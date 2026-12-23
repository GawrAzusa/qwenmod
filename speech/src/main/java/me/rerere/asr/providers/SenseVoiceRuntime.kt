package me.rerere.asr.providers

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import me.rerere.asr.ASRProviderSetting.SenseVoice
import java.io.File

internal const val SAMPLE_RATE = 16000
internal const val WINDOW = 512

internal interface SenseEngine {
    fun accept(samples: FloatArray)
    fun speaking(): Boolean
    fun nextSegment(): FloatArray?
    fun flush()
    fun decode(samples: FloatArray): String
}

// Owned exclusively by the manager under its session mutex. A VAD has per-recording history.
internal class SenseVoiceRuntime {
    private data class Key(val dir: File, val language: String, val itn: Boolean, val threads: Int)
    private var cached: Pair<Key, OfflineRecognizer>? = null

    fun release() {
        cached?.second?.release()
        cached = null
    }

    fun open(dir: File, provider: SenseVoice, verify: Boolean): NativeSenseEngine {
        val key = Key(dir, provider.language, provider.useItn, provider.numThreads.coerceIn(1, 4))
        require(key.language in listOf("auto", "zh", "en", "yue", "ja", "ko")) { "Invalid SenseVoice language" }
        require(provider.vadThreshold.isFinite()) { "Invalid VAD threshold" }
        if (verify || cached?.first != key) {
            for (file in senseFiles) {
                check(file.matches(dir.resolve(file.name))) { "${file.name}: SHA-256 mismatch" }
            }
        }
        if (cached?.first != key) {
            release()
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(
                        model = dir.resolve(senseModel.name).absolutePath,
                        language = key.language,
                        useInverseTextNormalization = key.itn,
                    ),
                    tokens = dir.resolve(senseTokens.name).absolutePath,
                    numThreads = key.threads,
                    provider = "cpu",
                ),
            )
            cached = key to OfflineRecognizer(config = config)
        }
        val vad = Vad(config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = dir.resolve(senseVad.name).absolutePath,
                threshold = provider.vadThreshold.coerceIn(0.15f, 0.85f),
                minSilenceDuration = provider.silenceDurationMs.coerceIn(400, 5000) / 1000f,
                minSpeechDuration = 0.2f,
                windowSize = WINDOW,
                maxSpeechDuration = 25f,
            ),
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
        ))
        return NativeSenseEngine(checkNotNull(cached).second, vad)
    }
}

internal class NativeSenseEngine(private val recognizer: OfflineRecognizer, private val vad: Vad) : SenseEngine {
    override fun accept(samples: FloatArray) = vad.acceptWaveform(samples)
    override fun speaking() = vad.isSpeechDetected()
    override fun flush() = vad.flush()
    override fun nextSegment(): FloatArray? {
        if (vad.empty()) return null
        return vad.front().samples.also { vad.pop() }
    }

    override fun decode(samples: FloatArray): String {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text
        } finally {
            stream.release()
        }
    }

    fun close() = vad.release()
}
