package com.vani.app.assistant

import android.content.Context
import android.content.Intent
import com.vani.app.VaniApp
import com.vani.app.data.ActionDef
import com.vani.app.data.AppDef
import com.vani.app.executor.VaniAccessibilityService
import kotlinx.serialization.json.*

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

    /** Only a whole short utterance matches, so long commands ("message mom on whatsapp") fall through to the normal path. */
    fun find(ctx: Context, said: String, apps: List<AppDef>, longOk: Boolean = false, actions: List<ActionDef> = emptyList()): Hit? {
        val (openApps, rules) = load(ctx)
        val c = core(Phonetics.fixWords(said))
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
                return ChainStep.Search(words.subList(from, end).joinToString(" ")) to end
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
