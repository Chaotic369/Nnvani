package com.vani.app.executor

/** What the centre popup shows for one finished action. Pure data, no Android, so it is unit tested. */
enum class CardTone { OK, FAIL }

data class CardSpec(val icon: String, val title: String, val subtitle: String = "", val progress: Float? = null, val tone: CardTone = CardTone.OK)

object CardSpecs {
    /** Tools that only look or think: no popup, they would flash on every step. */
    private val SILENT = setOf(
        "read_screen", "search_screen", "task_start", "device_state", "ai_step", "list_skills", "find_apps", "tap_element", "tap_node",
        "hold_element", "type_text", "scroll", "wait", "save_password", "type_password", "end_session", "run_skill", "repeat_task",
    )
    private val ICONS = mapOf(
        "flashlight" to ("🔦" to "Flashlight"), "torch" to ("🔦" to "Flashlight"), "volume" to ("🔊" to "Volume"), "brightness" to ("☀️" to "Brightness"),
        "mute" to ("🔇" to "Mute"), "dnd" to ("🌙" to "Do Not Disturb"), "wifi" to ("📶" to "Wi-Fi"), "bluetooth" to ("🔵" to "Bluetooth"),
        "airplane" to ("✈️" to "Airplane mode"), "rotation" to ("🔄" to "Rotation"), "alarm" to ("⏰" to "Alarm"), "timer" to ("⏱️" to "Timer"),
        "camera" to ("📷" to "Camera"), "media" to ("🎵" to "Media"), "battery" to ("🔋" to "Battery"), "battery_saver" to ("🔋" to "Battery saver"),
        "hotspot" to ("📡" to "Hotspot"), "dark_mode" to ("🌓" to "Dark mode"), "location" to ("📍" to "Location"), "nfc" to ("📲" to "NFC"),
        "ringer" to ("🔔" to "Ringer"), "screen_timeout" to ("💡" to "Screen timeout"), "wake_screen" to ("💡" to "Screen on"),
        "font_scale" to ("🔠" to "Text size"), "clear_notifications" to ("🧹" to "Notifications cleared"), "time" to ("🕒" to "Time"),
        "date" to ("📅" to "Date"), "storage" to ("💾" to "Storage"), "speaker" to ("📢" to "Speaker"), "read_notifications" to ("🔔" to "Notifications"), "read_calendar" to ("📅" to "Calendar"), "add_event" to ("📅" to "Event added"), "remind_me" to ("⏰" to "Reminder set"), "dnd_for" to ("🌙" to "Do Not Disturb"), "read_sms" to ("✉️" to "Texts"), "call_log" to ("📒" to "Calls"), "redial" to ("📞" to "Redialing"), "call_back" to ("📞" to "Calling back"), "answer_call" to ("📞" to "Answered"), "end_call" to ("📵" to "Call ended"),
    )
    private val FRAC = Regex("(\\d+)\\s*/\\s*(\\d+)")
    private val PCT = Regex("(\\d{1,3})\\s*%")

    private fun title(s: String) = s.replace('_', ' ').replaceFirstChar { it.uppercase() }

    /** 0..1 read from a result such as "Music volume 7/15" or "Brightness 60%", else null. */
    fun progressOf(note: String): Float? {
        FRAC.find(note)?.let { val a = it.groupValues[1].toFloat(); val b = it.groupValues[2].toFloat(); if (b > 0f && a <= b) return a / b }
        PCT.find(note)?.let { return it.groupValues[1].toFloat().coerceIn(0f, 100f) / 100f }
        return null
    }

    private fun onOff(value: String, note: String): String {
        val v = value.lowercase()
        val n = note.lowercase()
        return when {
            v in setOf("on", "true", "1") || (v.isBlank() && Regex("\\bon\\b").containsMatchIn(n)) -> "On"
            v in setOf("off", "false", "0") || (v.isBlank() && Regex("\\boff\\b").containsMatchIn(n)) -> "Off"
            else -> ""
        }
    }

    fun forTool(name: String, args: Map<String, String>, ok: Boolean, note: String): CardSpec? {
        if (name in SILENT && ok) return null
        if (!ok) return CardSpec("⚠️", "Didn't work", note.lineSequence().firstOrNull().orEmpty().removePrefix("FAILED:").trim().take(70), tone = CardTone.FAIL)
        val key = (args["key"] ?: "").lowercase().replace(' ', '_')
        val value = args["value"] ?: ""
        return when (name) {
            "call" -> CardSpec("📞", "Calling", args["name"]?.takeIf { it.isNotBlank() } ?: args["number"].orEmpty())
            "launch_app" -> CardSpec("🚀", "Opening", args["appName"].orEmpty())
            "whatsapp_message", "telegram_message", "send_media", "send_sms" ->
                CardSpec("💬", if (note.startsWith("UNCONFIRMED")) "Maybe sent" else "Sent", (args["contact"] ?: args["name"] ?: "").take(40))
            "add_event" -> CardSpec("📅", "Event added", args["title"].orEmpty().take(40))
            "remind_me" -> CardSpec("⏰", "Reminder set", args["text"].orEmpty().take(40))
            "speaker" -> CardSpec("📢", "Speaker", if (args["on"] == "true") "On" else "Off")
            "save_contact", "save_contacts" -> CardSpec("👤", "Saved", args["name"].orEmpty())
            "web_search" -> CardSpec("🔎", "Searching", args["query"].orEmpty().take(40))
            "open_url" -> CardSpec("🌐", "Opening", args["url"].orEmpty().removePrefix("https://").take(40))
            "global_action" -> CardSpec("🧭", title(args["action"].orEmpty()))
            "open_settings" -> CardSpec("⚙️", "Settings", title(args["page"].orEmpty()))
            "system_action" -> {
                val (icon, label) = ICONS[key] ?: ("✨" to title(key.ifBlank { "Done" }))
                val state = onOff(value, note)
                val p = progressOf(note)
                val sub = when {
                    p != null -> "${(p * 100).toInt()}%"
                    state.isNotEmpty() -> state
                    else -> value.take(30)
                }
                CardSpec(icon, label, sub, p)
            }
            else -> {
                val (icon, label) = ICONS[name] ?: ("✨" to title(name))
                CardSpec(icon, label, "", progressOf(note))
            }
        }
    }
}
