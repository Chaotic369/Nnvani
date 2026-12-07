package com.vani.app.assistant

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The short confirmation beep that replaces a spoken "Done." for fast commands (Gemini Live and Local mode). */
object Beep {
    fun ack(scope: CoroutineScope) {
        runCatching {
            val tg = android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 55)
            tg.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 90)
            scope.launch { delay(500); runCatching { tg.release() } }
        }
    }
}
