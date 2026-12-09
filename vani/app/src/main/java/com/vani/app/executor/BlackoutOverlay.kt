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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

/**
 * Unified timer / stopwatch + fullscreen blackout controller.
 * - Normal mode: timer renders inside OverlayManager's main overlay.
 * - Blackout mode: stays open during non-screen actions (flashlight, volume, settings, timer),
 *   exits only for screen-changing actions, and streams live orb mode + mic level animations.
 */
object BlackoutOverlay {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var prefsJob: Job? = null
    private var web: WebView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var ready = false
    private val queue = ArrayList<String>()

    /** Only these screen-changing tools auto-exit blackout mode. Non-screen tools (flashlight, volume, timer, settings) stay in blackout. */
    private val SCREEN_TOOLS = setOf(
        "launch_app", "open_url", "open_settings", "window_manage",
        "tap_element", "tap_coordinates", "double_tap", "long_press",
        "type_text", "press_key", "scroll", "swipe", "global_action",
        "read_screen", "web_search", "whatsapp_message", "telegram_message",
        "gmail_send", "call", "run_skill", "type_password"
    )

    @Volatile var active = false
        private set
    @Volatile var black = false
        private set
    val view: View? get() = web

    @Volatile private var lastMode = OverlayManager.ORB_IDLE
    private var lastPing = 0L
    private var lastLvlSent = 0L

    // Shared timer state synced between main overlay and blackout WebView
    @Volatile var hasTimer = false
        private set
    @Volatile var timerType = "timer"
        private set
    @Volatile var timerLenMs = 0L
        private set
    @Volatile var timerFromMs = 0L
        private set
    @Volatile var timerPausedAtMs = 0L
        private set
    @Volatile var timerLabel = ""
        private set
    @Volatile var timerDone = false
        private set

    private var tickerRunning = false
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!hasTimer) { tickerRunning = false; return }
            val now = System.currentTimeMillis()
            val elapsed = (if (timerPausedAtMs > 0L) timerPausedAtMs else now) - timerFromMs
            val displayMs = if (timerType == "sw") elapsed.coerceAtLeast(0L) else (timerLenMs - elapsed + 999L).coerceAtLeast(0L)
            if (timerType != "sw" && !timerDone && elapsed >= timerLenMs) {
                timerDone = true
                playBeep()
                main.postDelayed({
                    if (hasTimer && timerDone) {
                        if (black) clearTimerOnly() else close()
                    }
                }, 2500L)
            }
            if (!black) {
                svc()?.let { s ->
                    VaniApp.get(s).overlay.updateMainTimer(
                        visible = true,
                        label = timerLabel,
                        clock = if (timerDone) "Done" else formatMs(displayMs),
                        paused = timerPausedAtMs > 0L,
                        done = timerDone
                    )
                }
            }
            main.postDelayed(this, 250L)
        }
    }

    private fun startTicker() {
        if (tickerRunning) return
        tickerRunning = true
        main.post(tickRunnable)
    }

    private fun formatMs(ms: Long): String {
        val s = (ms / 1000L).coerceAtLeast(0L)
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        val sec = s % 60L
        return if (h > 0L) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private fun playBeep() {
        runCatching {
            android.media.ToneGenerator(android.media.AudioManager.STREAM_ALARM, 100).also { g ->
                g.startTone(android.media.ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 2000)
                main.postDelayed({ g.release() }, 2500)
            }
        }
    }

    private fun svc() = VaniAccessibilityService.instance
    private fun wm() = svc()?.getSystemService(WindowManager::class.java)
    private fun update() { val v = web ?: return; val p = lp ?: return; runCatching { wm()?.updateViewLayout(v, p) } }

    private fun isScreenAction(text: String): Boolean {
        val body = text.removePrefix("▶").removePrefix(">").trim()
        val tool = body.substringBefore(' ').substringBefore(':').lowercase(Locale.US)
        return tool in SCREEN_TOOLS
    }

    fun command(op: String, seconds: String, label: String): String {
        val s = svc() ?: throw StepFailure("FAILED: the accessibility service is off.")
        val cleanLabel = label.trim().take(40)
        return when (op.trim().lowercase()) {
            "timer" -> {
                val sec = seconds.toDoubleOrNull()?.toLong()?.takeIf { it > 0 }
                    ?: throw StepFailure("FAILED: say how long the timer is.")
                hasTimer = true; active = true
                timerType = "timer"; timerLenMs = sec * 1000L; timerFromMs = System.currentTimeMillis()
                timerPausedAtMs = 0L; timerLabel = cleanLabel; timerDone = false
                if (!black) VaniApp.get(s).overlay.ensureMainOverlayForTimer { close() }
                startTicker()
                if (black) pushTimerToWeb()
                "Timer set for ${sec}s"
            }
            "stopwatch" -> {
                hasTimer = true; active = true
                timerType = "sw"; timerLenMs = 0L; timerFromMs = System.currentTimeMillis()
                timerPausedAtMs = 0L; timerLabel = cleanLabel; timerDone = false
                if (!black) VaniApp.get(s).overlay.ensureMainOverlayForTimer { close() }
                startTicker()
                if (black) pushTimerToWeb()
                "Stopwatch started"
            }
            "pause" -> {
                if (!hasTimer) throw StepFailure("FAILED: no Vani timer is running.")
                togglePause()
                if (timerPausedAtMs > 0L) "Timer paused" else "Timer resumed"
            }
            "resume" -> {
                if (!hasTimer) throw StepFailure("FAILED: no Vani timer is running.")
                if (timerPausedAtMs > 0L) togglePause()
                "Timer resumed"
            }
            "restart" -> {
                if (!hasTimer) throw StepFailure("FAILED: no Vani timer is running.")
                restartTimer()
                "Timer restarted"
            }
            "label" -> {
                if (!hasTimer) throw StepFailure("FAILED: no Vani timer is running.")
                timerLabel = cleanLabel
                if (black) runWeb("label(${JSONObject.quote(timerLabel)})")
                "Label set"
            }
            "blackout", "black", "black_mode" -> {
                active = true
                main.post { setBlack(true) }
                "Blackout mode on"
            }
            "blackout_off", "black_off", "normal" -> {
                if (!black) return "Blackout mode is already off"
                main.post { setBlack(false) }
                "Blackout mode off"
            }
            "cancel", "stop" -> {
                if (black && hasTimer) {
                    clearTimerOnly()
                    "Timer stopped"
                } else {
                    close()
                    "Timer stopped"
                }
            }
            else -> throw StepFailure("FAILED: unknown timer command '$op'.")
        }
    }

    private fun clearTimerOnly() {
        hasTimer = false
        timerDone = false
        timerPausedAtMs = 0L
        main.post {
            main.removeCallbacks(tickRunnable)
            tickerRunning = false
            svc()?.let { s ->
                VaniApp.get(s).overlay.updateMainTimer(visible = false, label = "", clock = "", paused = false, done = false)
            }
            if (black) runWeb("clearTimer()")
        }
    }

    fun togglePause() {
        if (!hasTimer) return
        val now = System.currentTimeMillis()
        if (timerPausedAtMs > 0L) {
            timerFromMs += (now - timerPausedAtMs)
            timerPausedAtMs = 0L
        } else {
            timerPausedAtMs = now
        }
        if (black) pushTimerToWeb()
    }

    fun restartTimer() {
        if (!hasTimer) return
        val now = System.currentTimeMillis()
        timerFromMs = now
        timerDone = false
        if (timerPausedAtMs > 0L) timerPausedAtMs = now
        if (black) pushTimerToWeb()
    }

    fun enterBlackoutFromMain() {
        if (!active) active = true
        main.post { setBlack(true) }
    }

    fun cancel(): Boolean { if (!active && !hasTimer) return false; close(); return true }

    /** Streams live mic/voice amplitude to the blackout orb equalizer bars, and wakes orb over timer on speech. */
    fun level(l: Float) {
        if (!active || !black) return
        val clamped = l.coerceIn(0f, 1f)
        val n = System.currentTimeMillis()
        if (n - lastLvlSent >= 55L) {
            lastLvlSent = n
            runWeb("orbLvl(${"%.3f".format(Locale.US, clamped)})")
        }
        if (clamped >= 0.08f && n - lastPing >= 250L) {
            lastPing = n
            runWeb("aiPing()")
        }
    }

    fun speaking(on: Boolean) {
        if (!active || !black) return
        runWeb("aiOn($on)"); runWeb("speak($on)")
    }

    /** Updates orb animation state (0=idle mic, 1=listening bars, 2=speaking bars, 3=working wave) without locking out idle timer. */
    fun mode(m: Int) {
        lastMode = m
        if (!active || !black) return
        runWeb("orbMode($m)")
        if (m == OverlayManager.ORB_WORKING) runWeb("aiOn(true)")
        else if (m == OverlayManager.ORB_IDLE) runWeb("aiOn(false)")
    }

    fun ai(text: String) {
        if (!active || !black) return
        if (text.startsWith("▶") || text.startsWith("> ")) {
            if (isScreenAction(text)) {
                runWeb("aiOff()")
                main.post { setBlack(false) }
            }
            return
        }
        val ms = when {
            text.isBlank() -> 0
            text.startsWith("Vani:") -> maxOf(2800, text.length * 65)
            text.startsWith("You:") -> 3200
            else -> return
        }
        val who = when {
            text.startsWith("You:") -> "YOU"
            text.startsWith("Vani:") -> "VANI"
            else -> ""
        }
        val body = when {
            text.startsWith("You:") -> text.substring(4).trim()
            text.startsWith("Vani:") -> text.substring(5).trim()
            else -> text.trim()
        }
        runWeb("aiText($ms,${JSONObject.quote(who)},${JSONObject.quote(body)})")
    }

    fun close() {
        active = false
        hasTimer = false
        timerDone = false
        timerPausedAtMs = 0L
        main.post {
            main.removeCallbacks(tickRunnable)
            tickerRunning = false
            svc()?.let { s ->
                val ov = VaniApp.get(s).overlay
                ov.updateMainTimer(visible = false, label = "", clock = "", paused = false, done = false)
                if (black) { black = false; ov.blackoutChanged(false) }
            }
            destroyWebNow()
        }
    }

    private fun destroyWebNow() {
        prefsJob?.cancel(); prefsJob = null
        web?.let { v -> runCatching { wm()?.removeView(v) }; v.destroy() }
        web = null; lp = null; ready = false; queue.clear()
    }

    private fun pushTimerToWeb() {
        if (!hasTimer) {
            runWeb("clearTimer()")
            return
        }
        val js = "syncTimer(${JSONObject.quote(timerType)},$timerLenMs,$timerFromMs,$timerPausedAtMs,${JSONObject.quote(timerLabel)},$timerDone)"
        runWeb(js)
    }

    private fun runWeb(js: String) = main.post {
        if (!active || !black) return@post
        ensureBlackoutWeb()
        if (ready) web?.evaluateJavascript(js, null) else queue.add(js)
    }

    private fun startLivePrefsSync(s: Context) {
        prefsJob?.cancel()
        prefsJob = scope.launch {
            var lastAcc = ""
            var lastWdg = ""
            VaniApp.get(s).settings.prefs.collect { p ->
                if (!black || !ready) return@collect
                if (p.accent != lastAcc) {
                    lastAcc = p.accent
                    web?.evaluateJavascript("accent(${JSONObject.quote(p.accent)})", null)
                }
                if (p.widgets != lastWdg) {
                    lastWdg = p.widgets
                    web?.evaluateJavascript("wstyle(${JSONObject.quote(p.widgets)})", null)
                }
            }
        }
    }

    private fun ensureBlackoutWeb() {
        if (web != null) return
        val s = svc() ?: return
        val v = WebView(s)
        v.settings.javaScriptEnabled = true
        v.setBackgroundColor(0)
        v.addJavascriptInterface(Bridge(s.applicationContext), "N")
        v.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                ready = true
                val prefs = VaniApp.get(s).latestPrefs
                view.evaluateJavascript("accent(${JSONObject.quote(prefs.accent)})", null)
                view.evaluateJavascript("wstyle(${JSONObject.quote(prefs.widgets)})", null)
                if (hasTimer) {
                    view.evaluateJavascript("syncTimer(${JSONObject.quote(timerType)},$timerLenMs,$timerFromMs,$timerPausedAtMs,${JSONObject.quote(timerLabel)},$timerDone)", null)
                } else {
                    view.evaluateJavascript("clearTimer()", null)
                }
                view.evaluateJavascript("orbMode($lastMode)", null)
                if (lastMode == OverlayManager.ORB_SPEAKING) {
                    view.evaluateJavascript("speak(true);aiOn(true)", null)
                }
                queue.forEach { view.evaluateJavascript(it, null) }; queue.clear()
                startLivePrefsSync(s)
            }
        }
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP or Gravity.START; p.x = 0; p.y = 0
        if (android.os.Build.VERSION.SDK_INT >= 28) p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        v.loadUrl("file:///android_asset/overlay/blackout.html")
        if (runCatching { wm()?.addView(v, p) }.isSuccess) { web = v; lp = p } else { v.destroy(); black = false }
    }

    private fun setBlack(on: Boolean) {
        if (on == black) return
        val s = svc() ?: return
        black = on
        VaniApp.get(s).overlay.blackoutChanged(on)
        if (on) {
            ensureBlackoutWeb()
            pushTimerToWeb()
            val d = s.resources.displayMetrics.density
            val cx = (s.resources.displayMetrics.widthPixels / 2f / d) - 130f
            val cy = (s.resources.displayMetrics.heightPixels * 0.36f / d)
            runWeb("black(true,$cx,$cy)")
            runWeb("orbMode($lastMode)")
        } else {
            web?.evaluateJavascript("black(false)", null)
            main.postDelayed({
                if (!black) {
                    destroyWebNow()
                    if (hasTimer) {
                        VaniApp.get(s).overlay.ensureMainOverlayForTimer { close() }
                        startTicker()
                    } else {
                        active = false
                    }
                }
            }, 650L)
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

        @JavascriptInterface fun syncState(fromMs: Double, pausedAtMs: Double, done: Boolean, label: String) {
            timerFromMs = fromMs.toLong()
            timerPausedAtMs = pausedAtMs.toLong()
            timerDone = done
            timerLabel = label.take(40)
        }

        @JavascriptInterface fun blackout(on: Boolean) { main.post { if (!on && !black && web != null) destroyWebNow() else setBlack(on) } }
        @JavascriptInterface fun nav(cmd: String) {
            main.post {
                val s = svc() ?: return@post
                val act = when (cmd) {
                    "back" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
                    "home" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
                    "recents" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
                    else -> return@post
                }
                setBlack(false)
                main.postDelayed({ runCatching { s.performGlobalAction(act) } }, 120L)
            }
        }
        @JavascriptInterface fun stop() { if (black && hasTimer) clearTimerOnly() else close() }
        @JavascriptInterface fun beep() { playBeep() }
        @JavascriptInterface fun move(dx: Double, dy: Double) {}
        @JavascriptInterface fun pos(x: Double, y: Double) {}
        @JavascriptInterface fun focus(on: Boolean) {
            main.post {
                val p = lp ?: return@post
                p.flags = if (on) p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv() else p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                update()
            }
        }
    }
}