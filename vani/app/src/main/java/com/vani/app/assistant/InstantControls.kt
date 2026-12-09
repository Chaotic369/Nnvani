package com.vani.app.assistant

import android.content.Context
import android.content.Intent
import com.vani.app.VaniApp
import com.vani.app.data.ActionDef
import com.vani.app.data.AppDef
import com.vani.app.executor.VaniAccessibilityService
import kotlinx.serialization.json.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first

/** Voice control over the app's own features ("overlay opacity 60", "turbo on", "accent red", "overlay settings", "stop live mode"). Runs the change itself, no model call. */
object AppVoice {
    class Cmd(val key: String, val say: String, val delayMs: Long, val exec: suspend (VaniApp) -> Unit)

    private class Num(val key: String, val min: Double, val max: Double, val whole: Boolean, val w: Boolean, val unit: String, val label: String)
    private class Tog(val key: String, val w: Boolean, val label: String)
    private class Col(val key: String, val w: Boolean, val label: String, val def: String)

    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private val queue = java.util.concurrent.ConcurrentLinkedQueue<Pair<Long, String>>()
    private var lastSig = ""
    private var lastAt = 0L
    private var pend: Runnable? = null
    private var pendKey = ""

    private val NOISE = Regex("[^a-z0-9#.% ]")
    private val SPLIT = Regex("\\s+")
    private val HEX = Regex("#[0-9a-f]{6}")
    private val LEAD = setOf("vani", "hey", "ok", "okay", "please", "can", "could", "you", "set", "make", "turn", "switch", "change", "put", "the", "my")
    private val TAIL = setOf("please", "now", "thanks", "thank", "you")
    private val ON = setOf("on", "enable", "enabled", "activate", "yes")
    private val OFF = setOf("off", "disable", "disabled", "deactivate", "no")
    private val UP = setOf("up", "increase", "raise", "higher", "more", "bigger", "larger")
    private val DOWN = setOf("down", "decrease", "lower", "less", "reduce", "smaller")
    private val NAVV = setOf("go", "to", "open", "show", "expand", "take", "me", "see", "the", "launch")
    private val TABS = setOf("home", "actions", "tasks", "settings", "chat", "apps", "history", "controls")
    private val SECTIONS = mapOf("gemini" to "Gemini", "live mode" to "Live mode", "voice" to "Voice", "voice output" to "Voice output", "sending" to "Sending and speed", "learning" to "Learning", "wake word" to "Wake word", "triggers" to "Triggers", "overlay" to "Overlay", "widgets" to "Widgets", "control blocks" to "Control blocks", "permissions" to "Permissions", "safety" to "Safety", "ai patch" to "AI Patch", "data" to "Data")
    private val COLORS = mapOf("red" to "#ff453a", "green" to "#32d74b", "blue" to "#0a84ff", "yellow" to "#ffd60a", "orange" to "#ff9f0a", "pink" to "#ff375f", "purple" to "#bf5af2", "violet" to "#8b5cf6", "cyan" to "#64d2ff", "teal" to "#30d5c8", "white" to "#ffffff", "black" to "#000000", "grey" to "#8e8e93", "gray" to "#8e8e93", "magenta" to "#e879f9", "lime" to "#a3e635", "indigo" to "#5e5ce6", "gold" to "#ffd700", "silver" to "#c0c0c0", "brown" to "#a2845e")
    private val ONES = mapOf("zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "fifteen" to 15, "sixteen" to 16, "seventeen" to 17, "eighteen" to 18, "nineteen" to 19)
    private val TENS = mapOf("twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50, "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90)
    private val WDEF = mapOf("size" to 30.0, "op" to 80.0, "rad" to 24.0, "dim" to 100.0, "mop" to 5.0, "mrad" to 24.0)

    private val SPECS: List<Pair<String, Any>> = run {
        val l = ArrayList<Pair<String, Any>>()
        fun r(s: Any, vararg n: String) { n.forEach { l.add(it to s) } }
        r(Num("silenceSec", 0.0, 10.0, false, false, " seconds", "Silence"), "silence before action", "silence time", "silence", "wait time")
        r(Num("wakeSensitivity", 0.0, 1.0, false, false, "", "Wake sensitivity"), "wake word sensitivity", "wake sensitivity", "sensitivity")
        r(Num("owwThreshold", 0.1, 0.95, false, false, "", "Wake threshold"), "wake word threshold", "wake threshold", "threshold")
        r(Num("overlayOpacity", 0.0, 100.0, true, false, " percent", "Overlay opacity"), "overlay background opacity", "overlay opacity", "caption opacity")
        r(Num("overlayText", 10.0, 34.0, false, false, "", "Overlay text size"), "overlay text size", "overlay font size", "caption text size")
        r(Num("overlayRadius", 0.0, 34.0, true, false, "", "Overlay corners"), "overlay corner radius", "overlay corners", "overlay radius", "caption corners")
        r(Num("overlayOrb", 44.0, 100.0, true, false, "", "Orb size"), "overlay orb size", "orb size")
        r(Num("overlayWidth", 120.0, 260.0, true, false, "", "Caption width"), "caption width", "overlay width")
        r(Num("size", 18.0, 56.0, true, true, "", "Timer text size"), "timer text size", "timer size", "time size")
        r(Num("op", 0.0, 100.0, true, true, " percent", "Timer opacity"), "timer background opacity", "timer opacity")
        r(Num("rad", 0.0, 32.0, true, true, "", "Timer corners"), "timer corner radius", "timer corners")
        r(Num("dim", 40.0, 100.0, true, true, " percent", "Blackout darkness"), "blackout darkness", "darkness")
        r(Num("mop", 0.0, 60.0, true, true, " percent", "Music card opacity"), "music card opacity", "card opacity")
        r(Num("mrad", 0.0, 32.0, true, true, "", "Music card corners"), "music card corners", "card corners")
        r(Tog("wakeEnabled", false, "Wake word"), "wake word listening", "wake word")
        r(Tog("turboSteps", false, "Turbo steps"), "turbo steps", "turbo mode", "turbo")
        r(Tog("vaniFirst", false, "Vani first"), "only act when i say vani", "vani first mode", "vani first")
        r(Tog("confirmRisky", false, "Confirm risky actions"), "confirm risky actions", "risky action confirmation", "confirm risky")
        r(Tog("floatingButton", false, "Floating button"), "floating mic button", "floating button", "floating mic", "mic button")
        r(Tog("volumeUpDown", false, "Volume up then down trigger"), "volume up down trigger", "volume up then down trigger")
        r(Tog("volumeDoubleDown", false, "Volume down trigger"), "double volume down trigger", "volume down trigger")
        r(Tog("localSpeak", false, "Spoken replies"), "speak replies aloud", "speak replies", "spoken replies", "voice replies")
        r(Tog("localOffline", false, "Offline only"), "offline only mode", "offline only", "offline mode")
        r(Tog("localTranscribe", false, "Transcribe only"), "gemini transcribes only", "transcribe only")
        r(Tog("smartTranscribe", false, "Smart transcribe"), "gemini transcribes", "smart transcribe", "smart transcription")
        r(Tog("askBeforeSend", false, "Ask before sending"), "ask before sending messages", "ask before sending", "ask before send")
        r(Tog("autoReadScreen", false, "Read screen before replies"), "read the screen before each reply", "read screen before reply", "auto read screen")
        r(Tog("autoSaveTasks", false, "Auto save tasks"), "auto save successful tasks", "auto save tasks", "auto save")
        r(Tog("noWait", false, "No wait"), "no wait mode", "no wait")
        r(Tog("overlayOutline", false, "Overlay outline"), "caption outline", "overlay outline")
        r(Tog("orb", true, "AI orb"), "ai orb")
        r(Tog("glow", true, "Edge glow"), "edge glow")
        r(Tog("music", true, "Music card"), "music card")
        r(Tog("pulse", true, "Colour pulse"), "colour pulse", "color pulse")
        r(Col("overlayBg", false, "Overlay colour", "#000000"), "overlay background colour", "overlay background color", "overlay background", "overlay colour", "overlay color")
        r(Col("accent", false, "Accent", "#E879F9"), "accent colour", "accent color", "theme colour", "theme color", "accent")
        r(Col("time", true, "Timer colour", "#ff453a"), "timer colour", "timer color", "time colour", "time color")
        r(Col("label", true, "Label colour", "#ffffff"), "label colour", "label color")
        r(Col("cap", true, "Caption colour", "#f8f5ff"), "caption colour", "caption color")
        l
    }

    private fun push(c: String) { queue.add(System.currentTimeMillis() to c) }

    /** Called by the page about every 150 ms: the page commands waiting to run (one per line). */
    fun takeUi(): String {
        val now = System.currentTimeMillis()
        val out = ArrayList<String>()
        while (true) { val e = queue.poll() ?: break; if (now - e.first < 10_000L) out.add(e.second) }
        return out.joinToString("\n")
    }

    /** Runs [text] when it is a command for this app. Null: not one, so the normal path goes on. Numbers wait 300 ms so "6" then "60" ends at 60. */
    @Synchronized fun handle(ctx: Context, text: String): Cmd? {
        val c = parse(text) ?: return null
        val now = System.currentTimeMillis()
        val sig = c.key + "|" + c.say
        if (sig == lastSig && now - lastAt < 1500L) { lastAt = now; return c }
        lastSig = sig; lastAt = now
        val app = VaniApp.get(ctx)
        val job = Runnable { scope.launch { runCatching { c.exec(app) }; push("sync") } }
        if (pendKey == c.key) { pend?.let { main.removeCallbacks(it) }; pend = null; pendKey = "" }
        if (c.delayMs <= 0L) job.run() else { pend = job; pendKey = c.key; main.postDelayed(job, c.delayMs) }
        return c
    }

    private fun nav(c: String, say: String) = Cmd(c, say, 0L) { push(c) }
    private fun ri(v: Double) = Math.round(v).toInt()
    private fun fmt(v: Double): String = if (v == Math.floor(v)) v.toInt().toString() else (Math.round(v * 100) / 100.0).toString()

    private fun numberOf(t: List<String>): Double? {
        var i = 0
        while (i < t.size) {
            val s = t[i].trimEnd('%')
            s.toDoubleOrNull()?.let { return it }
            if (s in ONES || s in TENS || s == "hundred") {
                var v = 0
                var j = i
                while (j < t.size) {
                    val x = t[j]
                    if (x in ONES) v += ONES.getValue(x)
                    else if (x in TENS) v += TENS.getValue(x)
                    else if (x == "hundred") v = (if (v == 0) 1 else v) * 100
                    else if (x != "and") break
                    j++
                }
                var d = v.toDouble()
                if (t.getOrNull(j) == "point") {
                    var f = 0.1
                    var k = j + 1
                    while (k < t.size && t[k] in ONES) { d += ONES.getValue(t[k]) * f; f /= 10; k++ }
                }
                return d
            }
            i++
        }
        return null
    }

    private fun wget(j: String, k: String): JsonPrimitive? = runCatching { Json.parseToJsonElement(j).jsonObject[k] as? JsonPrimitive }.getOrNull()

    private fun setWidget(j: String, k: String, v: JsonElement): String {
        val o = runCatching { Json.parseToJsonElement(j).jsonObject }.getOrDefault(JsonObject(emptyMap()))
        return JsonObject(o + (k to v)).toString()
    }

    private fun pnum(p: com.vani.app.data.Prefs, k: String): Double = when (k) {
        "silenceSec" -> p.silenceSec.toDouble()
        "wakeSensitivity" -> p.wakeSensitivity.toDouble()
        "owwThreshold" -> p.owwThreshold.toDouble()
        "overlayOpacity" -> p.overlayOpacity.toDouble()
        "overlayText" -> p.overlayText.toDouble()
        "overlayRadius" -> p.overlayRadius.toDouble()
        "overlayOrb" -> p.overlayOrb.toDouble()
        "overlayWidth" -> p.overlayWidth.toDouble()
        else -> 0.0
    }

    private fun ptog(a: VaniApp, p: com.vani.app.data.Prefs, k: String): Boolean = when (k) {
        "wakeEnabled" -> p.wakeEnabled
        "turboSteps" -> p.turboSteps
        "vaniFirst" -> p.vaniFirst
        "confirmRisky" -> p.confirmRisky
        "floatingButton" -> p.floatingButton
        "volumeUpDown" -> p.volumeUpDown
        "volumeDoubleDown" -> p.volumeDoubleDown
        "localSpeak" -> p.localSpeak
        "localOffline" -> p.localOffline
        "localTranscribe" -> p.localTranscribe
        "smartTranscribe" -> p.smartTranscribe
        "askBeforeSend" -> p.askBeforeSend
        "autoReadScreen" -> p.autoReadScreen
        "autoSaveTasks" -> p.autoSaveTasks
        "overlayOutline" -> p.overlayOutline
        "noWait" -> InstantControls.noWait(a)
        else -> false
    }

    private fun parse(raw: String): Cmd? {
        val w0 = raw.lowercase().replace(NOISE, " ").trim().split(SPLIT).filter { it.isNotEmpty() }
        val flip = w0.any { it == "toggle" || it == "flip" }
        val t = w0.dropWhile { it in LEAD }.dropLastWhile { it in TAIL }.map { it.trim('.') }.filter { it.isNotEmpty() && it != "toggle" && it != "flip" }
        if (t.size < 2) return null
        val line = " " + t.joinToString(" ") + " "
        val last = t.last()
        val v0 = t[0]
        if (last == "tab" || last == "page" || last == "screen") {
            val n = t[t.size - 2]
            if (n in TABS && (n != "home" || last == "tab")) return nav("tab:$n", n.replaceFirstChar { it.uppercase() })
        }
        if (last == "settings" || last == "section" || last == "options") {
            val key = t.dropLast(1).dropWhile { it in NAVV }.joinToString(" ")
            SECTIONS[key]?.let { return nav("sec:$it", "$it settings") }
        }
        if (v0 in NAVV && (" ai patch " in line || " self patch " in line || " patch editor " in line)) {
            return Cmd("patch", "Opening AI patch.", 0L) { a -> main.post { runCatching { a.startActivity(Intent(a, com.vani.app.selfpatch.DevPatchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } } }
        }
        if (v0 in NAVV && (" instant controls " in line || " control words " in line)) return nav("act:ctl", "Instant controls")
        if (last == "preview" && t[t.size - 2] in setOf("blackout", "floating")) return nav("wdview:" + (if (t[t.size - 2] == "blackout") "black" else "card"), "Widget preview")
        if (" live mode " in line) {
            if (v0 in setOf("stop", "end", "close", "exit", "quit")) return Cmd("live", "Live mode off.", 0L) { a -> main.post { if (a.live.active.value) a.live.stop() } }
            if (v0 in setOf("start", "begin")) return Cmd("live", "Live mode on.", 0L) { a -> main.post { if (!a.live.active.value) a.live.start() } }
        }
        if (v0 == "reset" && t.size <= 3 && t[1] == "widgets") return Cmd("reset-w", "Widgets reset.", 0L) { a -> a.settings.setWidgets("{}") }
        if (v0 == "reset" && t.size <= 4 && t[1] == "overlay") return Cmd("reset-o", "Overlay look reset.", 0L) { a ->
            val s = a.settings
            s.setOverlayOpacity(80); s.setOverlayBg("#000000"); s.setOverlayText(14.5f); s.setOverlayRadius(24); s.setOverlayOrb(66); s.setOverlayOutline(false); s.setOverlayWidth(180)
        }
        var best: Pair<String, Any>? = null
        var at = -1
        for (sp in SPECS) {
            val al = sp.first.split(' ')
            if (al.size > t.size) continue
            if (best != null && al.size <= best.first.split(' ').size) continue
            for (i in 0..t.size - al.size) {
                if (t.subList(i, i + al.size) == al) { best = sp; at = i; break }
            }
        }
        val (alias, spec) = best ?: return null
        val rest = t.take(at) + t.drop(at + alias.split(' ').size)
        return when (spec) {
            is Num -> num(spec, rest)
            is Tog -> tog(spec, rest, flip)
            is Col -> col(spec, rest)
            else -> null
        }
    }

    private fun num(sp: Num, r: List<String>): Cmd? {
        val rel = if (r.any { it in UP }) 1 else if (r.any { it in DOWN }) -1 else 0
        val given = numberOf(r)
        val word: Double? = when {
            r.any { it == "max" || it == "maximum" || it == "full" || it == "highest" } -> sp.max
            r.any { it == "min" || it == "minimum" || it == "lowest" || it == "instant" || it == "none" } -> sp.min
            r.any { it == "half" } -> (sp.min + sp.max) / 2
            else -> null
        }
        val step = if (sp.max <= 1.0) 0.1 else maxOf(1.0, (sp.max - sp.min) / 10.0)
        val delta: Double? = if (rel != 0 && (given == null || "by" in r)) (given ?: step) * rel else null
        val abs: Double? = if (delta != null) null else (given?.let { if (sp.max <= 1.0 && it > 1.0) it / 100.0 else it } ?: word)
        if (delta == null && abs == null) return null
        val say = if (delta != null) "${sp.label} ${if (delta > 0) "up" else "down"}." else "${sp.label} ${fmt((abs ?: 0.0).coerceIn(sp.min, sp.max))}${sp.unit}."
        return Cmd(sp.key, say, if (given != null && delta == null) 300L else 0L) { a ->
            val s = a.settings
            val p = s.prefs.first()
            val cur = if (sp.w) (wget(p.widgets, sp.key)?.doubleOrNull ?: WDEF[sp.key] ?: sp.min) else pnum(p, sp.key)
            val v = (abs ?: (cur + (delta ?: 0.0))).coerceIn(sp.min, sp.max)
            if (sp.w) s.setWidgets(setWidget(p.widgets, sp.key, if (sp.whole) JsonPrimitive(ri(v)) else JsonPrimitive(v)))
            else when (sp.key) {
                "silenceSec" -> s.setSilence(v.toFloat())
                "wakeSensitivity" -> s.setSens(v.toFloat())
                "owwThreshold" -> s.setOwwThreshold(v.toFloat())
                "overlayOpacity" -> s.setOverlayOpacity(ri(v))
                "overlayText" -> s.setOverlayText(v.toFloat())
                "overlayRadius" -> s.setOverlayRadius(ri(v))
                "overlayOrb" -> s.setOverlayOrb(ri(v))
                "overlayWidth" -> s.setOverlayWidth(ri(v))
                else -> {}
            }
        }
    }

    private fun tog(sp: Tog, r: List<String>, flip: Boolean): Cmd? {
        val on = r.any { it in ON }
        val off = r.any { it in OFF }
        val want: Boolean? = if (on && !off) true else if (off && !on) false else if (flip) null else return null
        val say = if (want == null) "${sp.label} toggled." else "${sp.label} ${if (want) "on" else "off"}."
        return Cmd(sp.key, say, 0L) { a ->
            val s = a.settings
            val p = s.prefs.first()
            val v = want ?: !(if (sp.w) (wget(p.widgets, sp.key)?.booleanOrNull ?: true) else ptog(a, p, sp.key))
            if (sp.w) s.setWidgets(setWidget(p.widgets, sp.key, JsonPrimitive(v)))
            else when (sp.key) {
                "wakeEnabled" -> { s.setWake(v); if (v) WakeControl.start(a, p.wakeEngine) else WakeControl.stop(a) }
                "turboSteps" -> s.setTurbo(v)
                "vaniFirst" -> s.setVaniFirst(v)
                "confirmRisky" -> s.setConfirm(v)
                "floatingButton" -> { s.setFloat(v); a.overlay.showFloatingButton(v) }
                "volumeUpDown" -> s.setVolUD(v)
                "volumeDoubleDown" -> s.setVolDD(v)
                "localSpeak" -> s.setLocalSpeak(v)
                "localOffline" -> s.setLocalOffline(v)
                "localTranscribe" -> s.setLocalTranscribe(v)
                "smartTranscribe" -> s.setSmartTranscribe(v)
                "askBeforeSend" -> s.setAskBeforeSend(v)
                "autoReadScreen" -> s.setAutoReadScreen(v)
                "autoSaveTasks" -> s.setAutoSaveTasks(v)
                "overlayOutline" -> s.setOverlayOutline(v)
                "noWait" -> InstantControls.setNoWait(a, v)
                else -> {}
            }
        }
    }

    private fun col(sp: Col, r: List<String>): Cmd? {
        val hex = r.firstNotNullOfOrNull { x -> COLORS[x] ?: (if (x == "default" || x == "reset") sp.def else if (HEX.matches(x)) x else null) } ?: return null
        val nm = r.firstOrNull { it in COLORS || it == "default" || it == "reset" || HEX.matches(it) } ?: hex
        return Cmd(sp.key, "${sp.label} $nm.", 0L) { a ->
            val s = a.settings
            when {
                sp.w -> s.setWidgets(setWidget(s.prefs.first().widgets, sp.key, JsonPrimitive(hex)))
                sp.key == "accent" -> { s.setAccent(hex); a.overlay.refreshAccent(s.prefs.first().accent) }
                else -> s.setOverlayBg(hex.uppercase())
            }
        }
    }
}

/** Zero-wait rules checked on every piece of transcript: the user's control words, then the names of the apps on the Tasks page. */
object InstantControls {
    data class Rule(val say: String, val run: String, val on: Boolean, val name: String = "")

    sealed interface Hit {
        val waitMs: Long
        data class Open(val app: AppDef, override val waitMs: Long) : Hit
        data class Ctl(val control: LocalIntent.Control, override val waitMs: Long) : Hit
        data class Action(val action: ActionDef, override val waitMs: Long) : Hit
    }

    /** Used only when a longer name starts the same way ("youtube" / "youtube music"). */
    private const val LONGER_WAIT_MS = 250L
    private val NON_WORD = Regex("[^\\p{L}\\p{M}\\p{N} ]")
    private val SPACES = Regex("\\s+")
    private val FILLER = setOf("vani", "hey", "ok", "okay", "please", "can", "could", "you")
    private val END = setOf("please", "now")
    private val OPEN_LEAD = setOf("open", "launch", "start", "the", "my")
    private val OPEN_TAIL = setOf("app", "open", "kholo", "khol", "do", "karo", "kar")

    private val OFF_BY_DEFAULT = setOf("redial", "call back", "clear notifications")

    private val DEFAULTS = listOf(
        "flashlight on" to "torch on, flashlight on, flash on, torch jalao",
        "flashlight off" to "torch off, flashlight off, flash off, torch band karo",
        "volume up" to "volume up, louder",
        "volume down" to "volume down, quieter",
        "volume max" to "volume max, full volume",
        "volume min" to "volume minimum",
        "mute" to "mute",
        "unmute" to "unmute",
        "silent mode" to "silent mode",
        "vibrate mode" to "vibrate mode",
        "normal mode" to "normal mode",
        "play" to "resume music",
        "pause" to "pause, pause music",
        "play pause" to "play pause",
        "next song" to "next song",
        "previous song" to "previous song",
        "home" to "go home, home screen",
        "back" to "go back",
        "recents" to "recent apps",
        "notifications" to "show notifications",
        "close notifications" to "close notifications",
        "clear notifications" to "clear notifications",
        "quick settings" to "quick settings",
        "power menu" to "power menu",
        "split screen" to "split screen",
        "all apps" to "all apps, app drawer",
        "screenshot" to "screenshot, take screenshot",
        "lock phone" to "lock phone",
        "wake screen" to "wake screen",
        "never sleep" to "keep screen on",
        "brightness up" to "brightness up",
        "brightness down" to "brightness down",
        "brightness max" to "full brightness",
        "brightness min" to "minimum brightness",
        "auto brightness" to "auto brightness",
        "landscape" to "landscape mode",
        "portrait" to "portrait mode",
        "auto rotate on" to "auto rotate on",
        "auto rotate off" to "auto rotate off",
        "increase font" to "bigger font",
        "decrease font" to "smaller font",
        "wifi on" to "wifi on",
        "wifi off" to "wifi off",
        "bluetooth on" to "bluetooth on",
        "bluetooth off" to "bluetooth off",
        "airplane mode on" to "airplane mode on",
        "airplane mode off" to "airplane mode off",
        "location on" to "location on",
        "location off" to "location off",
        "hotspot on" to "hotspot on",
        "hotspot off" to "hotspot off",
        "nfc on" to "nfc on",
        "nfc off" to "nfc off",
        "dnd on" to "do not disturb on",
        "dnd off" to "do not disturb off",
        "battery saver on" to "battery saver on",
        "battery saver off" to "battery saver off",
        "dark mode on" to "dark mode on",
        "dark mode off" to "dark mode off",
        "scroll down" to "scroll down",
        "scroll up" to "scroll up",
        "scroll left" to "scroll left",
        "scroll right" to "scroll right",
        "scroll to top" to "scroll to top",
        "scroll to bottom" to "scroll to bottom",
        "swipe left" to "swipe left",
        "swipe right" to "swipe right",
        "swipe up" to "swipe up",
        "swipe down" to "swipe down",
        "refresh" to "refresh page",
        "zoom in" to "zoom in",
        "zoom out" to "zoom out",
        "press enter" to "press enter",
        "copy" to "copy this",
        "cut" to "cut this",
        "paste" to "paste it",
        "select all" to "select all",
        "take a photo" to "take a photo",
        "take a selfie" to "take a selfie",
        "record a video" to "record a video",
        "show alarms" to "show alarms",
        "show timers" to "show timers",
        "stop timer" to "stop timer",
        "stop alarm" to "stop alarm",
        "answer call" to "answer call",
        "hang up" to "hang up, end call",
        "speaker on" to "speaker on",
        "speaker off" to "speaker off",
        "redial" to "redial",
        "call back" to "call back",
        "settings" to "open settings",
        "wifi settings" to "wifi settings",
        "bluetooth settings" to "bluetooth settings",
        "display settings" to "display settings",
        "sound settings" to "sound settings",
        "battery settings" to "battery settings",
        "apps settings" to "apps settings",
        "storage settings" to "storage settings",
        "location settings" to "location settings",
        "developer settings" to "developer settings",
        "accessibility settings" to "accessibility settings",
        "open camera" to "open camera",
        "open clock" to "open clock",
        "open calculator" to "open calculator",
        "open calendar" to "open calendar",
        "open contacts" to "open contacts",
        "open messages" to "open messages",
        "open gallery" to "open gallery",
        "open browser" to "open browser",
        "open maps" to "open maps",
        "open music" to "open music",
        "open email" to "open email",
    ).map { Rule(it.second, it.first, it.first !in OFF_BY_DEFAULT) }

    @Volatile private var cache: Pair<Boolean, List<Rule>>? = null

    private fun norm(s: String) = s.lowercase().replace(NON_WORD, " ").replace(SPACES, " ").trim()
    private fun squash(s: String) = s.replace(" ", "")
    fun core(s: String): String = norm(s).split(' ').dropWhile { it in FILLER }.dropLastWhile { it in END }.joinToString(" ")

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("vani_instant", Context.MODE_PRIVATE)

    private fun parse(o: JsonObject): Pair<Boolean, List<Rule>> {
        val apps = (o["apps"] as? JsonPrimitive)?.booleanOrNull ?: true
        val list = (o["list"] as? JsonArray)?.mapNotNull { e ->
            val r = e as? JsonObject ?: return@mapNotNull null
            Rule((r["say"] as? JsonPrimitive)?.contentOrNull.orEmpty(), (r["run"] as? JsonPrimitive)?.contentOrNull.orEmpty(), (r["on"] as? JsonPrimitive)?.booleanOrNull ?: true, (r["name"] as? JsonPrimitive)?.contentOrNull.orEmpty())
        } ?: DEFAULTS
        return apps to list
    }

    private fun load(ctx: Context): Pair<Boolean, List<Rule>> {
        cache?.let { return it }
        val raw = prefs(ctx).getString("json", null)
        var v = raw?.let { runCatching { parse(Json.parseToJsonElement(it).jsonObject) }.getOrNull() } ?: (true to DEFAULTS)
        if (raw != null && v.second.isEmpty()) {
            v = v.first to DEFAULTS
            val o = buildJsonObject {
                put("apps", v.first)
                putJsonArray("list") { v.second.forEach { r -> addJsonObject { put("say", r.say); put("run", r.run); put("on", r.on); put("name", r.name) } } }
            }
            prefs(ctx).edit().putString("json", o.toString()).putBoolean("all_presets", true).apply()
        } else if (raw != null && !prefs(ctx).getBoolean("all_presets", false)) {
            val have = v.second.map { it.run }.toSet()
            v = v.first to (v.second + DEFAULTS.filter { it.run !in have })
            val o = buildJsonObject {
                put("apps", v.first)
                putJsonArray("list") { v.second.forEach { r -> addJsonObject { put("say", r.say); put("run", r.run); put("on", r.on); put("name", r.name) } } }
            }
            prefs(ctx).edit().putString("json", o.toString()).putBoolean("all_presets", true).apply()
        }
        cache = v
        return v
    }

    fun save(ctx: Context, q: JsonObject) {
        val isReset = (q["reset"] as? JsonPrimitive)?.booleanOrNull == true
        val hasList = q["list"] is JsonArray
        val ed = prefs(ctx).edit()
        if (isReset) {
            ed.clear()
        } else if (hasList) {
            ed.putString("json", q.toString())
        }
        (q["chain"] as? JsonPrimitive)?.booleanOrNull?.let { ed.putBoolean("chain", it) }
        ed.putBoolean("all_presets", true)
        ed.commit()
        cache = when {
            isReset -> true to DEFAULTS
            hasList -> parse(q)
            else -> load(ctx)
        }
    }

    private fun actionFor(run: String, actions: List<ActionDef>): ActionDef? {
        if (actions.isEmpty()) return null
        val nr = norm(run).removePrefix("run ").removePrefix("do ").removePrefix("execute ").trim()
        if (nr.isEmpty()) return null
        val defined = actions.filter { it.isDefined }
        defined.firstOrNull { norm(it.name) == nr }?.let { return it }
        return defined.firstOrNull { a -> a.phrases.any { norm(it) == nr } }
    }

    fun json(ctx: Context, savedApps: List<AppDef> = emptyList(), actions: List<ActionDef> = emptyList()): JsonObject {
        val (apps, rules) = load(ctx)
        return buildJsonObject {
            put("apps", apps)
            put("chain", chain(ctx))
            putJsonArray("list") {
                rules.forEach { r ->
                    val ok = LocalControls.match(norm(r.run)) != null || appFor(ctx, r.run, savedApps) != null || actionFor(r.run, actions) != null
                    addJsonObject { put("say", r.say); put("run", r.run); put("on", r.on); put("name", r.name); put("ok", ok) }
                }
            }
        }
    }

    private val META_INTENT = Regex(
        "\\b(teach|skill|save this|save it|save as|remember that|whenever you|listen|next time|going to teach|don.?t do|not in)\\b",
        RegexOption.IGNORE_CASE
    )

    /** Only a whole short utterance matches, so long commands ("message mom on whatsapp") fall through to the normal path. */
    fun find(ctx: Context, said: String, apps: List<AppDef>, longOk: Boolean = false, actions: List<ActionDef> = emptyList()): Hit? {
        val (openApps, rules) = load(ctx)
        val c = core(Phonetics.fixWords(said))
        if (META_INTENT.containsMatchIn(said) && c.split(' ').size >= 4) return null
                AppVoice.handle(ctx, said)?.let { v -> return Hit.Ctl(LocalIntent.Control("system_action", mapOf("key" to "say", "value" to v.say), v.say), v.delayMs) }
        if (c.isEmpty()) return null
        val shortcuts = actions.filter { a -> a.steps.size == 1 && a.steps[0].value?.startsWith(AppShortcuts.PREFIX) == true }
        shortcuts.firstOrNull { a -> (a.phrases + a.name).any { core(it) == c } }?.let { hit ->
            val longer = shortcuts.any { o -> o.id != hit.id && (o.phrases + o.name).any { core(it).startsWith("$c ") } }
            return Hit.Action(hit, if (longer) LONGER_WAIT_MS else 0L)
        }
        val phrases = rules.filter { it.on }.flatMap { r -> (r.say.split(',') + r.name).map { core(it) to r.run } }.filter { it.first.isNotEmpty() }
        val ck = Phonetics.key(c)
        val found = phrases.firstOrNull { it.first == c }
            ?: (if (ck.length >= 6) phrases.filter { Phonetics.key(it.first) == ck }.let { same -> if (same.map { it.second }.distinct().size == 1) same.first() else null } else null)
        found?.let { (p, run) ->
            val w = if (phrases.any { it.first.startsWith("$p ") }) LONGER_WAIT_MS else 0L
            actionFor(run, actions)?.let { return Hit.Action(it, w) }
            val m = LocalControls.match(norm(run))
            if (m != null) return Hit.Ctl(m, w)
            appFor(ctx, run, apps)?.let { return Hit.Open(it, w) }
        }
        if (openApps) {
            val bare = c.split(' ').dropWhile { it in OPEN_LEAD }.dropLastWhile { it in OPEN_TAIL }.joinToString(" ")
            val keys = listOf(norm(said), c, bare).map { squash(it) }.filter { it.isNotEmpty() }
            val verb = c.substringBefore(' ') in setOf("open", "launch", "start")
            val taughtPkg = if (bare.isEmpty()) null else ContactBook.findApp(ctx, bare)
            if (taughtPkg != null && ctx.packageManager.getLaunchIntentForPackage(taughtPkg) != null) {
                val longer = (apps + installed(ctx)).any { norm(it.label).startsWith("$bare ") }
                return Hit.Open(AppDef(taughtPkg, bare), if (longer) LONGER_WAIT_MS else 0L)
            }
            val savedHit = apps.firstOrNull { squash(norm(it.label)) in keys }
                ?: (if (longOk && verb) apps.filter { (c.substringAfter(' ') + " ").startsWith(norm(it.label) + " ") }.maxByOrNull { it.label.length } else null)
            if (savedHit != null) {
                val k = squash(norm(savedHit.label))
                val longer = apps.any { val o = squash(norm(it.label)); o != k && o.startsWith(k) }
                return Hit.Open(savedHit, if (longer) LONGER_WAIT_MS else 0L)
            }
            if (verb && bare.isNotEmpty() && !bare.contains(" and ") && !bare.contains(" then ")) {
                val bk = squash(bare)
                val inst = installed(ctx)
                val instHit = inst.firstOrNull { squash(norm(it.label)) == bk }
                if (instHit != null) {
                    val k = squash(norm(instHit.label))
                    val longer = (apps + inst).any { val o = squash(norm(it.label)); o != k && o.startsWith(k) }
                    return Hit.Open(instHit, if (longer) LONGER_WAIT_MS else 0L)
                }
            }
        }
        val disabledPhrases = rules.filter { !it.on }.flatMap { r -> (r.say.split(',') + r.name).map { core(it) } }.toSet()
        val disabledRuns = rules.filter { !it.on }.map { norm(it.run) }.toSet()
        if (c !in disabledPhrases && c !in disabledRuns) {
            val lm = LocalControls.match(c)
            if (lm != null && LocalControls.earlyDelayMs(c, lm) == LocalControls.EARLY_FAST_MS) {
                val rk = norm((lm.args["key"] ?: lm.args["action"]).orEmpty() + " " + lm.args["value"].orEmpty()).trim()
                if (rk !in disabledRuns) return Hit.Ctl(lm, 0L)
            }
        }
        return null
    }

    fun chain(ctx: Context): Boolean = prefs(ctx).getBoolean("chain", false)

    /** System speech only: remove every wait (silence windows, hold timers, loop pauses). Kept in its own file so "Reset controls" does not clear it. */
    fun noWait(ctx: Context): Boolean = ctx.getSharedPreferences("vani_speech", Context.MODE_PRIVATE).getBoolean("nowait", false)
    fun setNoWait(ctx: Context, v: Boolean) { ctx.getSharedPreferences("vani_speech", Context.MODE_PRIVATE).edit().putBoolean("nowait", v).apply() }

    private val APP_VERBS = setOf("open", "launch", "start")
    @Volatile private var installedCache: List<AppDef>? = null
    @Volatile private var installedAt = 0L
    private val loadingApps = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun loadInstalled(ctx: Context): List<AppDef>? = runCatching {
        (ctx.applicationContext as? VaniApp)?.repo?.installedApps()?.map { AppDef(it.packageName, it.label) }
    }.getOrNull()

    /** Fills the installed-app list ahead of the first command. */
    fun warmApps(ctx: Context) {
        loadInstalled(ctx)?.let { installedCache = it; installedAt = System.currentTimeMillis() }
    }

    private fun installed(ctx: Context): List<AppDef> {
        val c = installedCache
        if (c == null) { warmApps(ctx); return installedCache ?: emptyList() }
        if (System.currentTimeMillis() - installedAt > 60_000L && loadingApps.compareAndSet(false, true)) {
            Thread { try { warmApps(ctx) } finally { loadingApps.set(false) } }.start()
        }
        return c
    }

    /** The app a control like "open chrome" points at: the Tasks apps first, then every installed app; exact name, then a unique sound-alike. */
    private fun appFor(ctx: Context, run: String, apps: List<AppDef>): AppDef? {
        val nr = norm(run)
        if (nr.substringBefore(' ') !in APP_VERBS) return null
        val q = nr.substringAfter(' ', "").split(' ').dropWhile { it in OPEN_LEAD }.dropLastWhile { it in OPEN_TAIL }.joinToString(" ")
        if (q.isEmpty()) return null
        ContactBook.findApp(ctx, q)?.let { return AppDef(it, q) }
        val all = apps + installed(ctx).filter { i -> apps.none { it.packageName == i.packageName } }
        val k = squash(q)
        all.firstOrNull { squash(norm(it.label)) == k }?.let { return it }
        all.firstOrNull { it.packageName == q }?.let { return it }
        if (q.length >= 4) all.filter { val n = norm(it.label); n.startsWith("$q ") || n.endsWith(" $q") }.singleOrNull()?.let { return it }
        return all.filter { Phonetics.score(q, it.label) >= 0.88 }.singleOrNull()
    }

    private fun isCustom(r: Rule): Boolean {
        val d = DEFAULTS.firstOrNull { it.run == r.run }
        return d == null || d.say != r.say || r.name.isNotBlank()
    }

    private fun ruleWords(r: Rule): List<String> = (listOf(r.name) + r.say.split(',')).map { it.trim() }.filter { it.isNotEmpty() }

    /** Words the speech recogniser should lean towards: the user's own control words first, then [extra] (app names), then the built-in ones. */
    fun hints(ctx: Context, extra: List<String>): List<String> {
        val on = load(ctx).second.filter { it.on }
        return (on.filter { isCustom(it) }.flatMap { ruleWords(it) } + extra.map { it.trim() } + on.filter { !isCustom(it) }.flatMap { ruleWords(it) })
            .filter { it.isNotEmpty() }.distinct().take(100)
    }

    /** Added to the AI's system prompt so it knows the user's own control names and sound-alike words. Empty when nothing was customised. */
    fun note(ctx: Context): String {
        val custom = load(ctx).second.filter { it.on && isCustom(it) && ruleWords(it).isNotEmpty() }.take(60)
        if (custom.isEmpty()) return ""
        return "\n\nUSER CONTROL WORDS: the user named these commands and listed how the speech recogniser may write them. Treat any of the quoted words as that command: " +
            custom.joinToString("; ") { r -> ruleWords(r).distinct().joinToString(" / ") { "\"$it\"" } + " = " + r.run }
    }

    sealed interface ChainStep {
        data class Open(val app: AppDef) : ChainStep
        data class Search(val query: String) : ChainStep
        data class Ctl(val control: LocalIntent.Control) : ChainStep
        data class Action(val action: ActionDef) : ChainStep
    }

    private val VERBS = setOf("open", "launch", "start")
    private val FREE_TEXT = setOf("send", "message", "type", "write", "say", "saying", "text", "reply")

    fun words(s: String): List<String> = norm(s).split(' ').filter { it.isNotEmpty() }

    private fun isBreak(w: List<String>, i: Int): Boolean =
        w[i] in setOf("download", "then", "save") || (w[i] == "and" && w.getOrNull(i + 1) in setOf("download", "open", "save", "then", "click", "tap"))

    /** The first finished command in [words], with how many words it used. Null: nothing is complete yet. */
    fun next(ctx: Context, words: List<String>, apps: List<AppDef>, actions: List<ActionDef> = emptyList()): Pair<ChainStep, Int>? {
        val joined = words.joinToString(" ")
        if (META_INTENT.containsMatchIn(joined)) return null
        val (openApps, rules) = load(ctx)
        val phrases = rules.filter { it.on }.flatMap { r -> (r.say.split(',') + r.name).map { words(it) to r.run } }
            .filter { it.first.isNotEmpty() }.sortedByDescending { it.first.size }
        val disabledRuns = rules.filter { !it.on }.map { norm(it.run) }.toSet()
        val names = if (openApps) apps.map { it to squash(norm(it.label)) }.filter { it.second.isNotEmpty() } else emptyList()
        val instNames = if (openApps) installed(ctx).map { it to squash(norm(it.label)) }.filter { it.second.isNotEmpty() } else emptyList()
        for (i in words.indices) {
            val w = words[i]
            if (w in FREE_TEXT) return null
            if (w == "search") {
                var from = i + 1
                if (words.getOrNull(from) == "for") from++
                val end = (from + 1 until words.size).firstOrNull { isBreak(words, it) } ?: return null
                val qWords = words.subList(from, end)
                if (qWords.any { it in setOf("okay", "ok", "skill", "save", "teach") }) return null
                return ChainStep.Search(qWords.joinToString(" ")) to end
            }
            if (w in VERBS || i == 0) {
                val from = if (w in VERBS) i + 1 else i
                val taught = if (openApps) ContactBook.load(ctx).apps.map { AppDef(it.packageName, it.alias) to squash(norm(it.alias)) } else emptyList()
                val pool = taught + (if (w in VERBS) (names + instNames) else names)
                for (n in 3 downTo 1) {
                    if (from + n > words.size) continue
                    val key = words.subList(from, from + n).joinToString("")
                    val hit = pool.firstOrNull { it.second == key } ?: continue
                    if (from + n == words.size && pool.any { it.second != key && it.second.startsWith(key) }) return null
                    return ChainStep.Open(hit.first) to (from + n)
                }
            }
            phrases.firstOrNull { (p, _) -> i + p.size <= words.size && words.subList(i, i + p.size) == p }?.let { (p, run) ->
                actionFor(run, actions)?.let { return ChainStep.Action(it) to (i + p.size) }
                LocalControls.match(norm(run))?.let { return ChainStep.Ctl(it) to (i + p.size) }
                appFor(ctx, run, apps)?.let { return ChainStep.Open(it) to (i + p.size) }
            }
            for (n in 3 downTo 2) {
                if (i + n > words.size) continue
                val seg = words.subList(i, i + n).joinToString(" ")
                val lm = LocalControls.match(seg) ?: continue
                if (LocalControls.earlyDelayMs(seg, lm) == LocalControls.EARLY_FAST_MS) {
                    val rk = norm((lm.args["key"] ?: lm.args["action"]).orEmpty() + " " + lm.args["value"].orEmpty()).trim()
                    if (rk !in disabledRuns) return ChainStep.Ctl(lm) to (i + n)
                }
            }
        }
        return null
    }

    /** Straight to startActivity: no tool lock, no screen read, no verification. */
    fun launch(ctx: Context, pkg: String): Boolean {
        val c: Context = VaniAccessibilityService.instance ?: ctx
        val i = c.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching { c.startActivity(i); true }.getOrDefault(false)
    }
}
