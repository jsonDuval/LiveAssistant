package com.liveassistant.app

import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

/**
 * ASR streaming on-device (sherpa-onnx OnlineRecognizer, model zipformer tieng Viet "VietNote").
 * Thay SpeechRecognizer: partials realtime, khong mang, khong cho chot cau.
 * Luu y: weights cua model VietNote la CC BY-NC-SA 4.0 (chi phi thuong mai).
 */
object SherpaAsr {
    @JvmField @Volatile var ready = false

    private var recognizer: OnlineRecognizer? = null
    private var stream: com.k2fsa.sherpa.onnx.OnlineStream? = null

    @JvmStatic @Synchronized
    fun init(modelDir: String): Boolean {
        if (ready) return true // init o onCreate (background) + startListening co the chay song song
        return try {
            val tc = OnlineTransducerModelConfig(
                encoder = "${modelDir}/encoder.int8.onnx",
                decoder = "$modelDir/decoder.onnx",
                joiner = "$modelDir/joiner.int8.onnx",
            )
            val mc = OnlineModelConfig(
                transducer = tc,
                tokens = "$modelDir/tokens.txt",
                numThreads = 4,
                modelType = "zipformer2",
            )
            val cfg = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = mc,
                decodingMethod = "greedy_search",
            )
            // assetManager = null -> doc model tu duoc dan file trong config
            recognizer = OnlineRecognizer(null, cfg)
            newStream()
            ready = true
            Log.d("LiveAsst", "sherpa-asr ready: $modelDir")
            true
        } catch (e: Exception) {
            Log.e("LiveAsst", "sherpa init fail", e)
            false
        }
    }

    private fun newStream() {
        val old = stream
        stream = recognizer?.createStream()
        try { old?.release() } catch (_: Exception) {}
    }

    /** Nap 100ms samples (float 16k mono). Tra ve partial text hien tai (co the null/rong). */
    @JvmStatic @Synchronized
    fun feed(samples: FloatArray): String? {
        val r = recognizer ?: return null
        val s = stream ?: return null
        s.acceptWaveform(samples, 16000)
        while (r.isReady(s)) r.decode(s)
        return r.getResult(s).text
    }

    /** Xoa stream — goi sau khi da xu ly 1 cau. */
    @JvmStatic @Synchronized
    fun reset() {
        newStream()
    }
}
