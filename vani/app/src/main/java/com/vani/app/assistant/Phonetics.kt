package com.vani.app.assistant

/**
 * Sound-alike helpers tuned for Indian-English speech.
 *
 * An offline recogniser trained mostly on US/UK speech writes what it *hears*: "vatsapp" for WhatsApp, "jimail" for Gmail,
 * "istart" for start, "opan" for open, "pesbook" for Facebook. [key] folds the sounds Indian speakers commonly swap
 * (v/w, b/v, d/t, f/p, g/j, z/j, aspirated kh/gh/bh/dh/th, a leading vowel before s-clusters) so the spelling the recogniser
 * chose stops mattering. It is only ever used to compare two names; it is never shown or spoken.
 */
object Phonetics {
    private val ASPIRATE = Regex("([kgbdtj])h")
    private val FOLD = mapOf('q' to 'k', 'c' to 'k', 'w' to 'v', 'z' to 'j', 'g' to 'j', 'd' to 't', 'f' to 'p', 'b' to 'v')

    /** Consonant skeleton of [s] after folding common Indian-English sound swaps. Empty for blank input. */
    fun key(s: String): String {
        var t = s.lowercase().filter { it.isLetter() }
        if (t.isEmpty()) return ""
        t = t.replace("ph", "p").replace("ch", "k").replace("ck", "k").replace("sh", "s")
        t = ASPIRATE.replace(t, "$1")
        // "istart", "eskip": a helper vowel before an s-cluster
        if (t.length > 3 && (t[0] == 'i' || t[0] == 'e') && t[1] == 's' && t[2] in "ptkcbdgmnlrfh") t = t.substring(1)
        if (t.length > 2 && t[0] == 'y' && t[1] in "aeiou") t = "j" + t.substring(1)   // "yutub" / "jutub"
        t = t.replace("wr", "r").replace("kn", "n").replace("gn", "n")
        t = t.replace("x", "ks")
        val sb = StringBuilder()
        for ((i, raw) in t.withIndex()) {
            val ch = FOLD[raw] ?: raw
            if (i == 0) { sb.append(if (ch in "aeiouyh") 'a' else ch); continue }   // a leading h is often dropped or added ("ospital")
            if (ch in "aeiouyh") continue
            if (sb.last() == ch) continue
            sb.append(ch)
        }
        return sb.toString()
    }

    fun lev(a: String, b: String): Int {
        if (a == b) return 0
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }
    fun sim(a: String, b: String): Double = if (a.isEmpty() && b.isEmpty()) 1.0 else 1.0 - lev(a, b).toDouble() / maxOf(a.length, b.length)

    /** 0..0.88: how alike [a] and [b] sound under [key]. Names with a key shorter than 3 never count (too many collisions). */
    fun score(a: String, b: String): Double {
        val ka = key(a); val kb = key(b)
        if (ka.length < 3 || kb.length < 3) return 0.0
        return if (ka == kb) 0.88 else sim(ka, kb) * 0.85
    }

    // ---- the first word of a command: the verb the recogniser most often garbles ----
    private val VERB_FIX: Map<String, String> = buildMap {
        fun add(canon: String, vararg heard: String) = heard.forEach { put(it, canon) }
        add("open", "opan", "opn", "opun", "oopen", "oapen", "ope", "openn", "opon")
        add("launch", "lanch", "lonch", "launc", "lawnch")
        add("start", "stat", "stard", "sttart")
        add("call", "kol", "kal", "cal", "caal", "kaal", "col", "coll")
        add("message", "mesage", "mesege", "massege", "mesaj", "messeg", "msg")
        add("search", "serch", "sarch", "surch", "sirch")
        add("remind", "remaind", "rimind", "reminde")
        add("switch", "swich", "sweech", "swithc")
        add("play", "pley", "plai", "plae")
        add("stop", "istop", "estop", "stap", "stob")
        add("pause", "pouse", "pauz", "paaz")
        add("turn", "tarn", "tern", "tunr")
        add("close", "clos", "cloz", "kloz")
        add("navigate", "navigat", "nevigate", "navegate")
        add("whatsapp", "vatsapp", "watsapp", "whatsap", "watsap", "vhatsapp", "whatapp", "watsup", "vatsap")
    }
    private val S_WORDS = setOf("start", "stop", "skip", "screenshot", "switch", "scroll", "speak", "send", "search", "set", "show", "silent", "snooze")
    private val LEAD = Regex("^((?:\\s*(?:hey|ok|okay|hi|vani|please|can|could|you)\\b[\\s,]*)*)([\\p{L}]+)", RegexOption.IGNORE_CASE)

    // ---- command words anywhere in the sentence: only spellings that are NOT real English words, so free text is never damaged ----
    private val WORD_FIX: Map<String, String> = buildMap {
        fun add(canon: String, vararg heard: String) = heard.forEach { put(it, canon) }
        add("volume", "volyum", "volum", "wolume", "bolume", "volyume", "volumn", "walyum", "volyoom")
        add("brightness", "brightnes", "britness", "brightnass", "braitness", "britnes", "brightnis")
        add("flashlight", "flaslight", "flashlite", "flaslite", "flashlit", "flaslit")
        add("bluetooth", "blutooth", "bluetoot", "blootooth", "blututh", "bluetuth", "blututh")
        add("wifi", "wifai", "waifai", "vaifai", "vifi", "wify", "waifi", "wifay", "vaivai")
        add("screenshot", "skreenshot", "scrineshot", "scrinshot", "screenshoot", "screenshout", "skrinshot", "iskreenshot")
        add("notifications", "notificasion", "notifikation", "notificashun", "notifications")
        add("silent", "sailent", "silant", "sailant")
        add("vibrate", "vaibrate", "vibret", "vybrate", "vaibret")
        add("airplane", "aeroplane", "eroplane", "airplain", "airplen")
        add("timer", "taimer", "tymer", "timar")
        add("alarm", "alaram", "alarum", "alarem", "elarm")
        add("increase", "inkrease", "increse", "incress", "encrease", "inkres")
        add("decrease", "dekrease", "decrese", "decress", "dicrease", "dikrease")
        add("battery", "bettery", "batery", "baatery", "battry")
        add("calculator", "kalkulator", "calculater", "calkulator", "kalculater")
        add("camera", "kemera", "camra", "kaimra", "kamera")
        add("settings", "setings", "settinks", "settngs")
        add("music", "mujik", "myuzik", "musik", "mujic")
        add("previous", "previus", "privious", "previos", "previes")
        add("twenty", "tventy", "twenti", "tweny", "twanty", "twinty")
        add("thirty", "tirty", "thirti", "tharty")
        add("forty", "fourty", "forti", "vorty", "fority")
        add("fifty", "fipty", "fifti", "fifthy", "pifty")
        add("sixty", "sixti", "sikty", "sikti", "sixity")
        add("seventy", "sevanty", "seventi", "sevnty", "savanty")
        add("eighty", "eighti", "eity", "aity", "etty")
        add("ninety", "ninty", "nineti", "ninti", "nainty")
        add("hundred", "hundrad", "hundrid", "handred", "hundrd", "hundrat")
        add("five", "faiv", "fiv")
        add("seven", "sevan", "saven", "sevn")
    }
    /** "tree" is "three" only right after these words ("volume tree", "set timer to tree minutes"). */
    private val NUM_CTX = setOf("volume", "brightness", "timer", "alarm", "set", "to")
    private val TOKEN = Regex("[\\p{L}]+")

    /** Repairs garbled command and number words anywhere in [raw] ("volyum to fifti" -> "volume to fifty"); real words and names are left as heard. */
    fun fixWords(raw: String): String {
        var prev = ""
        return TOKEN.replace(raw) { m ->
            val w = m.value; val l = w.lowercase()
            val r = WORD_FIX[l] ?: if (l == "tree" && prev in NUM_CTX) "three" else null
            prev = l
            r ?: w
        }
    }

    /** The canonical verb for a garbled [word] ("opan" -> "open", "istart" -> "start"), or null when it needs no fixing. */
    fun fixVerb(word: String): String? {
        val l = word.lowercase()
        VERB_FIX[l]?.let { return it }
        if (l.length > 3 && (l[0] == 'i' || l[0] == 'e') && l.substring(1) in S_WORDS) return l.substring(1)
        return null
    }

    /** Repairs the first real word of a spoken command (after "hey vani", "please"...). Everything after it is left exactly as heard. */
    fun fixLeading(raw: String): String {
        val m = LEAD.find(raw) ?: return raw
        val fixed = fixVerb(m.groupValues[2]) ?: return raw
        return m.groupValues[1] + fixed + raw.substring(m.range.last + 1)
    }
}
