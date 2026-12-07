package com.vani.app.assistant

import com.vani.app.data.Step
import com.vani.app.data.StepType

/*
 * Round 18 - fewer model round trips. Everything here is pure Kotlin (no Android), so it is unit-tested on a JVM.
 *  - EarlyFire / Segmenter : Local mode ends a segment after a very short silence, runs what it recognises at once,
 *                            and holds anything else for ~0.5 s so a sentence split by a short pause is merged.
 *  - ScreenNeed            : the screen is only pre-read when the request points at the screen.
 *  - DeepLinks             : "play X on Spotify", "search X on Amazon" ... open the right page directly (no agent loop).
 *  - RepeatPolicy / RepeatCounter : the same sentence solved twice by the model becomes a saved skill that replays with no model call.
 */

private val NON_WORD = Regex("[^\\p{L}\\p{N} ]")
private val SPACES = Regex("\\s+")
private fun norm(s: String) = s.lowercase().replace(NON_WORD, " ").replace(SPACES, " ").trim()

object EarlyFire {
    /** Silero VAD silence that ends a segment in Local mode (was the "Silence before action" setting, 0.35 s or more). */
    const val VAD_SILENCE_SEC = 0.25f
    const val MIN_HOLD_MS = 500L

    /**
     * How long text that is NOT run at once is held so the next segment can be merged into it.
     * The "Silence before action" setting still decides: it counts from the end of speech, and the VAD already used 0.25 s of it.
     * 0 (instant) holds nothing.
     */
    fun holdMs(silenceSec: Float): Long =
        if (silenceSec <= 0f) 0L else ((silenceSec - VAD_SILENCE_SEC) * 1000f).toLong().coerceIn(MIN_HOLD_MS, 4000L)

    sealed interface Plan {
        data object Now : Plan
        /** [ms] = null: use the normal hold. */
        data class Hold(val ms: Long? = null) : Plan
    }

    private fun spoken(text: String, name: String): Boolean = name.isNotBlank() && (" " + norm(text) + " ").contains(" " + norm(name) + " ")

    /** Run now, or hold, for a segment that was recognised as [intent]. */
    fun plan(text: String, intent: LocalIntent): Plan = when (intent) {
        // the app's own name must really be in the sentence: no fuzzy guess from a misheard word fires before the user is done
        is LocalIntent.OpenApp -> if (spoken(text, intent.app.label)) Plan.Now else Plan.Hold()
        is LocalIntent.CallContact -> if (intent.safeEarly && (spoken(text, intent.alias.alias) || spoken(text, intent.alias.contactName))) Plan.Now else Plan.Hold()
        // a saved action that matched as a whole sentence
        is LocalIntent.RunAction -> if (intent.action.risky) Plan.Hold() else Plan.Now
        is LocalIntent.Control -> {
            val d = LocalControls.earlyDelayMs(text, intent)
            when {
                d == null -> Plan.Hold()                  // free text, calls by number, taps, searches: could still be growing
                d <= LocalControls.EARLY_FAST_MS -> Plan.Now
                else -> Plan.Hold(minOf(d, 250).toLong())             // "volume to 5" / "play": a number or a longer sentence may follow
            }
        }
        else -> Plan.Hold()
    }

    /**
     * Controls whose spoken reply IS the answer (battery, time, reading texts...). Every other fast command that worked is
     * confirmed with a beep, as Gemini Live mode does, instead of "Done." / "Volume set." read out by text-to-speech.
     */
    fun answersByVoice(c: LocalIntent.Control): Boolean =
        c.tool in setOf("read_sms", "read_notifications", "read_calendar", "call_log",
            "remind_me", "add_event", "dnd_for", "send_sms", "save_contact", "save_app_name") ||   // what was set / saved is part of the confirmation

            (c.tool == "system_action" && c.args["key"] in setOf("battery", "time", "date", "storage", "current_app", "wifi_state", "bluetooth_state", "say"))

    /** True when a finished control should only beep. Failures and UNCONFIRMED results are always spoken. */
    fun beepOnly(text: String, c: LocalIntent.Control, ok: Boolean, note: String): Boolean =
        ok && !note.trimStart().startsWith("UNCONFIRMED") && !answersByVoice(c) && LocalControls.earlyDelayMs(text, c) != null
}

/**
 * Local mode hands each VAD segment to [onSegment]. It either says "run this now" or "hold it, more may follow".
 * A held text is merged with the next segment; [expire] releases it when nothing else arrived within the hold time.
 */
class Segmenter(private val holdMs: Long) {
    sealed interface Out {
        data class Fire(val text: String) : Out
        data class Hold(val text: String, val ms: Long) : Out
    }

    private var pending = ""

    @Synchronized fun onSegment(raw: String, match: (String) -> LocalIntent): Out? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val merged = if (pending.isEmpty()) t else "$pending $t"
        val plan = EarlyFire.plan(merged, match(merged.trimEnd('.', '!', '?', ',', ' ')))
        return when (plan) {
            EarlyFire.Plan.Now -> { pending = ""; Out.Fire(merged) }
            is EarlyFire.Plan.Hold -> { pending = merged; Out.Hold(merged, if (holdMs == 0L) 0L else (plan.ms ?: holdMs)) }
        }
    }

    /** The held text once its hold time ran out (null when nothing is held, or a newer segment already took it). */
    @Synchronized fun expire(): String? { val p = pending; pending = ""; return p.ifEmpty { null } }
    @Synchronized fun cancel() { pending = "" }
    @Synchronized fun holding() = pending.isNotEmpty()
}

object ScreenNeed {
    private val pointsAtScreen = Regex(
        "\\b(?:this|these|here|screen|tap|click|press|scroll|swipe|select|tick|" +
            "on screen|that one|this one|first one|second one|third one|first result|top result|first video|" +
            "reply to it|read it|summari[sz]e it|translate it)\\b")

    /** Whether the screen should be read BEFORE the model is asked. "what's the weather" does not need it; "tap this" / "what is here" do. */
    fun wanted(userText: String): Boolean = pointsAtScreen.containsMatchIn(norm(userText))
}

object DeepLinks {
    data class Link(val url: String, val say: String)

    private fun enc(s: String) = java.net.URLEncoder.encode(s.trim(), "UTF-8")
    private val verb = "(?:play|search|find|look up|put on)(?: for)?"
    // https links on purpose: Android App Links open the installed app (Spotify, Play Store, YouTube Music, Amazon...) and fall back to the browser.
    private val rxSpotify = Regex("^$verb (.+?) (?:on|in|using) spotify$")
    private val rxYtMusic = Regex("^$verb (.+?) (?:on|in|using) (?:youtube music|yt music)$")
    private val rxPlayStore = Regex("^(?:$verb |download |install (?:the )?)(?:the )?(?:app )?(.+?)(?: app)?(?: (?:on|in|from) (?:the )?(?:google )?play ?store)$|^(?:download|install) (.+?) app$")
    private val rxAmazon = Regex("^$verb (.+?) (?:on|in|at) amazon$")
    private val rxFlipkart = Regex("^$verb (.+?) (?:on|in|at) flipkart$")
    private val rxWiki = Regex("^(?:$verb (.+?) (?:on|in) wikipedia|wikipedia (.+)|wiki (.+))$")
    private val rxImages = Regex("^(?:search |find |show (?:me )?)(?:for )?(?:images|pictures|photos|pics) (?:of|for) (.+)$")

    fun match(c: String): Link? {
        rxSpotify.find(c)?.let { return Link("https://open.spotify.com/search/" + enc(it.groupValues[1]), "Spotify.") }
        rxYtMusic.find(c)?.let { return Link("https://music.youtube.com/search?q=" + enc(it.groupValues[1]), "YouTube Music.") }
        rxPlayStore.find(c)?.let { m ->
            val q = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }.orEmpty().trim()
            if (q.isNotEmpty()) return Link("https://play.google.com/store/search?c=apps&q=" + enc(q), "Play Store.")
        }
        rxAmazon.find(c)?.let { return Link("https://www.amazon.in/s?k=" + enc(it.groupValues[1]), "Amazon.") }
        rxFlipkart.find(c)?.let { return Link("https://www.flipkart.com/search?q=" + enc(it.groupValues[1]), "Flipkart.") }
        rxWiki.find(c)?.let { m ->
            val q = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }.orEmpty().trim()
            if (q.isNotEmpty()) return Link("https://en.wikipedia.org/w/index.php?search=" + enc(q), "Wikipedia.")
        }
        rxImages.find(c)?.let { return Link("https://www.google.com/search?tbm=isch&q=" + enc(it.groupValues[1]), "Images.") }
        return null
    }
}

/** Decides which model-solved tasks are worth saving as skills. */
object RepeatPolicy {
    /** The same sentence solved by the model this many times in a row of successes becomes a skill. */
    const val AFTER = 2

    /** Never learned: money, secrets, deleting, and anything with its own verified path (messages, mail, calls). A replay would skip those checks. */
    private val never = Regex("\\b(?:pay|payment|upi|transfer|recharge|password|pin|otp|delete|remove|erase|uninstall|buy|purchase|order|book|send|message|msg|text|email|mail|whatsapp|telegram|sms|call|dial)\\b")

    fun key(sentence: String) = norm(sentence)

    fun eligible(sentence: String, steps: List<Step>): Boolean {
        val k = key(sentence)
        if (k.length < 4 || k.length > 100 || never.containsMatchIn(k)) return false
        if ("{" in sentence) return false
        return steps.size >= 2 && steps.any { it.type != StepType.LAUNCH }
    }
}

/** Counts, per normalised sentence, how often the model solved it. Small and bounded; [RepeatStore] keeps it on disk. */
class RepeatCounter(initial: Map<String, Int> = emptyMap(), private val max: Int = 200) {
    private val m = LinkedHashMap<String, Int>(initial)
    @Synchronized fun bump(key: String): Int {
        val n = (m.remove(key) ?: 0) + 1
        m[key] = n
        while (m.size > max) m.remove(m.keys.first())
        return n
    }
    @Synchronized fun forget(key: String) { m.remove(key) }
    @Synchronized fun snapshot(): Map<String, Int> = LinkedHashMap(m)
}
