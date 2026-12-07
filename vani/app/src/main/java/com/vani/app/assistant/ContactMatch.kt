package com.vani.app.assistant

/**
 * Pure name lookup over a list of people (no Android, no I/O), so a spoken "call <name>" can be resolved from memory
 * in microseconds instead of asking the AI or querying the contacts database.
 * The names are matched the way the user saved them in the phone: case, punctuation and emoji are ignored.
 */
object ContactMatch {
    /** [safeEarly] is true only for a full-name match that cannot be the start of a longer saved name ("Raj" when "Raj Kumar" exists is NOT safe). */
    data class Hit(val name: String, val number: String, val safeEarly: Boolean)

    private val NON_WORD = Regex("[^\\p{L}\\p{N} ]")
    private val SPACES = Regex("\\s+")

    fun norm(s: String) = s.lowercase().replace(NON_WORD, " ").replace(SPACES, " ").trim()

    /** Digits only, plus a leading "+" when there was one: "+91 98765-43210" -> "+919876543210". */
    fun cleanNumber(raw: String): String {
        val t = raw.trim()
        val d = t.filter(Char::isDigit)
        return if (t.startsWith("+")) "+$d" else d
    }

    private class Row(val name: String, val key: String, val number: String)

    private fun rows(people: List<DeviceContact>): List<Row> = people.mapNotNull {
        val n = cleanNumber(it.number)
        val k = norm(it.name)
        if (n.count(Char::isDigit) < 3 || k.isEmpty()) null else Row(it.name, k, n)
    }

    private fun lev(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }

    private fun single(l: List<Row>): Row? = if (l.map { it.number.filter(Char::isDigit) }.distinct().size == 1) l.first() else null

    /**
     * Exact full name, else a single unambiguous partial (first name / prefix), else a one-letter slip in a long name.
     * Two different people that fit equally well = null (the caller asks which one); it never guesses between them.
     */
    fun find(q: String, people: List<DeviceContact>): Hit? {
        val key = norm(q)
        if (key.isEmpty()) return null
        val all = rows(people)
        if (all.isEmpty()) return null
        val exact = all.filter { it.key == key }
        if (exact.isNotEmpty()) {
            val r = single(exact) ?: return null
            return Hit(r.name, r.number, safeEarly = all.none { it.key.startsWith("$key ") })
        }
        if (key.length < 2) return null
        val part = all.filter { it.key.startsWith(key) || it.key.split(' ').contains(key) }
        if (part.isNotEmpty()) return single(part)?.let { Hit(it.name, it.number, false) }
        if (key.length < 5) return null
        val near = all.filter { lev(it.key, key) <= 1 }
        return single(near)?.let { Hit(it.name, it.number, false) }
    }

    /** True when some saved name contains the spoken name: then a sound-alike guess must not override [find]'s "ambiguous". */
    fun anyPartial(q: String, people: List<DeviceContact>): Boolean {
        val key = norm(q)
        return key.isNotEmpty() && people.any { norm(it.name).let { n -> n.contains(key) } }
    }
}
