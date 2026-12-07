package com.vani.app.executor

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import java.util.Calendar

/** Notifications, calendar, reminders and timed Do Not Disturb. Results start VERIFIED / UNCONFIRMED / FAILED. */
object Planner {
    private fun has(c: Context, p: String) = c.checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------- notifications
    fun readNotifications(c: Context, appFilter: String, count: Int): String {
        val svc = NotificationCleaner.instance
            ?: throw StepFailure("FAILED: Notification access is off. Open Settings > Notification access > Vani, switch it on, then ask again.")
        val pm = c.packageManager
        val items = runCatching { svc.activeNotifications.toList() }.getOrDefault(emptyList()).filter {
            !it.isOngoing && it.packageName != c.packageName && (it.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0
        }.map {
            val ex = it.notification.extras
            val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(it.packageName, 0)).toString() }.getOrDefault(it.packageName)
            NotifItem(label, ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
                (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty(), it.postTime)
        }
        return NotificationDigest.summarize(items, count, appFilter)
    }

    // ---------------------------------------------------------------- calendar
    private fun dayStart(t: Long) = Calendar.getInstance().apply { timeInMillis = t; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis

    /** day = today (default), tomorrow or week. */
    fun readCalendar(c: Context, day: String): String {
        PhoneOps.need(c, Manifest.permission.READ_CALENDAR, "Reading the calendar")
        val now = System.currentTimeMillis()
        val d = day.lowercase()
        val (from, to, label) = when {
            "tomorrow" in d -> Triple(dayStart(now) + 86_400_000L, dayStart(now) + 2 * 86_400_000L, "tomorrow")
            "week" in d -> Triple(now, now + 7 * 86_400_000L, "this week")
            else -> Triple(now, dayStart(now) + 86_400_000L, "today")
        }
        val b = CalendarContract.Instances.CONTENT_URI.buildUpon(); ContentUris.appendId(b, from); ContentUris.appendId(b, to)
        val out = ArrayList<String>()
        c.contentResolver.query(b.build(), arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION),
            null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { cur ->
            while (cur.moveToNext() && out.size < 10) {
                val allDay = cur.getInt(2) != 0
                val loc = cur.getString(3)?.takeIf { it.isNotBlank() }?.let { " at $it" }.orEmpty()
                out += "${cur.getString(0)?.ifBlank { null } ?: "Untitled"}, ${WhenSpeak.describe(cur.getLong(1), now, allDay)}$loc"
            }
        }
        return if (out.isEmpty()) "VERIFIED: nothing on the calendar $label." else "VERIFIED: ${out.size} event${if (out.size > 1) "s" else ""} $label:\n" + out.joinToString("\n")
    }

    private fun writableCalendar(c: Context): Long? {
        var first: Long? = null
        c.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY),
            "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL}>=${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR} AND ${CalendarContract.Calendars.VISIBLE}=1",
            null, null
        )?.use { cur ->
            while (cur.moveToNext()) { val id = cur.getLong(0); if (cur.getInt(1) != 0) return id; if (first == null) first = id }
        }
        return first
    }

    /** Adds the event, then reads it back. [alertMinutes] < 0 = no alert. Returns the VERIFIED line. */
    fun addEvent(c: Context, title: String, startMs: Long, minutes: Int, alertMinutes: Int = 10): String {
        PhoneOps.need(c, Manifest.permission.WRITE_CALENDAR, "Adding to the calendar")
        if (title.isBlank()) throw StepFailure("FAILED: the event has no title.")
        val cal = writableCalendar(c) ?: throw StepFailure("FAILED: there is no writable calendar on this phone. Add a Google account or a calendar app first.")
        val v = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, cal); put(CalendarContract.Events.TITLE, title.trim())
            put(CalendarContract.Events.DTSTART, startMs); put(CalendarContract.Events.DTEND, startMs + minutes.coerceIn(1, 24 * 60) * 60_000L)
            put(CalendarContract.Events.EVENT_TIMEZONE, java.util.TimeZone.getDefault().id); put(CalendarContract.Events.HAS_ALARM, if (alertMinutes >= 0) 1 else 0)
        }
        val uri = c.contentResolver.insert(CalendarContract.Events.CONTENT_URI, v) ?: throw StepFailure("FAILED: the calendar refused the event.")
        val id = ContentUris.parseId(uri)
        if (alertMinutes >= 0) runCatching {
            c.contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, ContentValues().apply {
                put(CalendarContract.Reminders.EVENT_ID, id); put(CalendarContract.Reminders.MINUTES, alertMinutes); put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
            })
        }
        var seen = false
        c.contentResolver.query(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id), arrayOf(CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART), null, null, null)?.use {
            seen = it.moveToFirst() && it.getLong(1) == startMs
        }
        if (!seen) return "UNCONFIRMED: asked the calendar to add \"$title\" but could not read it back."
        return "VERIFIED: added \"${title.trim()}\" ${WhenSpeak.describe(startMs, System.currentTimeMillis())}."
    }

    /** A reminder: a calendar event with an alert at the exact time; with no calendar access, a labelled alarm in the clock app (within 24 h). */
    fun remind(c: Context, text: String, atMs: Long): String {
        val now = System.currentTimeMillis()
        if (atMs <= now) throw StepFailure("FAILED: that time has already passed.")
        if (has(c, Manifest.permission.WRITE_CALENDAR)) {
            val r = runCatching { addEvent(c, "Reminder: ${text.trim()}", atMs, 5, 0) }
            if (r.isSuccess) return r.getOrThrow().replace("added \"Reminder: ", "reminder set: \"").replace("VERIFIED: added", "VERIFIED:")
            if (atMs - now > 24 * 3_600_000L) throw StepFailure(r.exceptionOrNull()?.message ?: "FAILED: could not set the reminder.")
        } else if (atMs - now > 24 * 3_600_000L) throw StepFailure("FAILED: reminders more than a day ahead need the Calendar permission. Open Vani's app info and allow Calendar.")
        val cal = Calendar.getInstance().apply { timeInMillis = atMs }
        val ok = runCatching {
            c.startActivity(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, cal.get(Calendar.HOUR_OF_DAY)).putExtra(AlarmClock.EXTRA_MINUTES, cal.get(Calendar.MINUTE))
                .putExtra(AlarmClock.EXTRA_MESSAGE, text.trim()).putExtra(AlarmClock.EXTRA_SKIP_UI, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        if (!ok) throw StepFailure("FAILED: no clock app could set the reminder.")
        return "UNCONFIRMED: set a labelled alarm \"${text.trim()}\" for ${WhenSpeak.describe(atMs, now)} in the clock app (it cannot be read back)."
    }

    // ---------------------------------------------------------------- timed Do Not Disturb
    private const val DND_CODE = 7313
    private fun dndIntent(c: Context) = PendingIntent.getBroadcast(c, DND_CODE, Intent(c, DndOffReceiver::class.java).setAction("com.vani.app.DND_OFF"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun dndCancel(c: Context) { runCatching { (c.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(dndIntent(c)) } }

    /** Do Not Disturb on now, off again at [untilMs]. */
    fun dndUntil(c: Context, untilMs: Long): String {
        val now = System.currentTimeMillis()
        if (untilMs <= now) throw StepFailure("FAILED: that time has already passed.")
        val nm = c.getSystemService(NotificationManager::class.java)
        if (!nm.isNotificationPolicyAccessGranted) {
            runCatching { c.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            throw StepFailure("FAILED: Vani needs Do Not Disturb access. I opened that page; allow it, then ask again.")
        }
        nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val exact = android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        runCatching {
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, untilMs, dndIntent(c)) else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, untilMs, dndIntent(c))
        }.onFailure { runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, untilMs, dndIntent(c)) } }
        val on = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        val until = WhenSpeak.describe(untilMs, now)
        return if (on) "VERIFIED: Do Not Disturb is on until $until${if (exact) "." else " (give or take a few minutes: Android did not allow an exact alarm)."}"
        else "UNCONFIRMED: asked for Do Not Disturb until $until but the phone still reports it off."
    }
}

/** Fires when a timed Do Not Disturb ends. */
class DndOffReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent?) {
        runCatching {
            val nm = c.getSystemService(NotificationManager::class.java)
            if (nm.isNotificationPolicyAccessGranted) nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        }
    }
}
