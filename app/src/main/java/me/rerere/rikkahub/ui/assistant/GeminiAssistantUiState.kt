package me.rerere.rikkahub.ui.assistant

import android.graphics.Bitmap
import me.rerere.ai.ui.UIMessagePart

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
    val reply: List<UIMessagePart> = emptyList(),
    val screenshot: Bitmap? = null,
    val offerRetake: Boolean = false,
    val isSharing: Boolean = false,
    val isTemporarilyHiddenForCapture: Boolean = false,
    val sending: Boolean = false,
    val pendingTools: List<UIMessagePart.Tool> = emptyList(),
    val error: String? = null,
) {
    val generating get() = phase == AssistantPhase.THINKING || phase == AssistantPhase.STREAMING
}
