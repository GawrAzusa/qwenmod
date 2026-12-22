package me.rerere.rikkahub.ui.assistant

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import me.rerere.rikkahub.assistant.AttachedScreenSnapshot
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import kotlin.uuid.Uuid

internal enum class AssistantMode { LISTENING_CAPSULE, EXPANDED_CARD, MINIMIZED_PILL }

internal data class AssistantPanel(
    val mode: AssistantMode = AssistantMode.LISTENING_CAPSULE,
    val keyboard: Boolean = false,
    private val previous: AssistantMode = AssistantMode.LISTENING_CAPSULE,
) {
    fun expand() = copy(mode = AssistantMode.EXPANDED_CARD)
    fun toggleKeyboard() = expand().copy(keyboard = !keyboard)
    fun minimize() = AssistantPanel(AssistantMode.MINIMIZED_PILL, previous = mode)
    fun restore() = AssistantPanel(previous)
}

enum class AssistantPhase { IDLE, LISTENING, THINKING, STREAMING, SPEAKING }

data class GeminiAssistantUiState(
    val phase: AssistantPhase = AssistantPhase.IDLE,
    val audioLevel: Float = 0f,
    val partialTranscript: String = "",
    val transcript: String = "",
    val userMessageId: Uuid? = null,
    val reply: List<UIMessagePart> = emptyList(),
    val voicePhase: AssistantVoicePhase = AssistantVoicePhase.IDLE,
    val ttsEnabled: Boolean = false,
    val microphoneRequired: Boolean = false,
    val attachedScreen: AttachedScreenSnapshot? = null,
    val awaitingScreenDecision: Boolean = false,
    val captureStatus: ScreenCaptureStatus = ScreenCaptureStatus.IDLE,
    val isSharing: Boolean = false,
    val pendingTools: List<UIMessagePart.Tool> = emptyList(),
    val error: String? = null,
) {
    val awaitingToolApproval get() = voicePhase == AssistantVoicePhase.THINKING_STREAMING && pendingTools.isNotEmpty()
    val sending get() = generating || captureStatus == ScreenCaptureStatus.CAPTURING
    val generating get() = phase == AssistantPhase.THINKING || phase == AssistantPhase.STREAMING
}
