package me.rerere.rikkahub.ui.assistant

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import me.rerere.rikkahub.assistant.AttachedScreenSnapshot
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import kotlin.uuid.Uuid

internal fun replyHeightDp(usableHeightDp: Float, expanded: Boolean): Float =
    if (expanded) (usableHeightDp * 0.68f).coerceAtLeast(320f)
    else (usableHeightDp * 0.33f).coerceIn(180f, 220f)

internal fun canExpandReply(text: String, overflows: Boolean): Boolean =
    overflows || text.length > 180 || text.count { it == '\n' } >= 5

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
    val userAttachments: List<UIMessagePart> = emptyList(),
) {
    val listening: Boolean get() = voicePhase == AssistantVoicePhase.LISTENING || phase == AssistantPhase.LISTENING
    val voiceBusy: Boolean get() = voicePhase == AssistantVoicePhase.CONNECTING || voicePhase == AssistantVoicePhase.FINALIZING_ASR
    val hasConversation get() = generating || transcript.isNotBlank() || reply.isNotEmpty() || pendingTools.isNotEmpty()
    val hasAttachments get() = attachedScreen != null || userAttachments.isNotEmpty()
    val needsCard get() = hasConversation || isSharing || hasAttachments || awaitingScreenDecision ||
        captureStatus != ScreenCaptureStatus.IDLE || microphoneRequired || error != null
    internal fun mode(draft: String, menuOpen: Boolean, minimized: Boolean): AssistantMode = when {
        minimized -> AssistantMode.MINIMIZED_PILL
        needsCard || draft.isNotBlank() || menuOpen -> AssistantMode.EXPANDED_CARD
        else -> AssistantMode.LISTENING_CAPSULE
    }

    fun canSend(draft: String) = !sending && !voiceBusy && (draft.isNotBlank() || hasAttachments)
    val voiceReplyLabel get() = if (ttsEnabled) R.string.assistant_overlay_voice_on else R.string.assistant_overlay_voice_off
    val awaitingToolApproval get() = voicePhase == AssistantVoicePhase.THINKING_STREAMING && pendingTools.isNotEmpty()
    val sending get() = generating || captureStatus == ScreenCaptureStatus.CAPTURING
    val generating get() = phase == AssistantPhase.THINKING || phase == AssistantPhase.STREAMING
}