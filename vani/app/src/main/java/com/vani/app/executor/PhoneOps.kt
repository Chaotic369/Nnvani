package com.vani.app.executor

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.telecom.TelecomManager
import android.telephony.SmsManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Messages and calls without touching the screen. Every result starts VERIFIED / UNCONFIRMED / FAILED, like the chat tools. */
object PhoneOps {
    private fun has(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    internal fun need(c: Context, p: String, why: String) {
        if (!has(c, p)) throw StepFailure("FAILED: $why needs the permission ${p.substringAfterLast('.')}. Open Vani's app info (Settings > Apps > Vani > Permissions) and allow it, then ask again.")
    }

    /** Name saved in the phone for [number], or the number itself. */
    fun nameFor(c: Context, number: String): String {
        if (number.isBlank() || !has(c, Manifest.permission.READ_CONTACTS)) return number.ifBlank { "Unknown" }
        return runCatching {
            c.contentResolver.query(Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: number
    }

    // ---------------------------------------------------------------- SMS
    /** Sends a text and waits (up to 6 s) for the phone's own "sent" result. */
    suspend fun sendSms(c: Context, number: String, text: String, who: String): String {
        need(c, Manifest.permission.SEND_SMS, "Sending a text")
        val n = number.trim()
        if (n.count(Char::isDigit) < 3) throw StepFailure("FAILED: \"$who\" has no usable number. Nothing was sent.")
        if (text.isBlank()) throw StepFailure("FAILED: the text is empty. Nothing was sent.")
        val action = "com.vani.app.SMS_SENT_" + System.nanoTime()
        val done = CompletableDeferred<Int>()
        val rx = object : BroadcastReceiver() { override fun onReceive(ctx: Context?, i: Intent?) { done.complete(resultCode) } }
        val appCtx = c.applicationContext
        if (android.os.Build.VERSION.SDK_INT >= 33) appCtx.registerReceiver(rx, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED) else appCtx.registerReceiver(rx, IntentFilter(action))
        try {
            val sm: SmsManager = if (android.os.Build.VERSION.SDK_INT >= 31) appCtx.getSystemService(SmsManager::class.java) else @Suppress("DEPRECATION") SmsManager.getDefault()
            val parts = sm.divideMessage(text)
            val pi = PendingIntent.getBroadcast(appCtx, 0, Intent(action).setPackage(appCtx.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            if (parts.size > 1) sm.sendMultipartTextMessage(n, null, parts, ArrayList(parts.map { pi }), null) else sm.sendTextMessage(n, null, text, pi, null)
            val code = withTimeoutOrNull(6000) { done.await() }
            return when (code) {
                Activity.RESULT_OK -> "VERIFIED: text to $who accepted by the network (${parts.size} part${if (parts.size > 1) "s" else ""})."
                null -> "UNCONFIRMED: the text to $who was handed to the phone but no result came back. Do not send it again unless the user asks."
                else -> throw StepFailure("FAILED: the text to $who was not sent (code $code). Check the signal and the SIM.")
            }
        } finally { runCatching { appCtx.unregisterReceiver(rx) } }
    }

    /** Newest messages in the inbox, optionally only from [from] (name or number). */
    suspend fun readSms(c: Context, from: String, count: Int, numbersOf: (String) -> List<String>): String = withContext(Dispatchers.IO) {
        need(c, Manifest.permission.READ_SMS, "Reading texts")
        val wanted = if (from.isBlank()) emptyList() else numbersOf(from).map { it.filter(Char::isDigit).takeLast(9) }.filter { it.isNotEmpty() }
        if (from.isNotBlank() && wanted.isEmpty()) throw StepFailure("FAILED: I found no number for \"$from\".")
        val out = ArrayList<String>()
        c.contentResolver.query(Uri.parse("content://sms/inbox"), arrayOf("address", "body", "date", "read"), null, null, "date DESC")?.use { cur ->
            while (cur.moveToNext() && out.size < count.coerceIn(1, 10)) {
                val addr = cur.getString(0) ?: continue
                if (wanted.isNotEmpty() && wanted.none { addr.filter(Char::isDigit).endsWith(it) }) continue
                val ago = ago(cur.getLong(2))
                out += "${nameFor(c, addr)} ($ago${if (cur.getInt(3) == 0) ", unread" else ""}): ${(cur.getString(1) ?: "").take(300)}"
            }
        }
        if (out.isEmpty()) "VERIFIED: no texts" + (if (from.isBlank()) "" else " from $from") + " in the inbox." else "VERIFIED: " + out.joinToString("\n")
    }

    // ---------------------------------------------------------------- call log
    private fun ago(t: Long): String {
        val m = ((System.currentTimeMillis() - t) / 60000).coerceAtLeast(0)
        return when { m < 1 -> "just now"; m < 60 -> "$m min ago"; m < 1440 -> "${m / 60} h ago"; else -> "${m / 1440} d ago" }
    }

    class LogRow(val number: String, val type: Int, val date: Long, val seconds: Long)

    fun rows(c: Context, kind: String, count: Int): List<LogRow> {
        need(c, Manifest.permission.READ_CALL_LOG, "Reading the call log")
        val sel = when (kind) {
            "missed" -> "${CallLog.Calls.TYPE}=${CallLog.Calls.MISSED_TYPE}"
            "incoming" -> "${CallLog.Calls.TYPE}=${CallLog.Calls.INCOMING_TYPE}"
            "outgoing" -> "${CallLog.Calls.TYPE}=${CallLog.Calls.OUTGOING_TYPE}"
            else -> null
        }
        val out = ArrayList<LogRow>()
        c.contentResolver.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION), sel, null, "${CallLog.Calls.DATE} DESC")?.use { cur ->
            while (cur.moveToNext() && out.size < count.coerceIn(1, 15)) out += LogRow(cur.getString(0) ?: "", cur.getInt(1), cur.getLong(2), cur.getLong(3))
        }
        return out
    }

    fun callLog(c: Context, kind: String, count: Int): String {
        val k = kind.lowercase().ifBlank { "all" }
        val l = rows(c, k, count)
        if (l.isEmpty()) return "VERIFIED: no ${if (k == "all") "" else "$k "}calls in the log."
        return "VERIFIED: " + l.joinToString("\n") {
            val t = when (it.type) { CallLog.Calls.MISSED_TYPE -> "missed"; CallLog.Calls.INCOMING_TYPE -> "incoming"; CallLog.Calls.OUTGOING_TYPE -> "outgoing"; CallLog.Calls.REJECTED_TYPE -> "rejected"; else -> "call" }
            "${nameFor(c, it.number)}: $t, ${ago(it.date)}${if (it.seconds > 0) ", ${it.seconds}s" else ""}"
        }
    }

    /** Dials the last number the user called. */
    fun redial(c: Context): String {
        val last = rows(c, "outgoing", 1).firstOrNull()?.number?.takeIf { it.isNotBlank() } ?: throw StepFailure("FAILED: there is no outgoing call in the log to redial.")
        return "VERIFIED: " + SystemControl.call(c, last).replaceFirst("Calling ", "Redialing ") + " (${nameFor(c, last)})"
    }

    /** Calls back the newest missed call. */
    fun callBack(c: Context): String {
        val last = rows(c, "missed", 1).firstOrNull()?.number?.takeIf { it.isNotBlank() } ?: throw StepFailure("FAILED: there is no missed call to call back.")
        return "VERIFIED: " + SystemControl.call(c, last) + " (${nameFor(c, last)})"
    }

    // ---------------------------------------------------------------- live call control
    private fun telecom(c: Context): TelecomManager { need(c, Manifest.permission.ANSWER_PHONE_CALLS, "Answering or ending a call"); return c.getSystemService(TelecomManager::class.java) }

    @Suppress("MissingPermission") fun answer(c: Context): String { telecom(c).acceptRingingCall(); return "UNCONFIRMED: asked the phone to answer the ringing call." }

    /** Hangs up the active call, or rejects the ringing one. */
    @Suppress("MissingPermission", "DEPRECATION") fun hangUp(c: Context): String {
        val ok = telecom(c).endCall()
        if (!ok) throw StepFailure("FAILED: there was no call to end.")
        return "VERIFIED: the call was ended."
    }

    fun speaker(c: Context, on: Boolean): String {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        @Suppress("DEPRECATION") run { am.isSpeakerphoneOn = on }
        @Suppress("DEPRECATION") val now = am.isSpeakerphoneOn
        return if (now == on) "VERIFIED: speaker is ${if (on) "on" else "off"}." else "UNCONFIRMED: asked for speaker ${if (on) "on" else "off"} but the phone reports it ${if (now) "on" else "off"} (it only applies during a call)."
    }
}
