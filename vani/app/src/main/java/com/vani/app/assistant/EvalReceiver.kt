package com.vani.app.assistant

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.vani.app.VaniApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Automated evaluation harness receiver for `com.vani.app.EVAL`.
 * Routes `mode=local` to [LocalLive] and `mode=live` to [LiveSession], with hard barge-in on new commands.
 */
class EvalReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "VaniEval"
        private const val ACTION_EVAL = "com.vani.app.EVAL"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var activeJob: Job? = null
        private var evalSeq = 0
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_EVAL) return
        val id = intent.getStringExtra("id").orEmpty().trim()
        val mode = intent.getStringExtra("mode").orEmpty().trim().lowercase()
        val cmd = intent.getStringExtra("cmd").orEmpty().trim()
        if (cmd.isEmpty()) {
            Log.d(TAG, "VANI_EVAL_DONE id=$id status=FAILED: empty cmd")
            return
        }

        val app = VaniApp.get(context)
        val mySeq = ++evalSeq
        activeJob?.cancel()
        app.controller.stop()

        activeJob = scope.launch {
            val status = try {
                val wantLocal = mode != "live"
                while (app.live.starting) delay(10L)
                if (app.live.active.value && app.live.localMode != wantLocal) {
                    app.live.stop()
                }
                if (!app.live.active.value && !app.live.starting) {
                    app.live.start(
                        source = "Eval",
                        mic = false,
                        forceLocal = wantLocal,
                        forceCloud = !wantLocal,
                    )
                }
                val deadline = System.currentTimeMillis() + if (wantLocal) 4000L else 6000L
                while ((app.live.starting || app.live.active.value) && !app.live.isReady() && System.currentTimeMillis() < deadline) {
                    delay(20L)
                }
                if (!app.live.active.value || !app.live.isReady()) {
                    val err = app.controller.state.value.error ?: "session failed to become ready"
                    "FAILED: $err"
                } else if (wantLocal) {
                    app.live.local.submitEval(cmd)
                } else {
                    app.live.sendLiveEval(cmd)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                "FAILED: ${t.javaClass.simpleName}: ${t.message}"
            }
            if (mySeq == evalSeq) {
                val clean = status.replace(Regex("[\\r\\n]+"), " ").trim().take(500)
                Log.d(TAG, "VANI_EVAL_DONE id=$id status=$clean")
            }
        }
    }
}
