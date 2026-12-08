package com.vani.app.executor

import com.vani.app.data.InputTemplate
import com.vani.app.data.Step
import com.vani.app.data.StepType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.system.measureTimeMillis

/** [acted] = the gesture/click WAS delivered (it just had no visible effect), so it must never be repeated automatically. */
class StepFailure(message: String, val acted: Boolean = false) : Exception(message)

/** Runs steps through a [ScreenDriver]. Cancelling the calling coroutine aborts immediately (Stop button). */
class StepExecutor(
    private val driver: ScreenDriver,
    private val pollMs: Long = 100,
    /** How long the screen must stay unchanged after an action before the next step runs. Skill replays use less. */
    private val settleStableMs: Long = 250,
    private val aiStepRunner: (suspend (goal: String, screenSnapshot: String) -> Boolean)? = null,
        /** Live mode sets this to false: a tap that left the screen unchanged is reported as a note, not a failure (many pages never change their accessibility tree). */
        private val failOnNoEffect: Boolean = true,
        /** Called with the element a TAP / HOLD / SET_TEXT really hit; Live mode uses it to learn reliable targets. */
        private val onResolved: (suspend (Step, Match) -> Unit)? = null,
        /** Live mode: refuse to guess. A partial text match that fits several different elements, or typing with no field named while several fields are visible, fails with AMBIGUOUS instead of picking one. */
        private val strict: Boolean = false,
        /** Reads the locally encrypted PIN/password on demand for [StepType.ENTER_PIN] (works offline with zero AI). */
        private val secretProvider: (suspend () -> String?)? = null,
        /** Skill replays: do not abort on a stale dynamic [Step.expect] when the next step's target is already visible or the last step visibly changed the screen. */
        private val softExpect: Boolean = false,
) {

    /** @return null on success, otherwise the failure message. */
    suspend fun run(steps: List<Step>, inputs: Map<String, String>, onEvent: (StepEvent) -> Unit = {}): String? {
        val vars = inputs.toMutableMap()
        val missing = InputTemplate.missing(steps, vars)
        if (missing.isNotEmpty()) return "Missing inputs: ${missing.joinToString()}"
        var skipNextOnFalse = false
        var errorPolicy = "abort"
        // Control blocks: match every opener with its closer once before running.
                val endIfAt = HashMap<Int, Int>(); val elseAt = HashMap<Int, Int>(); val elseOwner = HashMap<Int, Int>()
                val loopEnd = HashMap<Int, Int>(); val loopStart = HashMap<Int, Int>(); val counters = HashMap<Int, Int>()
                val openers = ArrayDeque<Int>()
                steps.forEachIndexed { i, s ->
                    when (s.type) {
                        StepType.IF, StepType.LOOP -> openers.addLast(i)
                        StepType.ELSE -> openers.lastOrNull()?.let { elseAt[it] = i; elseOwner[i] = it }
                        StepType.END_IF -> openers.removeLastOrNull()?.let { endIfAt[it] = i }
                        StepType.END_LOOP -> openers.removeLastOrNull()?.let { loopEnd[it] = i; loopStart[i] = it }
                        else -> {}
                    }
                }
                var idx = 0
                while (idx < steps.size) {
            currentCoroutineContext().ensureActive()
            val raw = steps[idx]
            if (skipNextOnFalse) {
                skipNextOnFalse = false
                idx++
                continue
            }
            when (raw.type) {
                            StepType.IF -> {
                                if (conditionHolds(raw.value.orEmpty(), vars)) { idx++ } else { idx = (elseAt[idx] ?: endIfAt[idx] ?: idx) + 1 }
                                continue
                            }
                            StepType.ELSE -> { idx = (endIfAt[elseOwner[idx] ?: idx] ?: idx) + 1; continue }
                            StepType.END_IF -> { idx++; continue }
                            StepType.LOOP -> {
                                val done = counters.getOrDefault(idx, 0)
                                val times = raw.value?.trim()?.toIntOrNull() ?: 1
                                if (done >= times) { counters.remove(idx); idx = (loopEnd[idx] ?: idx) + 1 }
                                else { counters[idx] = done + 1; idx++ }
                                continue
                            }
                            StepType.END_LOOP -> { idx = loopStart[idx] ?: (idx + 1); continue }
                            StepType.END -> { onEvent(StepEvent.Finished); return null }
                            StepType.SET_VAR -> {
                                val kv = raw.value.orEmpty().split("=", limit = 2)
                                if (kv.size == 2 && kv[0].isNotBlank()) vars[kv[0].trim()] = kv[1].trim()
                                idx++; continue
                            }
                            else -> {}
                        }
                        val step = InputTemplate.apply(raw, vars)
                        onEvent(StepEvent.Started(idx, step, describeStep(step)))
                        try {
                            val note = runStep(
                                step = step,
                                vars = vars,
                                onSetSkipNext = { nextSkip -> skipNextOnFalse = nextSkip },
                                onSetErrorPolicy = { policy -> errorPolicy = policy },
                            )
                            val want = step.pkgAfter
                            if (!want.isNullOrBlank()) {
                                var waited = 0L
                                while (driver.currentPackage() != want && waited < 2500L) { driver.pause(150); waited += 150 }
                                val now = driver.currentPackage()
                                if (now != want) throw StepFailure("After this step $want should be in front but ${now ?: "another screen"} is. It did not end where it did when it was learned.", acted = true)
                            }
                            val exp = step.expect
                            if (!exp.isNullOrBlank()) {
                                // What this step made appear when it was learned. Not seeing it means the app did not react the same way: stop here, do not carry on blind.
                                var waited = 0L
                                while (!Expect.holds(driver.root(), exp, driver.screenSize()) && waited < 2500L) { driver.pause(150); waited += 150 }
                                if (!Expect.holds(driver.root(), exp, driver.screenSize())) {
                                    val nextStep = steps.getOrNull(idx + 1)?.let { InputTemplate.apply(it, vars) }
                                    val nextTarget = nextStep?.target
                                    val nextReady = softExpect && nextTarget != null &&
                                        (!nextTarget.viewId.isNullOrBlank() || !nextTarget.text.isNullOrBlank() || !nextTarget.contentDesc.isNullOrBlank()) &&
                                        driver.root()?.let { NodeFinder.find(it, nextTarget, driver.screenSize(), allowPosition = false) } != null
                                    val lastStepOk = softExpect && nextStep == null && !note.contains("NOT confirmed")
                                    if (!nextReady && !lastStepOk)
                                        throw StepFailure("After this step \"$exp\" should be on screen but it is not. The app did not react the way it did when this was learned.", acted = true)
                                }
                            }
                            onEvent(StepEvent.Done(idx, note))
            } catch (e: CancellationException) {
                throw e
            } catch (e: StepFailure) {
                onEvent(StepEvent.Failed(idx, e.message ?: "Step failed"))
                if (errorPolicy == "continue" || errorPolicy == "skip_next") {
                    if (errorPolicy == "skip_next") skipNextOnFalse = true
                    idx++
                    continue
                }
                onEvent(StepEvent.Finished)
                return "Step ${idx + 1} (${step.type.label}) failed: ${e.message}"
            }
            idx++
        }
        onEvent(StepEvent.Finished)
        return null
    }

    /** IF conditions: "text" = visible on screen, "!text" = not visible, "name=value" = variable check. */
        private suspend fun conditionHolds(cond: String, vars: Map<String, String>): Boolean {
            val c = cond.trim()
            if (c.isEmpty()) return false
            if (c.contains('=') && !c.startsWith("!")) {
                val (k, v) = c.split("=", limit = 2).map { it.trim() }
                return vars[k] == v
            }
            val neg = c.startsWith("!")
            val q = c.removePrefix("!").trim()
            val root = driver.root()
            val visible = root != null && root.walk().any { n -> (n.text?.contains(q, true) == true) || (n.contentDesc?.contains(q, true) == true) }
            return if (neg) !visible else visible
        }

        /** Runs one step with retries and self-healing fallback; used by the per-step Test button. */
        suspend fun runStep(
            step: Step,
            vars: MutableMap<String, String> = mutableMapOf(),
            onSetSkipNext: (Boolean) -> Unit = {},
            onSetErrorPolicy: (String) -> Unit = {},
        ): String {
            var last = "unknown error"
                        var acted = false
            repeat(step.retries.coerceAtLeast(0) + 1) { attempt ->
                currentCoroutineContext().ensureActive()
                try { return attemptStep(step, vars, onSetSkipNext, onSetErrorPolicy) } catch (e: StepFailure) { last = e.message ?: last; acted = e.acted }
                                if (acted) throw StepFailure(last, true)   // the tap/swipe/back already happened: repeating it would double-tap or go back twice
                if (attempt < step.retries) driver.settle(400)
            }
            // Self-healing attempt: if targeting a missing node, search by label across all screen text
            val t = step.target
            val label = t?.text?.takeIf { it.isNotBlank() } ?: t?.contentDesc?.takeIf { it.isNotBlank() }
            // Strict (Live) mode never takes this substring fallback: locate() already searched exact, partial and OCR matches, and this would just pick the first hit.
            if (label != null && !strict && !last.startsWith("AMBIGUOUS")) {
                val root = driver.root()
                val match = root?.walk()?.firstOrNull { n ->
                    n.visible && n.bounds.area > 0 && ((n.text?.contains(label, true) == true) || (n.contentDesc?.contains(label, true) == true))
                }
                if (match != null) {
                    val ok = when (step.type) {
                        StepType.TAP -> match.click() || driver.tapAt(match.bounds.cx, match.bounds.cy)
                        StepType.LONG_PRESS -> match.longClick() || driver.longPressAt(match.bounds.cx, match.bounds.cy)
                        else -> false
                    }
                    if (ok) return "${step.type.label} via self-healing fallback"
                }
            }
            throw StepFailure(last)
        }

        private fun hasVisibleLoader(root: UiNode?): Boolean {
            if (root == null) return false
            return root.walk().any { n ->
                if (!n.visible || n.bounds.area <= 0) return false
                val cls = n.className?.substringAfterLast('.') ?: ""
                if (cls.contains("Seek", true) || cls.contains("Slider", true)) return false
                if (cls.contains("ProgressBar", true)) return true
                if (!n.editable && !n.clickable) {
                    val l = (n.text ?: n.contentDesc ?: "").trim().lowercase()
                    if (l == "loading" || l == "loading..." || l == "please wait" || l == "please wait..." || l == "searching..." || l == "fetching...") return true
                }
                false
            }
        }

        private suspend fun settleWait(maxMs: Long = 900) {
                    if (driver.turbo && maxMs <= 900) return   // turbo steps: act on the next step at once (explicit Wait-until timeouts still apply)
                    var curRoot = driver.root()
                    var prev = curRoot?.signature()
                    var prevEv = driver.lastUiEventMs()
                    var sawLoader = hasVisibleLoader(curRoot)
                    var stable = 0L
                    var elapsed = 0L
                    while (elapsed < (if (sawLoader) maxOf(maxMs, 3500L) else maxMs)) {
                        currentCoroutineContext().ensureActive()
                        driver.pause(pollMs)
                        elapsed += pollMs
                        curRoot = driver.root()
                        val loading = hasVisibleLoader(curRoot)
                        if (loading) sawLoader = true
                        val cur = curRoot?.signature()
                        val curEv = driver.lastUiEventMs()
                        if (!loading && cur == prev && curEv == prevEv) {
                            stable += pollMs
                            if (stable >= settleStableMs) return
                        } else {
                            stable = 0L
                            prev = cur
                            prevEv = curEv
                        }
                    }
                }

        private suspend fun attemptStep(
            step: Step,
            vars: MutableMap<String, String>,
            onSetSkipNext: (Boolean) -> Unit,
            onSetErrorPolicy: (String) -> Unit,
        ): String = when (step.type) {
            StepType.LAUNCH -> {
                val pkg = step.value ?: throw StepFailure("No package given")
                if (pkg.startsWith("shortcut:")) {
                    if (!driver.launch(pkg)) throw StepFailure("Could not open this app shortcut. Add the shortcut again.")
                    settleWait()
                    "Opened shortcut"
                } else {
                    if (!driver.launch(pkg)) throw StepFailure("Could not launch $pkg (not installed or has no launcher activity)")
                    val first = minOf(step.timeoutMs, 2500L)
                    val up = waitFor(first) { driver.currentPackage() == pkg } != null ||
                        (driver.launchAlt(pkg) && waitFor(maxOf(step.timeoutMs - first, 3000L)) { driver.currentPackage() == pkg } != null)
                    if (!up) throw StepFailure("$pkg did not come to the foreground (tried two ways). Tell the user it did not open; do not claim success.")
                    if (step.mode != "nosettle") settleWait()   // nosettle: plain "open X" needs no wait for the UI to go still
                    "Opened $pkg"
                }
            }
            StepType.TAP, StepType.LONG_PRESS, StepType.HOLD -> {
                                        var m = locate(step)
                                        // If a non-input target is hidden behind an open soft keyboard, dismiss the keyboard first and re-locate so the tap never hits a key.
                                        val kbTop = driver.keyboardTop()
                                        val (_, sh) = driver.screenSize()
                                        val named = !step.target?.text.isNullOrBlank() || !step.target?.contentDesc.isNullOrBlank() || !step.target?.viewId.isNullOrBlank()
                                        if (named && kbTop < sh && m.y >= kbTop && m.node?.editable != true) {
                                            if (driver.back()) {
                                                driver.settle(350)
                                                m = runCatching { locate(step) }.getOrDefault(m)
                                            }
                                        }
                                        onResolved?.invoke(step, m)
                                        val before = driver.root()?.signature()
                                        val pkgBefore = driver.currentPackage()
                                        val kbBefore = driver.keyboardTop()
                            val isDouble = step.type == StepType.TAP && step.mode.equals("double", true)
                            var usedNodeClick = false
                            val ok = when {
                                isDouble -> driver.doubleTapAt(m.x, m.y)
                                step.type == StepType.TAP -> {
                                    val (w, h) = driver.screenSize()
                                    val node = m.node?.takeIf { it.bounds.r > it.bounds.l }
                                    val onScreen = m.x in 1 until w && m.y in 1 until h
                                    if (onScreen) {
                                        if (driver.tapAt(m.x, m.y)) true
                                        else { usedNodeClick = true; node?.click() ?: false }
                                    } else { usedNodeClick = true; node?.click() ?: false }
                                }
                                step.type == StepType.LONG_PRESS -> {
                                    val (w, h) = driver.screenSize()
                                    val onScreen = m.x in 1 until w && m.y in 1 until h
                                    if (onScreen) driver.longPressAt(m.x, m.y) || (m.node?.longClick() ?: false)
                                    else (m.node?.longClick() ?: false) || driver.longPressAt(m.x, m.y)
                                }
                                step.type == StepType.HOLD -> driver.holdAt(m.x, m.y, step.holdMs.coerceIn(200, 10_000)) || (m.node?.longClick() ?: false)
                                else -> false
                            }
                            if (!ok) throw StepFailure("The system rejected the ${step.type.label.lowercase()} at (${m.x}, ${m.y})")
                            val checkLimit = minOf(step.timeoutMs, 1500)
                            val isWebUi = ScreenIndex.hasWebView || (pkgBefore ?: "").lowercase().let {
                                it.contains("chrome") || it.contains("browser") || it.contains("firefox") || it.contains("brave") || it.contains("edge") || it.contains("opera") || it.contains("webview")
                            }
                            val canEscalateTap = !isWebUi && !isDouble && step.type == StepType.TAP && !usedNodeClick && m.node != null && (m.how != "position" || m.node.clickable)
                            val canEscalateHold = !isWebUi && (step.type == StepType.LONG_PRESS || step.type == StepType.HOLD) && m.node != null && (m.how != "position" || m.node.longClickable)
                            var changed = waitFor(if (canEscalateTap || canEscalateHold) minOf(checkLimit, 850) else checkLimit) {
                                driver.root()?.signature() != before || driver.currentPackage() != pkgBefore || driver.keyboardTop() != kbBefore
                            }
                            if (changed == null && isWebUi) {
                                // On browsers/WebViews, wait longer for the real touch to render instead of firing a second ACTION_CLICK/LONG_CLICK on a parent link.
                                changed = waitFor(minOf(checkLimit, 900)) { driver.root()?.signature() != before || driver.currentPackage() != pkgBefore || driver.keyboardTop() != kbBefore }
                            }
                            // Escalation ladder: on native apps, if a coordinate tap/hold had no effect and the target node itself is clickable/long-clickable, try accessibility action once.
                            if (changed == null && canEscalateTap) {
                                if (m.node!!.click()) {
                                    changed = waitFor(minOf(checkLimit, 900)) { driver.root()?.signature() != before || driver.currentPackage() != pkgBefore || driver.keyboardTop() != kbBefore }
                                }
                            } else if (changed == null && canEscalateHold) {
                                if (m.node!!.longClick()) {
                                    changed = waitFor(minOf(checkLimit, 900)) { driver.root()?.signature() != before || driver.currentPackage() != pkgBefore || driver.keyboardTop() != kbBefore }
                                }
                            }
                            if (changed == null && failOnNoEffect) throw StepFailure("${step.type.label} on ${step.target?.describe()} had no visible effect", acted = true)
                            if (changed != null) settleWait()
                            val lbl = if (isDouble) "Double-tap" else step.type.label
                            "$lbl on ${Guards.labelOf(m.node)} via ${m.how}" + if (changed == null) " (screen did not visibly change - NOT confirmed: do not tell the user it worked; check the attached screen or try another element/tap_coordinates)" else ""
                        }
        StepType.IF, StepType.ELSE, StepType.END_IF, StepType.LOOP, StepType.END_LOOP, StepType.END, StepType.SET_VAR -> "Control step"
                StepType.SUBMIT -> {
            val before = driver.root()?.signature(); val pkgBefore = driver.currentPackage(); val kbBefore = driver.keyboardTop()
            if (!driver.submit()) throw StepFailure("Could not press Enter/Search (no focused field or search button found)")
            var changed = waitFor(minOf(step.timeoutMs, 1000)) { driver.root()?.signature() != before || driver.currentPackage() != pkgBefore || driver.keyboardTop() != kbBefore }
            if (changed == null && driver.submitFallback()) {
                changed = waitFor(minOf(step.timeoutMs, 1200)) { driver.root()?.signature() != before || driver.currentPackage() != pkgBefore || driver.keyboardTop() != kbBefore }
            }
            if (changed == null) throw StepFailure("Enter/Search had no visible effect", acted = true)
            settleWait(2200)
            "Pressed Enter/Search"
        }
        StepType.OPEN_URL -> {
            val url = step.value?.takeIf { it.isNotBlank() } ?: throw StepFailure("Open URL needs an address")
            val before = driver.root()?.signature(); val pkgBefore = driver.currentPackage(); val evBefore = driver.lastUiEventMs()
            val wanted = step.appPkg?.takeIf { it.isNotBlank() }
            if (!driver.openUrl(url, wanted)) throw StepFailure(if (wanted != null) "$wanted could not open $url directly. Open that app with launch_app and search inside it; do not use another app." else "No app could open $url")
            val changed = waitFor(minOf(step.timeoutMs, 3000)) {
                driver.currentPackage() != pkgBefore || driver.root()?.signature() != before || (evBefore > 0L && driver.lastUiEventMs() != evBefore)
            }
            if (wanted != null && waitFor(3000L) { driver.currentPackage() == wanted } == null)
                throw StepFailure("The link did not open in $wanted. Do not claim success.", acted = true)
            if (changed != null && step.mode != "nosettle") settleWait(2200)
            val curPkg = (driver.currentPackage() ?: "").lowercase()
            val inBrowser = curPkg.contains("chrome") || curPkg.contains("browser") || curPkg.contains("firefox") || curPkg.contains("brave") || curPkg.contains("edge") || curPkg.contains("opera")
            if (changed == null && !inBrowser && failOnNoEffect) throw StepFailure("Opening $url had no visible effect", acted = true)
            when {
                changed != null -> "Opened $url"
                inBrowser -> "Opened $url in browser (still loading; do NOT call open_url or web_search again — wait_until settled and inspect the attached screen)"
                else -> "Opened $url (screen did not visibly change - NOT confirmed: do not tell the user it opened; check the attached screen)"
            }
        }
        StepType.WEB_SEARCH -> {
            val q = step.value?.takeIf { it.isNotBlank() } ?: throw StepFailure("Web search needs a query")
            val before = driver.root()?.signature(); val pkgBefore = driver.currentPackage(); val evBefore = driver.lastUiEventMs()
            if (!driver.webSearch(q, step.appPkg)) throw StepFailure("No browser could run the search")
            val changed = waitFor(minOf(step.timeoutMs, 3000)) {
                driver.currentPackage() != pkgBefore || driver.root()?.signature() != before || (evBefore > 0L && driver.lastUiEventMs() != evBefore)
            }
            if (changed != null && step.mode != "nosettle") settleWait(2200)
            val curPkg = (driver.currentPackage() ?: "").lowercase()
            val inBrowser = curPkg.contains("chrome") || curPkg.contains("browser") || curPkg.contains("firefox") || curPkg.contains("brave") || curPkg.contains("edge") || curPkg.contains("opera")
            if (changed == null && !inBrowser && failOnNoEffect) throw StepFailure("Web search for \"$q\" had no visible effect", acted = true)
            when {
                changed != null -> "Searched the web for \"$q\""
                inBrowser -> "Searched the web for \"$q\" in browser (still loading; do NOT search again — wait_until settled and read ONLY visible results)"
                else -> "Searched the web for \"$q\" (screen did not visibly change - NOT confirmed: do not invent search results; check the attached screen)"
            }
        }
        StepType.SET_TEXT -> {
                            val value = step.value ?: ""
                            val append = step.mode.equals("append", true)
                            var used: UiNode? = null
                            var tappedFocus = false
                            var activatedWrapper = false
                            var ambiguousFields: String? = null
                            val hasExplicitTarget = step.target.isSet()
                            val hasSemanticTarget = step.target != null && (!step.target.viewId.isNullOrBlank() || !step.target.text.isNullOrBlank() || !step.target.contentDesc.isNullOrBlank())
                            val maxWait = maxOf(step.timeoutMs, 4000)
                            var polls = 0
                            // Re-find, focus, set (with clipboard-paste fallback for React/WebView forms) and verify non-hint readback on every poll.
                            val ok = waitFor(maxWait) {
                                val root = driver.root() ?: return@waitFor null
                                val size = driver.screenSize()
                                val allowPos = !hasSemanticTarget || (!strict && (polls * pollMs) >= minOf(maxWait / 2, 2000L))
                                polls++
                                val m = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root, it, size, allowPosition = allowPos) }
                                var n: UiNode? = m?.node?.takeIf { it.editable }
                                    ?: m?.node?.walk()?.firstOrNull { it.editable && !it.password && it.visible }
                                if (n == null && hasExplicitTarget && m != null && !activatedWrapper) {
                                    // Target may be a clickable search pill/wrapper that reveals an EditText once tapped.
                                    activatedWrapper = true
                                    val tapped = driver.tapAt(m.x, m.y) || (m.node?.click() ?: false)
                                    if (tapped) { driver.settle(250); return@waitFor null }
                                }
                                if (n == null && (!hasExplicitTarget || activatedWrapper || !strict)) {
                                    n = if (strict) when (val c = Guards.FieldPicker.pick(root)) {
                                        is Guards.FieldPicker.Choice.One -> c.node
                                        is Guards.FieldPicker.Choice.Many -> { ambiguousFields = c.message; null }
                                        Guards.FieldPicker.Choice.None -> null
                                    } else root.walk().firstOrNull { it.editable && it.focused && !it.password }
                                        ?: root.walk().firstOrNull { it.editable && !it.password && it.visible }
                                }
                                val targetNode = n ?: return@waitFor null
                                if (targetNode.password) throw StepFailure("Refusing to set text in a password field")
                                if (!targetNode.focused && !tappedFocus && targetNode.bounds.area > 0) {
                                    tappedFocus = true
                                    val c = targetNode.bounds.clip(size.first, size.second)
                                    runCatching { driver.tapAt(c.cx, c.cy) }
                                    driver.settle(150)
                                }
                                val existing = if (append && !targetNode.showingHint) (targetNode.text ?: "") else ""
                                val full = existing + value
                                val wantNorm = Guards.norm(full)
                                val valNorm = Guards.norm(value)
                                suspend fun verified(): Boolean {
                                    val fresh = driver.root() ?: return false
                                    val fields = fresh.walk().filter { it.editable && !it.password && it.visible }.toList()
                                    if (full.isEmpty()) {
                                        val hit = fields.firstOrNull { it.focused }
                                            ?: fields.firstOrNull { it.viewId != null && it.viewId == targetNode.viewId }
                                            ?: fields.firstOrNull()
                                        return hit != null && (hit.showingHint || hit.text.isNullOrEmpty())
                                    }
                                    return fields.any { f ->
                                        if (f.showingHint) return@any false
                                        val cur = Guards.norm(f.text)
                                        if (cur.isEmpty()) return@any false
                                        cur == wantNorm || (append && cur.contains(valNorm)) || (valNorm.length >= 2 && cur.contains(valNorm) && cur.length <= wantNorm.length + 4)
                                    }
                                }
                                val setOk = targetNode.setText(full)
                                if (setOk) {
                                    driver.settle(250)
                                    if (verified()) { used = targetNode; return@waitFor true }
                                }
                                // Fallback for JS/React/WebView inputs that ignore ACTION_SET_TEXT or silently discard it.
                                if (targetNode.pasteText(full)) {
                                    driver.settle(250)
                                    if (verified()) { used = targetNode; return@waitFor true }
                                }
                                null
                            } ?: throw StepFailure(ambiguousFields ?: if (hasExplicitTarget && !activatedWrapper) "Could not find editable field ${step.target?.describe()}" else "Text was not accepted by the field")
                            used?.let { onResolved?.invoke(step, Match(it, it.bounds.cx, it.bounds.cy, "text field")) }
                            "Text set (${value.length} chars) in field ${Guards.fieldLabel(used)}, read back from the field"
                        }
        StepType.ENTER_PIN -> enterPinStep(step)
        StepType.SCROLL -> scrollStep(step)
        StepType.PINCH -> pinchStep(step)
        StepType.SELECT_TEXT -> selectTextStep(step)
        StepType.GLOBAL -> {
            val a = step.value?.trim().orEmpty()
            if (!driver.global(a)) throw StepFailure("System action \"$a\" was rejected (unknown or not supported on this Android version)")
            driver.settle(600); "System action: $a"
        }
        StepType.SYSTEM -> {
            val raw = step.value?.trim().orEmpty()
            val k = raw.substringBefore('=').trim(); val v = if (raw.contains('=')) raw.substringAfter('=') else ""
            if (k.isEmpty()) throw StepFailure("SYSTEM needs key=value")
            driver.system(k, v)
        }
        StepType.SWIPE -> {
            val before = driver.root()?.signature()
            if (!driver.swipe(step.value ?: "up")) throw StepFailure("Swipe gesture was rejected")
            val changed = waitFor(1500) { driver.root()?.signature() != before }
            if (changed == null && failOnNoEffect) throw StepFailure("Swipe had no visible effect", acted = true)
            "Swiped ${step.value}" + if (changed == null) " (screen did not visibly change - NOT confirmed: do not tell the user it worked)" else ""
        }
        StepType.BACK -> {
            val before = driver.root()?.signature(); val pkg = driver.currentPackage()
            if (!driver.back()) throw StepFailure("Back was rejected")
            val changed = waitFor(1500) { driver.root()?.signature() != before || driver.currentPackage() != pkg }
            if (changed == null && failOnNoEffect) throw StepFailure("Back had no visible effect", acted = true)
            "Back" + if (changed == null) " (screen did not visibly change - NOT confirmed: do not tell the user it worked)" else ""
        }
        StepType.WAIT -> {
                    val ms = step.value?.toLongOrNull() ?: throw StepFailure("Wait needs a number of milliseconds")
                    driver.pause(ms.coerceIn(0, 60_000)); "Waited $ms ms"
                }
                StepType.WAIT_UNTIL -> {
                    val cond = step.value?.trim().orEmpty()
                    if (cond.isEmpty()) throw StepFailure("WAIT_UNTIL needs a condition or text")
                    if (cond.equals("settled", true)) {
                        settleWait(step.timeoutMs.coerceIn(500, 30_000))
                        "UI settled"
                    } else {
                        val found = waitFor(step.timeoutMs.coerceIn(500, 30_000)) {
                            val root = driver.root() ?: return@waitFor null
                            val matched = root.walk().any { n ->
                                (n.text?.contains(cond, true) == true) || (n.contentDesc?.contains(cond, true) == true)
                            }
                            if (matched) true else null
                        }
                        if (found == null) throw StepFailure("Timed out waiting for \"$cond\" within ${step.timeoutMs} ms")
                        vars["last_matched"] = cond
                        "Found \"$cond\""
                    }
                }
                StepType.IF_PRESENT -> {
                    val query = step.value?.trim().orEmpty()
                    val root = driver.root()
                    val present = query.isNotEmpty() && root != null && root.walk().any { n ->
                        (n.text?.contains(query, true) == true) || (n.contentDesc?.contains(query, true) == true)
                    }
                    if (!present && step.elseAction.equals("skip_next", true)) {
                        onSetSkipNext(true)
                    }
                    "Condition \"$query\" -> $present"
                }
                StepType.ON_ERROR -> {
                    val mode = step.value?.trim()?.lowercase() ?: "abort"
                    if (mode !in setOf("abort", "continue", "skip_next")) throw StepFailure("ON_ERROR mode must be abort, continue, or skip_next")
                    onSetErrorPolicy(mode)
                    "Error policy: $mode"
                }
                StepType.AI_STEP -> {
                    val goal = step.value?.trim()?.takeIf { it.isNotEmpty() } ?: throw StepFailure("AI_STEP needs a goal")
                    val runner = aiStepRunner ?: throw StepFailure("AI_STEP unavailable in this context")
                    val snap = driver.snapshot()
                    val ok = runner(goal, snap)
                    if (!ok) throw StepFailure("AI_STEP failed for goal: $goal")
                    settleWait()
                    "AI_STEP completed: $goal"
                }
            }

    /**
     * Enters the locally saved encrypted PIN/password without AI: works on both standard Android password fields
     * and custom UPI / banking numeric keypads (0-9 + confirm/tick), never logging or returning the secret.
     */
    private suspend fun enterPinStep(step: Step): String {
        val secret = secretProvider?.invoke()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw StepFailure("No PIN or password is saved yet. Save one in Settings > Safety or tell Vani your PIN once.")
        val allDigits = secret.all { it.isDigit() }
        val mode = step.mode?.trim()?.lowercase().orEmpty()
        val wantNoSubmit = mode == "nosubmit"
        val wantSubmit = mode == "submit" || mode == "true"

        fun findKeypadDigit(root: UiNode, digit: Char, size: Pair<Int, Int>): UiNode? {
            val (w, h) = size
            val d = digit.toString()
            val cands = root.walk().filter { n ->
                n.visible && n.enabled && !n.editable && n.bounds.area > 0 &&
                    n.bounds.r > 0 && n.bounds.l < w && n.bounds.b > 0 && n.bounds.t < h &&
                    (n.text?.trim() == d || n.contentDesc?.trim() == d)
            }.toList()
            return cands.minWithOrNull(compareBy(
                { if (it.bounds.cy >= (h * 0.35).toInt()) 0 else 1 },
                { if (it.clickable) 0 else 1 },
                { it.bounds.area },
            ))
        }

        fun hasKeypad(root: UiNode, size: Pair<Int, Int>): Boolean {
            if (!allDigits) return false
            var count = 0
            for (ch in '0'..'9') if (findKeypadDigit(root, ch, size) != null) count++
            return count >= 5
        }

        fun findConfirmKey(root: UiNode, size: Pair<Int, Int>): UiNode? {
            val (w, h) = size
            val exactLabels = setOf("✓", "✔", "☑", "submit", "confirm", "done", "ok", "verify", "enter", "proceed", "next", "go")
            val idHints = listOf("submit", "confirm", "tick", "done", "check", "verify", "ok", "enter")
            val live = root.walk().filter { n ->
                n.visible && n.enabled && !n.editable && n.bounds.area > 0 &&
                    n.bounds.r > 0 && n.bounds.l < w && n.bounds.b > 0 && n.bounds.t < h
            }.toList()
            val byLabel = live.filter { n ->
                val t = Guards.norm(n.text); val d = Guards.norm(n.contentDesc)
                t in exactLabels || d in exactLabels ||
                    d.contains("submit") || d.contains("confirm") || d.contains("done") || d.contains("tick") || d.contains("check")
            }
            if (byLabel.isNotEmpty()) return byLabel.minWithOrNull(compareBy({ if (it.bounds.cy >= (h * 0.45).toInt()) 0 else 1 }, { if (it.clickable) 0 else 1 }, { it.bounds.area }))
            val byId = live.filter { n ->
                val id = n.viewId?.substringAfter(":id/")?.lowercase().orEmpty()
                id.isNotEmpty() && idHints.any { h0 -> id == h0 || id.contains(h0) } && !id.contains("delete") && !id.contains("clear") && !id.contains("back")
            }
            return byId.minWithOrNull(compareBy({ if (it.bounds.cy >= (h * 0.45).toInt()) 0 else 1 }, { if (it.clickable) 0 else 1 }, { it.bounds.area }))
        }

        val ready = waitFor(maxOf(step.timeoutMs, 4500)) {
            val root = driver.root() ?: return@waitFor null
            val size = driver.screenSize()
            if (hasKeypad(root, size)) return@waitFor "keypad"
            val m = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root, it, size) }
            val field = m?.node?.takeIf { it.editable }
                ?: root.walk().firstOrNull { it.editable && it.password && it.focused && it.visible }
                ?: root.walk().firstOrNull { it.editable && it.password && it.visible }
                ?: root.walk().firstOrNull { it.editable && it.focused && it.visible }
                ?: root.walk().filter { it.editable && it.visible && it.bounds.area > 0 }.toList().singleOrNull()
            if (field != null) "field" else null
        } ?: throw StepFailure("No PIN keypad or password field found on screen")

        if (ready == "keypad") {
            val size = driver.screenSize()
            for (ch in secret) {
                val root = driver.root()
                val key = root?.let { findKeypadDigit(it, ch, size) }
                val tapped = if (key != null) {
                    val c = key.bounds.clip(size.first, size.second)
                    driver.tapAt(c.cx, c.cy) || key.click()
                } else {
                    driver.ocrFind(ch.toString())?.let { (x, y) -> driver.tapAt(x, y) } ?: false
                }
                if (!tapped) throw StepFailure("Could not tap PIN keypad digit")
                driver.pause(110)
            }
            if (!wantNoSubmit) {
                driver.pause(180)
                val r = driver.root()
                val okBtn = r?.let { findConfirmKey(it, size) }
                if (okBtn != null) {
                    val c = okBtn.bounds.clip(size.first, size.second)
                    if (!(driver.tapAt(c.cx, c.cy) || okBtn.click())) driver.submit()
                } else {
                    driver.submit()
                }
                settleWait()
            }
            return "Entered saved PIN via keypad"
        }

        // Standard password / PIN EditText field
        val root = driver.root() ?: throw StepFailure("The screen could not be read")
        val size = driver.screenSize()
        val m = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root, it, size) }
        val field = m?.node?.takeIf { it.editable }
            ?: root.walk().firstOrNull { it.editable && it.password && it.focused && it.visible }
            ?: root.walk().firstOrNull { it.editable && it.password && it.visible }
            ?: root.walk().firstOrNull { it.editable && it.focused && it.visible }
            ?: root.walk().firstOrNull { it.editable && it.visible && it.bounds.area > 0 }
            ?: throw StepFailure("No password or PIN field is visible")
        if (!field.focused && field.bounds.area > 0) {
            val c = field.bounds.clip(size.first, size.second)
            runCatching { driver.tapAt(c.cx, c.cy) }
            driver.settle(150)
        }
        val before = driver.root()?.signature()
        var accepted = field.setText(secret)
        if (accepted) driver.settle(200)
        val afterSet = driver.root()
        val changed = afterSet?.signature() != before || afterSet?.walk()?.any { it.editable && !it.showingHint && (it.text?.length ?: 0) >= secret.length } == true
        if (!accepted || !changed) {
            accepted = field.pasteText(secret)
            if (accepted) driver.settle(200)
        }
        if (!accepted) throw StepFailure("The PIN/password field refused the saved PIN")
        if (wantSubmit || (!wantNoSubmit && field.password)) {
            driver.pause(120)
            val r2 = driver.root()
            val okBtn = r2?.let { findConfirmKey(it, size) }
            if (okBtn != null) {
                val c = okBtn.bounds.clip(size.first, size.second)
                if (!(driver.tapAt(c.cx, c.cy) || okBtn.click())) driver.submit()
            } else {
                driver.submit()
            }
            settleWait()
        }
        return "Entered saved PIN"
    }

    /**
     * One real finger tap at the element's centre, like the user would do. Only when the point is off screen (or the gesture is
     * refused) the node's own click action is used: ACTION_CLICK often "succeeds" on a wrong or hidden ancestor and does nothing.
     */
    private suspend fun tapNow(m: Match): Boolean {
        val (w, h) = driver.screenSize()
        val node = m.node?.takeIf { it.bounds.r > it.bounds.l }
        val onScreen = m.x in 1 until w && m.y in 1 until h
        return if (onScreen) driver.tapAt(m.x, m.y) || (node?.click() ?: false) else (node?.click() ?: false)
    }

    /** Picks the best visible scrollable container for [dir] (or containing [target] if specified). */
        private suspend fun mainScrollable(root: UiNode, dir: String = "down", target: com.vani.app.data.Target? = null): UiNode? {
            val (w, h) = driver.screenSize()
            val scrollables = root.walk().filter { it.scrollable && it.visible && it.bounds.clip(w, h).area > 0 }.toList()
            if (target.isSet()) {
                val m = NodeFinder.find(root, target!!, w to h)
                if (m != null) {
                    val containing = scrollables.filter { it.bounds.l <= m.x && m.x <= it.bounds.r && it.bounds.t <= m.y && m.y <= it.bounds.b }
                        .minByOrNull { it.bounds.area }
                    if (containing != null) return containing
                }
            }
            val canDir = scrollables.filter {
                when (dir) {
                    "down" -> it.canScrollDown; "up" -> it.canScrollUp
                    "right" -> it.canScrollRight; "left" -> it.canScrollLeft
                    else -> true
                }
            }
            val pool = canDir.ifEmpty {
                if (dir == "left" || dir == "right") {
                    scrollables.filter { (it.bounds.r - it.bounds.l) >= (it.bounds.b - it.bounds.t) }.ifEmpty { scrollables }
                } else scrollables
            }
            return pool.maxByOrNull { it.bounds.clip(w, h).area }
        }

        /**
         * One scroll. Tries directional accessibility scroll first when applicable, then automatically falls back to a
         * safe-margin finger swipe (fixing WebViews, Chrome, Compose, Flutter, maps and custom lists where ACTION_SCROLL fails).
         */
        private suspend fun scrollOnce(dir: String, amount: Float?, fast: Boolean, container: com.vani.app.data.Target? = null): Boolean {
            val root = driver.root()
            val (w, h) = driver.screenSize()
            val pkg = (driver.currentPackage() ?: "").lowercase()
            val isWebUi = ScreenIndex.hasWebView || pkg.contains("chrome") || pkg.contains("browser") || pkg.contains("firefox") || pkg.contains("brave") || pkg.contains("edge") || pkg.contains("opera") || pkg.contains("webview")
            val sc = root?.let { mainScrollable(it, dir, container) }
            val before = root?.signature()
            val fwd = dir == "down" || dir == "right"
            if (sc != null && amount == null && !fast && !isWebUi) {
                if (sc.scrollDir(dir)) {
                    if (waitFor(600) { driver.root()?.signature() != before } != null) return true
                }
            }
            val ignoreThinWebStrip = isWebUi && container == null && (dir == "up" || dir == "down") && sc != null && (sc.bounds.b - sc.bounds.t) < h * 0.35f
            val targetBounds = if (sc != null && !ignoreThinWebStrip) sc.bounds.clip(w, h)
            else if (container.isSet() && root != null) NodeFinder.find(root, container!!, w to h)?.node?.bounds?.clip(w, h)
            else null
            val b = targetBounds?.takeIf { (it.r - it.l) > w * 0.15f && (it.b - it.t) > h * 0.12f }
                ?: Bounds((w * 0.10).toInt(), (h * 0.18).toInt(), (w * 0.90).toInt(), (h * 0.84).toInt())
            val frac = (amount ?: if (fast) 0.82f else 0.58f).coerceIn(0.12f, 0.92f)
            val dur = if (fast) 130L else 380L
            val kbTop = driver.keyboardTop()
            fun cl(v: Int, lo: Int, hi: Int) = v.coerceIn(lo, hi.coerceAtLeast(lo))
            val ok = if (dir == "up" || dir == "down") {
                val topSafe = maxOf(b.t + ((b.b - b.t) * 0.14).toInt(), (h * 0.18).toInt())
                val rawBot = minOf(b.b - ((b.b - b.t) * 0.10).toInt(), (h * 0.86).toInt())
                val botSafe = if (kbTop < h) minOf(rawBot, (kbTop - (h * 0.04).toInt()).coerceAtLeast(topSafe + 40)) else rawBot
                val span = ((botSafe - topSafe) * frac).toInt().coerceAtLeast((h * 0.12).toInt())
                val cy = (topSafe + botSafe) / 2
                val yLo = cl(cy - span / 2, topSafe, botSafe)
                val yHi = cl(cy + span / 2, topSafe, botSafe)
                // Keep downward finger drag (scroll up) below the top 28% of screen so pull-to-refresh isn't triggered accidentally.
                val y1 = if (fwd) yHi else maxOf(yLo, (h * 0.28).toInt().coerceAtMost(botSafe))
                val y2 = if (fwd) yLo else yHi
                driver.swipeBy(b.cx, y1, b.cx, y2, dur) || driver.swipe(if (fwd) "up" else "down", gentle = true)
            } else {
                // Stay away from Android's left/right system edge-back gesture zones (14%..86%) and above any open keyboard.
                val leftSafe = maxOf(b.l + ((b.r - b.l) * 0.08).toInt(), (w * 0.14).toInt())
                val rightSafe = minOf(b.r - ((b.r - b.l) * 0.08).toInt(), (w * 0.86).toInt())
                val span = ((rightSafe - leftSafe) * frac).toInt().coerceAtLeast((w * 0.20).toInt())
                val cx = (leftSafe + rightSafe) / 2
                val xLo = cl(cx - span / 2, leftSafe, rightSafe)
                val xHi = cl(cx + span / 2, leftSafe, rightSafe)
                val x1 = if (fwd) xHi else xLo; val x2 = if (fwd) xLo else xHi
                val safeY = if (kbTop < h) b.cy.coerceAtMost((kbTop - (h * 0.06).toInt()).coerceAtLeast((h * 0.15).toInt())) else b.cy
                driver.swipeBy(x1, safeY, x2, safeY, dur) || driver.swipe(if (fwd) "left" else "right", gentle = true)
            }
            if (!ok) throw StepFailure("Nothing could be scrolled $dir")
            if (root == null) { driver.settle(350); return true }
            return waitFor(if (fast) 700 else 1100) { driver.root()?.signature() != before } != null
        }

        private fun visibleText(root: UiNode?, q: String) = root?.walk()?.any { n -> n.visible && ((n.text?.contains(q, true) == true) || (n.contentDesc?.contains(q, true) == true)) } == true

        private suspend fun scrollStep(step: Step): String {
            val dir = (step.value ?: "down").lowercase()
            val container = if (step.mode.equals("until", true)) null else step.target
            when (step.mode?.lowercase()) {
                "top", "bottom" -> {
                    val d = if (step.mode.equals("top", true)) "up" else "down"; var stuck = 0; var n = 0
                    while (n < 40 && stuck < 2) { n++; if (scrollOnce(d, step.amount, true, container)) stuck = 0 else stuck++ }
                    return "Reached the ${if (d == "up") "top" else "bottom"} after $n scrolls"
                }
                "until" -> {
                    val q = step.target?.text?.takeIf { it.isNotBlank() } ?: step.target?.contentDesc?.takeIf { it.isNotBlank() } ?: throw StepFailure("Scroll until needs the text to look for")
                    var stuck = 0
                    for (n in 0..25) {
                        val curRoot = driver.root()
                        val sparse = curRoot == null || ScreenIndex.last.size < 6
                        if (visibleText(curRoot, q) || (sparse && driver.ocrFind(q) != null)) return "Found \"$q\"" + if (n > 0) " after $n scrolls" else ""
                        if (scrollOnce(dir, step.amount, false, null)) stuck = 0 else if (++stuck >= 2) break
                    }
                    throw StepFailure("Did not find \"$q\" while scrolling $dir (reached the end)")
                }
                else -> {
                    val moved = scrollOnce(dir, step.amount, step.mode.equals("fast", true), container)
                    val fwd = dir == "down" || dir == "right"
                    return if (moved) "Scrolled $dir" else "Already at the ${if (fwd) "end" else "start"}; nothing more to scroll $dir"
                }
            }
        }

    private suspend fun pinchStep(step: Step): String {
        val root = driver.root() ?: throw StepFailure("No window content available")
        val (w, h) = driver.screenSize()
        val m = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root, it, w to h) }
        val centre = m?.let { it.x to it.y } ?: mainScrollable(root)?.let { it.bounds.cx to it.bounds.cy } ?: (w / 2 to h / 2)
        val zoomIn = !(step.value ?: "in").trim().equals("out", true)
        val span = (minOf(w, h) * (step.amount ?: 0.45f).coerceIn(0.15f, 0.9f)).toInt()
        val before = root.signature()
        if (!driver.pinch(zoomIn, centre.first, centre.second, span, 450)) throw StepFailure("The pinch gesture was rejected (needs Android 7+ and the accessibility service)")
        waitFor(1000) { driver.root()?.signature() != before }
        return if (zoomIn) "Zoomed in" else "Zoomed out"
    }

    private suspend fun tapLabel(vararg labels: String): Boolean {
        repeat(6) {
            val root = driver.root()
            val hit = root?.walk()?.firstOrNull { n -> labels.any { l -> n.text.equals(l, true) || n.contentDesc.equals(l, true) } }
            if (hit != null && (hit.click() || driver.tapAt(hit.bounds.cx, hit.bounds.cy))) return true
            driver.pause(150)
        }
        return false
    }

    /** value: all | range:<text> | start | end | copy | cut | paste | clear. Works on inputs; on plain text it long-presses to open the selection toolbar. */
    private suspend fun selectTextStep(step: Step): String {
        val op = (step.value ?: "all").trim()
        val root = driver.root() ?: throw StepFailure("No window content available")
        val size = driver.screenSize()
        val named = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root, it, size) }
        val field = named?.node?.takeIf { it.editable } ?: root.walk().firstOrNull { it.editable && it.focused } ?: root.walk().firstOrNull { it.editable && !it.password && it.visible }
        val lower = op.lowercase()
        fun len(n: UiNode) = if (n.showingHint) 0 else (n.text?.length ?: 0)
        return when {
            lower == "copy" -> if ((field?.copy() == true) || tapLabel("Copy")) "Copied" else throw StepFailure("Nothing selected to copy")
            lower == "cut" -> if ((field?.cut() == true) || tapLabel("Cut")) "Cut" else throw StepFailure("Nothing selected to cut")
            lower == "paste" -> if ((field?.paste() == true) || tapLabel("Paste")) "Pasted" else throw StepFailure("Could not paste (no focused input)")
            lower == "clear" -> { val f = field ?: throw StepFailure("No input field to clear"); if (!f.setText("")) throw StepFailure("The field refused to be cleared"); "Cleared the field" }
            lower == "start" || lower == "end" -> { val f = field ?: throw StepFailure("No input field"); val p = if (lower == "start") 0 else len(f); if (!f.selectRange(p, p)) throw StepFailure("Cursor move was refused"); "Cursor at the $lower" }
            lower == "all" -> {
                if (field != null && field.selectRange(0, len(field))) "Selected all text in the field"
                else {
                    val t = named?.let { it.x to it.y } ?: field?.let { it.bounds.cx to it.bounds.cy } ?: throw StepFailure("Select all needs a target (text or field)")
                    driver.longPressAt(t.first, t.second); driver.settle(400)
                    if (tapLabel("Select all", "Select All")) "Selected all (via long-press toolbar)" else "Long-pressed; the selection toolbar did not offer Select all"
                }
            }
            lower.startsWith("range:") -> {
                val q = op.substring(6)
                val src = field ?: named?.node ?: throw StepFailure("Select range needs a field or a target text")
                val txt = src.text ?: ""; val at = txt.indexOf(q, ignoreCase = true)
                if (at < 0) throw StepFailure("\"$q\" is not in that text")
                if (src.editable && src.selectRange(at, at + q.length)) "Selected \"$q\""
                else {
                    val b = src.bounds; val frac = (at + q.length / 2f) / txt.length.coerceAtLeast(1)
                    driver.longPressAt((b.l + (b.r - b.l) * frac).toInt().coerceIn(b.l + 2, b.r - 2), b.cy)
                    "Long-pressed near \"$q\" to select that word; adjust the handles if the whole phrase is needed"
                }
            }
            else -> throw StepFailure("select_text op must be all, range:<text>, start, end, copy, cut, paste or clear")
        }
    }

    private suspend fun locate(step: Step): Match {
        val t = step.target ?: throw StepFailure("This step has no target")
        val hasSemantic = !t.viewId.isNullOrBlank() || !t.text.isNullOrBlank() || !t.contentDesc.isNullOrBlank()
        if (hasSemantic) {
            waitFor(step.timeoutMs) {
                val root = driver.root() ?: return@waitFor null
                NodeFinder.find(root, t, driver.screenSize(), allowPosition = false)
            }?.let { m ->
                if (strict && m.how != "position") {
                    val root = driver.root()
                    if (root != null) Guards.AmbiguityGuard.partialCandidates(root, t, driver.screenSize())
                        ?.let { throw StepFailure(Guards.AmbiguityGuard.message(t.text?.takeIf { q -> q.isNotBlank() } ?: t.contentDesc.orEmpty(), it)) }
                }
                return m
            }
            // Last resort: the text may be drawn without an accessibility node (canvas, game, web view). Read it off a screenshot.
            val label = t.text?.takeIf { it.isNotBlank() } ?: t.contentDesc?.takeIf { it.isNotBlank() }
            if (label != null) driver.ocrFind(label)?.let { (x, y) -> return Match(null, x, y, "on-screen text (OCR)") }
            // Replay fallback: if a learned target's dynamic label changed (e.g. feed/video title) but coordinates were saved, use them once the screen is settled.
            if (!strict && t.relX != null && t.relY != null) {
                settleWait(1500)
                val root = driver.root()
                if (root != null) NodeFinder.find(root, t, driver.screenSize(), allowPosition = true)?.let { return it }
            }
            throw StepFailure("Could not find ${t.describe()} within ${step.timeoutMs} ms")
        }
        // Position-only target: wait for in-flight loading/transitions to settle before tapping coordinates.
        if (!strict) settleWait(2000)
        waitFor(step.timeoutMs) {
            val root = driver.root() ?: return@waitFor null
            NodeFinder.find(root, t, driver.screenSize(), allowPosition = true)
        }?.let { return it }
        throw StepFailure("Could not find ${t.describe()} within ${step.timeoutMs} ms")
    }

    /** Polls [check] until it returns a non-null/true value or the timeout passes. */
    private suspend fun <T : Any> waitFor(timeoutMs: Long, check: suspend () -> T?): T? {
        var waited = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val r = check()
            if (r != null && r != false) return r
            if (waited >= timeoutMs) return null
            driver.pause(pollMs); waited += pollMs
        }
    }
}
