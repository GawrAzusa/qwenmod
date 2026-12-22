package me.rerere.rikkahub.ui.assistant

import android.app.assist.AssistStructure
import android.graphics.Bitmap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
    fun setTtsEnabled(enabled: Boolean)
    fun cancelListening()
    fun captureScreen(retake: Boolean)
    fun sendTextOnly()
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
    private val toolApproval: (String, Boolean) -> Unit,
    createVoice: (suspend () -> AssistantScreenPayload?) -> AssistantVoiceCoordinator,
) : GeminiAssistantSessionDriver {
    private val microphoneRequired = MutableStateFlow(false)
    private enum class ScreenChoice { RETRY, TEXT_ONLY }
    private val pendingChoice = MutableStateFlow<CompletableDeferred<ScreenChoice>?>(null)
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
        var payload = screenManager.providePayloadForTurn(shareController)
        while (payload == null && screenManager.status.value in captureFailures) {
            val choice = CompletableDeferred<ScreenChoice>()
            pendingChoice.value = choice
            val decision = try {
                choice.await()
            } finally {
                pendingChoice.value = null
            }
            if (decision == ScreenChoice.TEXT_ONLY) {
                screenManager.clear()
                break
            }
            screenManager.retake(hideOverlay)
            payload = screenManager.providePayloadForTurn(shareController)
        }
        payload
    }

    init {
        scope.launch {
            screen.map { it.screenshot }.distinctUntilChanged().collect(screenManager::setSystemAssistScreenshot)
        }
    }

    private val chatState = combine(
        combine(conversation, voice.submittedTurnId) { chat, turnId ->
            if (turnId == null || chat.userMessageId == turnId) chat
            else chat.copy(phase = AssistantPhase.IDLE, reply = emptyList(), error = null)
        },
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
                voicePhase == AssistantVoicePhase.ERROR -> AssistantPhase.IDLE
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

    override val state = combine(
        turnState, voice.audioLevel, voice.partialTranscript, voice.ttsEnabled, pendingChoice,
    ) { turn, level, partial, speaker, pending ->
        turn.copy(
            audioLevel = level,
            partialTranscript = partial,
            ttsEnabled = speaker,
            awaitingScreenDecision = pending != null,
            reply = if (pending != null) emptyList() else turn.reply,
        )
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

    override fun setTtsEnabled(enabled: Boolean) = voice.setTtsEnabled(enabled)

    override fun cancelListening() = voice.cancelListening()

    override fun captureScreen(retake: Boolean) {
        if (screenManager.status.value == ScreenCaptureStatus.CAPTURING) return
        pendingChoice.value?.let {
            it.complete(ScreenChoice.RETRY)
            return
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            screenManager.captureSingleScreen(hideOverlay, forceFresh = retake)
        }
    }

    override fun sendTextOnly() {
        pendingChoice.value?.complete(ScreenChoice.TEXT_ONLY)
    }

    override fun removeScreenshot() = screenManager.clear()

    override fun setSharing(enabled: Boolean) {
        if (enabled) shareController.startSharing() else shareController.stopSharing()
    }

    override fun send(text: String, onSent: () -> Unit) {
        voice.submitText(text, allowAttachmentOnly = screenManager.attachedScreen.value != null, onSent = onSent)
    }

    override fun stopGeneration() = voice.interruptResponse()

    override fun approve(toolCallId: String, approved: Boolean) = toolApproval(toolCallId, approved)

    override fun onHide() {
        voice.close()
        shareController.stopSharing()
        screenManager.clear()
    }
}

private val captureFailures = setOf(
    ScreenCaptureStatus.NO_PERMISSION, ScreenCaptureStatus.PROTECTED_SCREEN, ScreenCaptureStatus.CAPTURE_FAILED,
)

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
    val user = conversation.currentMessages.lastOrNull { it.role == MessageRole.USER && !it.isNoticeOnly }
    val error = started?.let { since -> errors.lastOrNull { it.conversationId == id && it.timestamp >= since } }
    GeminiAssistantUiState(
        phase = when {
            job == null -> AssistantPhase.IDLE
            parts.isEmpty() -> AssistantPhase.THINKING
            else -> AssistantPhase.STREAMING
        },
        transcript = user?.toText()?.trim().orEmpty(),
        userMessageId = user?.id,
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
