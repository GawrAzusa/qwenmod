package me.rerere.asr.providers

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import me.rerere.common.android.RedactedLog
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.asr.ASRController
import me.rerere.asr.ASRProviderSetting.AndroidOnDevice
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.ASRVoiceTurn
import me.rerere.asr.appendAmplitude
import java.util.Locale
import kotlin.time.TimeSource

// 停止后等识别器交出最后结果的时间；不给中间结果的识别器要靠它才能留下最后一句
// 到时 hasUnfinishedText 仍成立就继续等，由 listen 的期限报错
private const val FINAL_DRAIN_MS = 5_000L

internal fun recognitionLocale(language: String): Locale =
    Locale.forLanguageTag(language.trim().replace('_', '-')).takeIf { it.language.isNotEmpty() }
        ?: Locale.getDefault()

private val regionalTags = mapOf(
    "en" to "en-US", "ja" to "ja-JP", "ko" to "ko-KR", "fr" to "fr-FR", "de" to "de-DE",
    "es" to "es-ES", "it" to "it-IT", "pt" to "pt-BR", "ru" to "ru-RU", "hi" to "hi-IN",
)

internal fun mlKitCandidateLocales(locale: Locale): List<Locale> {
    val language = locale.language.lowercase(Locale.ROOT)
    val country = locale.country.uppercase(Locale.ROOT)
    val regional = regionalTags[language]
    return when {
        language == "yue" || language == "zh" && (country == "HK" || country == "MO") ->
            listOf(Locale.forLanguageTag("yue-Hant-HK"), Locale.forLanguageTag("cmn-Hant-TW"), locale)
        language == "zh" || language == "cmn" ->
            if (locale.script.equals("Hant", ignoreCase = true) || country == "TW") {
                listOf(Locale.forLanguageTag("cmn-Hant-TW"), locale)
            } else {
                listOf(Locale.forLanguageTag("cmn-Hans-CN"), Locale.forLanguageTag("zh-CN"))
            }
        country.isEmpty() && regional != null -> listOf(Locale.forLanguageTag(regional), locale)
        else -> listOf(locale)
    }.distinct()
}

internal enum class LocalEngine { Advanced, Basic, OnDevice, System }

internal fun AndroidOnDevice.engines(sdk: Int) = buildList {
    if (sdk >= Build.VERSION_CODES.S) {
        if (preferGenAi) {
            add(LocalEngine.Advanced)
            add(LocalEngine.Basic)
        }
        if (preferOfflineFallback) add(LocalEngine.OnDevice)
    }
    add(LocalEngine.System)
}

class AndroidOnDeviceASRController internal constructor(
    private val engines: List<LocalEngine>,
    private val hasPermission: () -> Boolean,
    private val recognize: suspend LocalCapture.(LocalEngine) -> Unit,
    private val onFinished: () -> Unit = {},
) : ASRController {
    constructor(
        context: Context,
        provider: AndroidOnDevice,
        singleTurn: Boolean = false,
        onFinished: () -> Unit = {},
    ) : this(
        engines = provider.engines(Build.VERSION.SDK_INT),
        hasPermission = { context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
        recognize = { engine ->
            val locale = recognitionLocale(provider.language)
            val silenceDurationMs = provider.silenceDurationMs.coerceIn(400, 5_000).toLong()
            when (engine) {
                LocalEngine.Advanced, LocalEngine.Basic -> recognizeWithMlKit(
                    engine, locale, provider.autoDownloadModel, singleTurn, silenceDurationMs,
                )
                LocalEngine.OnDevice, LocalEngine.System -> recognizeWithAndroid(
                    context.applicationContext, engine, locale, provider.preferOfflineFallback,
                    singleTurn, silenceDurationMs,
                )
            }
        },
        onFinished = onFinished,
    )

    private val scope = CoroutineScope(Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(ASRState(isAvailable = true))
    override val state = mutableState.asStateFlow()
    private var recording: Job? = null
    private var capture: LocalCapture? = null

    override fun start(onTranscriptChange: (String) -> Unit) {
        // Both voice consumers inspect status immediately, even when called off the main thread.
        val previous = state.value
        if (!scope.isActive || previous.isRecording) return
        val connecting = ASRState(status = ASRStatus.Connecting, isAvailable = true)
        if (!mutableState.compareAndSet(previous, connecting)) return
        recording = scope.launch {
            val session = LocalCapture(mutableState, onTranscriptChange)
            capture = session
            try {
                check(hasPermission()) { "Microphone permission is required" }
                for (engine in engines) {
                    try {
                        session.recognize(engine)
                        currentCoroutineContext().ensureActive()
                        check(state.value.voiceTurn.isComplete || session.stopping && state.value.voiceTurn.itemId == null) {
                            "Speech recognition ended without a final result"
                        }
                        break
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        warn("$engine failed: ${e.javaClass.simpleName}")
                        // Never reopen a microphone after speech, a stop request or a permission failure.
                        if (e is SecurityException || session.stopping || state.value.voiceTurn.itemId != null ||
                            engine == LocalEngine.System
                        ) throw e
                    }
                }
                mutableState.value = state.value.copy(status = ASRStatus.Idle)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                mutableState.value = state.value.copy(
                    status = ASRStatus.Error,
                    errorMessage = e.message ?: "Failed to initialize ASR session",
                )
            } finally {
                capture = null
                onFinished()
            }
        }
    }

    override fun pauseCapture() = finish(pause = true)
    override fun stop() = finish(pause = false)

    private fun finish(pause: Boolean) {
        scope.launch {
            val session = capture ?: return@launch
            if (session.stopping) return@launch
            if (!session.listening) {
                session.requestStop()
                recording?.cancelAndJoin()
                mutableState.value = state.value.copy(status = ASRStatus.Idle)
            } else {
                // A paused voice consumer still requires Listening until the final text arrives.
                if (!pause) mutableState.value = state.value.copy(status = ASRStatus.Stopping)
                session.requestStop()
            }
        }
    }

    override fun dispose() {
        scope.cancel()
        mutableState.value = state.value.copy(status = ASRStatus.Idle, isAvailable = false)
    }
}

/** A fresh capture per start. Android callbacks and ML Kit collection both run on Main. */
internal class LocalCapture(
    private val state: MutableStateFlow<ASRState>,
    private val onTranscriptChange: (String) -> Unit,
) {
    val setupStarted = TimeSource.Monotonic.markNow()
    private val stopRequested = CompletableDeferred<Unit>()
    val stopping get() = stopRequested.isCompleted
    var listening = false
        private set
    private var committed = ""
    private var committedTurn = ASRVoiceTurn()
    val hasCommitted get() = committed.isNotEmpty()
    val hasPartial get() = state.value.transcript != committed

    /** 单轮模式下已有确认的句子，后面也没有新内容，这时停止不用再等识别器 */
    fun isTurnSettled(singleTurn: Boolean) = singleTurn && hasCommitted && !hasPartial

    /** 停止时还有没确认的半句，又没有别的句子能算作这一轮的结果：要保留文字并报错，不能当作正常结束 */
    fun hasUnfinishedText(singleTurn: Boolean) = hasPartial && !(singleTurn && hasCommitted)

    private var segment = 1
    private val id get() = "local-$segment"

    fun requestStop() { stopRequested.complete(Unit) }

    suspend fun listen(stop: suspend () -> Unit, stream: suspend () -> Unit) = coroutineScope {
        listening = true
        state.value = state.value.copy(status = ASRStatus.Listening)
        val stopper = launch {
            stopRequested.await()
            withTimeoutOrNull(14_000) {
                stop()
                awaitCancellation()
            }
            error("Timed out waiting for final ASR result")
        }
        try {
            stream()
        } finally {
            listening = false
            stopper.cancel()
        }
    }

    fun level(value: Float) {
        state.value = state.value.copy(amplitudes = state.value.amplitudes.appendAmplitude(value.coerceIn(0f, 1f)))
    }

    fun begin() {
        val current = state.value.voiceTurn
        val turn = if (current.isComplete) {
            segment++
            ASRVoiceTurn()
        } else current
        state.value = state.value.copy(voiceTurn = turn.started(id))
    }

    fun end() {
        state.value = state.value.copy(voiceTurn = state.value.voiceTurn.stopped(id))
    }

    fun text(value: String, final: Boolean, deferEndpoint: Boolean = false) {
        val text = value.trim()
        if (text.isEmpty()) return
        begin()
        val transcript = if (hasCommitted) "$committed $text" else text
        val turn = state.value.voiceTurn
        if (final) {
            committed = transcript
            committedTurn = if (deferEndpoint) turn else turn.stopped(id).completed(id, text)
        }
        state.value = state.value.copy(transcript = transcript, voiceTurn = if (final) committedTurn else turn)
        onTranscriptChange(transcript)
    }

    fun discardPartial() {
        if (!hasPartial) return
        state.value = state.value.copy(transcript = committed, voiceTurn = committedTurn)
        onTranscriptChange(committed)
    }

    // A recognizer's final segment need not be the end of the user's turn. Keep the
    // deadline outside individual listens, so re-arming never extends the pause.
    suspend fun collectSegments(
        singleTurn: Boolean,
        silenceDurationMs: Long,
        stream: suspend CoroutineScope.(report: (String, Boolean) -> Unit, unmatched: () -> Unit) -> Unit,
    ) = coroutineScope {
        val reader = launch {
            var silence: Job? = null
            fun armSilence() {
                if (!singleTurn || !hasCommitted || stopping) return
                silence = launch {
                    delay(silenceDurationMs)
                    requestStop()
                }
            }
            stream({ value, final ->
                if (value.isNotBlank()) {
                    silence?.cancel()
                    text(value, final, deferEndpoint = singleTurn)
                    if (final) armSilence()
                }
            }, {
                // An unmatched partial cancelled the deadline. Silent restarts must not reset it.
                if (hasPartial) {
                    discardPartial()
                    armSilence()
                }
            })
            silence?.cancel()
        }
        val stopReader = launch {
            stopRequested.await()
            // 没有中间结果不代表没有声音，先让识别器收尾，正在说的半句才不会丢
            if (!isTurnSettled(singleTurn)) withTimeoutOrNull(FINAL_DRAIN_MS) { reader.join() }
            if (!hasUnfinishedText(singleTurn)) reader.cancel()
        }
        try {
            reader.join()
        } finally {
            stopReader.cancel()
        }
        if (singleTurn && hasCommitted) {
            discardPartial()
            end()
            state.value = state.value.copy(voiceTurn = state.value.voiceTurn.completed(id, committed))
        }
    }
}

private suspend fun LocalCapture.recognizeWithMlKit(
    engine: LocalEngine,
    language: Locale,
    autoDownload: Boolean,
    singleTurn: Boolean,
    silenceDurationMs: Long,
) {
    // Share the startup budget across all locales and modes (voice connects within 15 s).
    val result = speechRuntime.select(
        engine, language, autoDownload, waitMs = if (singleTurn) 8_000L else 45_000L, started = setupStarted,
    ) { locale, client ->
        RedactedLog.i(ASR_TAG, "Selected $engine · ${locale.toLanguageTag()}")
        try {
            listen(stop = {
                try {
                    client.stop()
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (hasUnfinishedText(singleTurn)) throw e
                    warn("$engine · ${locale.toLanguageTag()}: already closed when stopping", e)
                }
            }) {
                collectResponses(client.responses(), singleTurn, silenceDurationMs)
            }
            true
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is SecurityException || stopping || hasPartial || hasCommitted) throw e
            warn("$engine · ${locale.toLanguageTag()}: stream failed before speech, trying next candidate", e)
            false
        }
    }
    when (result) {
        is AndroidOnDeviceModelStatus.Preparing -> {
            warn("$engine · ${result.locale}: wake budget exhausted; preparation continues in background")
            error("Speech model not ready yet")
        }
        is AndroidOnDeviceModelStatus.Fallback -> error("Speech model unavailable: $result")
        else -> Unit
    }
}

internal suspend fun LocalCapture.collectResponses(
    responses: Flow<SpeechRecognizerResponse>,
    singleTurn: Boolean,
    silenceDurationMs: Long = 1_800L,
) = collectSegments(singleTurn, silenceDurationMs) { report, unmatched ->
    // Retry one instant empty stream, but don't loop on a broken recognizer.
    var retriedEmpty = false
    var listened = false
    val warmup = launch(start = CoroutineStart.UNDISPATCHED) {
        delay(300)
        listened = true
    }
    try {
        while (!stopping) {
            responses.firstOrNull { response ->
                when (response) {
                    is SpeechRecognizerResponse.AudioLevelResponse -> level(response.audioLevel / 100f)
                    is SpeechRecognizerResponse.PartialTextResponse -> report(response.text, false)
                    is SpeechRecognizerResponse.FinalTextResponse -> {
                        report(response.text, true)
                        if (response.text.isNotBlank() && (stopping || singleTurn && silenceDurationMs == 0L)) {
                            return@firstOrNull true
                        }
                    }
                    is SpeechRecognizerResponse.ErrorResponse -> throw response.e
                    is SpeechRecognizerResponse.CompletedResponse -> return@firstOrNull true
                }
                listened = true
                false
            }
            if (stopping || hasCommitted && singleTurn && silenceDurationMs == 0L) break
            if (!listened) {
                check(!retriedEmpty) { "Speech recognition ended without a final result" }
                retriedEmpty = true
            }
            unmatched()
            delay(100)
        }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        val mustReport = if (stopping) hasUnfinishedText(singleTurn) else !hasCommitted
        if (mustReport) throw e
        warn("ML Kit stream ended after a final segment or a stop; keeping committed speech", e)
    } finally {
        warmup.cancel()
    }
}

// null denotes a busy recognizer; an empty string is a completed listen without a match.
internal suspend fun LocalCapture.collectAndroidResults(
    engine: LocalEngine,
    singleTurn: Boolean,
    silenceDurationMs: Long,
    startListening: suspend (partial: (String) -> Unit) -> String?,
) = collectSegments(singleTurn, silenceDurationMs) { report, _ ->
    var busyRetries = 0
    while (!stopping) {
        val result = try {
            startListening { report(it, false) }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (!stopping || hasUnfinishedText(singleTurn)) throw e
            warn("$engine: failed while stopping; keeping committed speech", e)
            ""
        }
        if (result.isNullOrBlank()) {
            // 没认出来和报错一样处理：带着半句退出，外层会报没有最终结果
            if (stopping && hasUnfinishedText(singleTurn)) break
            discardPartial()
            if (stopping || singleTurn && hasCommitted) break
            busyRetries = if (result == null) busyRetries + 1 else 0
            check(busyRetries <= 3) { "Android speech recognition error: ${SpeechRecognizer.ERROR_RECOGNIZER_BUSY}" }
            delay(100)
        } else {
            busyRetries = 0
            report(result, true)
            // System recognizers may beep every time startListening is called.
            if (singleTurn && engine == LocalEngine.System) break
        }
    }
}

private suspend fun LocalCapture.recognizeWithAndroid(
    context: Context,
    engine: LocalEngine,
    locale: Locale,
    offline: Boolean,
    singleTurn: Boolean,
    silenceDurationMs: Long,
) {
    val recognizer = if (engine == LocalEngine.OnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        check(SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) { "On-device speech recognition unavailable" }
        SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
    } else {
        check(SpeechRecognizer.isRecognitionAvailable(context)) { "Android speech recognition unavailable" }
        SpeechRecognizer.createSpeechRecognizer(context)
    }
    try {
        RedactedLog.i(ASR_TAG, "Selected $engine · ${locale.toLanguageTag()}")
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale.toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, offline)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 25_000L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceDurationMs)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silenceDurationMs)
        listen(stop = { if (!isTurnSettled(singleTurn)) recognizer.stopListening() }) {
            collectAndroidResults(engine, singleTurn, silenceDurationMs) { partial ->
                recognizer.listenOnce(intent, partial, ::level)
            }
        }
    } finally {
        recognizer.destroy()
    }
}

private suspend fun SpeechRecognizer.listenOnce(
    intent: Intent,
    partial: (String) -> Unit,
    level: (Float) -> Unit,
): String? {
    val result = CompletableDeferred<String?>()
    setRecognitionListener(object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onEndOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) { if (result.isActive) level(rmsdB / 10f) }
        override fun onPartialResults(partialResults: Bundle?) {
            if (result.isActive) partial(partialResults.bestText())
        }
        override fun onResults(results: Bundle?) { result.complete(results.bestText()) }
        override fun onError(error: Int) {
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> result.complete("")
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> result.complete(null)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    result.completeExceptionally(SecurityException("Microphone permission is required"))
                else -> result.completeExceptionally(IllegalStateException("Android speech recognition error: $error"))
            }
        }
    })
    try {
        startListening(intent)
        return result.await()
    } finally {
        if (result.isActive) {
            result.cancel()
            cancel()
        }
    }
}

private fun Bundle?.bestText() = this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
