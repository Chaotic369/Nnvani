package com.vani.app.executor

import java.util.Calendar
import java.util.TimeZone

/**
 * Turns spoken times into a moment, no AI: "in 30 minutes", "tomorrow at 5 pm", "friday 6:30 pm", "at 9", "tonight",
 * "till 8", "for 2 hours". Pure (no Android) so it is unit tested. Returns null when nothing usable was said.
 */
object WhenParser {
    private val DAYS = listOf("sunday", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday")
    private val REL = Regex("""\bin\s+(\d+|an?)\s*(minute|min|hour|hr|day|week)s?\b""")
    private val AMPM = Regex("""\b(\d{1,2})(?::(\d{2}))?\s*(am|pm)\b""")
    private val AT24 = Regex("""\bat\s+(\d{1,2})(?::(\d{2}))?\b""")
    private val BARE = Regex("""^(?:till|until|by)?\s*(\d{1,2})(?::(\d{2}))?$""")

    fun parse(phrase: String, now: Long, tz: TimeZone = TimeZone.getDefault()): Long? {
        var p = phrase.lowercase().replace("a.m.", "am").replace("p.m.", "pm").replace(Regex("\\s+"), " ").trim()
        if (p.isEmpty()) return null
        p = p.replace(Regex("^(?:till|until|by)\\s+"), "").replace(Regex("^for\\s+(?=\\d|an?\\s)"), "in ")
        REL.find(p)?.let { m ->
            val n = m.groupValues[1].let { if (it == "a" || it == "an") 1L else it.toLong() }
            val unit = when (m.groupValues[2]) { "minute", "min" -> 60_000L; "hour", "hr" -> 3_600_000L; "day" -> 86_400_000L; else -> 7 * 86_400_000L }
            return now + n * unit
        }
        val cal = Calendar.getInstance(tz).apply { timeInMillis = now }
        var dayOffset: Int? = null
        when {
            "day after tomorrow" in p -> dayOffset = 2
            "tomorrow" in p -> dayOffset = 1
            "today" in p || "tonight" in p -> dayOffset = 0
            else -> DAYS.indexOfFirst { it in p }.takeIf { it >= 0 }?.let { d ->
                val today = cal.get(Calendar.DAY_OF_WEEK) - 1
                dayOffset = ((d - today + 7) % 7).let { if (it == 0) 7 else it }
            }
        }
        var hour: Int? = null; var min = 0; var explicitAmPm = false
        when {
            "noon" in p -> hour = 12
            "midnight" in p -> { hour = 0; if (dayOffset == null) dayOffset = 1 }
            else -> {
                val a = AMPM.find(p)
                if (a != null) {
                    val h = a.groupValues[1].toInt(); if (h !in 1..12) return null
                    min = a.groupValues[2].ifEmpty { "0" }.toInt()
                    hour = (h % 12) + if (a.groupValues[3] == "pm") 12 else 0; explicitAmPm = true
                } else {
                    val b = AT24.find(p) ?: BARE.find(p)
                    if (b != null) {
                        val h = b.groupValues[1].toInt(); if (h > 23) return null
                        min = b.groupValues[2].ifEmpty { "0" }.toInt(); hour = h
                        if ("tonight" in p && h < 12) hour = h + 12
                    }
                }
            }
        }
        if (min > 59) return null
        if (hour == null && dayOffset == null) return null
        if (hour == null) { hour = if ("tonight" in p) 20 else 9 }
        cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0); cal.set(Calendar.HOUR_OF_DAY, hour!!); cal.set(Calendar.MINUTE, min)
        if (dayOffset != null) { cal.add(Calendar.DAY_OF_YEAR, dayOffset!!); return cal.timeInMillis }
        // only a time was said: the next time that clock reading comes round
        if (cal.timeInMillis > now) return cal.timeInMillis
        if (!explicitAmPm && hour!! < 12) { val pm = cal.timeInMillis + 12 * 3_600_000L; if (pm > now) return pm }
        cal.add(Calendar.DAY_OF_YEAR, 1)
        return cal.timeInMillis
    }
}

/** Short spoken wording for a moment, relative to now: "3:30 PM", "tomorrow 3:30 PM", "Fri 3:30 PM". */
object WhenSpeak {
    fun describe(at: Long, now: Long, allDay: Boolean = false, tz: TimeZone = TimeZone.getDefault()): String {
        fun day(t: Long) = Calendar.getInstance(tz).apply { timeInMillis = t; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
        val diffDays = Math.round((day(at) - day(now)) / 86_400_000.0).toInt()
        val clock = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault()).apply { timeZone = tz }.format(java.util.Date(at))
        val dayName = when {
            diffDays == 0 -> ""
            diffDays == 1 -> "tomorrow"
            diffDays in 2..6 -> java.text.SimpleDateFormat("EEE", java.util.Locale.getDefault()).apply { timeZone = tz }.format(java.util.Date(at))
            else -> java.text.SimpleDateFormat("d MMM", java.util.Locale.getDefault()).apply { timeZone = tz }.format(java.util.Date(at))
        }
        return (if (allDay) (if (dayName.isEmpty()) "today, all day" else "$dayName, all day") else listOf(dayName, clock).filter { it.isNotEmpty() }.joinToString(" ")).trim()
    }
}

data class NotifItem(val app: String, val title: String, val text: String, val whenMs: Long)

/** Newest first, filtered by app, deduplicated, trimmed to something worth saying aloud. */
object NotificationDigest {
    fun summarize(items: List<NotifItem>, count: Int, appFilter: String = ""): String {
        val f = appFilter.trim().lowercase()
        val all = items.filter { (it.title.isNotBlank() || it.text.isNotBlank()) && (f.isEmpty() || it.app.lowercase().contains(f)) }
            .distinctBy { Triple(it.app, it.title, it.text) }.sortedByDescending { it.whenMs }
        if (all.isEmpty()) return "VERIFIED: no notifications" + (if (f.isEmpty()) "." else " from $appFilter.")
        val n = count.coerceIn(1, 10)
        val lines = all.take(n).map { i ->
            val body = listOf(i.title, i.text).filter { it.isNotBlank() }.joinToString(": ").replace(Regex("\\s+"), " ").take(140)
            "${i.app}: $body"
        }
        val more = all.size - lines.size
        return "VERIFIED: " + lines.joinToString("\n") + if (more > 0) "\n(and $more more)" else ""
    }
}
