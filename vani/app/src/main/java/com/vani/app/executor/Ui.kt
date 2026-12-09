package com.vani.app.executor

import com.vani.app.data.Step
import com.vani.app.data.StepType
import com.vani.app.data.Target

data class Bounds(val l: Int, val t: Int, val r: Int, val b: Int) {
    val cx get() = (l + r) / 2
    val cy get() = (t + b) / 2
    val area get() = (r - l).coerceAtLeast(0).toLong() * (b - t).coerceAtLeast(0).toLong()
    /** Clips bounds to the visible screen so partially off-screen cards still tap inside the viewport. */
    fun clip(w: Int, h: Int): Bounds {
        val nl = l.coerceIn(0, w); val nt = t.coerceIn(0, h)
        val nr = r.coerceIn(0, w); val nb = b.coerceIn(0, h)
        return if (nr > nl && nb > nt) Bounds(nl, nt, nr, nb) else this
    }
}

/** Abstraction over AccessibilityNodeInfo so the executor can be tested with a fake tree. */
interface UiNode {
    val viewId: String?
    val text: String?
    val contentDesc: String?
    val hint: String? get() = null
    val role: String? get() = null
    val hasClickableAncestor: Boolean get() = clickable
    val clickableAncestorViewId: String? get() = viewId
    val bounds: Bounds
    val editable: Boolean
    val password: Boolean
    val scrollable: Boolean
    val children: List<UiNode>
    val className: String? get() = null
    val clickable: Boolean get() = false
    val longClickable: Boolean get() = false
    /** null = not a checkable control. */
    val checked: Boolean? get() = null
    val selected: Boolean get() = false
    val focused: Boolean get() = false
    val enabled: Boolean get() = true
    val visible: Boolean get() = true
    /** The text shown is only the field's hint (the field is empty). */
    val showingHint: Boolean get() = false
    val canScrollFwd: Boolean get() = scrollable
    val canScrollBack: Boolean get() = scrollable
    val canScrollUp: Boolean get() = canScrollBack
    val canScrollDown: Boolean get() = canScrollFwd
    val canScrollLeft: Boolean get() = false
    val canScrollRight: Boolean get() = false
    fun selectRange(start: Int, end: Int): Boolean = false
    fun copy(): Boolean = false
    fun cut(): Boolean = false
    fun paste(): Boolean = false
    fun click(): Boolean
        fun longClick(): Boolean
        fun setText(value: String): Boolean
        /** Clipboard-paste fallback for React/Angular/WebView inputs that ignore ACTION_SET_TEXT. */
        fun pasteText(value: String): Boolean = false
        fun scroll(forward: Boolean): Boolean
    /** Directional scroll (up/down/left/right); falls back to forward/backward. */
    fun scrollDir(direction: String): Boolean = scroll(direction == "down" || direction == "right")
    /** Fires the keyboard's Enter/Search action on this field (Android 11+). */
    fun imeEnter(): Boolean = false
}

interface ScreenDriver {
    suspend fun root(): UiNode?
    suspend fun currentPackage(): String?
    suspend fun screenSize(): Pair<Int, Int>
    suspend fun tapAt(x: Int, y: Int): Boolean
        suspend fun doubleTapAt(x: Int, y: Int): Boolean = tapAt(x, y) && tapAt(x, y)
        suspend fun longPressAt(x: Int, y: Int): Boolean
        suspend fun holdAt(x: Int, y: Int, durationMs: Long = 700): Boolean = longPressAt(x, y)
        suspend fun swipe(direction: String, gentle: Boolean = false): Boolean
        suspend fun back(): Boolean
        suspend fun launch(packageName: String): Boolean
        /** Second way to open an app when [launch] did not bring it to the front (some phones ignore plain startActivity from a service). */
        suspend fun launchAlt(packageName: String): Boolean = false
        suspend fun pause(ms: Long)
        /** Fixed settle pause after an action. Turbo mode shortens it; polling loops and explicit Wait steps keep using [pause]. */
        suspend fun settle(ms: Long) = pause(ms)
        /** Turbo steps: skip the wait-for-screen-to-go-still after each action. */
        val turbo: Boolean get() = false
        /** Timestamp of the last external accessibility UI event (0 if unavailable). */
                fun lastUiEventMs(): Long = 0L
                /** Top Y pixel of the visible soft keyboard window, or Int.MAX_VALUE when closed. */
                suspend fun keyboardTop(): Int = Int.MAX_VALUE
                /** Indexed, role-tagged text view of the screen for the AI (see [ScreenReader]). */
        suspend fun snapshot(): String = ScreenReader.describe(this)
        /** Two-finger gesture around (cx, cy). zoomIn = fingers move apart. */
        suspend fun pinch(zoomIn: Boolean, cx: Int, cy: Int, span: Int, durationMs: Long = 450): Boolean = false
        /** Straight finger drag; short durations behave like a fling. */
        suspend fun swipeBy(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean = false
        /** Long-press at (x1,y1) for [holdMs], then drag to (x2,y2) over [moveMs]: the gesture that picks up an item for drag and drop. */
        suspend fun dragHold(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, moveMs: Long): Boolean = false
        /** Full lift -> multi-waypoint drag -> settle-drop gesture. */
        suspend fun dragDrop(points: List<Pair<Int, Int>>, holdMs: Long = 0L, moveMs: Long = 450L, dropHoldMs: Long = 0L): Boolean {
            if (points.size < 2) return false
            val (x1, y1) = points.first(); val (x2, y2) = points.last()
            return if (holdMs > 0) dragHold(x1, y1, x2, y2, holdMs, moveMs) else swipeBy(x1, y1, x2, y2, moveMs)
        }
        /** home, back, recents, notifications, quick_settings, power_dialog, lock_screen, screenshot, split_screen, all_apps, dismiss_shade */
        suspend fun global(action: String): Boolean = false
        /** System settings and device controls (brightness, volume, flashlight, wifi...). Returns a note; throws [StepFailure]. */
        suspend fun system(key: String, value: String): String = throw StepFailure("System control is not available here")
        /** One line: screen on/off, locked, keyboard, battery, open windows. */
        suspend fun deviceInfo(): String = ""
        /** Screenshot + OCR lines (for canvas / game / video screens that have no accessibility nodes). */
        suspend fun ocrLines(): List<OcrLine> = emptyList()
        /** Presses Enter/Search: IME action on the focused field, then a search/go button, then a tap near the keyboard's action key. */
        suspend fun submit(): Boolean = false
        /** Secondary Enter/Search fallback (e.g. tapping the soft keyboard action key) when [submit] returned true without changing the screen. */
        suspend fun submitFallback(): Boolean = false
        suspend fun openUrl(url: String, packageName: String? = null): Boolean = false
        suspend fun webSearch(query: String, packageName: String? = null): Boolean = false
        /** Screenshot + OCR lookup of visible text; returns its centre in screen pixels, or null. */
        suspend fun ocrFind(label: String): Pair<Int, Int>? = null
    }

data class OcrLine(val text: String, val cx: Int, val cy: Int)

fun com.vani.app.data.Target?.isSet(): Boolean = this != null && (!viewId.isNullOrBlank() || !text.isNullOrBlank() || !contentDesc.isNullOrBlank() || (relX != null && relY != null))

fun UiNode.walk(): Sequence<UiNode> = sequence { yield(this@walk); for (c in children) yieldAll(c.walk()) }

fun UiNode.signature(): Int = walk().fold(17) { h, n ->
    var acc = 31 * h + (n.text ?: "").hashCode() + 7 * (n.viewId ?: "").hashCode() + n.bounds.hashCode() + 13 * (n.contentDesc ?: "").hashCode() + 5 * (n.hint ?: "").hashCode() + 3 * (n.checked?.hashCode() ?: 0)
    if (n.focused) acc = acc xor 0x101
    if (n.selected) acc = acc xor 0x203
    if (!n.enabled) acc = acc xor 0x407
    if (!n.visible) acc = acc xor 0x809
    acc
}

data class Match(val node: UiNode?, val x: Int, val y: Int, val how: String)

/** Reads the active address bar text in Chrome, Brave, Firefox, Edge, or Opera when visible. */
fun browserUrl(root: UiNode?): String? {
    if (root == null) return null
    val urlIds = setOf("url_bar", "location_bar", "mozac_browser_toolbar_url_view", "address_bar", "url_field")
    val hit = root.walk().firstOrNull { n ->
        val id = n.viewId?.substringAfter(":id/")?.lowercase().orEmpty()
        id in urlIds && !n.text.isNullOrBlank()
    } ?: return null
    val raw = hit.text?.trim().orEmpty()
    return if (raw.contains('.') && !raw.contains(' ')) raw else null
}

object NodeFinder {
    private fun norm(s: String?): String =
        s?.replace('\u00A0', ' ')?.replace(Regex("\\s+"), " ")?.trim().orEmpty()

    private fun tokens(s: String): Set<String> =
        s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }.toSet()

    fun find(root: UiNode, t: Target, screen: Pair<Int, Int>, allowPosition: Boolean = true): Match? =
        findDetailed(root, t, screen, allowPosition = allowPosition, excludeBounds = emptySet(), allowFuzzy = false)

    /**
     * Precision local matcher:
     * 1) viewId / bare HTML id -> 2) exact text/desc/hint -> 3) prefix/substring ->
     * 4) optional weighted multi-signal fuzzy scorer (token overlap + proximity + interactivity) ->
     * 5) optional coordinate fallback. Skips any [excludeBounds] from prior misstaps.
     */
    fun findDetailed(
        root: UiNode,
        t: Target,
        screen: Pair<Int, Int>,
        allowPosition: Boolean = true,
        excludeBounds: Set<Bounds> = emptySet(),
        allowFuzzy: Boolean = true,
    ): Match? {
        val (w, h) = screen
        fun isExcluded(n: UiNode): Boolean {
            if (excludeBounds.isEmpty()) return false
            val c = n.bounds.clip(w, h)
            return c in excludeBounds || excludeBounds.any { eb ->
                kotlin.math.abs(eb.cx - c.cx) <= 18 && kotlin.math.abs(eb.cy - c.cy) <= 18
            }
        }
        val all = root.walk().withIndex().filter { !isExcluded(it.value) }.toList()
        fun onScreen(n: UiNode) = n.visible && n.bounds.r > n.bounds.l && n.bounds.b > n.bounds.t && n.bounds.r > 0 && n.bounds.l < w && n.bounds.b > 0 && n.bounds.t < h
        fun pick(cands: List<IndexedValue<UiNode>>): UiNode? = cands.minWithOrNull(compareBy(
            { if (onScreen(it.value)) 0 else if (it.value.visible) 1 else 2 },
            { if (it.value.enabled) 0 else 1 },
            { if (it.value.clickable || it.value.editable || it.value.checked != null || it.value.longClickable) 0 else if (it.value.hasClickableAncestor) 1 else 2 },
            { if (it.value.bounds.area > 0) it.value.bounds.area else Long.MAX_VALUE },
            { -it.index },
        ))?.value

        fun choose(cands: List<IndexedValue<UiNode>>, exact: Boolean): UiNode? {
            val shown = Occurrence.distinct(cands.map { it.value }.filter { onScreen(it) })
            if (shown.size < 2) return pick(cands)
            if (exact) t.nth?.let { k -> shown.getOrNull(k - 1)?.let { return it } }
            if (t.relX != null && t.relY != null) {
                val px = t.relX * w; val py = t.relY * h
                return shown.minByOrNull { n -> val dx = n.bounds.cx - px; val dy = n.bounds.cy - py; dx * dx + dy * dy }
            }
            return pick(cands)
        }

        fun toMatch(n: UiNode, how: String): Match {
            val c = n.bounds.clip(w, h)
            return Match(n, c.cx, c.cy, how)
        }

        t.viewId?.takeIf { it.isNotBlank() }?.let { id ->
            val short = id.substringAfter(":id/")
            pick(all.filter { it.value.viewId == id })
                ?: pick(all.filter { n -> n.value.viewId?.endsWith(":id/$short") == true || n.value.viewId.equals(short, true) })
        }?.let { return toMatch(it, "view id") }

        val txt = norm(t.text).takeIf { it.isNotEmpty() }
        val desc = norm(t.contentDesc).takeIf { it.isNotEmpty() }

        if (txt != null) choose(all.filter { norm(it.value.text).equals(txt, true) }, true)?.let { return toMatch(it, "text") }
        if (desc != null) choose(all.filter { norm(it.value.contentDesc).equals(desc, true) }, true)?.let { return toMatch(it, "description") }
        if (txt != null) choose(all.filter { norm(it.value.hint).equals(txt, true) }, true)?.let { return toMatch(it, "hint") }
        if (desc != null) choose(all.filter { norm(it.value.hint).equals(desc, true) }, true)?.let { return toMatch(it, "hint") }

        if (txt != null) {
            (choose(all.filter { norm(it.value.text).startsWith(txt, true) }, false)
                ?: choose(all.filter { norm(it.value.text).contains(txt, true) }, false)
                ?: choose(all.filter { norm(it.value.hint).contains(txt, true) }, false))
                ?.let { return toMatch(it, "text") }
        }
        if (desc != null) {
            (choose(all.filter { norm(it.value.contentDesc).startsWith(desc, true) }, false)
                ?: choose(all.filter { norm(it.value.contentDesc).contains(desc, true) }, false)
                ?: choose(all.filter { norm(it.value.hint).contains(desc, true) }, false))
                ?.let { return toMatch(it, "description") }
        }

        // Weighted multi-signal local fuzzy scorer (zero LLM, safe confidence gate)
        val queryLabel = txt ?: desc
        if (allowFuzzy && queryLabel != null) {
            val qToks = tokens(queryLabel)
            val shortId = t.viewId?.substringAfter(":id/")?.lowercase().orEmpty()
            val scored = ArrayList<Pair<Int, UiNode>>()
            for ((idx, n) in all) {
                if (!onScreen(n) || !n.enabled) continue
                val candStr = listOf(norm(n.text), norm(n.contentDesc), norm(n.hint)).filter { it.isNotEmpty() }.joinToString(" ")
                if (candStr.isEmpty()) continue
                var score = 0
                val cToks = tokens(candStr)
                if (qToks.isNotEmpty() && cToks.isNotEmpty()) {
                    val overlap = qToks.intersect(cToks).size
                    if (overlap > 0) {
                        val ratio = overlap.toFloat() / maxOf(qToks.size, cToks.size).toFloat()
                        val recall = overlap.toFloat() / qToks.size.toFloat()
                        score += (maxOf(ratio, recall * 0.85f) * 50f).toInt()
                    }
                } else if (queryLabel.length >= 4 && (candStr.contains(queryLabel.take(4), true) || queryLabel.contains(candStr.take(4), true))) {
                    score += 34
                }
                if (score == 0) continue
                if (n.clickable || n.editable || n.checked != null) score += 18
                else if (n.hasClickableAncestor) score += 12
                if (shortId.length >= 3 && n.viewId?.lowercase()?.contains(shortId) == true) score += 15
                if (t.relX != null && t.relY != null) {
                    val dx = (n.bounds.cx.toFloat() / w) - t.relX
                    val dy = (n.bounds.cy.toFloat() / h) - t.relY
                    val d2 = dx * dx + dy * dy
                    if (d2 <= 0.015f) score += 15
                    else if (d2 <= 0.06f) score += 8
                }
                if (idx > all.size / 2) score += 2
                if (score >= 55) scored += score to n
            }
            if (scored.isNotEmpty()) {
                scored.sortByDescending { it.first }
                val best = scored[0]
                val second = scored.getOrNull(1)
                if (second == null || best.first - second.first >= 8 || best.first >= 75) {
                    return toMatch(best.second, "fuzzy")
                }
            }
        }

        if (allowPosition && t.relX != null && t.relY != null) {
            val x = (t.relX * w).toInt().coerceIn(1, (w - 2).coerceAtLeast(1))
            val y = (t.relY * h).toInt().coerceIn(1, (h - 2).coerceAtLeast(1))
            val under = all.filter { (_, n) -> n.visible && n.bounds.l <= x && x <= n.bounds.r && n.bounds.t <= y && y <= n.bounds.b }
            val hit = under.filter { (_, n) -> n.clickable || n.checked != null || n.editable || n.longClickable }
                .minWithOrNull(compareBy({ it.value.bounds.area }, { -it.index }))?.value
                ?: under.filter { (_, n) -> n.hasClickableAncestor }
                    .minWithOrNull(compareBy({ it.value.bounds.area }, { -it.index }))?.value
                ?: under.minWithOrNull(compareBy({ it.value.bounds.area }, { -it.index }))?.value
            return Match(hit, x, y, "position")
        }
        return null
    }
}
sealed interface StepEvent {
    data class Started(val index: Int, val step: Step, val label: String) : StepEvent
    data class Done(val index: Int, val note: String) : StepEvent
    data class Failed(val index: Int, val message: String) : StepEvent
    data object Finished : StepEvent
}

fun describeStep(s: Step): String = when (s.type) {
    StepType.LAUNCH -> "Launch ${s.value}"
    StepType.TAP -> "Tap ${s.target?.describe()}"
    StepType.LONG_PRESS -> "Long-press ${s.target?.describe()}"
    StepType.HOLD -> "Hold ${s.target?.describe()} (${s.holdMs} ms)"
    // never echo text into the log: it may be a secret
    StepType.SET_TEXT -> "Type text into ${s.target?.describe()} (${s.value?.length ?: 0} chars)"
    StepType.ENTER_PIN -> "Enter saved PIN"
    StepType.SCROLL -> "Scroll ${s.value}${s.mode?.let { " ($it)" } ?: ""}"
    StepType.SWIPE -> "Swipe ${s.value}"
    StepType.BACK -> "Press Back"
    StepType.WAIT -> "Wait ${s.value} ms"
    StepType.WAIT_UNTIL -> "Wait until \"${s.value}\""
    StepType.IF_PRESENT -> "If present \"${s.value}\""
    StepType.ON_ERROR -> "On error -> ${s.value}"
    StepType.AI_STEP -> "AI step: \"${s.value}\""
    StepType.SUBMIT -> "Press Enter / Search"
    StepType.OPEN_URL -> "Open ${s.value}"
    StepType.WEB_SEARCH -> "Search the web for \"${s.value}\""
        StepType.IF -> "If ${s.value}"
        StepType.ELSE -> "Else"
        StepType.END_IF -> "End if"
        StepType.LOOP -> "Repeat ${s.value} times"
        StepType.END_LOOP -> "End repeat"
        StepType.END -> "End (stop action)"
        StepType.SET_VAR -> "Set variable ${s.value}"
        StepType.PINCH -> "Pinch ${if (s.value == "out") "out (zoom out)" else "in (zoom in)"}"
        StepType.SELECT_TEXT -> "Text: ${s.value ?: "all"}"
        StepType.GLOBAL -> "System: ${s.value}"
        StepType.SYSTEM -> "Setting: ${s.value}"
}
