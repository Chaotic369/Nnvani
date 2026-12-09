package com.vani.app.executor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.provider.Settings
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Native overlay Vani orb matching assets/ui/index.html:
 * shrinks slightly, spins fast, and radiates an accent glow while Live mode is active.
 */
class OrbView(ctx: Context) : View(ctx) {
    var accent = 0xFFE879F9.toInt()
        set(v) {
            field = v
            updateGlowPaints(v)
            invalidate()
        }

    /** 0 idle, 1 listening, 2 speaking, 3 working. */
    @Volatile var mode = 0
    /** True whenever Live overlay is active so glow + shrink + fast spin stay on continuously. */
    @Volatile var liveActive = false
    /** Multiplies line widths; the overlay animation sets it to 1/scale so lines keep their thickness while scaled. */
    @Volatile var strokeMul = 1f
    @Volatile private var level = 0f
    fun push(l: Float) { if (l > level) level = l }

    private val still = runCatching { Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }.getOrDefault(false)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val innerRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val wavyA: List<Path> = List(4) { ring(39f, 7f, 5f, it * PI.toFloat() / 2f) }
    private val wavyB: List<Path> = List(3) { ring(28f, 4f, 4f, it * PI.toFloat() * 2f / 3f) }
    private val spokes: Path = Path().apply {
        for (i in 0 until 12) {
            val a = i * 30f
            val (x0, y0) = pt(22f, a); val (x1, y1) = pt(31f, a + 34f); val (x2, y2) = pt(40f, a - 4f); val (x3, y3) = pt(49f, a + 30f)
            moveTo(x0, y0); cubicTo(x1, y1, x2, y2, x3, y3)
        }
    }

    private var spin = 0f
    private var speed = 1f
    private var glowAmt = 0f
    private var t = 0f
    private var last = 0L
    private val rect = RectF()

    init {
        updateGlowPaints(accent)
    }

    private fun updateGlowPaints(c: Int) {
        val hi = androidx.core.graphics.ColorUtils.blendARGB(c, Color.WHITE, 0.45f)
        halo.color = androidx.core.graphics.ColorUtils.setAlphaComponent(c, 0x99)
        innerRim.color = androidx.core.graphics.ColorUtils.setAlphaComponent(hi, 0xCC)
        glow.shader = RadialGradient(
            50f, 50f, 50f,
            intArrayOf(
                0x00000000,
                androidx.core.graphics.ColorUtils.setAlphaComponent(c, 0x26),
                androidx.core.graphics.ColorUtils.setAlphaComponent(hi, 0x99),
                androidx.core.graphics.ColorUtils.setAlphaComponent(c, 0x4D),
                0x00000000
            ),
            floatArrayOf(0f, 0.56f, 0.80f, 0.91f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun pt(r: Float, deg: Float): Pair<Float, Float> {
        val a = Math.toRadians(deg.toDouble())
        return (50 + r * cos(a)).toFloat() to (50 + r * sin(a)).toFloat()
    }

    private fun ring(r: Float, amp: Float, k: Float, o: Float): Path = Path().apply {
        for (i in 0 until 120) {
            val (x, y) = pt(r + amp * sin(k * i * PI.toFloat() / 60f + o), i * 3f)
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }

    override fun onDraw(c: Canvas) {
        val now = System.nanoTime()
        val dt = if (last == 0L) 0.016f else min(0.05f, (now - last) / 1_000_000_000f)
        last = now

        val liveOn = liveActive || mode != 0
        if (!still) {
            val targetSpeed = when {
                mode == 3 -> 8.5f
                mode == 2 -> 7.5f
                liveOn -> 6.5f
                else -> 1f
            }
            speed += (targetSpeed - speed) * min(1f, dt * 3f)
            spin += dt * speed
            t += dt
        }
        val targetGlow = if (liveOn) 1f else 0f
        glowAmt += (targetGlow - glowAmt) * min(1f, dt * 4f)
        level *= exp(-dt * 5f)

        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val s = size / 100f
        val px = resources.displayMetrics.density
        val w = max(if (liveOn) 0.78f else 0.5f, 0.85f * px / s) * strokeMul

        c.save()
        c.translate((width - size) / 2f, (height - size) / 2f)
        c.scale(s, s)

        // Radiant outer glow + rim halo around shrunk orb when Live mode is on
        if (glowAmt > 0.005f) {
            val pulse = 0.84f + 0.16f * sin(t * (if (mode == 2) 5.5f else 3.2f))
            val boost = min(1f, glowAmt * pulse + level * 0.35f)
            glow.alpha = (255 * boost).toInt().coerceIn(0, 255)
            c.drawCircle(50f, 50f, 50f, glow)
            halo.alpha = (185 * boost).toInt().coerceIn(0, 255)
            halo.strokeWidth = max(2.0f, 2.4f * px / s) * strokeMul
            c.drawCircle(50f, 50f, 43.5f, halo)
            innerRim.alpha = (210 * boost).toInt().coerceIn(0, 255)
            innerRim.strokeWidth = max(0.9f, 1.1f * px / s) * strokeMul
            c.drawCircle(50f, 50f, 42.5f, innerRim)
        }

        // Smooth orb shrink while Live mode is on (1.0 -> 0.90)
        val shrink = 1f - 0.10f * glowAmt
        c.save()
        c.scale(shrink, shrink, 50f, 50f)

        line.color = accent
        line.alpha = 255
        line.strokeWidth = w

        for (i in wavyA.indices) { c.save(); c.rotate(spin * 4f, 50f, 50f); c.drawPath(wavyA[i], line); c.restore() }
        for (i in wavyB.indices) { c.save(); c.rotate(-spin * 6f, 50f, 50f); c.drawPath(wavyB[i], line); c.restore() }
        c.save(); c.rotate(spin * 2f, 50f, 50f); c.drawPath(spokes, line); c.restore()

        line.alpha = 255
        line.strokeWidth = max(1.2f, 1.5f * px / s)

        if ((mode == 1 || mode == 2) && level > 0.04f) {
            bar.color = accent
            for (i in 0 until 5) {
                val h = 4f + 20f * level * (0.55f + 0.45f * sin(t * 11f + i * 1.3f))
                rect.set(50f - 11.5f + i * 5.2f, 50f - h / 2f, 50f - 11.5f + i * 5.2f + 3.2f, 50f + h / 2f)
                c.drawRoundRect(rect, 1.6f, 1.6f, bar)
            }
        } else {
            bar.color = accent
            line.strokeWidth = 1.2f; rect.set(47.5f, 41.67f, 52.5f, 51.67f); c.drawRoundRect(rect, 2.5f, 2.5f, line)
            line.strokeWidth = 2.2f; rect.set(44.17f, 44.17f, 55.83f, 55.83f); c.drawArc(rect, 0f, 180f, false, line)
            c.drawLine(55.83f, 48.33f, 55.83f, 50f, line); c.drawLine(44.17f, 48.33f, 44.17f, 50f, line)
            c.drawLine(50f, 55.83f, 50f, 58.33f, line)
        }

        c.restore()
        c.restore()
        if (!still) postInvalidateOnAnimation()
    }
}