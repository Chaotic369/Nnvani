package com.vani.app.assistant

import android.accessibilityservice.AccessibilityService
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import com.vani.app.VaniApp
import com.vani.app.executor.ScreenDriver
import com.vani.app.executor.ScreenOcr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Sending things to people on WhatsApp for the Live tools (send_media, whatsapp_message).
 * Nothing here asks for confirmation: the caller only gets here when the user clearly asked for the send.
 * The Send tap itself is done by the caller through the step executor, so it gets the same retries and logging as every other step.
 */
object Messaging {
    const val WA = "com.whatsapp"
    const val WA_BUSINESS = "com.whatsapp.w4b"

    /** The installed WhatsApp package (personal first), or null. */
    fun whatsappPkg(app: VaniApp): String? = listOf(WA, WA_BUSINESS).firstOrNull { app.repo.isInstalled(it) }

    /** Display name + international digits for a contact. Saved aliases with a number come first, then the phone's contacts. */
    suspend fun resolve(app: VaniApp, name: String): Pair<String, String>? = withContext<Pair<String, String>?>(Dispatchers.IO) {
        val q = name.trim()
        if (q.isEmpty()) return@withContext null
        ContactBook.findContact(app, q)?.let { b -> ContactBook.waDigits(b, ContactBook.cc(app))?.let { return@withContext b.name to it } }
        val (_, _, aliases) = app.repo.snapshot()
        val alias = aliases.firstOrNull { it.alias.equals(q, true) || it.contactName.equals(q, true) }
        // wa.me needs the full international number, so only a saved number that starts with "+" is trusted (same rule as the Controller).
        val digits = alias?.number?.trim()?.takeIf { it.startsWith("+") }?.filter(Char::isDigit)
        if (alias != null && digits != null && digits.length >= 8) return@withContext q to digits
        app.repo.whatsappNumber(q)
    }

    /** Opens WhatsApp's chat with [text] already typed. The caller then taps Send. */
    fun launchText(app: VaniApp, pkg: String, digits: String, text: String) {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits?text=" + Uri.encode(text)))
            .setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        app.startActivity(i)
    }

    /** Opens WhatsApp's share screen for one picture or video addressed to [digits]. The caller then taps Send. */
    fun launchFile(app: VaniApp, pkg: String, uri: Uri, mime: String, digits: String, caption: String) {
        val i = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra("jid", "$digits@s.whatsapp.net")
            .setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.clipData = android.content.ClipData.newRawUri("vani", uri)
        if (caption.isNotBlank()) i.putExtra(Intent.EXTRA_TEXT, caption)
        app.startActivity(i)
    }

    /** Takes a screenshot now and stores it in the gallery (Pictures/Vani) so WhatsApp can receive it. Null when the screen cannot be captured. */
    suspend fun saveScreenshot(app: VaniApp, svc: AccessibilityService): Pair<Uri, String>? {
        val bmp = ScreenOcr.screenshot(svc) ?: return null
        return withContext<Pair<Uri, String>?>(Dispatchers.IO) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "vani_${System.currentTimeMillis()}.png")
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (android.os.Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Vani")
            }
            val uri = app.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext null
            val written = runCatching {
                app.contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } ?: false
            }.getOrDefault(false)
            if (!written) {
                runCatching { app.contentResolver.delete(uri, null, null) }
                return@withContext null
            }
            uri to "image/png"
        }
    }

    /** The newest photo or video in the gallery ([kind] = "photo" or "video"). Needs the photo permission. */
    suspend fun newestMedia(app: VaniApp, kind: String): Pair<Uri, String>? = withContext<Pair<Uri, String>?>(Dispatchers.IO) {
        val video = kind.contains("video")
        val base = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        runCatching {
            app.contentResolver.query(base, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.MIME_TYPE), null, null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                if (!c.moveToFirst()) null
                else ContentUris.withAppendedId(base, c.getLong(0)) to (c.getString(1) ?: if (video) "video/*" else "image/*")
            }
        }.getOrNull()
    }

    /** The newest downloaded file from MediaStore.Downloads (API 29+), or null. */
    suspend fun newestDownload(app: VaniApp): Pair<Uri, String>? = withContext<Pair<Uri, String>?>(Dispatchers.IO) {
        if (android.os.Build.VERSION.SDK_INT < 29) return@withContext null
        val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        runCatching {
            app.contentResolver.query(base, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.MIME_TYPE), null, null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                if (!c.moveToFirst()) null
                else ContentUris.withAppendedId(base, c.getLong(0)) to (c.getString(1) ?: "*/*")
            }
        }.getOrNull()
    }

    /** Verifies whether a new file actually landed in Downloads, Images or Videos within the last [sinceSec] seconds. */
    suspend fun recentDownloads(app: VaniApp, sinceSec: Int = 120, query: String = ""): String = withContext(Dispatchers.IO) {
        val sec = sinceSec.coerceIn(10, 600)
        val nowMs = System.currentTimeMillis()
        val cutoffSec = (nowMs / 1000L) - sec
        val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.length >= 2 }
        data class Hit(val name: String, val size: Long, val ageSec: Long, val where: String)
        val hits = ArrayList<Hit>()
        fun matches(name: String) = words.isEmpty() || words.any { name.lowercase().contains(it) }
        fun scanUri(uri: Uri, where: String) {
            runCatching {
                val cols = arrayOf(
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.DATE_ADDED,
                    MediaStore.MediaColumns.DATE_MODIFIED,
                )
                val sel = "${MediaStore.MediaColumns.DATE_ADDED} >= ? OR ${MediaStore.MediaColumns.DATE_MODIFIED} >= ?"
                val args = arrayOf(cutoffSec.toString(), cutoffSec.toString())
                app.contentResolver.query(uri, cols, sel, args, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")?.use { c ->
                    var count = 0
                    while (c.moveToNext() && count < 10) {
                        val name = c.getString(0) ?: continue
                        if (!matches(name)) continue
                        val size = c.getLong(1)
                        val ts = maxOf(c.getLong(2), c.getLong(3))
                        val age = ((nowMs / 1000L) - ts).coerceAtLeast(0L)
                        hits += Hit(name, size, age, where)
                        count++
                    }
                }
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) scanUri(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "Downloads")
        scanUri(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Images")
        scanUri(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Videos")
        runCatching {
            @Suppress("DEPRECATION")
            val dir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
            dir?.listFiles()?.filter { it.isFile && it.lastModified() >= nowMs - sec * 1000L && matches(it.name) }
                ?.sortedByDescending { it.lastModified() }?.take(10)
                ?.forEach { f ->
                    if (hits.none { it.name.equals(f.name, true) }) {
                        hits += Hit(f.name, f.length(), ((nowMs - f.lastModified()) / 1000L).coerceAtLeast(0L), "Downloads")
                    }
                }
        }
        val uniq = hits.distinctBy { it.name.lowercase() }.sortedBy { it.ageSec }.take(6)
        if (uniq.isEmpty()) {
            "UNCONFIRMED: no new file" + (if (words.isNotEmpty()) " matching \"$query\"" else "") +
                " was found in Downloads, Images or Videos in the last ${sec}s. Do NOT claim the download succeeded unless the screen explicitly confirms it."
        } else {
            val summary = uniq.joinToString("; ") { h ->
                val kb = if (h.size >= 1024) "${h.size / 1024} KB" else "${h.size} B"
                "\"${h.name}\" ($kb, ${h.ageSec}s ago, ${h.where})"
            }
            "VERIFIED: found ${uniq.size} recent file(s): $summary."
        }
    }

    /** Waits up to [ms] for [pkg] to be in front, so the Send tap lands in WhatsApp and not in Vani. */
    suspend fun waitForApp(drv: ScreenDriver, pkg: String, ms: Long = 6000): Boolean {
        var waited = 0L
        while (waited < ms) {
            if (drv.currentPackage() == pkg) return true
            delay(250); waited += 250
        }
        return false
    }
}
