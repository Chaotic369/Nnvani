package com.vani.app.executor

/**
 * Helpers that do not touch Android, so they can be tested with fake trees.
 *
 *  - [Occurrence]  which of several elements with the SAME label is meant (place number, counted top to bottom, then left to right)
 *  - [Expect]      a short text that appeared after a step, so a replay can tell the step did what it did when it was learned
 */
object Occurrence {
    private val readingOrder = compareBy<UiNode>({ it.bounds.t }, { it.bounds.l })

    fun showsLabel(n: UiNode, label: String) = n.text.equals(label, true) || n.contentDesc.equals(label, true)

    fun onScreen(n: UiNode, w: Int, h: Int) =
        n.visible && n.bounds.r > n.bounds.l && n.bounds.b > n.bounds.t && n.bounds.r > 0 && n.bounds.l < w && n.bounds.b > 0 && n.bounds.t < h

    /** A label that is safe to remember: short, and with no digits (times, counters and unread badges change). */
    fun isStable(s: String?): Boolean = s != null && s.isNotBlank() && s.trim().length <= 40 && s.none(Char::isDigit)

    /** Reading order, with nested nodes that sit at exactly the same place counted once (a button and the text inside it). */
    fun distinct(nodes: List<UiNode>): List<UiNode> {
        val out = ArrayList<UiNode>()
        for (n in nodes.sortedWith(readingOrder)) if (out.none { it.bounds == n.bounds }) out += n
        return out
    }

    /** The distinct places on screen that show [label] exactly, in reading order. */
    fun places(root: UiNode, label: String, size: Pair<Int, Int>): List<UiNode> {
        val (w, h) = size
        return distinct(root.walk().filter { onScreen(it, w, h) && showsLabel(it, label) }.toList())
    }

    /**
     * The text that names an element. Its own text or description; for a row or a card that has none, the first
     * stable text inside it (top to bottom, left to right), so a tap on a chat row is remembered as "Rahul", not as
     * "the row with id row_container" that every row shares.
     */
    fun labelFor(n: UiNode): String? {
        if (n.password) return null
        if (!n.editable) {
            n.text?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            n.contentDesc?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return n.walk().drop(1)
            .filter { it.visible && !it.password && !it.editable }
            .sortedWith(readingOrder)
            .mapNotNull { c -> listOfNotNull(c.text, c.contentDesc).map { it.trim() }.firstOrNull { isStable(it) } }
            .firstOrNull()
    }

    class Place(val nth: Int, val total: Int)

    /**
     * Which of the identical labels is [tapped]? Null when the label is unique on the screen (no number needed) or
     * when [tapped] cannot be found on it (the screen already changed): the caller then keeps the position only.
     */
    fun placeOf(root: UiNode, tapped: UiNode, label: String, size: Pair<Int, Int>): Place? {
        val all = places(root, label, size)
        if (all.size < 2) return null
        val b = tapped.bounds
        val i = all.indexOfFirst { it.bounds == b }.takeIf { it >= 0 }
            ?: all.indexOfFirst { it.bounds.cx in b.l..b.r && it.bounds.cy in b.t..b.b }.takeIf { it >= 0 }
            ?: return null
        return Place(i + 1, all.size)
    }
}

object Expect {
    private fun clean(s: String?) = s?.trim()?.lowercase()?.replace(Regex("\\s+"), " ").orEmpty()

    /** Every text and description visible right now (lower case). Take this BEFORE the step: a live tree reads the new screen later. */
    fun texts(root: UiNode?, size: Pair<Int, Int>): Set<String> {
        if (root == null) return emptySet()
        val (w, h) = size
        val out = HashSet<String>()
        for (n in root.walk()) {
            if (!Occurrence.onScreen(n, w, h) || n.password) continue
            clean(n.text).takeIf { it.isNotEmpty() }?.let { out += it }
            clean(n.contentDesc).takeIf { it.isNotEmpty() }?.let { out += it }
        }
        return out
    }

    /**
     * A short stable text that is on screen AFTER the step but was not BEFORE it: the screen title, a dialog heading, a tab name.
     * Digits are skipped (times, counters), so is anything typed into a field. Null when nothing new and stable appeared.
     */
    fun pick(before: Set<String>, after: UiNode?, size: Pair<Int, Int>): String? {
        if (after == null) return null
        val (w, h) = size
        return after.walk()
            .filter { Occurrence.onScreen(it, w, h) && !it.editable && !it.password }
            .sortedWith(compareBy<UiNode>({ it.bounds.t }, { it.bounds.l }))
            .mapNotNull { n -> listOfNotNull(n.text, n.contentDesc).map { it.trim() }.firstOrNull { it.length in 3..30 && Occurrence.isStable(it) } }
            .firstOrNull { clean(it) !in before }
    }

    /** True when [expect] is visible on the screen now. */
    fun holds(root: UiNode?, expect: String, size: Pair<Int, Int>): Boolean {
        if (root == null) return false
        val q = clean(expect)
        if (q.isEmpty()) return true
        val (w, h) = size
        return root.walk().any { n -> Occurrence.onScreen(n, w, h) && (clean(n.text).contains(q) || clean(n.contentDesc).contains(q)) }
    }
}

/** What Live mode notices about an element right BEFORE it is tapped, while the screen is still the one it was found on. */
object Learn {
    class Facts(val w: Int, val h: Int, val idUnique: Boolean, val rowLabel: String?, val places: Map<String, Int>)

    fun facts(root: UiNode?, step: com.vani.app.data.Step, m: Match, size: Pair<Int, Int>): Facts {
        val n = m.node
        val id = n?.viewId?.takeIf { it.isNotBlank() }
        val unique = id != null && root != null && root.walk().count { it.viewId == id } == 1
        val row = n?.let { runCatching { Occurrence.labelFor(it) }.getOrNull() }
        val places = HashMap<String, Int>()
        if (root != null && n != null) {
            val labels = listOfNotNull(step.target?.text, step.target?.contentDesc, n.text, n.contentDesc, row)
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            for (l in labels) Occurrence.placeOf(root, n, l, size)?.let { places[l.lowercase()] = it.nth }
        }
        return Facts(size.first, size.second, unique, row, places)
    }
}
