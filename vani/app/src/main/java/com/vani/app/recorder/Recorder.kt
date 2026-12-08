package com.vani.app.recorder

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.vani.app.data.*
import com.vani.app.data.Target
import com.vani.app.executor.Occurrence
import com.vani.app.executor.RealNode
import com.vani.app.executor.VaniAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Turns accessibility events into steps. Password fields are never recorded (neither value nor event).
 * The recorder ignores events from Vani itself and from the system UI.
 */
class Recorder(private val ownPackage: String) {
    private val _steps = MutableStateFlow<List<Step>>(emptyList())
    val steps: StateFlow<List<Step>> = _steps
    val active = MutableStateFlow(false)
    /** Set to the target package when recording ends, so the UI opens the review sheet. */
    val review = MutableStateFlow<String?>(null)
    var targetPackage: String? = null
    private var lastEventAt = 0L
    private var lastPkg: String? = null
    private var pendingText: Pair<Target, String>? = null
    private var lastScroll = 0L
    private var lastTap: Pair<String, Long>? = null

    fun start(pkg: String?) { targetPackage = pkg; _steps.value = emptyList(); lastEventAt = System.currentTimeMillis(); lastPkg = null; pendingText = null; active.value = true
            VaniAccessibilityService.instance?.recorder = ::onEvent }
        fun stop(): List<Step> { flushText(); active.value = false; VaniAccessibilityService.instance?.recorder = null; return cleanRecordedSteps(_steps.value) }

        private fun add(s: Step) {
            val now = System.currentTimeMillis()
            val gap = now - lastEventAt
            if (gap > 1200 && _steps.value.isNotEmpty()) _steps.value = _steps.value + Step(StepType.WAIT_UNTIL, value = "settled", timeoutMs = gap.coerceIn(1500, 8000))
            _steps.value = _steps.value + s; lastEventAt = now
        }

        /** Cleans raw recorded steps (see [RecorderLogic.clean]). */
        fun cleanRecordedSteps(raw: List<Step>): List<Step> = RecorderLogic.clean(raw)
    private fun flushText() { pendingText?.let { (t, v) -> add(Step(StepType.SET_TEXT, t, v)) }; pendingText = null }

    private fun targetOf(n: AccessibilityNodeInfo?, screenW: Int, screenH: Int): Target {
        if (n == null) return Target()
        val r = android.graphics.Rect(); n.getBoundsInScreen(r)
        return Target(viewId = n.viewIdResourceName, text = n.text?.toString()?.take(60), contentDesc = n.contentDescription?.toString()?.take(60),
            relX = if (screenW > 0) r.exactCenterX() / screenW else null, relY = if (screenH > 0) r.exactCenterY() / screenH else null)
    }

    /**
     * Target for a tap or long-press: the text of the thing tapped (for a row or card, the text inside it), and
     * which of several identical labels on the screen it was, so replay does not take the wrong one.
     * The place number is counted on the screen as it is when the event arrives; if that screen is already gone,
     * the number is left out and the position stays as the fallback.
     */
    private fun tapTargetOf(svc: VaniAccessibilityService, src: AccessibilityNodeInfo, screenW: Int, screenH: Int): Target {
        val base = targetOf(src, screenW, screenH)
        val node = RealNode(src)
        val label = runCatching { Occurrence.labelFor(node) }.getOrNull() ?: return base
        val named = base.copy(
            text = base.text?.takeIf { it.isNotBlank() } ?: if (base.contentDesc.isNullOrBlank()) label else null,
        )
        val place = runCatching {
            svc.rootInActiveWindow?.let { Occurrence.placeOf(RealNode(it), node, label, screenW to screenH) }
        }.getOrNull()
        return named.copy(nth = place?.nth)
    }

    fun onEvent(e: AccessibilityEvent) {
        if (!active.value) return
        val pkg = e.packageName?.toString() ?: return
        if (pkg == ownPackage || pkg == "com.android.systemui" || (targetPackage != null && pkg != targetPackage)) return
        val svc = VaniAccessibilityService.instance ?: return
        val dm = svc.resources.displayMetrics
        val src = e.source
        if (src?.isPassword == true || e.isPassword) {
            // Never record actual secret characters; record a single AI-free ENTER_PIN step instead.
            if (e.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED && _steps.value.lastOrNull()?.type != StepType.ENTER_PIN) {
                flushText(); add(Step(StepType.ENTER_PIN))
            }
            return
        }
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> if (pkg != lastPkg) { flushText(); lastPkg = pkg; if (_steps.value.isEmpty() || _steps.value.last().type != StepType.LAUNCH || _steps.value.last().value != pkg) add(Step(StepType.LAUNCH, value = pkg)) }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (src == null) return
                val tt = tapTargetOf(svc, src, dm.widthPixels, dm.heightPixels)
                val key = "${tt.viewId}|${tt.text}|${tt.contentDesc}|${tt.nth}|${tt.relX?.times(50)?.toInt()}|${tt.relY?.times(50)?.toInt()}"
                val nowTap = System.currentTimeMillis()
                val prevTap = lastTap
                if (prevTap != null && prevTap.first == key && nowTap - prevTap.second < 350) return
                lastTap = key to nowTap
                flushText(); add(Step(StepType.TAP, tt))
            }
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> { if (src == null) return; flushText(); add(Step(StepType.LONG_PRESS, tapTargetOf(svc, src, dm.widthPixels, dm.heightPixels))) }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val t = targetOf(src, dm.widthPixels, dm.heightPixels).copy(text = null, contentDesc = src?.hintText?.toString())
                val prevPending = pendingText
                if (prevPending != null && prevPending.first.viewId != t.viewId) flushText()   // a different field started: keep the first one's text
                pendingText = t to (e.text?.joinToString("") ?: "")   // keep only the latest value
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                val now = System.currentTimeMillis(); if (now - lastScroll < 800) return; lastScroll = now; flushText()
                if (e.scrollDeltaY == 0) return   // ignore horizontal and zero-movement scroll events (they are noise)
                val dir = if (e.scrollDeltaY < 0) "up" else "down"
                add(Step(StepType.SCROLL, value = dir))
            }
        }
    }
    // Swipes and the Back key are not delivered as accessibility events to services; they can be added manually in the review screen.
    fun replace(steps: List<Step>) { _steps.value = steps }
}
