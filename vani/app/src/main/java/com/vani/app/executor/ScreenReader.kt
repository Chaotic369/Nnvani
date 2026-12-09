package com.vani.app.executor

import com.vani.app.data.Target

/** One numbered element from the last screen description. Lets the AI say "tap #7" instead of guessing text. */
data class IndexedNode(
    val idx: Int,
    val target: Target,
    val cx: Int,
    val cy: Int,
    val label: String,
    val editable: Boolean,
    val bounds: Bounds = Bounds(cx, cy, cx, cy),
    val clickable: Boolean = false,
)

object ScreenIndex {
    @Volatile var last: List<IndexedNode> = emptyList()
    @Volatile var hasWebView: Boolean = false
    @Volatile var hasLoader: Boolean = false
    @Volatile var hasPopup: Boolean = false
    @Volatile var currentUrl: String? = null
    fun get(i: Int): IndexedNode? = last.firstOrNull { it.idx == i }
}

/**
 * Turns the accessibility tree into a short, numbered list the model can act on:
 * `#7 [btn] "Send" id=send @0.92,0.93 focused`.
 * Modal/dialog elements (e.g. IRCTC language popups appended at the bottom of the DOM) are
 * always emitted FIRST so they are never truncated by the element budget.
 */
object ScreenReader {
    private const val MAX_VISIT = 5000
    private const val MAX_OUT = 220
    private const val MAX_CHARS = 12000

    private val popupCues = listOf(
        "select language", "choose language", "preferred language",
        "safevalue", "confirmation", "hindi", "\u0939\u093F\u0902\u0926\u0940", "\u0939\u093F\u0928\u094D\u0926\u0940"
    )

    private data class Candidate(
        val node: UiNode,
        val bounds: Bounds,
        val label: String,
        val roleTag: String,
        val isImg: Boolean,
        val inModal: Boolean,
        val interactive: Boolean,
    )

    private fun clean(s: String?) = (s ?: "").replace('\u00A0', ' ').replace(Regex("\\s+"), " ").trim()

    private fun own(n: UiNode): String {
        val t = clean(n.text)
        val d = clean(n.contentDesc)
        val h = clean(n.hint)
        val primary = when {
            t.isEmpty() -> d.take(90)
            d.isEmpty() || t.equals(d, true) || t.contains(d, true) -> t.take(90)
            d.contains(t, true) -> d.take(90)
            else -> "$t ($d)".take(90)
        }
        return if (primary.isNotEmpty()) primary else h.take(90)
    }

    private fun isLoaderNode(n: UiNode, cls: String, isBrowser: Boolean): Boolean {
        if (cls.contains("Seek", true) || cls.contains("Slider", true)) return false
        if (cls.contains("ProgressBar", true)) return true
        if (isBrowser) {
            val d = clean(n.contentDesc).lowercase()
            if (d == "stop" || d == "stop loading") return true
        }
        if (!n.editable && !n.clickable) {
            val l = own(n).lowercase()
            if (l == "loading" || l == "loading..." || l == "please wait" || l == "please wait..." || l == "searching..." || l == "fetching...") return true
        }
        return false
    }

    private fun role(n: UiNode): String {
        val c = n.className?.substringAfterLast('.') ?: ""
        val r = clean(n.role).lowercase()
        return when {
            n.editable -> if (n.password) "password" else "edit"
            r.contains("dialog") || r.contains("alert") || c.contains("Dialog") -> "dialog"
            r.contains("button") || c.contains("Button") -> "btn"
            r.contains("link") -> "link"
            r.contains("tab") -> "tab"
            r.contains("combobox") || r.contains("listbox") || r.contains("option") -> "opt"
            c.contains("Switch") || c.contains("Toggle") -> "switch"
            c.contains("CheckBox") -> "check"
            c.contains("Radio") -> "radio"
            c.contains("Image") -> "img"
            c.contains("WebView") -> "web"
            c.contains("ProgressBar") -> "loading"
            c.contains("Seek") || c.contains("Slider") -> "slider"
            n.scrollable -> "list"
            n.clickable || n.hasClickableAncestor -> "tap"
            else -> "text"
        }
    }

    private fun isModalContainer(n: UiNode, cls: String, label: String): Boolean {
        val r = clean(n.role).lowercase()
        if (r.contains("dialog") || r.contains("alert") || cls.contains("Dialog")) return true
        val id = n.viewId?.lowercase().orEmpty()
        if (id.contains("dialog") || id.contains("modal") || id.contains("popup") || id.contains("alert")) return true
        val l = label.lowercase()
        return l.isNotEmpty() && popupCues.any { l.contains(it) }
    }

    /** True when a clickable wrapper contains distinct interactive/ARIA/image children that must stay individually tappable. */
    private fun hasDistinctChild(n: UiNode): Boolean {
        var budget = 28
        fun go(x: UiNode): Boolean {
            if (budget-- <= 0) return false
            for (c in x.children) {
                if (!c.visible) continue
                val cls = c.className?.substringAfterLast('.') ?: ""
                val r = clean(c.role).lowercase()
                if (c.clickable || c.longClickable || c.editable || c.checked != null || c.scrollable ||
                    cls.contains("Button") || cls.contains("Image") || cls.contains("Switch") || cls.contains("CheckBox") ||
                    r.contains("button") || r.contains("link") || r.contains("option") || r.contains("tab")) return true
                if (go(c)) return true
            }
            return false
        }
        return go(n)
    }

    private fun descendantLabels(n: UiNode, max: Int): List<String> {
        val out = ArrayList<String>(); var budget = 25
        fun go(x: UiNode) {
            if (out.size >= max || budget-- <= 0) return
            for (c in x.children) { val l = own(c); if (l.isNotEmpty()) out += l; go(c); if (out.size >= max) return }
        }
        go(n); return out.distinct()
    }

    suspend fun describe(d: ScreenDriver, maxOut: Int = MAX_OUT): String {
        val root = d.root()
        val (w, h) = d.screenSize()
        val pkg = d.currentPackage() ?: "?"
        val isBrowser = pkg.lowercase().let {
            it.contains("chrome") || it.contains("browser") || it.contains("firefox") || it.contains("brave") || it.contains("edge") || it.contains("opera")
        }
        val info = d.deviceInfo()
        val head = "app=$pkg screen=${w}x$h $info".trim()
        if (root == null) {
            ScreenIndex.last = emptyList(); ScreenIndex.hasWebView = false; ScreenIndex.hasLoader = false
            ScreenIndex.hasPopup = false; ScreenIndex.currentUrl = null
            return "$head\n(no readable window content: the app blocks accessibility, is a game/canvas, Vani itself is in front, or the screen is off/locked. Use look_screen.)"
        }

        val kbTop = d.keyboardTop()
        val urlNow = if (isBrowser) browserUrl(root) else null
        val modalCands = ArrayList<Candidate>()
        val pageCands = ArrayList<Candidate>()
        val seen = HashSet<String>()
        var visited = 0; var rawVisited = 0; var focusLabel = ""
        var webFound = isBrowser; var loaderFound = false; var popupFound = false

        fun visit(n: UiNode, inModal: Boolean) {
            if (rawVisited++ > MAX_VISIT * 2) return
            val cls = n.className?.substringAfterLast('.') ?: ""
            if (cls.contains("WebView", true)) webFound = true
            val ownLabel = own(n)
            val nowModal = inModal || isModalContainer(n, cls, ownLabel)
            if (nowModal) popupFound = true
            if (!n.visible) {
                // Some WebView/Angular portal containers mark the outer wrapper invisible while inner dialog children are visible.
                if (nowModal || webFound) {
                    for (c in n.children) visit(c, nowModal)
                }
                return
            }
            if (visited++ > MAX_VISIT) return

            var label = ownLabel
            val isImg = cls.contains("Image")
            val interactive = n.clickable || n.longClickable || n.editable || n.scrollable || n.checked != null || n.hasClickableAncestor
            var mergedKids = false
            if (label.isEmpty() && (n.clickable || n.longClickable) && !n.editable && !hasDistinctChild(n)) {
                val parts = descendantLabels(n, 3)
                if (parts.isNotEmpty()) { label = parts.joinToString(" \u00B7 ").take(80); mergedKids = true }
            }
            val rawB = n.bounds
            val onScreen = rawB.r > rawB.l && rawB.b > rawB.t && rawB.r > 0 && rawB.l < w && rawB.b > 0 && rawB.t < h
            if (onScreen && isLoaderNode(n, cls, isBrowser)) loaderFound = true
            val b = if (onScreen) rawB.clip(w, h) else rawB
            val dupKey = if (!n.editable && label.isNotEmpty()) "${b.l / 4},${b.t / 4},${b.r / 4},${b.b / 4}|${label.lowercase()}" else null
            val skipDup = dupKey != null && !seen.add(dupKey)
            if (!skipDup && (label.isNotEmpty() || interactive || (isImg && b.area >= 3600)) && onScreen) {
                val cand = Candidate(n, b, label, role(n), isImg, nowModal, interactive)
                if (nowModal) modalCands += cand else pageCands += cand
            }
            if (!mergedKids) for (c in n.children) visit(c, nowModal)
        }
        visit(root, false)

        // Emit modal/popup elements FIRST so late-DOM web popups are never cut off by maxOut.
        val combined = ArrayList<Candidate>(modalCands.size + pageCands.size)
        combined.addAll(modalCands)
        combined.addAll(pageCands)
        val omitted = (combined.size - maxOut).coerceAtLeast(0)
        val chosen = combined.take(maxOut)

        // Count duplicate labels so repeated buttons get an exact occurrence index (nth).
        val totalByLabel = HashMap<String, Int>()
        for (c in chosen) {
            val k = if (c.node.password) "" else c.label.lowercase()
            if (k.isNotEmpty()) totalByLabel[k] = (totalByLabel[k] ?: 0) + 1
        }
        val seenByLabel = HashMap<String, Int>()

        val out = ArrayList<IndexedNode>(chosen.size)
        val sb = StringBuilder()
        for (cand in chosen) {
            val n = cand.node; val b = cand.bounds; val label = cand.label
            val idx = out.size + 1
            val nx = "%.2f".format(b.cx.toFloat() / w); val ny = "%.2f".format(b.cy.toFloat() / h)
            val bestViewId = n.clickableAncestorViewId
            val id = bestViewId?.substringAfter(":id/")
            val flags = buildList {
                if (cand.inModal) add("popup")
                if (n.focused) { add("focused"); if (n.editable) focusLabel = label.ifEmpty { "input" } }
                if (n.selected) add("selected")
                n.checked?.let { add(if (it) "checked" else "unchecked") }
                if (!n.enabled) add("disabled")
                if (n.editable && n.showingHint) add("empty")
                if (kbTop < h && b.cy >= kbTop) add("behind_keyboard")
                if (n.scrollable) {
                    val arrows = (if (n.canScrollUp) "\u2191" else "") + (if (n.canScrollDown) "\u2193" else "") +
                        (if (n.canScrollLeft) "\u2190" else "") + (if (n.canScrollRight) "\u2192" else "")
                    add("${arrows}scroll")
                }
            }
            val shown = if (n.password) "" else label
            val k = shown.lowercase()
            val nthVal = if (k.isNotEmpty() && (totalByLabel[k] ?: 0) > 1) {
                val nextN = (seenByLabel[k] ?: 0) + 1
                seenByLabel[k] = nextN
                nextN
            } else null

            sb.append("#$idx [${cand.roleTag}]")
            if (shown.isNotEmpty()) sb.append(" \"$shown\"")
            if (!id.isNullOrBlank()) sb.append(" id=$id")
            sb.append(" @$nx,$ny")
            val showSize = (cand.isImg && b.area >= 12000) || (webFound && b.area >= 30000 && b.area < (w.toLong() * h.toLong() * 0.80).toLong())
            if (showSize) {
                sb.append(" %.2fx%.2f".format((b.r - b.l).toFloat() / w, (b.b - b.t).toFloat() / h))
            }
            if (flags.isNotEmpty()) sb.append(" ").append(flags.joinToString(","))
            sb.append('\n')
            out += IndexedNode(
                idx = idx,
                target = Target(
                    viewId = bestViewId,
                    text = shown.ifEmpty { null },
                    contentDesc = n.contentDesc?.takeIf { it.isNotBlank() },
                    relX = b.cx.toFloat() / w,
                    relY = b.cy.toFloat() / h,
                    nth = nthVal,
                ),
                cx = b.cx, cy = b.cy, label = shown, editable = n.editable, bounds = b,
                clickable = n.clickable || n.longClickable || n.hasClickableAncestor || n.checked != null || cand.isImg,
            )
        }

        ScreenIndex.last = out
        ScreenIndex.hasWebView = webFound
        ScreenIndex.hasLoader = loaderFound
        ScreenIndex.hasPopup = popupFound
        ScreenIndex.currentUrl = urlNow

        val foot = buildString {
            if (omitted > 0) append("(+$omitted more elements not listed; scroll or ask for a narrower look)\n")
            if (out.size < 5) append("(few elements readable: this screen may be a canvas, video, game or image. Call look_screen.)\n")
        }
        val extraHead = buildString {
            if (!urlNow.isNullOrBlank()) append(" url=\"$urlNow\"")
            if (focusLabel.isNotEmpty()) append(" focus=\"$focusLabel\"")
            if (webFound) append(" webview=true")
            if (loaderFound) append(" loading=true")
            if (popupFound) append(" popup=true")
        }
        val text = (head + extraHead + "\n" + sb + foot)
        return if (text.length <= MAX_CHARS) text else text.take(MAX_CHARS) + "\n(truncated)"
    }
}