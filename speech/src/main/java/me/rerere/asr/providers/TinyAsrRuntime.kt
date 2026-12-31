package me.rerere.asr.providers

import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import me.rerere.asr.ASRProviderSetting.TinyAsr
import org.json.JSONArray
import java.io.File

internal object TinyAsrNative {
    init {
        System.loadLibrary("tinyasr_jni")
    }

    @JvmStatic external fun nativeVersion(): Int
    @JvmStatic external fun nativeLoad(asrPath: String, vadPath: String, threads: Int): Long
    @JvmStatic external fun nativeFree(handle: Long)
    @JvmStatic external fun nativeDecodeJson(handle: Long, language: String, pcm: FloatArray, beam: Int): ByteArray

    fun decodeText(handle: Long, language: String, samples: FloatArray, beam: Int = 4): String {
        val bytes = nativeDecodeJson(handle, language, samples, beam)
        if (bytes.isEmpty()) return ""
        val json = String(bytes, Charsets.UTF_8)
        if (json.isBlank() || json == "[]") return ""
        val array = JSONArray(json)
        var result = ""
        for (i in 0 until array.length()) {
            val text = array.optJSONObject(i)?.optString("text").orEmpty().trim()
            if (text.isNotEmpty()) result = joinSenseText(result, text)
        }
        return result
    }
}

internal class TinyAsrRuntime {
    private data class Key(val dir: File, val language: String, val threads: Int)
    private var cached: Pair<Key, Long>? = null

    fun release() {
        cached?.second?.let { handle ->
            runCatching { TinyAsrNative.nativeFree(handle) }
        }
        cached = null
    }

    fun open(dir: File, provider: TinyAsr, verify: Boolean): TinyAsrEngine {
        val spec = tinyAsrSpec(provider.language)
        val key = Key(dir, spec.code, provider.numThreads.coerceIn(1, 4))
        require(provider.vadThreshold.isFinite()) { "Invalid VAD threshold" }
        if (verify || cached?.first != key) {
            for (file in tinyAsrFiles(spec)) {
                check(file.matches(dir.resolve(file.name))) { "${file.name}: SHA-256 mismatch" }
            }
        }
        if (cached?.first != key) {
            release()
            val handle = TinyAsrNative.nativeLoad(
                dir.resolve(spec.modelName).absolutePath,
                dir.resolve(tinyAsrVad.name).absolutePath,
                key.threads,
            )
            check(handle != 0L) { "TinyASR native load failed" }
            cached = key to handle
        }
        val vad = Vad(config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = dir.resolve(tinyAsrSherpaVad.name).absolutePath,
                threshold = provider.vadThreshold.coerceIn(0.15f, 0.85f),
                minSilenceDuration = provider.silenceDurationMs.coerceIn(400, 5000) / 1000f,
                minSpeechDuration = 0.2f,
                windowSize = WINDOW,
                maxSpeechDuration = 25f,
            ),
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
        ))
        return TinyAsrEngine(checkNotNull(cached).second, spec.code, vad)
    }
}

internal class TinyAsrEngine(
    private val handle: Long,
    private val language: String,
    private val vad: Vad,
) : SenseEngine {
    override fun accept(samples: FloatArray) = vad.acceptWaveform(samples)
    override fun speaking() = vad.isSpeechDetected()
    override fun flush() = vad.flush()
    override fun nextSegment(): FloatArray? {
        if (vad.empty()) return null
        return vad.front().samples.also { vad.pop() }
    }

    override fun decode(samples: FloatArray): String {
        if (samples.isEmpty()) return ""
        return TinyAsrNative.decodeText(handle, language, samples, beam = 4)
    }

    fun close() = vad.release()
}
