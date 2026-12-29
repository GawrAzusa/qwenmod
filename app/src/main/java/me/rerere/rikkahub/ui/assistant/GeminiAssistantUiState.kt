package me.rerere.rikkahub.ui.assistant

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import me.rerere.rikkahub.assistant.AttachedScreenSnapshot
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import kotlin.uuid.Uuid

// Reserve the overlay chrome before capping the scrollable part of the card.
private const val CardChromeDp = 86f

internal fun replyHeightDp(usableHeightDp: Float, expanded: Boolean): Float =
    if (expanded) (usableHeightDp * 0.45f - CardChromeDp).coerceIn(196f, 320f)
    else (usableHeightDp * 0.26f - CardChromeDp).coerceIn(108f, 136f)

internal fun canExpandReply(text: String, overflows: Boolean): Boolean =
    overflows || text.length > 110 || text.count { it == '\n' } >= 3

internal fun shouldUseMultilineComposer(draft: String): Boolean =
    draft.length > 24 || '\n' in draft

internal fun shouldUseTwoRowComposer(compact: Boolean, listening: Boolean, draft: String): Boolean =
    compact || listening || shouldUseMultilineComposer(draft)

internal fun shouldUseReadingSlimBar(
    replyScrollValue: Int,
    activity: OverlayActivity,
    inputFocused: Boolean,
    plusMenuOpen: Boolean,
    draft: String,
    hasAttachments: Boolean,
    readingSlimDismissed: Boolean,
): Boolean = replyScrollValue > 24 && !activity.generating && !activity.listening &&
    !inputFocused && !plusMenuOpen && draft.isEmpty() && !hasAttachments && !readingSlimDismissed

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
    val continuousVoiceEnabled: Boolean = false,
    val microphoneRequired: Boolean = false,
    val attachedScreen: AttachedScreenSnapshot? = null,
    val awaitingScreenDecision: Boolean = false,
    val captureStatus: ScreenCaptureStatus = ScreenCaptureStatus.IDLE,
    val isSharing: Boolean = false,
    val pendingTools: List<UIMessagePart.Tool> = emptyList(),
    val error: String? = null,
    val userAttachments: List<UIMessagePart> = emptyList(),
    val isSummarizingPage: Boolean = false,
    val isReadingHtml: Boolean = false,
    val isCapturingLongScreenshot: Boolean = false,
    val longScreenshotFrameCount: Int = 0,
    val pageNotice: String? = null,
) {
    val listening: Boolean get() = voicePhase == AssistantVoicePhase.LISTENING || phase == AssistantPhase.LISTENING
    val voiceBusy: Boolean get() = voicePhase == AssistantVoicePhase.CONNECTING || voicePhase == AssistantVoicePhase.FINALIZING_ASR
    val hasConversation get() = generating || transcript.isNotBlank() || reply.isNotEmpty() || pendingTools.isNotEmpty()
    val hasAttachments get() = attachedScreen != null || userAttachments.isNotEmpty()
    val pageBusy get() = isReadingHtml || isCapturingLongScreenshot || isSummarizingPage
    val needsCard get() = pageBusy || hasConversation || isSharing || hasAttachments || awaitingScreenDecision ||
        captureStatus != ScreenCaptureStatus.IDLE || microphoneRequired || error != null
    internal fun mode(draft: String, menuOpen: Boolean, minimized: Boolean): AssistantMode = when {
        minimized && !awaitingScreenDecision -> AssistantMode.MINIMIZED_PILL
        needsCard || draft.isNotBlank() || menuOpen -> AssistantMode.EXPANDED_CARD
        else -> AssistantMode.LISTENING_CAPSULE
    }

    fun canSend(draft: String) = !sending && !voiceBusy && (draft.isNotBlank() || hasAttachments)
    val voiceReplyLabel get() = if (ttsEnabled) R.string.assistant_overlay_voice_on else R.string.assistant_overlay_voice_off
    val continuousVoiceLabel get() = if (continuousVoiceEnabled) R.string.assistant_overlay_continuous_voice_on else R.string.assistant_overlay_continuous_voice_off
    internal val pausedForUser get() = pendingTools.isNotEmpty() || awaitingScreenDecision
    val awaitingToolApproval get() = voicePhase == AssistantVoicePhase.THINKING_STREAMING && pendingTools.isNotEmpty()
    val sending get() = pageBusy || generating || captureStatus == ScreenCaptureStatus.CAPTURING

    /** 助手在听、在生成或在朗读时保持亮屏，等用户操作时不保持；[readingAloud] 是用户手动点的朗读 */
    fun keepScreenOn(readingAloud: Boolean) = readingAloud || !awaitingToolApproval && !awaitingScreenDecision &&
        (generating || listening || voiceBusy || phase == AssistantPhase.SPEAKING)

    val generating get() = phase == AssistantPhase.THINKING || phase == AssistantPhase.STREAMING
}