package com.vani.app.executor

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.vani.app.VaniApp

/**
 * Floating status pill (with Stop) and recorder bubble. Uses TYPE_ACCESSIBILITY_OVERLAY while the accessibility
 * service is connected (no overlay permission needed); otherwise TYPE_APPLICATION_OVERLAY if "Display over other apps" is granted.
 */
/** Look of the Live-mode overlay; set in Settings > Overlay. */
data class OverlayStyle(val opacity: Int = 80, val bg: String = "#000000", val text: Float = 14.5f, val radius: Int = 24, val orb: Int = 66, val outline: Boolean = false)

/** Dark rectangle that fills its bounds; the outer [pad] px fade to transparent (soft edges and corners). */
private class VignetteDrawable(private val pad: Float) : android.graphics.drawable.Drawable() {
    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val dark = 0xB3000000.toInt()
    private val clear = 0x00000000
    private val clamp = android.graphics.Shader.TileMode.CLAMP
    override fun draw(c: android.graphics.Canvas) {
        val b = bounds; if (b.isEmpty) return
                val sc = c.saveLayerAlpha(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), a255)
        val l = b.left.toFloat(); val t = b.top.toFloat(); val r = b.right.toFloat(); val bt = b.bottom.toFloat()
        val pd = minOf(pad, b.width() / 2f, b.height() / 2f)
        val il = l + pd; val it = t + pd; val ir = r - pd; val ib = bt - pd
        p.shader = null; p.color = dark
        c.drawRect(il, it, ir, ib, p)
        p.color = 0xFF000000.toInt()
        p.shader = android.graphics.LinearGradient(0f, t, 0f, it, clear, dark, clamp); c.drawRect(il, t, ir, it, p)
        p.shader = android.graphics.LinearGradient(0f, ib, 0f, bt, dark, clear, clamp); c.drawRect(il, ib, ir, bt, p)
        p.shader = android.graphics.LinearGradient(l, 0f, il, 0f, clear, dark, clamp); c.drawRect(l, it, il, ib, p)
        p.shader = android.graphics.LinearGradient(ir, 0f, r, 0f, dark, clear, clamp); c.drawRect(ir, it, r, ib, p)
        p.shader = android.graphics.RadialGradient(il, it, pd, dark, clear, clamp); c.drawRect(l, t, il, it, p)
        p.shader = android.graphics.RadialGradient(ir, it, pd, dark, clear, clamp); c.drawRect(ir, t, r, it, p)
        p.shader = android.graphics.RadialGradient(il, ib, pd, dark, clear, clamp); c.drawRect(l, ib, il, bt, p)
        p.shader = android.graphics.RadialGradient(ir, ib, pd, dark, clear, clamp); c.drawRect(ir, ib, r, bt, p)
                c.restoreToCount(sc)
            }
            private var a255 = 255
            override fun setAlpha(alpha: Int) { a255 = alpha; invalidateSelf() }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/** Soft accent glow along all four screen edges; shown while Vani speaks. */
private class EdgeGlowDrawable(private val color: Int, private val depth: Float) : android.graphics.drawable.Drawable() {
    private val p = android.graphics.Paint()
    override fun draw(c: android.graphics.Canvas) {
        val b = bounds; if (b.isEmpty) return
        val l = b.left.toFloat(); val t = b.top.toFloat(); val r = b.right.toFloat(); val bt = b.bottom.toFloat()
        val clamp = android.graphics.Shader.TileMode.CLAMP
        val peak = 0x3E
        val pos = floatArrayOf(0f, 0.2f, 0.4f, 0.6f, 0.8f, 1f)
        val fall = floatArrayOf(1f, 0.57f, 0.28f, 0.10f, 0.02f, 0f)
        val cols = IntArray(6) { androidx.core.graphics.ColorUtils.setAlphaComponent(color, (peak * fall[it]).toInt()) }
        p.isAntiAlias = true
        p.shader = android.graphics.LinearGradient(0f, t, 0f, t + depth, cols, pos, clamp); c.drawRect(l, t, r, t + depth, p)
        p.shader = android.graphics.LinearGradient(0f, bt, 0f, bt - depth, cols, pos, clamp); c.drawRect(l, bt - depth, r, bt, p)
        p.shader = android.graphics.LinearGradient(l, 0f, l + depth, 0f, cols, pos, clamp); c.drawRect(l, t, l + depth, bt, p)
        p.shader = android.graphics.LinearGradient(r, 0f, r - depth, 0f, cols, pos, clamp); c.drawRect(r - depth, t, r, bt, p)
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

class OverlayManager(private val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var svc: VaniAccessibilityService? = null
    private var pill: View? = null
    private var bubble: View? = null
    private var floatBtn: View? = null
    private var liveView: View? = null
    private var liveText: TextView? = null
    private var liveOrb: OrbView? = null
    private var liveCap: View? = null
    private var liveTalkRow: View? = null
    private var liveTimerBox: LinearLayout? = null
    private var liveTimerLabel: TextView? = null
    private var liveTimerClock: TextView? = null
    private var liveTimerBtns: LinearLayout? = null
    private var liveTimerPauseBtn: SvgIconView? = null
    private class SvgIconView(c: Context, d: String) : View(c) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = 2f
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
        }
        private var path: android.graphics.Path = androidx.core.graphics.PathParser.createPathFromPathData(d)
        private val mtx = android.graphics.Matrix()
        private val scaled = android.graphics.Path()
        fun setPath(d: String) {
            path = androidx.core.graphics.PathParser.createPathFromPathData(d)
            invalidate()
        }
        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = (width - paddingLeft - paddingRight).coerceAtLeast(1).toFloat()
            val h = (height - paddingTop - paddingBottom).coerceAtLeast(1).toFloat()
            val sz = minOf(w, h)
            val s = sz / 24f
            mtx.reset()
            mtx.setScale(s, s)
            mtx.postTranslate(paddingLeft + (w - sz) / 2f, paddingTop + (h - sz) / 2f)
            path.transform(mtx, scaled)
            paint.strokeWidth = (2f * s).coerceAtLeast(1.5f)
            canvas.drawPath(scaled, paint)
        }
    }
    private val SVG_PAUSE = "M9 5v14M15 5v14"
    private val SVG_PLAY = "M7 5l12 7-12 7z"
    private val SVG_RESTART = "M4 12a8 8 0 1 0 2.3-5.6M4 4v5h5"
    private val SVG_STOP = "M6 6l12 12M18 6L6 18"
    private val SVG_BLACKOUT = "M20 14.5A8.5 8.5 0 0 1 9.5 4a8.5 8.5 0 1 0 10.5 10.5z"
    private var timerModeOn = false
    private var liveTalking = false
    private var lastLiveMode = ORB_IDLE
    private val idleToTimer = Runnable { liveTalking = false; syncMainTimerVisibility() }
    private fun fadeSwap(v: View?, show: Boolean) {
        if (v == null) return
        val want = if (show) "show" else "hide"
        if (v.tag == want) return
        v.tag = want
        v.animate().cancel()
        if (show) {
            if (v.visibility != View.VISIBLE) { v.alpha = 0f; v.visibility = View.VISIBLE }
            v.animate().alpha(1f).setDuration(220L).start()
        } else if (v.visibility == View.VISIBLE) {
            v.animate().alpha(0f).setDuration(180L).withEndAction { if (v.tag == "hide") v.visibility = View.GONE }.start()
        }
    }
    private fun syncMainTimerVisibility() {
        val showTimer = timerModeOn && !liveTalking
        fadeSwap(liveTimerBox, showTimer)
        fadeSwap(liveTalkRow, !showTimer)
    }
    fun ensureMainOverlayForTimer(onEnd: () -> Unit) = main.post {
        if (liveView == null) showLive(onEnd = onEnd)
    }
    fun updateMainTimer(visible: Boolean, label: String, clock: String, paused: Boolean, done: Boolean) = main.post {
        timerModeOn = visible
        liveTimerLabel?.apply { text = label; visibility = if (label.isBlank()) View.GONE else View.VISIBLE }
        liveTimerClock?.text = clock
        liveTimerPauseBtn?.apply { setPath(if (paused) SVG_PLAY else SVG_PAUSE); visibility = if (done) View.GONE else View.VISIBLE }
        syncMainTimerVisibility()
    }
    private var liveParams: WindowManager.LayoutParams? = null
    private var liveOrbOffset: Int = 0
    /** Screen anchor (x, y, orbOffsetPx, heightPx) of the main Live orb overlay, or null if hidden. */
    fun liveAnchor(): IntArray? {
        val v = liveView ?: return null; val p = liveParams ?: return null
        return intArrayOf(p.x, p.y, liveOrbOffset, v.height)
    }
    private var dragTarget: TextView? = null
    private val accent: Int get() = runCatching { androidx.core.graphics.ColorUtils.blendARGB(Color.parseColor(VaniApp.get(ctx).latestPrefs.accent), Color.BLACK, 0.45f) }.getOrDefault(Color.parseColor("#5B21B6"))
    @Volatile private var accentLight = Color.parseColor("#F0ABFC")
    @Volatile private var liveAccent = Color.parseColor("#E879F9")
    companion object { const val ORB_IDLE = 0; const val ORB_LISTENING = 1; const val ORB_SPEAKING = 2; const val ORB_WORKING = 3 }

    fun attach(s: VaniAccessibilityService) { svc = s }
    fun detach() { BlackoutOverlay.close(); main.post { hideAll(); svc = null } }

    private fun wm(): WindowManager? = (svc ?: ctx).getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    private fun canDraw() = svc != null || Settings.canDrawOverlays(ctx)
    /** Lets the overlay draw above the lock screen (honoured by most devices for accessibility overlays). */
    @Suppress("DEPRECATION") private val SHOW_LOCKED = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED

    private fun lp(gravity: Int, y: Int) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        if (svc != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or SHOW_LOCKED, PixelFormat.TRANSLUCENT
    ).apply { this.gravity = gravity; this.y = y }

    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()
    private fun chip(text: String, bg: Int = accent) = TextView(svc ?: ctx).apply {
        this.text = text; setTextColor(Color.WHITE); textSize = 13f; setPadding(dp(14), dp(8), dp(14), dp(8))
        background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(bg) }
    }

    /** Pass null to hide. Shows text and a Stop control that aborts the running action immediately. */
    fun showPill(text: String?) = main.post {
        pill?.let { runCatching { wm()?.removeView(it) } }; pill = null
        if (text == null || !canDraw()) return@post
        val row = LinearLayout(svc ?: ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(26).toFloat(); setColor(Color.parseColor("#E6101010")) }
            setPadding(dp(6), dp(4), dp(6), dp(4))
            addView(TextView(context).apply { this.text = text.take(40); setTextColor(Color.WHITE); textSize = 13f; setPadding(dp(12), 0, dp(10), 0) })
            addView(chip("Stop").apply { setOnClickListener { VaniApp.get(ctx).controller.stop() } })
        }
        runCatching { wm()?.addView(row, lp(Gravity.TOP or Gravity.CENTER_HORIZONTAL, dp(48))); pill = row }
    }

    /** Recorder bubble: draggable, tap to finish recording. */
    fun showRecorder(onStop: () -> Unit, countText: () -> String) = main.post {
        bubble?.let { runCatching { wm()?.removeView(it) } }
        if (!canDraw()) return@post
        val v = chip("● ${countText()} · tap to stop")
        val p = lp(Gravity.TOP or Gravity.END, dp(120)).apply { x = dp(12) }
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = p.x; oy = p.y; moved = false }
                MotionEvent.ACTION_MOVE -> { val dx = (e.rawX - sx).toInt(); val dy = (e.rawY - sy).toInt(); if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > 12) moved = true
                    p.x = ox - dx; p.y = oy + dy; wm()?.updateViewLayout(v, p) }
                MotionEvent.ACTION_UP -> if (!moved) onStop()
            }; true
        }
        runCatching { wm()?.addView(v, p); bubble = v }
    }
    fun updateRecorder(text: String) = main.post { (bubble as? TextView)?.text = "● $text · tap to stop" }
    fun hideRecorder() = main.post { bubble?.let { runCatching { wm()?.removeView(it) } }; bubble = null }

    /**
     * Live mode overlay: the Vani orb fades in large in the middle of the screen, holds for a moment, then shrinks and
     * glides to the corner. Beside it a small caption shows live speech (you / Vani) with an End control. Drag the orb
     * to move it; tap it to hide or show the caption.
     */
    fun showLive(style: OverlayStyle = OverlayStyle(), onEnd: () -> Unit) = main.post {
        removeLiveNow()
        if (!canDraw()) return@post
        val c = svc ?: ctx
        val dm = ctx.resources.displayMetrics
        val pad = dp(8); val big = dp(190); val small = dp(style.orb) * 3 / 4; val endX = dp(10); val endY = dp(84)
        val orb = OrbView(c).apply { liveActive = true }
        val acc = runCatching { Color.parseColor(VaniApp.get(ctx).latestPrefs.accent) }.getOrDefault(Color.parseColor("#E879F9"))
        val accDark = androidx.core.graphics.ColorUtils.blendARGB(acc, Color.BLACK, 0.45f)
        val accHi = androidx.core.graphics.ColorUtils.blendARGB(acc, Color.WHITE, 0.25f)
        accentLight = accHi; orb.accent = acc; liveAccent = acc
        val capW = minOf(dm.widthPixels - small - endX - dp(14) - pad, dp(VaniApp.get(ctx).latestPrefs.overlayWidth.coerceIn(120, 260)))
        val tv = TextView(c).apply {
            text = "Connecting…"; setTextColor(runCatching { Color.parseColor(org.json.JSONObject(VaniApp.get(ctx).latestPrefs.widgets).getString("cap")) }.getOrDefault(Color.parseColor("#F8F5FF"))); textSize = style.text * 0.85f; maxLines = 8
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                        setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), 0x99000000.toInt())
            ellipsize = android.text.TextUtils.TruncateAt.END; setLineSpacing(0f, 1.25f); letterSpacing = 0.01f; includeFontPadding = false
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val cap = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE; alpha = 0f
            background = GradientDrawable().apply {
                cornerRadius = dp(style.radius).toFloat()
                val base = runCatching { Color.parseColor(style.bg) }.getOrDefault(Color.BLACK)
                val al = style.opacity.coerceIn(0, 100) * 255 / 100
                                orientation = GradientDrawable.Orientation.TL_BR
                                colors = intArrayOf(
                                    Color.argb(al, Color.red(base), Color.green(base), Color.blue(base)),
                                    Color.argb(al, (Color.red(base) * 0.6f + 0x4C * 0.4f).toInt(), (Color.green(base) * 0.6f + 0x1D * 0.4f).toInt(), (Color.blue(base) * 0.6f + 0x95 * 0.4f).toInt())
                                )
                                setStroke(dp(1), Color.parseColor(if (style.outline) "#66F0ABFC" else "#33C084FC"))
            }
            background = null
            tv.maxWidth = capW; addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val target = TextView(c).apply {
            text = "✕"; gravity = Gravity.CENTER; setTextColor(Color.WHITE); textSize = 22f; alpha = 0f; visibility = View.GONE
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(accDark, 0xE6)); setStroke(dp(2), androidx.core.graphics.ColorUtils.setAlphaComponent(accHi, 0xCC)) }
        }
        val tp = WindowManager.LayoutParams(dp(68), dp(68),
            if (svc != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or SHOW_LOCKED, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(56) }
        var targetOn = false
        fun overTarget(root: View, p: WindowManager.LayoutParams): Boolean {
            val ocx = p.x + pad + orb.width / 2f   // the orb is the left-most child
            val ocy = p.y + root.height / 2f
            val tcx = dm.widthPixels / 2f; val tcy = dm.heightPixels - dp(56) - dp(34).toFloat()
            return kotlin.math.hypot(ocx - tcx, ocy - tcy) < dp(80)
        }
        val p = lp(Gravity.TOP or Gravity.START, 0).apply {
            flags = flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            x = endX - pad; y = endY - pad
        }
        val startX = p.x; val startY = p.y
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
        var tapCount = 0; var lastTapMs = 0L
        val root = object : LinearLayout(c) {
            override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = e.rawX; sy = e.rawY; ox = p.x; oy = p.y; moved = false
                        return false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (e.rawX - sx).toInt(); val dy = (e.rawY - sy).toInt()
                        if (!moved && kotlin.math.abs(dx) + kotlin.math.abs(dy) > 12) {
                            moved = true
                            if (dragTarget == null) runCatching { wm()?.addView(target, tp); dragTarget = target }
                            target.visibility = View.VISIBLE; target.animate().alpha(1f).setDuration(160).start()
                            return true
                        }
                    }
                }
                return false
            }
            override fun onTouchEvent(e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = e.rawX; sy = e.rawY; ox = p.x; oy = p.y; moved = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (e.rawX - sx).toInt(); val dy = (e.rawY - sy).toInt()
                        if (!moved && kotlin.math.abs(dx) + kotlin.math.abs(dy) > 12) {
                            moved = true
                            if (dragTarget == null) runCatching { wm()?.addView(target, tp); dragTarget = target }
                            target.visibility = View.VISIBLE; target.animate().alpha(1f).setDuration(160).start()
                        }
                        if (moved) {
                            val maxX = (dm.widthPixels - width.coerceAtLeast(dp(60))).coerceAtLeast(0)
                            val maxY = (dm.heightPixels - height.coerceAtLeast(dp(70))).coerceAtLeast(0)
                            p.x = (ox + dx).coerceIn(0, maxX); p.y = (oy + dy).coerceIn(0, maxY)
                            runCatching { wm()?.updateViewLayout(this, p) }
                            val on = overTarget(this, p)
                            if (on != targetOn) {
                                targetOn = on
                                target.animate().scaleX(if (on) 1.3f else 1f).scaleY(if (on) 1.3f else 1f).setDuration(120).start()
                                (target.background as? GradientDrawable)?.setColor(if (on) liveAccent else androidx.core.graphics.ColorUtils.setAlphaComponent(androidx.core.graphics.ColorUtils.blendARGB(liveAccent, Color.BLACK, 0.45f), 0xE6))
                            }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val close = moved && targetOn && e.action == MotionEvent.ACTION_UP
                        removeDragTarget(); targetOn = false
                        if (close) {
                            onEnd()
                        } else if (!moved && e.action == MotionEvent.ACTION_UP) {
                            val now = android.os.SystemClock.uptimeMillis()
                            tapCount = if (now - lastTapMs <= 600L) tapCount + 1 else 1
                            lastTapMs = now
                            if (tapCount >= 4) {
                                tapCount = 0
                                BlackoutOverlay.enterBlackoutFromMain()
                            } else if (timerModeOn && !liveTalking) {
                                liveTimerBtns?.let { b -> b.visibility = if (b.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
                            } else {
                                cap.animate().cancel()
                                if (cap.visibility == View.VISIBLE) cap.animate().alpha(0f).setDuration(160).withEndAction { cap.visibility = View.GONE }.start()
                                else { cap.visibility = View.VISIBLE; cap.animate().alpha(1f).setDuration(200).start() }
                            }
                        }
                        return true
                    }
                }
                return super.onTouchEvent(e)
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; alpha = 0f
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(style.radius).toFloat()
                setColor(Color.BLACK)
                setAlpha(style.opacity.coerceIn(0, 100) * 255 / 100)
            }
            val wJson = runCatching { org.json.JSONObject(VaniApp.get(ctx).latestPrefs.widgets) }.getOrNull()
            val wTimeCol = runCatching { Color.parseColor(wJson?.optString("time", "#FF453A") ?: "#FF453A") }.getOrDefault(Color.parseColor("#FF453A"))
            val wLabelCol = runCatching { Color.parseColor(wJson?.optString("label", "#FFFFFF") ?: "#FFFFFF") }.getOrDefault(Color.argb(225, 255, 255, 255))
            val wTimeSz = (wJson?.optDouble("size", 28.0)?.toFloat() ?: 28f).coerceIn(24f, 42f)
            val tLabel = TextView(c).apply { setTextColor(wLabelCol); textSize = 12f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; visibility = View.GONE; typeface = android.graphics.Typeface.DEFAULT_BOLD; includeFontPadding = false }
            val tClock = TextView(c).apply { setTextColor(wTimeCol); textSize = wTimeSz; typeface = android.graphics.Typeface.DEFAULT_BOLD; includeFontPadding = false; letterSpacing = 0.02f }
            fun mkSvgBtn(pathD: String, desc: String, onClick: () -> Unit) = SvgIconView(c, pathD).apply {
                contentDescription = desc
                alpha = 0.85f
                setPadding(dp(3), dp(3), dp(3), dp(3))
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(6) }
                setOnClickListener { onClick() }
            }
            val tPause = mkSvgBtn(SVG_PAUSE, "Pause") { BlackoutOverlay.togglePause() }
            val tBtns = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; visibility = View.GONE
                addView(tPause)
                addView(mkSvgBtn(SVG_RESTART, "Restart") { BlackoutOverlay.restartTimer() })
                addView(mkSvgBtn(SVG_STOP, "Cancel") { BlackoutOverlay.close() })
                addView(mkSvgBtn(SVG_BLACKOUT, "Blackout") { BlackoutOverlay.enterBlackoutFromMain() })
            }
            val tBox = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; visibility = View.GONE
                minimumWidth = dp(104)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                addView(tLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(2) })
                addView(tClock, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                addView(tBtns, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
            }
            val talkRow = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(orb, LinearLayout.LayoutParams(small, small))
                addView(cap, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(4) })
            }
            val slot = android.widget.FrameLayout(c).apply {
                addView(talkRow, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.START))
                addView(tBox, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.CENTER_HORIZONTAL))
            }
            liveTalkRow = talkRow; liveTimerBox = tBox; liveTimerLabel = tLabel; liveTimerClock = tClock; liveTimerBtns = tBtns; liveTimerPauseBtn = tPause
            addView(slot, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        runCatching { wm()?.addView(root, p); liveView = root; liveText = tv; liveOrb = orb; liveCap = cap; liveParams = p; liveOrbOffset = pad + small + dp(4) } .onFailure { return@post }
        root.alpha = 1f
        if (BlackoutOverlay.black) root.visibility = View.INVISIBLE
        cap.visibility = View.VISIBLE
        cap.alpha = 1f
        syncMainTimerVisibility()
        return@post

        // 1) fade in (orb grows slightly), 2) hold, 3) shrink + glide to the corner, 4) caption fades in
        val calm = Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        root.animate().alpha(1f).setDuration(if (calm) 0 else 750).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        orb.scaleX = 0.7f; orb.scaleY = 0.7f
        orb.animate().scaleX(1f).scaleY(1f).setDuration(if (calm) 0 else 750).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        main.postDelayed({
            if (liveView !== root) return@postDelayed
            // Animate with GPU transforms inside the (unchanged) window: no relayout and no window update per frame.
            val endScale = small.toFloat() / big
            val dx = (endX + small / 2f) - (startX + pad + big / 2f)
            val dy = (endY + small / 2f) - (startY + pad + big / 2f)
            val bg = root.background
            val bgA = style.opacity.coerceIn(0, 100) * 255 / 100
            orb.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            val va = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (calm) 0 else 650; interpolator = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener { a ->
                    val f = a.animatedValue as Float
                    val s = 1f + (endScale - 1f) * f
                    orb.scaleX = s; orb.scaleY = s; orb.strokeMul = 1f / s
                    orb.translationX = dx * f; orb.translationY = dy * f
                    bg?.alpha = ((1f - f) * bgA).toInt()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(an: android.animation.Animator) {
                        if (liveView !== root) return
                        orb.setLayerType(View.LAYER_TYPE_NONE, null)
                        orb.scaleX = 1f; orb.scaleY = 1f; orb.translationX = 0f; orb.translationY = 0f; orb.strokeMul = 1f
                        orb.layoutParams = (orb.layoutParams as LinearLayout.LayoutParams).apply { width = small; height = small }
                        p.flags = p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                        p.x = endX - pad; p.y = endY - pad
                        runCatching { wm()?.updateViewLayout(root, p) }
                        android.animation.ValueAnimator.ofInt(0, bgA).apply {
                            duration = if (calm) 0 else 220
                            addUpdateListener { v -> bg?.alpha = v.animatedValue as Int }
                            start()
                        }
                        cap.visibility = View.VISIBLE; cap.animate().alpha(1f).setDuration(260).start()
                    }
                })
            }
            va.start()
        }, if (calm) 0L else 1250L)
    }
    private fun removeDragTarget() { dragTarget?.let { t -> t.animate().cancel(); runCatching { wm()?.removeView(t) } }; dragTarget = null }
    /** Current live status line (what Vani is doing now); the Chat tab shows it as a working or loading bar. */
    fun updateLive(text: String) {
        LiveStatus.text.value = text; drawLive(text); BlackoutOverlay.ai(text)
        if (text.startsWith("You:") || text.startsWith("Vani:") || text.startsWith("▶")) {
            main.post {
                liveTalking = true; syncMainTimerVisibility()
                main.removeCallbacks(idleToTimer)
                val holdMs = if (text.startsWith("Vani:")) maxOf(2800L, text.length * 65L) else 3000L
                if (lastLiveMode != ORB_SPEAKING) main.postDelayed(idleToTimer, holdMs)
            }
        }
    }
        fun blackoutChanged(on: Boolean) { main.post { if (on) hideEdgeGlow(); liveView?.visibility = if (on) View.INVISIBLE else View.VISIBLE } }

    private fun drawLive(text: String) = main.post {
        val tv = liveText ?: return@post
        val you = text.startsWith("You:"); val vani = text.startsWith("Vani:")
        if (you || vani) {
            val who = if (you) "YOU" else "VANI"
                        val n = who.length
                        val sp = android.text.SpannableString(who + "\n" + text.substring(if (you) 4 else 5).trim())
                        sp.setSpan(android.text.style.ForegroundColorSpan(if (you) Color.parseColor("#FFC857") else accentLight), 0, n, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sp.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, n, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        sp.setSpan(android.text.style.RelativeSizeSpan(0.75f), 0, n, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            tv.text = sp
        } else tv.text = text
    }
    /** 0 connecting / idle, 1 listening, 2 speaking, 3 working. */
    fun setLiveMode(m: Int) {
        LiveStatus.mode.value = m; lastLiveMode = m
        liveOrb?.mode = m; BlackoutOverlay.mode(m); BlackoutOverlay.speaking(m == ORB_SPEAKING); orbGlow(m == ORB_SPEAKING)
        main.post {
            if (m == ORB_SPEAKING || m == ORB_WORKING) {
                liveTalking = true; main.removeCallbacks(idleToTimer); syncMainTimerVisibility()
            } else if (timerModeOn) {
                main.removeCallbacks(idleToTimer); main.postDelayed(idleToTimer, 2200L)
            }
        }
        main.post { if (m == ORB_SPEAKING && liveView != null && !BlackoutOverlay.black) showEdgeGlow() else hideEdgeGlow() }
    }
    private var glowAnim: android.animation.ValueAnimator? = null
        /** Pulsing accent halo behind the small live orb while Vani speaks. */
        private fun orbGlow(on: Boolean) = main.post {
            glowAnim?.cancel(); glowAnim = null
            val o = liveOrb ?: return@post
            if (!on) { o.background = null; return@post }
            val r = if (o.width > 0) o.width / 2f else dp(25).toFloat()
            val g = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; gradientType = GradientDrawable.RADIAL_GRADIENT; gradientRadius = r
                colors = intArrayOf(androidx.core.graphics.ColorUtils.setAlphaComponent(liveAccent, 0x99), androidx.core.graphics.ColorUtils.setAlphaComponent(liveAccent, 0x33), 0)
            }
            o.background = g
            glowAnim = android.animation.ValueAnimator.ofInt(110, 255).apply {
                duration = 600; repeatMode = android.animation.ValueAnimator.REVERSE; repeatCount = android.animation.ValueAnimator.INFINITE
                addUpdateListener { g.alpha = it.animatedValue as Int }
                start()
            }
        }
    private var edgeGlow: View? = null
    private var edgeGlowAnim: android.animation.ObjectAnimator? = null
        private val passCount = java.util.concurrent.atomic.AtomicInteger(0)
        private val hideCount = java.util.concurrent.atomic.AtomicInteger(0)
        private val savedVis = HashMap<View, Int>()

        private fun runOnMainSync(block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) { runCatching(block); return }
            val latch = java.util.concurrent.CountDownLatch(1)
            main.post { try { runCatching(block) } finally { latch.countDown() } }
            runCatching { latch.await(80, java.util.concurrent.TimeUnit.MILLISECONDS) }
        }

        /** Makes Vani's overlays non-touchable while an accessibility gesture runs so taps/drags land underneath the orb/caption too. */
        fun setGesturePassThrough(pass: Boolean): Boolean {
            val active = if (pass) passCount.incrementAndGet() > 0 else passCount.updateAndGet { maxOf(0, it - 1) } > 0
            var changed = false
            runOnMainSync {
                listOfNotNull(liveView, pill, bubble, floatBtn, BlackoutOverlay.view).forEach { v ->
                    val p = v.layoutParams as? WindowManager.LayoutParams ?: return@forEach
                    val had = (p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
                    if (had == active) return@forEach
                    p.flags = if (active) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    if (runCatching { wm()?.updateViewLayout(v, p) }.isSuccess) changed = true
                }
            }
            return changed
        }

        /** Temporarily hides Vani's own overlays during takeScreenshot() so the vision model sees an unobstructed app screen. */
        fun setHiddenForCapture(hide: Boolean) {
            val active = if (hide) hideCount.incrementAndGet() > 0 else hideCount.updateAndGet { maxOf(0, it - 1) } > 0
            runOnMainSync {
                val views = listOfNotNull(liveView, edgeGlow, pill, bubble, floatBtn, BlackoutOverlay.view)
                if (active) {
                    views.forEach { v -> if (v !in savedVis) savedVis[v] = v.visibility; v.visibility = View.INVISIBLE }
                } else {
                    views.forEach { v -> v.visibility = savedVis.remove(v) ?: View.VISIBLE }
                    savedVis.clear()
                }
            }
        }

        private fun showEdgeGlow() {
        if (edgeGlow != null || !canDraw()) return
        val v = View(svc ?: ctx).apply { background = EdgeGlowDrawable(liveAccent, dp(42).toFloat()); alpha = 0f }
        val glp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            if (svc != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT
        )
        if (runCatching { wm()?.addView(v, glp) }.isSuccess) {
            edgeGlow = v
            edgeGlowAnim?.cancel()
            edgeGlowAnim = android.animation.ObjectAnimator.ofFloat(v, "alpha", 0.25f, 0.72f).apply {
                duration = 1100L
                repeatMode = android.animation.ValueAnimator.REVERSE
                repeatCount = android.animation.ValueAnimator.INFINITE
                start()
            }
        }
    }
    private fun hideEdgeGlow() {
        val v = edgeGlow ?: return
        edgeGlow = null
        edgeGlowAnim?.cancel(); edgeGlowAnim = null
        v.animate().cancel()
        runCatching { wm()?.removeView(v) }
    }
        /** Recolour a running Live overlay when the accent changes in Settings. */
        fun refreshAccent(hex: String) = main.post {
            val c = runCatching { Color.parseColor(hex) }.getOrNull() ?: return@post
            accentLight = androidx.core.graphics.ColorUtils.blendARGB(c, Color.WHITE, 0.25f)
            liveAccent = c
            liveOrb?.accent = c
            LiveStatus.text.value.takeIf { it.isNotBlank() }?.let { drawLive(it) }
            if (edgeGlow != null) edgeGlow?.background = EdgeGlowDrawable(c, dp(42).toFloat())
        }
    /** Audio level 0..1 from the microphone or Vani's voice, any thread. */
    fun pushLiveLevel(l: Float) { liveOrb?.push(l); BlackoutOverlay.level(l) }
    private fun removeLiveNow() { glowAnim?.cancel(); glowAnim = null; hideEdgeGlow(); removeDragTarget(); liveView?.let { v -> v.animate().cancel(); runCatching { wm()?.removeView(v) } }; main.removeCallbacks(idleToTimer); liveView = null; liveText = null; liveOrb = null; liveCap = null; liveTimerBox = null; liveTimerLabel = null; liveTimerClock = null; liveTimerBtns = null; liveTimerPauseBtn = null; liveTalkRow = null; liveParams = null; liveOrbOffset = 0 }
    fun hideLive() { LiveStatus.text.value = ""; LiveStatus.mode.value = 0; BlackoutOverlay.ai(""); hideLiveView() }

    private fun hideLiveView() = main.post {
        val v = liveView ?: return@post
        v.animate().alpha(0f).setDuration(220).withEndAction { if (liveView === v) removeLiveNow() else runCatching { wm()?.removeView(v) } }.start()
    }

        /** Persistent floating mic button trigger. */
    fun showFloatingButton(on: Boolean) = main.post {
        floatBtn?.let { runCatching { wm()?.removeView(it) } }; floatBtn = null
        if (!on || !canDraw()) return@post
        val v = chip("🎙")
        val p = lp(Gravity.CENTER_VERTICAL or Gravity.END, 0)
        v.setOnClickListener { VaniApp.get(ctx).live.trigger("Floating button") }
        runCatching { wm()?.addView(v, p); floatBtn = v }
    }
    fun hideAll() { removeLiveNow(); pill?.let { runCatching { wm()?.removeView(it) } }; bubble?.let { runCatching { wm()?.removeView(it) } }; floatBtn?.let { runCatching { wm()?.removeView(it) } }; pill = null; bubble = null; floatBtn = null }
}

/** The live status line as a flow, so the page can show progress while Vani works or loads (see MainActivity). */
object LiveStatus {
    val text = kotlinx.coroutines.flow.MutableStateFlow("")
    val mode = kotlinx.coroutines.flow.MutableStateFlow(0)
}
