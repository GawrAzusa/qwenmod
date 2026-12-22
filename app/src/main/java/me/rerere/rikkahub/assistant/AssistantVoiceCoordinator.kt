package me.rerere.rikkahub.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.VoiceTurnHandle
import me.rerere.rikkahub.ui.pages.chat.createVoiceAsr
import me.rerere.rikkahub.utils.extractQuotedContentAsText
import me.rerere.rikkahub.utils.removeBracketedContent
import me.rerere.rikkahub.utils.stripMarkdown
import me.rerere.tts.controller.TtsController
import me.rerere.tts.provider.TTSManager
import okhttp3.OkHttpClient
import kotlin.uuid.Uuid

enum class AssistantVoicePhase { IDLE, CONNECTING, LISTENING, FINALIZING_ASR, THINKING_STREAMING, SPEAKING_TTS, ERROR }

internal data class AssistantCapture(val recorder: ASRController, val serverVad: Boolean)

class AssistantVoiceCoordinator internal constructor(
    private val scope: CoroutineScope,
    private val hasPermission: () -> Boolean,
    private val createCapture: suspend () -> AssistantCapture,
    private val screenContextSupplier: suspend () -> AssistantScreenPayload?,
    private val send: (List<UIMessagePart>) -> VoiceTurnHandle,
    private val speak: suspend (String) -> Unit,
    private val noSpeechTimeoutMs: Long,
    private val checkAdmission: () -> Unit = {},
    private val autoPlay: () -> Boolean = { false },
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        conversationId: Uuid,
        chatService: ChatService,
        settingsStore: SettingsStore,
        client: OkHttpClient,
        ttsManager: TTSManager,
        screenContextSupplier: suspend () -> AssistantScreenPayload? = { null },
        noSpeechTimeoutMs: Long = 10_000,
    ) : this(
        scope = scope,
        hasPermission = {
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        },
        createCapture = {
            val provider = checkNotNull(settingsStore.awaitLoaded().getSelectedASRProvider()) { "请先配置语音识别服务" }
            AssistantCapture(
                createVoiceAsr(context.applicationContext, client, provider, assistantSession = true),
                provider.supportsServerVadVoiceMode,
            )
        },
        screenContextSupplier = screenContextSupplier,
        autoPlay = { settingsStore.settingsFlow.value.displaySetting.autoPlayTTSAfterGeneration },
        checkAdmission = { chatService.checkVoiceAdmission(conversationId) },
        send = { parts -> chatService.enqueueVoiceMessage(conversationId, parts) },
        speak = { reply ->
            val settings = settingsStore.awaitLoaded()
            val provider = settings.getSelectedTTSProvider()
            var text = reply
            if (settings.displaySetting.ttsOnlyReadQuoted) text = text.extractQuotedContentAsText() ?: text
            if (settings.displaySetting.ttsOnlyReadOutsideBrackets) text = text.removeBracketedContent() ?: text
            text = text.stripMarkdown()
            if (provider != null && text.isNotBlank()) {
                val player = TtsController(context.applicationContext, ttsManager)
                try {
                    player.setProvider(provider)
                    player.setSpeed(settings.defaultTTSPlaybackSpeed)
                    player.speak(text)
                    combine(player.isSpeaking, player.error) { speaking, error ->
                        check(error == null) { error.orEmpty() }
                        !speaking
                    }.first { it }
                } finally {
                    player.dispose()
                }
            }
        },
        noSpeechTimeoutMs = noSpeechTimeoutMs,
    )

    private val speaker = MutableStateFlow(autoPlay())
    val ttsEnabled = speaker.asStateFlow()

    fun setTtsEnabled(enabled: Boolean) {
        speaker.value = enabled
        if (!enabled && phase.value == AssistantVoicePhase.SPEAKING_TTS) reset()
    }

    private val phase = MutableStateFlow(AssistantVoicePhase.IDLE)
    val voicePhase = phase.asStateFlow()
    private val partial = MutableStateFlow("")
    val partialTranscript = partial.asStateFlow()
    private val last = MutableStateFlow("")
    val lastUserTranscript = last.asStateFlow()
    private val level = MutableStateFlow(0f)
    val audioLevel = level.asStateFlow()
    private val failure = MutableStateFlow<String?>(null)
    val errorMessage = failure.asStateFlow()
    private var turn: Job? = null
    private var inFlightTurn: VoiceTurnHandle? = null
    private val submitted = MutableStateFlow<Uuid?>(null)
    val submittedTurnId = submitted.asStateFlow()
    private var finish = MutableStateFlow<Endpoint?>(null)
    private enum class Endpoint { SERVER, FLUSH, EMPTY }

    fun microphoneGranted() = hasPermission()

    fun startListening() {
        if (turn?.isActive == true) return
        phase.value = AssistantVoicePhase.CONNECTING
        finish = MutableStateFlow(null)
        runTurn(null)
    }

    fun retry() = startListening()

    fun stopListeningAndSendNow() {
        if (phase.value == AssistantVoicePhase.LISTENING) finish.value = Endpoint.FLUSH
    }

    fun submitText(text: String, allowAttachmentOnly: Boolean = false, onSent: () -> Unit = {}) {
        if (text.isBlank() && !allowAttachmentOnly) return
        if (phase.value == AssistantVoicePhase.SPEAKING_TTS) reset()
        cancelListening()
        if (turn?.isActive == true) return
        phase.value = AssistantVoicePhase.THINKING_STREAMING
        runTurn(text.trim(), onSent)
    }

    fun cancelListening() {
        when (phase.value) {
            AssistantVoicePhase.CONNECTING, AssistantVoicePhase.LISTENING,
            AssistantVoicePhase.FINALIZING_ASR, AssistantVoicePhase.ERROR -> reset()
            else -> Unit
        }
    }

    fun interruptResponse() = reset()

    // Dismissing the voice UI must not cancel unrelated work in a retained chat.
    fun close() {
        reset()
        last.value = ""
    }

    private fun reset() {
        val owned = inFlightTurn
        inFlightTurn = null
        turn?.cancel()
        owned?.cancel()
        partial.value = ""
        failure.value = null
        level.value = 0f
        phase.value = AssistantVoicePhase.IDLE
    }

    private fun runTurn(typed: String?, onSent: () -> Unit = {}) {
        failure.value = null
        partial.value = ""
        submitted.value = null
        val previous = turn
        val endpoint = finish
        turn = scope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.join()
                val text = typed ?: listen(endpoint).trim()
                if (typed != null || text.isNotEmpty()) {
                    phase.value = AssistantVoicePhase.THINKING_STREAMING
                    last.value = text
                    val handle = enqueue(text)
                    val reply = if (handle == null) null else {
                        inFlightTurn = handle
                        submitted.value = handle.turnId
                        onSent()
                        try {
                            handle.completion.await()
                        } catch (e: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            null // Only the owned generation was cancelled, not the wake scope.
                        } finally {
                            // The host may cancel the wake scope directly, without an explicit interrupt.
                            if (!isActive && inFlightTurn === handle) handle.cancel()
                            inFlightTurn = null
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (!reply.isNullOrBlank() && speaker.value && (typed == null || autoPlay())) {
                        phase.value = AssistantVoicePhase.SPEAKING_TTS
                        speak(reply)
                    }
                }
                phase.value = AssistantVoicePhase.IDLE
            } catch (e: Exception) {
                if (e is CancellationException && !isActive) throw e
                failure.value = if (e is TimeoutCancellationException) "语音识别超时，请重试" else e.message ?: "语音会话失败"
                phase.value = AssistantVoicePhase.ERROR
            }
        }
        turn?.start()
    }

    private suspend fun enqueue(text: String): VoiceTurnHandle? {
        checkAdmission()
        val screen = screenContextSupplier()
        val handle = try {
            currentCoroutineContext().ensureActive()
            val parts = listOfNotNull(screen?.part, text.takeIf { it.isNotEmpty() }?.let { UIMessagePart.Text(it) })
            if (parts.isEmpty()) return null
            send(parts)
        } catch (e: Exception) {
            screen?.rollback?.invoke()
            throw e
        }
        screen?.commit?.invoke()
        return handle
    }

    private suspend fun listen(endpoint: MutableStateFlow<Endpoint?>): String {
        check(hasPermission()) { "请在系统设置中允许麦克风权限" }
        val (recorder, serverVad) = createCapture()
        try {
            recorder.start {}
            withTimeout(15_000) {
                recorder.state.first { state ->
                    state.checkError()
                    state.status != ASRStatus.Connecting
                }
            }
            phase.value = AssistantVoicePhase.LISTENING
            val end = withTimeout(120_000) { awaitEndpoint(recorder, serverVad, endpoint) }
            if (end == Endpoint.EMPTY) return ""
            phase.value = AssistantVoicePhase.FINALIZING_ASR
            level.value = 0f
            if (end == Endpoint.SERVER) recorder.pauseCapture() else recorder.stop()
            return withTimeout(if (serverVad) 15_000L else 60_000L) {
                val final = recorder.state.first { state ->
                    state.checkError()
                    partial.value = state.transcript
                    if (end == Endpoint.SERVER) {
                        check(state.voiceTurn.isComplete || state.status == ASRStatus.Listening) { "语音识别提前断开" }
                        state.voiceTurn.isComplete
                    } else {
                        state.status == ASRStatus.Idle || state.voiceTurn.isComplete
                    }
                }
                final.voiceTurn.finalText ?: final.transcript
            }
        } finally {
            recorder.dispose()
            level.value = 0f
            partial.value = ""
        }
    }

    private suspend fun awaitEndpoint(
        recorder: ASRController,
        serverVad: Boolean,
        endpoint: MutableStateFlow<Endpoint?>,
    ): Endpoint = coroutineScope {
        val idle = launch {
            delay(noSpeechTimeoutMs)
            endpoint.compareAndSet(null, Endpoint.EMPTY)
        }
        var silence: Job? = null
        var heard = false
        try {
            combine(recorder.state, endpoint) { state, request ->
                state.checkError()
                check(state.status == ASRStatus.Listening || state.voiceTurn.isComplete) { "语音识别已断开" }
                partial.value = state.transcript
                // All six speech adapters already compute normalized PCM RMS (-60..0 dB).
                val rms = state.amplitudes.lastOrNull()?.coerceIn(0f, 1f) ?: 0f
                level.value = rms
                if (state.voiceTurn.itemId != null || state.transcript.isNotBlank() || (!serverVad && rms > 0.32f)) {
                    heard = true
                    idle.cancel()
                }
                if (!serverVad && heard) {
                    if (rms > 0.32f) {
                        silence?.cancel()
                        silence = null
                    } else if (silence == null) {
                        silence = launch {
                            delay(900)
                            endpoint.compareAndSet(null, Endpoint.FLUSH)
                        }
                    }
                }
                if (serverVad && state.voiceTurn.speechEnded) Endpoint.SERVER else request
            }.first { it != null }!!
        } finally {
            idle.cancel()
            silence?.cancel()
        }
    }
}

private fun ASRState.checkError() {
    check(errorMessage == null && status != ASRStatus.Error) { errorMessage ?: "语音识别失败" }
}
