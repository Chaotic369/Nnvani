package com.vani.app.executor

import android.accessibilityservice.AccessibilityService
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.view.Display
import com.vani.app.VaniApp
import com.vani.app.data.Step
import com.vani.app.data.StepType
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Fallback helpers that make automation survive apps with poor accessibility trees.
 * Ported from the "whole fix" project into the com.vani.app executor.
 */

/** Opens URLs and web searches straight through Intents, skipping the browser's address bar entirely. */
object IntentBypass {
    private fun normalize(url: String) = url.trim().let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }

    fun openUrl(ctx: Context, url: String, preferredPackage: String? = null): Boolean {
        val target = normalize(url)
        val asked = preferredPackage?.takeIf { it.isNotBlank() }
        val pkg = asked ?: taughtAppFor(ctx, target)
        return try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pkg != null) i.setPackage(pkg)
            ctx.startActivity(i)
            true
        } catch (e: ActivityNotFoundException) {
            // Retry with the system default only when the wanted app is not installed. An installed app that cannot open
            // the link must not be silently replaced by another one.
            if (asked != null && ctx.packageManager.getLaunchIntentForPackage(asked) == null) openUrl(ctx, target, null) else false
        } catch (e: Exception) { false }
    }

    /** The app the user taught for this site: "youtube" for YouTube links, "spotify" for Spotify links, and so on. */
    private fun taughtAppFor(ctx: Context, url: String): String? {
        val host = Uri.parse(url).host?.lowercase() ?: return null
        val names = when {
            host == "music.youtube.com" -> listOf("youtube music", "yt music")
            host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com") -> listOf("youtube", "yt")
            else -> {
                val p = host.split('.')
                val i = if (p.size >= 3 && p[p.size - 2] in setOf("co", "com")) p.size - 3 else p.size - 2
                listOfNotNull(p.getOrNull(i)?.takeIf { it != "google" })
            }
        }
        return names.firstNotNullOfOrNull { com.vani.app.assistant.ContactBook.findApp(ctx, it) }
            ?.takeIf { ctx.packageManager.getLaunchIntentForPackage(it) != null }
    }

    /** A link that follows "open app X" (or belongs to an action of app X) is opened in X when X can handle it. */
    fun bind(ctx: Context, steps: List<Step>, owner: String?): List<Step> {
        var cur = owner
        return steps.map { s ->
            if (s.type == StepType.LAUNCH) {
                cur = s.value
                s
            } else if (s.type == StepType.OPEN_URL && s.appPkg.isNullOrBlank()) {
                val p = cur
                val u = s.value
                if (p != null && u != null && !isBrowser(p) && canOpen(ctx, u, p)) s.copy(appPkg = p) else s
            } else s
        }
    }

    private fun isBrowser(p: String) = listOf("chrome", "browser", "firefox", "brave", "emmx", "opera").any { p.contains(it, true) }

    private fun canOpen(ctx: Context, url: String, pkg: String): Boolean = runCatching {
        ctx.packageManager.resolveActivity(Intent(Intent.ACTION_VIEW, Uri.parse(normalize(url))).setPackage(pkg), 0) != null
    }.getOrDefault(false)

    /** Web search in the user's default browser (plain https URL, no Google app or Google API). */
    fun searchWeb(ctx: Context, query: String, preferredPackage: String? = null): Boolean {
        val wantChrome = runCatching { VaniApp.get(ctx).latestPrefs.searchBrowser }.getOrDefault("chrome") != "default"
        val pkg = preferredPackage ?: if (wantChrome) CHROME else null
        return openUrl(ctx, "https://www.google.com/search?q=" + Uri.encode(query), pkg)
    }

    /** Chrome. When it is missing, openUrl retries with the default browser. */
    const val CHROME = "com.android.chrome"
}

/** Clipboard helper used when ACTION_SET_TEXT is refused by a field. The text is never logged. */
object ClipboardPaste {
    fun copy(ctx: Context, text: String): Boolean = try {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("vani_input", text)) != null
    } catch (e: Exception) { false }
}

/** Screenshot + on-device OCR so a tap can still find text that has no accessibility node. Needs Android 11+. */
object ScreenOcr {
    private val executor = Executors.newSingleThreadExecutor()
    /** One warm recogniser for the whole process: creating and closing one per call reloads the model every time. */
    private val sharedRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    /** Runs one tiny recognition in the background at start, so the first real OCR (first sparse / web screen) does not load the model. */
    suspend fun warm() { runCatching { lines(Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)) } }

    private suspend fun takeRaw(service: AccessibilityService): Pair<Bitmap?, Int> {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null to -1
            return suspendCancellableCoroutine { c ->
                try {
                    service.takeScreenshot(Display.DEFAULT_DISPLAY, executor, object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val bmp = try {
                                Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                            } catch (e: Exception) { null } finally { runCatching { result.hardwareBuffer.close() } }
                            if (c.isActive) c.resume(bmp to 0)
                        }
                        override fun onFailure(errorCode: Int) { if (c.isActive) c.resume(null to errorCode) }
                    })
                } catch (e: Exception) { if (c.isActive) c.resume(null to -1) }
            }
        }

        suspend fun screenshot(service: AccessibilityService): Bitmap? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
            val ov = runCatching { VaniApp.get(service).overlay }.getOrNull()
            ov?.setHiddenForCapture(true)
            return try {
                delay(45)
                val (first, code) = takeRaw(service)
                if (first != null) first
                else if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    delay(350)
                    takeRaw(service).first
                } else null
            } finally {
                ov?.setHiddenForCapture(false)
            }
        }

        /**
         * Draws Set-of-Mark numbered bounding boxes (#1, #2...) and subtle 0.0..1.0 edge coordinate rulers on a scaled copy
         * so multimodal Gemini models can tap numbered nodes OR pinpoint exact coordinates on canvas/WebView/game UIs.
         */
        fun annotate(bmp: Bitmap, nodes: List<IndexedNode>, screenW: Int, screenH: Int, maxSide: Int = 960): Bitmap {
            val k = minOf(1f, maxSide.toFloat() / maxOf(bmp.width, bmp.height))
            val out = (if (k < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt().coerceAtLeast(1), (bmp.height * k).toInt().coerceAtLeast(1), true) else bmp)
                .copy(Bitmap.Config.ARGB_8888, true)
            val canvas = Canvas(out)
            val sx = out.width.toFloat() / screenW.coerceAtLeast(1)
            val sy = out.height.toFloat() / screenH.coerceAtLeast(1)

            // Subtle 0.2..0.8 coordinate ticks along top and left edges for raw coordinate grounding.
            val rulerBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xAA000000.toInt(); style = Paint.Style.FILL }
            val rulerTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = (out.width * 0.022f).coerceIn(14f, 22f); typeface = Typeface.DEFAULT_BOLD }
            val gridLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26FFFFFF; strokeWidth = 1f }
            for (step in listOf(2, 4, 6, 8)) {
                val f = step / 10f
                val tx = out.width * f; val ty = out.height * f
                canvas.drawLine(tx, 0f, tx, 14f, gridLine)
                canvas.drawLine(0f, ty, 14f, ty, gridLine)
                val lbl = "0.$step"
                val tw = rulerTxt.measureText(lbl)
                canvas.drawRoundRect(RectF(tx - tw / 2f - 4f, 2f, tx + tw / 2f + 4f, rulerTxt.textSize + 6f), 4f, 4f, rulerBg)
                canvas.drawText(lbl, tx - tw / 2f, rulerTxt.textSize + 2f, rulerTxt)
                canvas.drawRoundRect(RectF(2f, ty - rulerTxt.textSize / 2f - 3f, tw + 10f, ty + rulerTxt.textSize / 2f + 3f), 4f, 4f, rulerBg)
                canvas.drawText(lbl, 6f, ty + rulerTxt.textSize / 2f - 2f, rulerTxt)
            }

            // Skip full-screen background wrappers and prioritize inputs, large image/card targets, and interactive controls.
            val fullArea = screenW.toLong() * screenH.toLong()
            val usable = nodes.filter { it.bounds.area > 0 && it.bounds.area < (fullArea * 0.82).toLong() }
            val picked = (
                usable.filter { it.editable } +
                usable.filter { !it.editable && it.clickable && it.bounds.area >= 12000 } +
                usable.filter { !it.editable && it.clickable && it.bounds.area < 12000 } +
                usable.filter { !it.editable && !it.clickable }
            ).take(100)
            val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f }
            val tagBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            val tagTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = (out.width * 0.026f).coerceIn(16f, 26f); typeface = Typeface.DEFAULT_BOLD }
            val usedBadges = ArrayList<RectF>()

            for (n in picked) {
                val l = (n.bounds.l * sx).coerceIn(0f, out.width - 2f)
                val t = (n.bounds.t * sy).coerceIn(0f, out.height - 2f)
                val r = (n.bounds.r * sx).coerceIn(l + 2f, out.width.toFloat())
                val b = (n.bounds.b * sy).coerceIn(t + 2f, out.height.toFloat())
                val accent = when {
                    n.editable -> Color.parseColor("#F59E0B")
                    n.clickable -> Color.parseColor("#22D3EE")
                    else -> Color.parseColor("#E879F9")
                }
                boxPaint.color = (accent and 0x00FFFFFF) or 0xAA000000.toInt()
                canvas.drawRect(l, t, r, b, boxPaint)

                val label = n.idx.toString()
                val bw = tagTxt.measureText(label) + 10f
                val bh = tagTxt.textSize + 6f
                val maxX = (out.width - bw - 2f).coerceAtLeast(2f)
                val maxY = (out.height - bh - 2f).coerceAtLeast(2f)
                val spots = listOf(
                    l.coerceIn(2f, maxX) to t.coerceIn(2f, maxY),
                    (r - bw).coerceIn(2f, maxX) to t.coerceIn(2f, maxY),
                    l.coerceIn(2f, maxX) to (b - bh).coerceIn(2f, maxY),
                    (r - bw).coerceIn(2f, maxX) to (b - bh).coerceIn(2f, maxY),
                )
                val badge = spots.map { (bx, by) -> RectF(bx, by, bx + bw, by + bh) }
                    .firstOrNull { cand -> usedBadges.none { RectF.intersects(it, cand) } }
                    ?: RectF(spots[0].first, spots[0].second, spots[0].first + bw, spots[0].second + bh)
                usedBadges += badge
                tagBg.color = 0xDD000000.toInt()
                canvas.drawRoundRect(badge, 5f, 5f, tagBg)
                boxPaint.color = accent
                canvas.drawRoundRect(badge, 5f, 5f, boxPaint)
                canvas.drawText(label, badge.left + 5f, badge.bottom - 5f, tagTxt)
            }
            return out
        }

    /** Every recognised text line with its centre in screen pixels (reading order). */
    suspend fun lines(bmp: Bitmap, max: Int = 80): List<OcrLine> {
        val recognizer = sharedRecognizer
        return suspendCancellableCoroutine { c ->
            recognizer.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { text ->
                    val out = text.textBlocks.flatMap { it.lines }.mapNotNull { l -> l.boundingBox?.let { OcrLine(l.text, it.centerX(), it.centerY()) } }
                    if (c.isActive) c.resume(out.take(max))
                }
                .addOnFailureListener { if (c.isActive) c.resume(emptyList()) }
        }
    }

    /** Downscaled JPEG (base64) for sending the screen to a vision model. */
        fun jpegBase64(bmp: Bitmap, maxSide: Int = 960, quality: Int = 72): String {
            val k = maxSide.toFloat() / maxOf(bmp.width, bmp.height)
            val small = if (k < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true) else bmp
            val bo = java.io.ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, quality, bo)
            return android.util.Base64.encodeToString(bo.toByteArray(), android.util.Base64.NO_WRAP)
        }

        /** Centre of the best matching on-screen text line or word for [label], in screen pixels (exact > whole-word > substring). */
        suspend fun find(service: AccessibilityService, label: String): Pair<Int, Int>? {
            val bmp = screenshot(service) ?: return null
            val q = label.trim()
            if (q.isEmpty()) return null
            val wordRx = Regex("(?i)(?<![\\p{L}\\p{N}])" + Regex.escape(q) + "(?![\\p{L}\\p{N}])")
            val recognizer = sharedRecognizer
            return try {
                suspendCancellableCoroutine { c ->
                    recognizer.process(InputImage.fromBitmap(bmp, 0))
                        .addOnSuccessListener { text ->
                            var best: Rect? = null; var bestScore = Int.MAX_VALUE
                            fun offer(r: Rect?, score: Int) { if (r != null && score < bestScore) { bestScore = score; best = r } }
                            for (b in text.textBlocks) for (l in b.lines) {
                                val lt = l.text.trim()
                                when {
                                    lt.equals(q, true) -> offer(l.boundingBox, 0)
                                    wordRx.containsMatchIn(lt) -> offer(l.boundingBox, 2)
                                    q.length >= 3 && lt.contains(q, true) -> offer(l.boundingBox, 4)
                                }
                                for (el in l.elements) {
                                    val et = el.text.trim()
                                    when {
                                        et.equals(q, true) -> offer(el.boundingBox, 1)
                                        q.length >= 3 && et.startsWith(q, true) -> offer(el.boundingBox, 3)
                                        q.length >= 4 && et.contains(q, true) -> offer(el.boundingBox, 5)
                                    }
                                }
                            }
                            if (c.isActive) c.resume(best?.let { it.centerX() to it.centerY() })
                        }
                        .addOnFailureListener { if (c.isActive) c.resume(null) }
                }
            } finally { }
        }
}
