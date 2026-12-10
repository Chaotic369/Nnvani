package com.vani.app.executor

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.PathParser
import com.vani.app.VaniApp
import com.vani.app.data.Prefs
import org.json.JSONObject

/**
 * Floating overlays: status pill (with Stop), recorder bubble, floating mic button and the main Live card.
 *
 * The Live card is ONE window. It holds two interchangeable faces in the same spot:
 *  - talk face : orb + live YOU / VANI caption (shown while Vani listens, speaks or works)
 *  - timer face: compact timer / stopwatch with thin-stroke SVG controls (shown when idle and a timer exists)
 * Uses TYPE_ACCESSIBILITY_OVERLAY while the accessibility service is connected (no overlay permission needed);
 * otherwise TYPE_APPLICATION_OVERLAY if "Display over other apps" is granted.
 */

/** Look of the Live-mode card; set in Settings > Overlay. */
data class OverlayStyle(
    val opacity: Int = 80, val bg: String = "#000000", val text: Float = 14.5f,
    val radius: Int = 24, val orb: Int = 66, val outline: Boolean = false,
) {
    companion object {
        fun from(p: Prefs) = OverlayStyle(p.overlayOpacity, p.overlayBg, p.overlayText, p.overlayRadius, p.overlayOrb, p.overlayOutline)
    }
}

/** Timer / caption look from Settings > Widgets (the `widgets` JSON), shared with blackout.html. */
private data class WidgetLook(val time: Int, val label: Int, val size: Float, val cap: Int) {
    companion object {
        const val DEFAULT_SIZE = 36f
        fun from(json: String): WidgetLook {
            val o = runCatching { JSONObject(json) }.getOrNull()
            fun col(k: String, d: String) = runCatching { Color.parseColor(o?.optString(k, d) ?: d) }.getOrDefault(Color.parseColor(d))
            val size = (o?.optDouble("size", DEFAULT_SIZE.toDouble()) ?: DEFAULT_SIZE.toDouble()).toFloat().coerceIn(18f, 56f)
            return WidgetLook(col("time", "#FF453A"), col("label", "#FFFFFF"), size, col("cap", "#F8F5FF"))
        }
    }
}

/** Soft accent glow along all four screen edges; caches shaders on bounds change for zero per-frame allocations. */
private class EdgeGlowDrawable(color: Int, private val depth: Float) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pos = floatArrayOf(0f, 0.2f, 0.4f, 0.6f, 0.8f, 1f)
    private val cols = IntArray(6) {
        val fall = floatArrayOf(1f, 0.5f, 0.22f, 0.08f, 0.02f, 0f)
        ColorUtils.setAlphaComponent(color, (0x2A * fall[it]).toInt())
    }
    private var topShader: LinearGradient? = null
    private var bottomShader: LinearGradient? = null
    private var leftShader: LinearGradient? = null
    private var rightShader: LinearGradient? = null
    private var lastW = -1
    private var lastH = -1

    private fun ensureShaders(b: Rect) {
        if (b.width() == lastW && b.height() == lastH && topShader != null) return
        lastW = b.width(); lastH = b.height()
        val l = b.left.toFloat(); val t = b.top.toFloat(); val r = b.right.toFloat(); val bt = b.bottom.toFloat()
        val clamp = Shader.TileMode.CLAMP
        topShader = LinearGradient(0f, t, 0f, t + depth, cols, pos, clamp)
        bottomShader = LinearGradient(0f, bt, 0f, bt - depth, cols, pos, clamp)
        leftShader = LinearGradient(l, 0f, l + depth, 0f, cols, pos, clamp)
        rightShader = LinearGradient(r, 0f, r - depth, 0f, cols, pos, clamp)
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        if (!bounds.isEmpty) ensureShaders(bounds)
    }

    override fun draw(c: Canvas) {
        val b = bounds; if (b.isEmpty) return
        ensureShaders(b)
        val l = b.left.toFloat(); val t = b.top.toFloat(); val r = b.right.toFloat(); val bt = b.bottom.toFloat()
        p.shader = topShader; c.drawRect(l, t, r, t + depth, p)
        p.shader = bottomShader; c.drawRect(l, bt - depth, r, bt, p)
        p.shader = leftShader; c.drawRect(l, t, l + depth, bt, p)
        p.shader = rightShader; c.drawRect(r - depth, t, r, bt, p)
    }

    override fun setAlpha(alpha: Int) { p.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(cf: ColorFilter?) { p.colorFilter = cf; invalidateSelf() }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Thin-stroke 24x24 vector icon (the same paths blackout.html uses); caches scaled Path outside onDraw. */
private class SvgIconView(c: Context, d: String) : View(c) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private var currentData = d
    private var rawPath: Path = PathParser.createPathFromPathData(d) ?: Path()
    private val mtx = Matrix()
    private val scaled = Path()
    private var ready = false

    fun setPath(d: String) {
        if (d == currentData) return
        currentData = d
        rawPath = PathParser.createPathFromPathData(d) ?: Path()
        rebuildPath()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildPath()
    }

    override fun setPadding(left: Int, top: Int, right: Int, bottom: Int) {
        super.setPadding(left, top, right, bottom)
        rebuildPath()
    }

    private fun rebuildPath() {
        val w = (width - paddingLeft - paddingRight).coerceAtLeast(0).toFloat()
        val h = (height - paddingTop - paddingBottom).coerceAtLeast(0).toFloat()
        if (w <= 0f || h <= 0f) { ready = false; return }
        val sz = minOf(w, h)
        val s = sz / 24f
        mtx.reset()
        mtx.setScale(s, s)
        mtx.postTranslate(paddingLeft + (w - sz) / 2f, paddingTop + (h - sz) / 2f)
        rawPath.transform(mtx, scaled)
        paint.strokeWidth = (2f * s).coerceAtLeast(1.4f)
        ready = true
    }

    override fun onDraw(canvas: Canvas) {
        if (ready) canvas.drawPath(scaled, paint)
    }
}

class OverlayManager(private val ctx: Context) {
    companion object {
        const val ORB_IDLE = 0; const val ORB_LISTENING = 1; const val ORB_SPEAKING = 2; const val ORB_WORKING = 3
        private const val SVG_PAUSE = "M9 5v14M15 5v14"
        private const val SVG_PLAY = "M7 5l12 7-12 7z"
        private const val SVG_RESTART = "M4 12a8 8 0 1 0 2.3-5.6M4 4v5h5"
        private const val SVG_STOP = "M6 6l12 12M18 6L6 18"
        private const val SVG_BLACKOUT = "M20 14.5A8.5 8.5 0 0 1 9.5 4a8.5 8.5 0 1 0 10.5 10.5z"
        private const val TAP_WINDOW_MS = 600L
        private const val TAPS_FOR_BLACKOUT = 4
        private val EASE_OUT = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    }

    private val main = Handler(Looper.getMainLooper())
    private var svc: VaniAccessibilityService? = null
    private var pill: View? = null
    private var bubble: View? = null
    private var floatBtn: View? = null
    private var card: LiveCard? = null
    private var dragTarget: TextView? = null

    // What the card should show. Kept here (not in the card) so a re-created card restores it at once.
    private var timerModeOn = false
    private var liveTalking = false
    private var lastLiveMode = ORB_IDLE
    private var lastTimer = TimerFace("", "", false, false)
    private data class TimerFace(val label: String, val clock: String, val paused: Boolean, val done: Boolean)

    @Volatile private var accentLight = Color.parseColor("#F0ABFC")
    @Volatile private var liveAccent = Color.parseColor("#E879F9")
    @Volatile private var lastAccentHex = ""

    private val idleToTimer = Runnable { liveTalking = false; syncSlot() }

    fun attach(s: VaniAccessibilityService) { svc = s }
    fun detach() { BlackoutOverlay.close(); main.post { hideAll(); svc = null } }

    private fun wm(): WindowManager? = (svc ?: ctx).getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    private fun canDraw() = svc != null || Settings.canDrawOverlays(ctx)
    private fun overlayType() = if (svc != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    private fun isCalm() = runCatching { Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }.getOrDefault(false)
    private fun dur(ms: Long) = if (isCalm()) 0L else ms

    /** Lets the overlay draw above the lock screen (honoured by most devices for accessibility overlays). */
    @Suppress("DEPRECATION") private val SHOW_LOCKED = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED

    private fun lp(gravity: Int, y: Int) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or SHOW_LOCKED, PixelFormat.TRANSLUCENT
    ).apply { this.gravity = gravity; this.y = y }

    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()
    private val accent: Int get() = runCatching { ColorUtils.blendARGB(Color.parseColor(VaniApp.get(ctx).latestPrefs.accent), Color.BLACK, 0.45f) }.getOrDefault(Color.parseColor("#5B21B6"))
    private fun chip(text: String, bg: Int = accent) = TextView(svc ?: ctx).apply {
        this.text = text; setTextColor(Color.WHITE); textSize = 13f; setPadding(dp(14), dp(8), dp(14), dp(8))
        background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(bg) }
    }

    // ------------------------------------------------------------------ pill / recorder / floating button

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
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - sx).toInt(); val dy = (e.rawY - sy).toInt()
                    if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > 12) moved = true
                    val nx = ox - dx; val ny = oy + dy
                    if (nx != p.x || ny != p.y) { p.x = nx; p.y = ny; runCatching { wm()?.updateViewLayout(v, p) } }
                }
                MotionEvent.ACTION_UP -> if (!moved) onStop()
            }; true
        }
        runCatching { wm()?.addView(v, p); bubble = v }
    }
    fun updateRecorder(text: String) = main.post { (bubble as? TextView)?.text = "● $text · tap to stop" }
    fun hideRecorder() = main.post { bubble?.let { runCatching { wm()?.removeView(it) } }; bubble = null }

    /** Persistent floating mic button trigger. */
    fun showFloatingButton(on: Boolean) = main.post {
        floatBtn?.let { runCatching { wm()?.removeView(it) } }; floatBtn = null
        if (!on || !canDraw()) return@post
        val v = chip("🎙")
        val p = lp(Gravity.CENTER_VERTICAL or Gravity.END, 0)
        v.setOnClickListener { VaniApp.get(ctx).live.trigger("Floating button") }
        runCatching { wm()?.addView(v, p); floatBtn = v }
    }

    // ------------------------------------------------------------------ the Live card

    /**
     * One window, one touch handler, two faces. Dragging works from anywhere on the card (orb, caption, timer).
     * A single tap smoothly toggles the timer controls (timer face) or the caption (talk face); four quick taps open blackout.
     * FLAG_NOT_TOUCHABLE is never set at creation; it is only added temporarily by [setGesturePassThrough].
     */
    private inner class LiveCard(
        c: Context,
        private val onEnd: () -> Unit,
        val timerOnly: Boolean,
    ) : LinearLayout(c) {
        private val pad = dp(8)
        val orb = OrbView(c).apply { liveActive = true }
        val tv = TextView(c)
        val cap = LinearLayout(c)
        private val talkRow = LinearLayout(c)
        private val tBox = LinearLayout(c)
        private val tLabel = TextView(c)
        private val tClock = TextView(c)
        private val tBtns = LinearLayout(c)
        private val tPause: SvgIconView
        private val bg = GradientDrawable()
        private val want = HashMap<View, Boolean>()
        val params: WindowManager.LayoutParams = lp(Gravity.TOP or Gravity.START, 0).apply { x = dp(10) - pad; y = dp(84) - pad }

        // touch state
        private var downX = 0f; private var downY = 0f; private var startX = 0; private var startY = 0
        private var dragging = false; private var targetHot = false
        private var tapCount = 0; private var lastTapMs = 0L

        init {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            background = bg

            tv.apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), 0x99000000.toInt())
                ellipsize = TextUtils.TruncateAt.END; maxLines = 8
                setLineSpacing(0f, 1.25f); letterSpacing = 0.01f; includeFontPadding = false
                setPadding(dp(8), dp(6), dp(10), dp(6))
            }
            cap.addView(tv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            want[cap] = true

            talkRow.orientation = HORIZONTAL; talkRow.gravity = Gravity.CENTER_VERTICAL
            talkRow.addView(orb, LayoutParams(dp(40), dp(40)))
            talkRow.addView(cap, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(2) })

            tLabel.apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; visibility = GONE; typeface = Typeface.DEFAULT_BOLD; includeFontPadding = false; setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f) }
            tClock.apply { typeface = Typeface.DEFAULT_BOLD; includeFontPadding = false; letterSpacing = 0.02f; maxLines = 1 }
            fun icon(path: String, desc: String, onClick: () -> Unit) = SvgIconView(c, path).apply {
                contentDescription = desc; alpha = 0.9f; setPadding(dp(6), dp(6), dp(6), dp(6))
                layoutParams = LayoutParams(dp(28), dp(28)).apply { marginStart = dp(2); marginEnd = dp(2) }
                setOnClickListener { onClick() }
            }
            tPause = icon(SVG_PAUSE, "Pause") { BlackoutOverlay.togglePause() }
            tBtns.orientation = HORIZONTAL; tBtns.gravity = Gravity.CENTER; tBtns.visibility = GONE
            tBtns.addView(tPause)
            tBtns.addView(icon(SVG_RESTART, "Restart") { BlackoutOverlay.restartTimer() })
            tBtns.addView(icon(SVG_STOP, "Cancel") { BlackoutOverlay.close() })
            tBtns.addView(icon(SVG_BLACKOUT, "Blackout") { BlackoutOverlay.enterBlackoutFromMain() })
            want[tBtns] = false

            tBox.orientation = VERTICAL; tBox.gravity = Gravity.CENTER_HORIZONTAL; tBox.visibility = GONE
            tBox.minimumWidth = dp(96)
            tBox.setPadding(dp(8), dp(2), dp(8), dp(2))
            tBox.addView(tLabel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(2) })
            tBox.addView(tClock, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            tBox.addView(tBtns, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })

            val slot = FrameLayout(c)
            slot.addView(talkRow, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.START))
            slot.addView(tBox, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(slot, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }

        /** One code path for first build and live Settings changes. */
        fun applyLook(style: OverlayStyle, look: WidgetLook) {
            val base = runCatching { Color.parseColor(style.bg) }.getOrDefault(Color.BLACK)
            val a = style.opacity.coerceIn(0, 100) * 255 / 100
            bg.shape = GradientDrawable.RECTANGLE
            bg.cornerRadius = dp(style.radius.coerceIn(0, 34)).toFloat()
            bg.setColor(Color.argb(a, Color.red(base), Color.green(base), Color.blue(base)))
            if (style.outline) bg.setStroke(dp(1), Color.parseColor("#66F0ABFC")) else bg.setStroke(0, Color.TRANSPARENT)
            val orbPx = dp(style.orb.coerceIn(44, 100)) * 3 / 4
            (orb.layoutParams as? LinearLayout.LayoutParams)?.let {
                if (it.width != orbPx || it.height != orbPx) { it.width = orbPx; it.height = orbPx; orb.layoutParams = it }
            }
            val dm = ctx.resources.displayMetrics
            val capMax = minOf(dm.widthPixels - orbPx - dp(34) - pad * 2, dp(VaniApp.get(ctx).latestPrefs.overlayWidth.coerceIn(120, 260)))
            tv.maxWidth = capMax.coerceAtLeast(dp(80))
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, style.text.coerceIn(10f, 34f) * 0.85f)
            tv.setTextColor(look.cap)
            tLabel.setTextColor(look.label)
            tClock.setTextColor(look.time)
            tClock.setTextSize(TypedValue.COMPLEX_UNIT_DIP, look.size)
            invalidate()
        }

        fun setTimer(f: TimerFace) {
            tLabel.text = f.label
            tLabel.visibility = if (f.label.isBlank()) GONE else VISIBLE
            tClock.text = f.clock
            tPause.setPath(if (f.paused) SVG_PLAY else SVG_PAUSE)
            tPause.visibility = if (f.done) GONE else VISIBLE
        }

        /** Cross-fade between talk and timer faces. Supports immediate setup before addView so there is no first-frame flash. */
        fun showFace(timerFace: Boolean, immediate: Boolean = false) {
            animatePresence(tBox, timerFace, immediate = immediate, scale = true)
            animatePresence(talkRow, !timerFace, immediate = immediate, scale = true)
        }

        /** Intent-guarded GPU visibility transition so rapid toggles can never strand an invisible clickable view. */
        private fun animatePresence(v: View, show: Boolean, immediate: Boolean = false, scale: Boolean = false, slideY: Float = 0f) {
            if (!immediate && want[v] == show && ((v.visibility == VISIBLE) == show)) return
            want[v] = show
            v.animate().cancel()
            val d = if (immediate) 0L else dur(if (show) 220L else 160L)
            if (d == 0L) {
                settle(v)
                return
            }
            if (show) {
                if (v.visibility != VISIBLE) {
                    v.alpha = 0f
                    if (scale) { v.scaleX = 0.96f; v.scaleY = 0.96f }
                    if (slideY != 0f) v.translationY = slideY
                    v.visibility = VISIBLE
                }
                v.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                    .setDuration(d).setInterpolator(EASE_OUT)
                    .withEndAction { settle(v) }.start()
            } else if (v.visibility == VISIBLE) {
                val anim = v.animate().alpha(0f).setDuration(d).setInterpolator(EASE_OUT)
                if (scale) anim.scaleX(0.96f).scaleY(0.96f)
                if (slideY != 0f) anim.translationY(slideY)
                anim.withEndAction { settle(v) }.start()
            } else {
                settle(v)
            }
        }

        private fun settle(v: View) {
            v.scaleX = 1f; v.scaleY = 1f; v.translationY = 0f
            if (want[v] == true) { v.alpha = 1f; v.visibility = VISIBLE } else { v.visibility = GONE; v.alpha = 1f }
        }

        fun timerFaceShowing() = want[tBox] == true

        // ---- touch: one handler for the whole card ----
        private fun begin(e: MotionEvent) {
            downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y; dragging = false
        }
        private fun beyondSlop(e: MotionEvent) = kotlin.math.abs(e.rawX - downX) + kotlin.math.abs(e.rawY - downY) > dp(6)

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> begin(e)
                MotionEvent.ACTION_MOVE -> if (!dragging && beyondSlop(e)) { startDrag(); return true }
            }
            return dragging
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { begin(e); return true }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && beyondSlop(e)) startDrag()
                    if (dragging) dragTo(e)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { endTouch(e.actionMasked); return true }
            }
            return super.onTouchEvent(e)
        }

        private fun startDrag() {
            dragging = true
            tapCount = 0
            showDragTarget()
        }

        private fun dragTo(e: MotionEvent) {
            val dm = ctx.resources.displayMetrics
            val maxX = (dm.widthPixels - width.coerceAtLeast(dp(60))).coerceAtLeast(0)
            val maxY = (dm.heightPixels - height.coerceAtLeast(dp(70))).coerceAtLeast(0)
            val nx = (startX + (e.rawX - downX).toInt()).coerceIn(0, maxX)
            val ny = (startY + (e.rawY - downY).toInt()).coerceIn(0, maxY)
            if (nx != params.x || ny != params.y) {
                params.x = nx; params.y = ny
                runCatching { wm()?.updateViewLayout(this, params) }
            }
            val tx = dm.widthPixels / 2f; val ty = (dm.heightPixels - dp(56) - dp(30)).toFloat()
            val hot = kotlin.math.hypot(e.rawX - tx, e.rawY - ty) < (if (targetHot) dp(64) else dp(52)).toFloat()
            if (hot != targetHot) { targetHot = hot; setTargetHot(hot); shrinkToTarget(hot) }
        }

        private fun shrinkToTarget(on: Boolean) {
            pivotX = (downX - startX).coerceIn(0f, width.coerceAtLeast(1).toFloat())
            pivotY = (downY - startY).coerceIn(0f, height.coerceAtLeast(1).toFloat())
            val sc = if (on) (dp(48).toFloat() / maxOf(width, height).coerceAtLeast(dp(48))).coerceIn(0.24f, 0.55f) else 1f
            val al = if (on) 0.88f else 1f
            animate().cancel()
            val d = dur(160L)
            if (d > 0L) animate().scaleX(sc).scaleY(sc).alpha(al).setDuration(d).setInterpolator(EASE_OUT).start()
            else { scaleX = sc; scaleY = sc; alpha = al }
        }

        private fun endTouch(action: Int) {
            val wasDragging = dragging; val close = wasDragging && targetHot && action == MotionEvent.ACTION_UP
            dragging = false; targetHot = false
            removeDragTarget()
            if (close) { onEnd(); return }
            if (scaleX != 1f || scaleY != 1f || alpha != 1f) shrinkToTarget(false)
            if (wasDragging || action != MotionEvent.ACTION_UP) return
            val now = SystemClock.uptimeMillis()
            tapCount = if (now - lastTapMs <= TAP_WINDOW_MS) tapCount + 1 else 1
            lastTapMs = now
            when {
                tapCount >= TAPS_FOR_BLACKOUT -> { tapCount = 0; BlackoutOverlay.enterBlackoutFromMain() }
                tapCount == 1 -> singleTap()
            }
        }

        private fun singleTap() {
            if (timerFaceShowing()) {
                animatePresence(tBtns, want[tBtns] != true, slideY = -dp(4).toFloat())
            } else {
                animatePresence(cap, want[cap] != true)
            }
        }
    }

    // ---- drag-to-close target (a separate, never-touchable window) ----
    private fun showDragTarget() {
        if (dragTarget != null) return
        val acc = liveAccent
        val t = TextView(svc ?: ctx).apply {
            text = "✕"; gravity = Gravity.CENTER; setTextColor(Color.WHITE); textSize = 22f
            alpha = if (isCalm()) 1f else 0f
            scaleX = if (isCalm()) 1f else 0.85f; scaleY = if (isCalm()) 1f else 0.85f
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(30).toFloat()
                setColor(ColorUtils.setAlphaComponent(ColorUtils.blendARGB(acc, Color.BLACK, 0.45f), 0xE6))
                setStroke(dp(2), ColorUtils.setAlphaComponent(ColorUtils.blendARGB(acc, Color.WHITE, 0.25f), 0xCC))
            }
        }
        val tp = WindowManager.LayoutParams(dp(60), dp(60), overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or SHOW_LOCKED, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(56) }
        if (runCatching { wm()?.addView(t, tp) }.isSuccess) {
            dragTarget = t
            val d = dur(180L)
            if (d > 0L) t.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(d).setInterpolator(EASE_OUT).start()
        }
    }
    private fun setTargetHot(on: Boolean) {
        val t = dragTarget ?: return
        // Scaling a view inside its WRAP_CONTENT overlay window clips it at the window edge, so highlight with fill, ring and alpha instead.
        t.animate().cancel()
        t.scaleX = 1f; t.scaleY = 1f
        val idleFill = ColorUtils.setAlphaComponent(ColorUtils.blendARGB(liveAccent, Color.BLACK, 0.45f), 0xE6)
        (t.background as? GradientDrawable)?.apply {
            setColor(if (on) liveAccent else idleFill)
            setStroke(if (on) dp(3) else dp(2), if (on) Color.WHITE else ColorUtils.setAlphaComponent(Color.WHITE, 0xB0))
        }
        val d = dur(140L)
        val a = if (on) 1f else 0.92f
        if (d > 0L) t.animate().alpha(a).setDuration(d).setInterpolator(EASE_OUT).start() else t.alpha = a
    }
    private fun removeDragTarget() { dragTarget?.let { t -> t.animate().cancel(); runCatching { wm()?.removeView(t) } }; dragTarget = null }

    // ---- creating / removing the card ----
    private fun addCard(style: OverlayStyle, onEnd: () -> Unit, timerOnly: Boolean) {
        removeLiveNow()
        if (!canDraw()) return
        val prefs = VaniApp.get(ctx).latestPrefs
        val acc = runCatching { Color.parseColor(prefs.accent) }.getOrDefault(Color.parseColor("#E879F9"))
        accentLight = ColorUtils.blendARGB(acc, Color.WHITE, 0.25f); liveAccent = acc; lastAccentHex = prefs.accent
        val v = LiveCard(svc ?: ctx, onEnd, timerOnly)
        v.orb.accent = acc
        v.tv.text = if (timerOnly) "" else "Connecting…"
        v.applyLook(style, WidgetLook.from(prefs.widgets))
        v.setTimer(lastTimer)
        v.showFace(timerOnly || (timerModeOn && !liveTalking), immediate = true)
        val animateIn = !BlackoutOverlay.black && !isCalm()
        if (animateIn) { v.alpha = 0f; v.scaleX = 0.94f; v.scaleY = 0.94f }
        if (!runCatching { wm()?.addView(v, v.params) }.isSuccess) return
        card = v
        if (BlackoutOverlay.black) {
            v.visibility = View.INVISIBLE
        } else if (animateIn) {
            v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220L).setInterpolator(EASE_OUT).start()
        }
    }

    /** Timer / stopwatch with no Live session running: a timer-only card (same look, same place, same drag). */
    fun ensureMainOverlayForTimer(onEnd: () -> Unit) = main.post {
        if (card == null) addCard(OverlayStyle.from(VaniApp.get(ctx).latestPrefs), onEnd, timerOnly = true)
    }

    /** Live-mode card: orb + live caption, with the timer in the same spot while Vani is idle. */
    fun showLive(style: OverlayStyle = OverlayStyle(), onEnd: () -> Unit) = main.post {
        liveTalking = false
        addCard(style, onEnd, timerOnly = false)
    }

    private fun syncSlot() { card?.showFace(timerModeOn && !liveTalking) }

    fun updateMainTimer(visible: Boolean, label: String, clock: String, paused: Boolean, done: Boolean) = main.post {
        val next = TimerFace(label, clock, paused, done)
        val c = card
        if (c != null && !visible && c.timerOnly) {
            timerModeOn = false; lastTimer = next
            hideLiveView()
            return@post
        }
        if (visible == timerModeOn && next == lastTimer && c != null) return@post
        timerModeOn = visible
        lastTimer = next
        if (c == null) return@post
        c.setTimer(next)
        syncSlot()
    }

    /** Re-apply Settings (overlay look, widget colours, accent) to a card that is already on screen. */
    fun applyPrefs(p: Prefs) = main.post {
        if (p.accent != lastAccentHex) refreshAccent(p.accent)
        card?.applyLook(OverlayStyle.from(p), WidgetLook.from(p.widgets))
    }

    private fun removeLiveNow() {
        glowAnim?.cancel(); glowAnim = null; glowColor = 0; hideEdgeGlow(); removeDragTarget()
        main.removeCallbacks(idleToTimer)
        card?.let { v -> v.animate().cancel(); runCatching { wm()?.removeView(v) } }
        card = null
    }

    private fun hideLiveView() = main.post {
        val v = card ?: return@post
        val d = dur(180L)
        if (d == 0L) { removeLiveNow(); return@post }
        v.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(d).setInterpolator(EASE_OUT)
            .withEndAction { if (card === v) removeLiveNow() else runCatching { wm()?.removeView(v) } }.start()
    }

    /** Live session ended. A running timer keeps its card; otherwise the card fades away. */
    fun hideLive() {
        LiveStatus.text.value = ""; LiveStatus.mode.value = 0; BlackoutOverlay.ai("")
        main.post {
            liveTalking = false; main.removeCallbacks(idleToTimer); hideEdgeGlow(); glowAnim?.cancel(); glowAnim = null; glowColor = 0
            if (BlackoutOverlay.hasTimer && !BlackoutOverlay.black) {
                addCard(OverlayStyle.from(VaniApp.get(ctx).latestPrefs), { BlackoutOverlay.close() }, timerOnly = true)
            } else hideLiveView()
        }
    }

    fun hideAll() {
        removeLiveNow()
        pill?.let { runCatching { wm()?.removeView(it) } }; bubble?.let { runCatching { wm()?.removeView(it) } }; floatBtn?.let { runCatching { wm()?.removeView(it) } }
        pill = null; bubble = null; floatBtn = null
    }

    // ------------------------------------------------------------------ live text / modes

    /** Current live status line (what Vani is doing now); the Chat tab shows it as a working or loading bar. */
    fun updateLive(text: String) {
        LiveStatus.text.value = text; drawLive(text); BlackoutOverlay.ai(text)
        if (text.startsWith("You:") || text.startsWith("Vani:") || text.startsWith("▶")) {
            main.post {
                liveTalking = true; syncSlot()
                main.removeCallbacks(idleToTimer)
                val holdMs = if (text.startsWith("Vani:")) maxOf(2800L, text.length * 65L) else 3000L
                if (lastLiveMode != ORB_SPEAKING) main.postDelayed(idleToTimer, holdMs)
            }
        }
    }

    fun blackoutChanged(on: Boolean) = main.post {
        if (on) hideEdgeGlow()
        val v = card ?: return@post
        v.animate().cancel()
        if (on) {
            v.visibility = View.INVISIBLE
        } else {
            val d = dur(200L)
            if (d == 0L) {
                v.alpha = 1f; v.scaleX = 1f; v.scaleY = 1f; v.visibility = View.VISIBLE
            } else {
                v.alpha = 0f; v.scaleX = 0.96f; v.scaleY = 0.96f; v.visibility = View.VISIBLE
                v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(d).setInterpolator(EASE_OUT).start()
            }
        }
    }

    private fun drawLive(text: String) = main.post {
        val tv = card?.tv ?: return@post
        val you = text.startsWith("You:"); val vani = text.startsWith("Vani:")
        if (you || vani) {
            val who = if (you) "YOU" else "VANI"
            val n = who.length
            val sp = SpannableString(who + "\n" + text.substring(if (you) 4 else 5).trim())
            sp.setSpan(ForegroundColorSpan(if (you) Color.parseColor("#FFC857") else accentLight), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sp.setSpan(StyleSpan(Typeface.BOLD), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sp.setSpan(RelativeSizeSpan(0.75f), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            tv.text = sp
        } else tv.text = text
    }

    /** 0 connecting / idle, 1 listening, 2 speaking, 3 working. */
    fun setLiveMode(m: Int) {
        LiveStatus.mode.value = m; lastLiveMode = m
        card?.orb?.mode = m; BlackoutOverlay.mode(m); BlackoutOverlay.speaking(m == ORB_SPEAKING); orbGlow(m == ORB_SPEAKING)
        main.post {
            if (m == ORB_SPEAKING || m == ORB_WORKING) {
                liveTalking = true; main.removeCallbacks(idleToTimer); syncSlot()
            } else if (timerModeOn) {
                main.removeCallbacks(idleToTimer); main.postDelayed(idleToTimer, 2200L)
            }
            if (m == ORB_SPEAKING && card != null && !BlackoutOverlay.black) showEdgeGlow() else hideEdgeGlow()
        }
    }

    /** Audio level 0..1 from the microphone or Vani's voice, any thread. */
    fun pushLiveLevel(l: Float) { card?.orb?.push(l); BlackoutOverlay.level(l) }

    /** Recolour a running Live overlay when the accent changes in Settings. */
    fun refreshAccent(hex: String) = main.post {
        val c = runCatching { Color.parseColor(hex) }.getOrNull() ?: return@post
        lastAccentHex = hex
        accentLight = ColorUtils.blendARGB(c, Color.WHITE, 0.25f)
        liveAccent = c
        card?.orb?.accent = c
        LiveStatus.text.value.takeIf { it.isNotBlank() }?.let { drawLive(it) }
        edgeGlow?.background = EdgeGlowDrawable(c, dp(36).toFloat())
        if (glowColor != 0) orbGlow(true)
    }

    // ------------------------------------------------------------------ glow (kept subtle)

    private var glowAnim: ValueAnimator? = null
    private var glowColor = 0

    /** Faint accent halo behind the small orb while Vani speaks. */
    private fun orbGlow(on: Boolean) = main.post {
        val o = card?.orb ?: return@post
        if (!on) {
            glowAnim?.cancel(); glowAnim = null; glowColor = 0
            o.background = null
            return@post
        }
        if (glowColor == liveAccent && (glowAnim?.isRunning == true || isCalm())) return@post
        glowAnim?.cancel(); glowAnim = null
        glowColor = liveAccent
        val r = if (o.width > 0) o.width / 2f else dp(20).toFloat()
        val g = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; gradientType = GradientDrawable.RADIAL_GRADIENT; gradientRadius = r
            colors = intArrayOf(ColorUtils.setAlphaComponent(liveAccent, 0x4D), ColorUtils.setAlphaComponent(liveAccent, 0x18), 0)
        }
        o.background = g
        if (isCalm()) {
            g.alpha = 150
        } else {
            glowAnim = ValueAnimator.ofInt(90, 200).apply {
                duration = 900; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
                addUpdateListener { g.alpha = it.animatedValue as Int }
                start()
            }
        }
    }

    private var edgeGlow: View? = null
    private var edgeGlowAnim: ObjectAnimator? = null

    private fun showEdgeGlow() {
        if (edgeGlow != null || !canDraw()) return
        val v = View(svc ?: ctx).apply {
            background = EdgeGlowDrawable(liveAccent, dp(36).toFloat())
            alpha = if (isCalm()) 0.35f else 0f
        }
        val glp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT
        )
        if (runCatching { wm()?.addView(v, glp) }.isSuccess) {
            edgeGlow = v
            edgeGlowAnim?.cancel(); edgeGlowAnim = null
            if (!isCalm()) {
                edgeGlowAnim = ObjectAnimator.ofFloat(v, "alpha", 0.2f, 0.55f).apply {
                    duration = 1400L
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    start()
                }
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

    // ------------------------------------------------------------------ gestures / screenshots

    private val passCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val hideCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val savedVis = HashMap<View, Int>()
    private val passFailsafe = Runnable { passCount.set(0); applyPassThrough(false) }

    private fun runOnMainSync(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) { runCatching(block); return }
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post { try { runCatching(block) } finally { latch.countDown() } }
        runCatching { latch.await(80, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    private fun applyPassThrough(active: Boolean): Boolean {
        var changed = false
        listOfNotNull<View>(card, pill, bubble, floatBtn, BlackoutOverlay.view).forEach { v ->
            val p = v.layoutParams as? WindowManager.LayoutParams ?: return@forEach
            val had = (p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
            if (had == active) return@forEach
            p.flags = if (active) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            if (runCatching { wm()?.updateViewLayout(v, p) }.isSuccess) changed = true
        }
        return changed
    }

    /**
     * Makes Vani's overlays non-touchable while an accessibility gesture runs so taps/drags land underneath.
     * A failsafe releases it after 15 s, so an unbalanced caller can never leave the card untouchable.
     */
    fun setGesturePassThrough(pass: Boolean): Boolean {
        val active = if (pass) passCount.incrementAndGet() > 0 else passCount.updateAndGet { maxOf(0, it - 1) } > 0
        var changed = false
        runOnMainSync {
            main.removeCallbacks(passFailsafe)
            if (active) main.postDelayed(passFailsafe, 15_000L)
            changed = applyPassThrough(active)
        }
        return changed
    }

    /** Temporarily hides Vani's own overlays during takeScreenshot() so the vision model sees an unobstructed app screen. */
    fun setHiddenForCapture(hide: Boolean) {
        val active = if (hide) hideCount.incrementAndGet() > 0 else hideCount.updateAndGet { maxOf(0, it - 1) } > 0
        runOnMainSync {
            val views = listOfNotNull<View>(card, edgeGlow, pill, bubble, floatBtn, BlackoutOverlay.view)
            if (active) {
                views.forEach { v -> if (v !in savedVis) savedVis[v] = v.visibility; v.visibility = View.INVISIBLE }
            } else {
                views.forEach { v -> v.visibility = savedVis.remove(v) ?: View.VISIBLE }
                savedVis.clear()
            }
        }
    }
}

/** The live status line as a flow, so the page can show progress while Vani works or loads (see MainActivity). */
object LiveStatus {
    val text = kotlinx.coroutines.flow.MutableStateFlow("")
    val mode = kotlinx.coroutines.flow.MutableStateFlow(0)
}