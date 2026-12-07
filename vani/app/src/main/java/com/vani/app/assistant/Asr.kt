package com.vani.app.assistant

import com.k2fsa.sherpa.onnx.*

/** One speech recogniser behind a single call, so offline (whole utterance) and streaming models plug into the same microphone loop. */
interface Asr {
    fun decode(samples: FloatArray): String
    fun release()
}

class OfflineAsr(private val r: OfflineRecognizer) : Asr {
    override fun decode(samples: FloatArray): String {
        val st = r.createStream()
        return try {
            st.acceptWaveform(samples, 16000)
            r.decode(st)
            r.getResult(st).text.trim()
        } finally {
            runCatching { st.release() }
        }
    }
    override fun release() { r.release() }
}

/** A streaming (online) model fed one finished VAD segment: audio, a little silence so the last word is flushed, then decode to the end. */
class OnlineAsr(private val r: OnlineRecognizer) : Asr {
    override fun decode(samples: FloatArray): String {
        val st = r.createStream()
        return try {
            st.acceptWaveform(samples, 16000)
            st.acceptWaveform(FloatArray(8000), 16000)
            st.inputFinished()
            while (r.isReady(st)) r.decode(st)
            r.getResult(st).text.trim()
        } finally {
            runCatching { st.release() }
        }
    }
    override fun release() { r.release() }
}

object AsrFactory {
    /** Builds the recogniser for an imported model: CTC (NeMo), transducer (Zipformer, offline or streaming, e.g. the 20M model), Whisper or Paraformer. */
    fun build(p: LocalModel.Profile): Asr {
        val tok = p.file("tokens.txt").absolutePath
        if (p.streaming) {
            require(p.kind == "transducer") { "Streaming needs a transducer model (encoder + decoder + joiner)." }
            val cfg = OnlineRecognizerConfig().apply {
                featConfig = FeatureConfig().apply { sampleRate = 16000; featureDim = 80 }
                modelConfig = OnlineModelConfig().apply {
                    transducer = OnlineTransducerModelConfig().apply {
                        encoder = p.file("encoder.onnx").absolutePath
                        decoder = p.file("decoder.onnx").absolutePath
                        joiner = p.file("joiner.onnx").absolutePath
                    }
                    tokens = tok; numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4); provider = "cpu"; debug = false
                }
                decodingMethod = "greedy_search"
                enableEndpoint = false
            }
            return OnlineAsr(OnlineRecognizer(config = cfg))
        }
        val cfg = OfflineRecognizerConfig().apply {
            featConfig = FeatureConfig().apply { sampleRate = 16000; featureDim = 80 }
            modelConfig = OfflineModelConfig().apply {
                when (p.kind) {
                    "transducer" -> transducer = OfflineTransducerModelConfig().apply {
                        encoder = p.file("encoder.onnx").absolutePath
                        decoder = p.file("decoder.onnx").absolutePath
                        joiner = p.file("joiner.onnx").absolutePath
                    }
                    "whisper" -> whisper = OfflineWhisperModelConfig().apply {
                        encoder = p.file("encoder.onnx").absolutePath
                        decoder = p.file("decoder.onnx").absolutePath
                        language = "en"
                        task = "transcribe"
                    }
                    "paraformer" -> paraformer = OfflineParaformerModelConfig().apply {
                        model = p.file("model.onnx").absolutePath
                    }
                    else -> nemo = OfflineNemoEncDecCtcModelConfig().apply {
                        model = p.file("model.onnx").absolutePath
                    }
                }
                tokens = tok; numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4); provider = "cpu"; debug = false
            }
            decodingMethod = "greedy_search"
        }
        return OfflineAsr(OfflineRecognizer(config = cfg))
    }
}
