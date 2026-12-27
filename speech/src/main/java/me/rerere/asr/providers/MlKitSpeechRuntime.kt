package me.rerere.asr.providers

import android.os.Build
import me.rerere.common.android.RedactedLog
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.audio.AudioSource
import com.google.mlkit.genai.speechrecognition.SpeechRecognition
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import com.google.mlkit.genai.speechrecognition.speechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.speechRecognizerRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.asr.ASRProviderSetting.AndroidOnDevice
import java.io.Closeable
import java.util.Locale
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal const val ASR_TAG = "AndroidOnDeviceASR"

sealed interface AndroidOnDeviceModelStatus {
    data class AdvancedReady(val locale: String) : AndroidOnDeviceModelStatus
    data class BasicReady(val locale: String) : AndroidOnDeviceModelStatus
    data class Preparing(val locale: String, val bytesDownloaded: Long?) : AndroidOnDeviceModelStatus
    enum class Fallback : AndroidOnDeviceModelStatus { Disabled, Unsupported, DownloadRequired, Unavailable }
}

internal interface MlKitSpeechClient : Closeable {
    suspend fun checkStatus(): Int
    fun download(): Flow<DownloadStatus>
    suspend fun warmup()
    fun responses(): Flow<SpeechRecognizerResponse>
    suspend fun stop()
}

private class DeviceSpeechClient(language: Locale, engine: LocalEngine) : MlKitSpeechClient {
    private val client = SpeechRecognition.getClient(speechRecognizerOptions {
        locale = language
        preferredMode = if (engine == LocalEngine.Advanced) SpeechRecognizerOptions.Mode.MODE_ADVANCED
        else SpeechRecognizerOptions.Mode.MODE_BASIC
    })

    override suspend fun checkStatus() = client.checkStatus()
    override fun download() = client.download()
    override suspend fun warmup() = client.warmup()
    override suspend fun stop() = client.stopRecognition()
    override fun close() = client.close()

    // One mic per collection, never cached with the AICore channel.
    override fun responses() = flow {
        AudioSource.fromMic().use { mic ->
            emitAll(client.startRecognition(speechRecognizerRequest { audioSource = mic }))
        }
    }
}

internal suspend fun modelReady(
    status: Int,
    autoDownload: Boolean,
    recheck: suspend () -> Int = { FeatureStatus.UNAVAILABLE },
    download: () -> Flow<DownloadStatus>,
): Boolean {
    when (status) {
        FeatureStatus.AVAILABLE -> return true
        FeatureStatus.DOWNLOADABLE -> if (!autoDownload) return false
        FeatureStatus.DOWNLOADING -> Unit // Join a download that is already in progress.
        else -> return false
    }
    val result = download().firstOrNull {
        it is DownloadStatus.DownloadCompleted || it is DownloadStatus.DownloadFailed
    }
    if (result != null) return result is DownloadStatus.DownloadCompleted
    // Some services finish the observer flow before the system download finishes.
    var current = recheck()
    while (current == FeatureStatus.DOWNLOADING) {
        delay(1_000)
        current = recheck()
    }
    return current == FeatureStatus.AVAILABLE
}

/** The process owns preparation; a timed-out or cancelled wake only stops waiting. */
internal class MlKitSpeechRuntime(
    private val scope: CoroutineScope,
    private val create: (Locale, LocalEngine) -> MlKitSpeechClient,
) {
    private data class Key(val locale: Locale, val engine: LocalEngine)
    private class Entry {
        val microphone = Mutex()
        var users = 0
        var client: MlKitSpeechClient? = null
        var warmed = false
        @Volatile var bytes: Long? = null
        lateinit var preparation: Deferred<AndroidOnDeviceModelStatus>
        val needsCheck get() = !::preparation.isInitialized || preparation.isCompleted
    }

    private val cache = LinkedHashMap<Key, Entry>(4, 0.75f, true)

    // Only idle clients can be replaced. A preparation may outlive all its waiters.
    private fun trim() {
        val idle = cache.entries.filter { it.value.users == 0 && it.value.preparation.isCompleted }
        for ((key, entry) in idle.filterNot { it.value.warmed } + idle.filter { it.value.warmed }.dropLast(2)) {
            cache.remove(key)
            runCatching { entry.client?.close() }.onFailure { warn("Close $key", it) }
        }
    }

    private fun acquire(key: Key, autoDownload: Boolean): Entry = synchronized(cache) {
        val entry = cache.getOrPut(key) { Entry() }
        if (entry.users++ == 0 && entry.needsCheck) {
            entry.preparation = scope.async { prepare(key, entry, autoDownload) }
            entry.preparation.invokeOnCompletion { synchronized(cache) { trim() } }
        }
        entry
    }

    private suspend fun prepare(key: Key, entry: Entry, autoDownload: Boolean): AndroidOnDeviceModelStatus {
        val tag = key.locale.toLanguageTag()
        val label = "${key.engine} · $tag"
        val wasWarm = entry.warmed
        entry.warmed = false
        entry.bytes = null
        try {
            val client = entry.client ?: create(key.locale, key.engine).also { entry.client = it }
            suspend fun status() = withTimeoutOrNull(4_000L) { client.checkStatus() }
                ?: error("Status check timed out")
            val initial = status()
            if (initial == FeatureStatus.DOWNLOADABLE && !autoDownload) {
                warn("$label: automatic model download disabled")
                return AndroidOnDeviceModelStatus.Fallback.DownloadRequired
            }
            val ready = withTimeoutOrNull(600_000L) {
                modelReady(initial, autoDownload, ::status) {
                    entry.bytes = 0L
                    client.download().onEach {
                        if (it is DownloadStatus.DownloadProgress) entry.bytes = it.totalBytesDownloaded
                    }
                }
            }
            check(ready == true) { "Model unavailable or download failed (status=$initial)" }
            entry.bytes = null
            if (!wasWarm || initial != FeatureStatus.AVAILABLE) {
                check(withTimeoutOrNull(30_000L) { client.warmup() } != null) { "Warmup timed out" }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) RedactedLog.i(ASR_TAG, "Prewarmed $label")
            }
            entry.warmed = true
            return if (key.engine == LocalEngine.Advanced) AndroidOnDeviceModelStatus.AdvancedReady(tag)
            else AndroidOnDeviceModelStatus.BasicReady(tag)
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            warn("$label: preparation failed", e)
            return AndroidOnDeviceModelStatus.Fallback.Unavailable
        }
    }

    suspend fun select(
        engine: LocalEngine,
        language: Locale,
        autoDownload: Boolean,
        waitMs: Long,
        started: TimeMark = TimeSource.Monotonic.markNow(),
        // False means the stream rejected this candidate before any speech was heard.
        recognize: (suspend (Locale, MlKitSpeechClient) -> Boolean)? = null,
    ): AndroidOnDeviceModelStatus {
        var fallback = AndroidOnDeviceModelStatus.Fallback.Unavailable
        for (locale in mlKitCandidateLocales(language)) {
            val remaining = waitMs - started.elapsedNow().inWholeMilliseconds
            if (remaining <= 0L) {
                warn("$engine: no startup time left, falling back")
                break
            }
            val entry = acquire(Key(locale, engine), autoDownload)
            try {
                val result = withTimeoutOrNull(remaining) { entry.preparation.await() }
                    ?: return AndroidOnDeviceModelStatus.Preparing(locale.toLanguageTag(), entry.bytes)
                if (result is AndroidOnDeviceModelStatus.Fallback) {
                    if (result == AndroidOnDeviceModelStatus.Fallback.DownloadRequired) fallback = result
                    continue
                }
                if (recognize != null) {
                    val accepted = entry.microphone.withLock {
                        recognize(locale, checkNotNull(entry.client))
                    }
                    if (!accepted) continue
                }
                return result
            } finally {
                synchronized(cache) {
                    entry.users--
                    trim()
                }
            }
        }
        return fallback
    }
}

internal fun warn(message: String, error: Throwable? = null) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) RedactedLog.w(ASR_TAG, message, error)
}

internal val speechRuntime = MlKitSpeechRuntime(CoroutineScope(SupervisorJob() + Dispatchers.IO), ::DeviceSpeechClient)

suspend fun prepareAndroidOnDeviceModel(provider: AndroidOnDevice): AndroidOnDeviceModelStatus {
    if (!provider.preferGenAi) return AndroidOnDeviceModelStatus.Fallback.Disabled
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return AndroidOnDeviceModelStatus.Fallback.Unsupported
    val locale = recognitionLocale(provider.language)
    var fallback = AndroidOnDeviceModelStatus.Fallback.Unavailable
    for (engine in listOf(LocalEngine.Advanced, LocalEngine.Basic)) {
        val result = speechRuntime.select(engine, locale, provider.autoDownloadModel, waitMs = 4_500L)
        if (result !is AndroidOnDeviceModelStatus.Fallback) return result
        if (result == AndroidOnDeviceModelStatus.Fallback.DownloadRequired) fallback = result
    }
    return fallback
}
