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
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import me.rerere.rikkahub.service.ChatService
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

/** One wake = one turn. Use the session's main scope; cancelling it releases the mic and playback. */
class AssistantVoiceCoordinator internal constructor(
    private val scope: CoroutineScope,
    private val hasPermission: () -> Boolean,
    private val createCapture: suspend () -> AssistantCapture,
    private val screenContextSupplier: suspend () -> AssistantScreenPayload?,
    private val send: suspend (List<UIMessagePart>) -> String?,
    private val stopGeneration: suspend () -> Unit,
    private val speak: suspend (String) -> Unit,
    private val noSpeechTimeoutMs: Long,
    private val prepare: suspend () -> Unit = {},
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
        prepare = {
            chatService.initializeConversation(conversationId)
            check(!chatService.getConversationFlow(conversationId).value.isAwaitingToolApproval) { "请先处理工具审批" }
            check(chatService.getInboxFlow(conversationId).value.messages.isEmpty()) { "请先处理排队消息" }
            check(chatService.getGenerationJobStateFlow(conversationId).first() == null) { "请先中断当前回复" }
        },
        send = { parts -> chatService.sendAssistantTurn(conversationId, parts) },
        stopGeneration = { chatService.stopGeneration(conversationId) },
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

    fun interruptResponse() {
        val generating = phase.value == AssistantVoicePhase.THINKING_STREAMING
        reset()
        if (generating) scope.launch(start = CoroutineStart.UNDISPATCHED) { stopGeneration() }
    }

    // Dismissing the voice UI must not cancel unrelated work in a retained chat.
    fun close() {
        reset()
        last.value = ""
    }

    private fun reset() {
        turn?.cancel()
        partial.value = ""
        failure.value = null
        level.value = 0f
        phase.value = AssistantVoicePhase.IDLE
    }

    private fun runTurn(typed: String?, onSent: () -> Unit = {}) {
        failure.value = null
        partial.value = ""
        val previous = turn
        val endpoint = finish
        turn = scope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.join()
                val text = typed ?: listen(endpoint).trim()
                if (typed != null || text.isNotEmpty()) {
                    phase.value = AssistantVoicePhase.THINKING_STREAMING
                    prepare()
                    val screen = screenContextSupplier()
                    currentCoroutineContext().ensureActive()
                    val parts =
                        listOfNotNull(screen?.part, text.takeIf { it.isNotEmpty() }?.let { UIMessagePart.Text(it) })
                    if (parts.isNotEmpty()) {
                        last.value = text
                        onSent()
                    }
                    val reply = if (parts.isEmpty()) null else send(parts)
                    currentCoroutineContext().ensureActive()
                    if (!reply.isNullOrBlank()) {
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

/** sendMessage installs the generation job synchronously, but has no per-item reply Deferred. */
private suspend fun ChatService.sendAssistantTurn(id: Uuid, parts: List<UIMessagePart>): String? {
    val conversation = getConversationFlow(id)
    val previous = conversation.value.currentMessages.mapTo(hashSetOf()) { it.id }
    val knownErrors = errors.value.mapTo(hashSetOf()) { it.id }
    sendMessage(id, parts)
    val job = getGenerationJobStateFlow(id).first()
    job?.join()
    if (job?.isCancelled == true || conversation.value.isAwaitingToolApproval) return null
    val replies = conversation.value.currentMessages.filter { it.id !in previous && it.role == MessageRole.ASSISTANT }
    if (replies.isEmpty()) {
        errors.value.lastOrNull { it.conversationId == id && it.id !in knownErrors }?.let {
            error(it.error.message ?: "助手回复失败")
        }
    }
    return replies.joinToString("\n") { it.toText() }
}
