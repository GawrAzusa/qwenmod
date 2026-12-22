package me.rerere.rikkahub.ui.assistant

import android.app.assist.AssistStructure
import android.graphics.Bitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.AssistantScreenContextManager
import me.rerere.rikkahub.assistant.AssistantScreenPayload
import me.rerere.rikkahub.assistant.AssistantScreenShareController
import me.rerere.rikkahub.assistant.AssistantVoiceCoordinator
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import me.rerere.rikkahub.assistant.HideAssistantOverlay
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import me.rerere.rikkahub.data.model.pendingToolCalls
import me.rerere.rikkahub.service.ChatService
import kotlin.uuid.Uuid

/** Memory only. Receiving context never attaches, persists or sends it. */
data class AssistantScreenSnapshot(val screenshot: Bitmap? = null, val structure: AssistStructure? = null)

interface GeminiAssistantSessionDriver {
    val state: StateFlow<GeminiAssistantUiState>
    fun onShow(fromKeyguard: Boolean)
    fun onHide()
    fun listen()
    fun cancelListening()
    fun captureScreen(retake: Boolean)
    fun removeScreenshot()
    fun setSharing(enabled: Boolean)
    fun send(text: String, onSent: () -> Unit)
    fun stopGeneration()
    fun approve(toolCallId: String, approved: Boolean)

    fun interface Factory {
        fun create(
            scope: CoroutineScope,
            conversationId: Uuid,
            screen: StateFlow<AssistantScreenSnapshot>,
            hideOverlay: HideAssistantOverlay,
        ): GeminiAssistantSessionDriver
    }
}

/** The host owns the scope and the conversation reference for exactly one visible wake. */
internal class WakeSessionDriver(
    private val scope: CoroutineScope,
    screen: StateFlow<AssistantScreenSnapshot>,
    private val hideOverlay: HideAssistantOverlay,
    frameTimeoutMessage: String,
    private val screenManager: AssistantScreenContextManager,
    private val shareController: AssistantScreenShareController,
    conversation: Flow<GeminiAssistantUiState>,
    private val stopChat: () -> Unit,
    private val toolApproval: (String, Boolean) -> Unit,
    createVoice: (suspend () -> AssistantScreenPayload?) -> AssistantVoiceCoordinator,
) : GeminiAssistantSessionDriver {
    private val microphoneRequired = MutableStateFlow(false)
    private val voice = createVoice {
        // A VAD endpoint can race a retake. Do not silently submit without that attachment.
        screenManager.status.first { it != ScreenCaptureStatus.CAPTURING }
        if (screenManager.attachedScreen.value == null && shareController.isSharing.value) {
            // Consent can finish before the projection worker publishes its first frame.
            val ready = withTimeoutOrNull(5_000) {
                combine(shareController.latestFrame, shareController.isSharing) { frame, active ->
                    frame != null || !active
                }.first { it }
            }
            check(ready == true) { frameTimeoutMessage }
        }
        screenManager.providePayloadForTurn(shareController)
    }

    init {
        scope.launch {
            screen.map { it.screenshot }.distinctUntilChanged().collect(screenManager::setSystemAssistScreenshot)
        }
    }

    private val chatState = combine(
        conversation,
        screenManager.attachedScreen,
        screenManager.status,
        shareController.isSharing,
        shareController.errorMessage,
    ) { chat, attachment, status, sharing, shareError ->
        chat.copy(attachedScreen = attachment, captureStatus = status, isSharing = sharing, error =
            shareError ?: chat.error)
    }

    private val turnState = combine(
        chatState,
        voice.voicePhase,
        voice.lastUserTranscript,
        voice.errorMessage,
        microphoneRequired,
    ) { chat, voicePhase, transcript, error, permission ->
        chat.copy(
            phase = when {
                chat.generating -> chat.phase
                voicePhase == AssistantVoicePhase.SPEAKING_TTS -> AssistantPhase.SPEAKING
                voicePhase == AssistantVoicePhase.THINKING_STREAMING -> AssistantPhase.THINKING
                voicePhase == AssistantVoicePhase.CONNECTING || voicePhase == AssistantVoicePhase.LISTENING ||
                    voicePhase == AssistantVoicePhase.FINALIZING_ASR -> AssistantPhase.LISTENING
                else -> AssistantPhase.IDLE
            },
            voicePhase = voicePhase,
            microphoneRequired = permission,
            transcript = transcript.ifBlank { chat.transcript },
            error = error ?: chat.error,
        )
    }

    override val state = combine(turnState, voice.audioLevel, voice.partialTranscript) { turn, level, partial ->
        turn.copy(audioLevel = level, partialTranscript = partial)
    }.stateIn(scope, SharingStarted.Eagerly, GeminiAssistantUiState())

    override fun onShow(fromKeyguard: Boolean) {
        // FloatingWakeController has already awaited settings and the host checked the lock.
        listen()
    }

    override fun listen() {
        microphoneRequired.value = !voice.microphoneGranted()
        if (microphoneRequired.value) return
        when (voice.voicePhase.value) {
            AssistantVoicePhase.LISTENING -> voice.stopListeningAndSendNow()
            AssistantVoicePhase.SPEAKING_TTS -> {
                voice.interruptResponse()
                voice.startListening()
            }
            else -> voice.startListening()
        }
    }

    override fun cancelListening() = voice.cancelListening()

    override fun captureScreen(retake: Boolean) {
        if (screenManager.status.value == ScreenCaptureStatus.CAPTURING) return
        scope.launch { screenManager.captureSingleScreen(hideOverlay, forceFresh = retake) }
    }

    override fun removeScreenshot() = screenManager.clear()

    override fun setSharing(enabled: Boolean) {
        if (enabled) shareController.startSharing() else shareController.stopSharing()
    }

    override fun send(text: String, onSent: () -> Unit) {
        voice.submitText(text, allowAttachmentOnly = screenManager.attachedScreen.value != null, onSent = onSent)
    }

    override fun stopGeneration() {
        val owned = voice.voicePhase.value == AssistantVoicePhase.THINKING_STREAMING
        voice.interruptResponse()
        if (!owned && state.value.generating) stopChat()
    }

    override fun approve(toolCallId: String, approved: Boolean) = toolApproval(toolCallId, approved)

    override fun onHide() {
        voice.close()
        shareController.stopSharing()
        screenManager.clear()
    }
}

internal fun ChatService.assistantConversation(id: Uuid): Flow<GeminiAssistantUiState> = combine(
    getConversationFlow(id),
    getReplyMessageIdFlow(id),
    getGenerationJobStateFlow(id),
    getGenerationStartedAtFlow(id),
    errors,
) { conversation, replyId, job, started, errors ->
    val reply = replyId?.let { key ->
        conversation.getMessageNodeByMessageId(key)?.messages?.firstOrNull { it.id == key }
    }
    val parts = reply?.parts.orEmpty().assistantReplyParts()
    val error = started?.let { since -> errors.lastOrNull { it.conversationId == id && it.timestamp >= since } }
    GeminiAssistantUiState(
        phase = when {
            job == null -> AssistantPhase.IDLE
            parts.isEmpty() -> AssistantPhase.THINKING
            else -> AssistantPhase.STREAMING
        },
        transcript = conversation.currentMessages.lastOrNull {
            it.role == MessageRole.USER && !it.isNoticeOnly
        }?.toText()?.trim().orEmpty(),
        reply = parts,
        pendingTools = conversation.pendingToolCalls,
        error = error?.let { it.title ?: it.error.message ?: "回复失败" },
    )
}.flowOn(Dispatchers.Default)

internal fun List<UIMessagePart>.assistantReplyParts() = flatMap { part ->
    when (part) {
        is UIMessagePart.Text, is UIMessagePart.Image, is UIMessagePart.ServerTool -> listOf(part)
        is UIMessagePart.Tool -> listOf(part) + part.output.filterIsInstance<UIMessagePart.Image>()
        else -> emptyList()
    }
}
