package com.vani.app.recorder

import com.vani.app.data.Step
import com.vani.app.data.StepType
import com.vani.app.data.Target
import com.vani.app.executor.Occurrence

/** The recorder's clean-up, kept free of Android so it can be tested. */
object RecorderLogic {
    /**
     * Raw recorded steps -> steps worth saving.
     *  - A tap is remembered by the text or description of the thing tapped (for a row or card, the text inside it).
     *    Text that changes (digits, very long) is dropped. Several identical labels keep their place number.
     *  - A tap with no usable label keeps its view id, or else its position.
     *  - Typed text becomes {input_n} so the action works for other inputs.
     */
    fun clean(raw: List<Step>): List<Step> {
        val out = mutableListOf<Step>()
        var textVarIndex = 1
        for (s in raw) {
            when (s.type) {
                StepType.TAP, StepType.LONG_PRESS -> {
                    val t = s.target
                    val cleanTarget = t?.let {
                        fun stable(x: String?) = x?.trim()?.takeIf { v -> Occurrence.isStable(v) }
                        val txt = stable(it.text); val dsc = stable(it.contentDesc)
                        val named = txt != null || dsc != null
                        Target(
                            viewId = if (named) null else it.viewId, text = txt, contentDesc = dsc,
                            relX = if (named || it.viewId != null) null else it.relX, relY = if (named || it.viewId != null) null else it.relY,
                            // a place number only means something next to the label it was counted for
                            nth = if (named) it.nth else null,
                        )
                    }
                    out += s.copy(target = cleanTarget)
                }
                StepType.SET_TEXT -> {
                    val literal = s.value?.trim().orEmpty()
                    if (literal.isNotEmpty() && !literal.startsWith("{")) { out += s.copy(value = "{input_$textVarIndex}"); textVarIndex++ } else out += s
                }
                else -> out += s
            }
        }
        while (out.lastOrNull()?.type == StepType.WAIT_UNTIL) out.removeAt(out.lastIndex)
        return out.filterIndexed { i, s -> !(s.type == StepType.WAIT_UNTIL && i > 0 && out[i - 1].type == StepType.WAIT_UNTIL) }
    }
}
