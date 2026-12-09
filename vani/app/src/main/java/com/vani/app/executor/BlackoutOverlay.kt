
package com.vani.app.executor

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import com.vani.app.VaniApp
import org.json.JSONObject

/** On-screen timer / stopwatch with blackout mode and music card (assets/overlay/blackout.html). */
object BlackoutOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var ready = false
    private val queue = ArrayList<String>()
    @Volatile var active = false
        private set
    @Volatile var black = false
        private set
    val view: View? get() = web

    private fun svc() = VaniAccessibilityService.instance
    private fun den() = svc()?.resources?.displayMetrics?.density ?: 1f
    private fun wm() = svc()?.getSystemService(WindowManager::class.java)
    private fun update() { val v = web ?: return; val p = lp ?: return; runCatching { wm()?.updateViewLayout(v, p) } }

    fun command(op: String, seconds: String, label: String): String {
        if (svc() == null) throw StepFailure("FAILED: the accessibility service is off.")
        val q = JSONObject.quote(label.trim().take(40))
        if (op != "timer" && op != "stopwatch" && !active) throw StepFailure("FAILED: no Vani timer is running.")
        return when (op) {
            "timer" -> {
                val s = seconds.toDoubleOrNull()?.toLong()?.takeIf { it > 0 } ?: throw StepFailure("FAILED: say how long the timer is.")
                active = true; run("start('timer',${s * 1000},$q)"); "Timer set for ${s}s"
            }
            "stopwatch" -> { active = true; run("start('sw',0,$q)"); "Stopwatch started" }
            "label" -> { run("label($q)"); "Label set" }
            "blackout" -> { main.post { setBlack(true) }; "Blackout on" }
            "blackout_off" -> { main.post { setBlack(false) }; "Blackout off" }
            "cancel" -> { close(); "Timer stopped" }
            else -> throw StepFailure("FAILED: unknown timer command.")
        }
    }

    fun cancel(): Boolean { if (!active) return false; close(); return true }

        private var lastPing = 0L

            /** Mic or voice level 0..1: while someone is making sound, the orb and glow show; they fade out when it goes quiet. */
            fun level(l: Float) {
                if (!active || !black || l < 0.08f) return
                val n = System.currentTimeMillis()
                if (n - lastPing < 250) return
                lastPing = n
                run("aiPing()")
            }

            /** Vani speaking holds the edge glow and orb; any other state lets them fade out (blackout only). */
            fun speaking(on: Boolean) {
                if (!active) return
                run("aiOn($on)"); run("speak($on)")
            }

            /** Legacy hook, no longer called; speaking() and level() are used instead. */
        fun mode(m: Int) {
            if (!active) return
            run("aiOn(${m == OverlayManager.ORB_LISTENING || m == OverlayManager

    /** Live-mode status text drives the glow and orb in blackout. */
    fun ai(text: String) {
            if (!active) return
            if (text.startsWith("▶") && black) { run("aiOff()"); main.post { setBlack(false) }; return }
            val ms = when {
            text.isBlank() -> 0
            text.startsWith("Vani:") -> maxOf(2500, text.length * 65)
            text.startsWith("You:") || text.startsWith("▶") -> 3000
            else -> return
        }
        run("ai($ms)")
    }

    fun close() {
        active = false
        main.post {
            if (black) { black = false; svc()?.let { VaniApp.get(it).overlay.blackoutChanged(false) } }
            web?.let { v -> runCatching { wm()?.removeView(v) }; v.destroy() }
            web = null; lp = null; ready = false; queue.clear()
        }
    }

    private fun run(js: String) = main.post {
        if (!active) return@post
        ensure()
        if (ready) web?.evaluateJavascript(js, null) else queue.add(js)
    }

    private fun ensure() {
        if (web != null) return
        val s = svc() ?: return
        val d = den()
        val v = WebView(s)
        v.settings.javaScriptEnabled = true
        v.setBackgroundColor(0)
        v.addJavascriptInterface(Bridge(s.applicationContext), "N")
        v.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                ready = true
                view.evaluateJavascript("accent(${JSONObject.quote(VaniApp.get(s).latestPrefs.accent)})", null)
                                view.evaluateJavascript("wstyle(${JSONObject.quote(VaniApp.get(s).latestPrefs.widgets)})", null)
                queue.forEach { view.evaluateJavascript(it, null) }; queue.clear()
            }
        }
        val p = WindowManager.LayoutParams(
            (260 * d).toInt(), (190 * d).toInt(), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP or Gravity.START; p.x = (40 * d).toInt(); p.y = (90 * d).toInt()
        if (android.os.Build.VERSION.SDK_INT >= 28) p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        v.loadUrl("file:///android_asset/overlay/blackout.html")
        if (runCatching { wm()?.addView(v, p) }.isSuccess) { web = v; lp = p } else { v.destroy(); active = false }
    }

    private var wx = 0
    private var wy = 0
    private fun setBlack(on: Boolean) {
        val p = lp ?: run { if (active) main.postDelayed({ setBlack(on) }, 200); return }
        if (on == black) return
        val s = svc() ?: return
        val d = den()
        black = on
        VaniApp.get(s).overlay.blackoutChanged(on)
        if (on) {
            wx = p.x; wy = p.y; p.x = 0; p.y = 0
            p.width = WindowManager.LayoutParams.MATCH_PARENT; p.height = WindowManager.LayoutParams.MATCH_PARENT
            p.flags = p.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            update()
            main.postDelayed({ web?.evaluateJavascript("black(true,${wx / d},${wy / d})", null) }, 80)
        } else {
            web?.evaluateJavascript("black(false)", null)
            main.postDelayed({
                if (!black && lp === p) {
                    p.x = wx; p.y = wy; p.width = (260 * d).toInt(); p.height = (190 * d).toInt()
                    p.flags = p.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
                    update(); web?.evaluateJavascript("small()", null)
                }
            }, 900)
        }
    }

    private class Bridge(private val c: Context) {
        private var artKey = ""
        private var art = ""

        private fun player(): MediaController? = runCatching {
            val l = c.getSystemService(MediaSessionManager::class.java).getActiveSessions(ComponentName(c, NotificationCleaner::class.java))
            l.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: l.firstOrNull()
        }.getOrNull()

        @JavascriptInterface fun media(): String {
            val m = player() ?: return ""
            val md = m.metadata ?: return ""
            val title = md.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
                            ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.takeIf { it.isNotBlank() } ?: return ""
                        val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
                            ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.takeIf { it.isNotBlank() }
                            ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: ""
            val ps = m.playbackState
            val playing = ps?.state == PlaybackState.STATE_PLAYING
            var pos = ps?.position ?: 0L
            if (playing && ps != null) pos += ((android.os.SystemClock.elapsedRealtime() - ps.lastPositionUpdateTime) * ps.playbackSpeed).toLong()
            val key = "$title|$artist"
            if (key != artKey || art.isEmpty()) {
                artKey = key
                art = runCatching {
                    val b = md.getBitmap(MediaMetadata.METADATA_KEY_ART) ?: md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                                            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
                    val o = java.io.ByteArrayOutputStream()
                    Bitmap.createScaledBitmap(b!!, 160, 160, true).compress(Bitmap.CompressFormat.JPEG, 80, o)
                    "data:image/jpeg;base64," + Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP)
                }.getOrDefault("")
            }
            return JSONObject().put("key", key).put("title", title).put("artist", artist).put("art", art)
                .put("playing", playing).put("pos", pos).put("dur", md.getLong(MediaMetadata.METADATA_KEY_DURATION)).toString()
        }

        @JavascriptInterface fun ctl(cmd: String, ms: Double) {
            val m = player() ?: return
            val t = m.transportControls
            when (cmd) {
                "prev" -> t.skipToPrevious()
                "next" -> t.skipToNext()
                "seek" -> t.seekTo(ms.toLong())
                else -> if (m.playbackState?.state == PlaybackState.STATE_PLAYING) t.pause() else t.play()
            }
        }

        @JavascriptInterface fun blackout(on: Boolean) { main.post { setBlack(on) } }
        @JavascriptInterface fun stop() { close() }
        @JavascriptInterface fun beep() { runCatching { android.media.ToneGenerator(android.media.AudioManager.STREAM_ALARM, 100).also { g -> g.startTone(android.media.ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 2000); main.postDelayed({ g.release() }, 2500) } } }
        @JavascriptInterface fun move(dx: Double, dy: Double) { main.post { val p = lp ?: return@post; if (!black) { p.x += (dx * den()).toInt(); p.y += (dy * den()).toInt(); update() } } }
        @JavascriptInterface fun pos(x: Double, y: Double) { main.post { wx = (x * den()).toInt(); wy = (y * den()).toInt() } }
        @JavascriptInterface fun focus(on: Boolean) {
            main.post {
                val p = lp ?: return@post
                p.flags = if (on) p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv() else p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                update()
            }
        }
    }
}