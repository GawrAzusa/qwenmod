package me.rerere.rikkahub.ui.floating

import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.first
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.hugeicons.stroke.SmartPhone01
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import me.rerere.rikkahub.assistant.AttachedScreenSnapshot
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.PHONE_USE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.phoneUseActionOf
import me.rerere.rikkahub.data.model.GenerationPhase
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.ui.assistant.OverlayActionItem
import me.rerere.rikkahub.ui.assistant.OverlayActivity
import me.rerere.rikkahub.ui.assistant.OverlayCaptureStatus
import me.rerere.rikkahub.ui.assistant.OverlayQueueState
import me.rerere.rikkahub.ui.assistant.OverlayReplyImage
import me.rerere.rikkahub.ui.assistant.OverlayScreenAttachment
import me.rerere.rikkahub.ui.assistant.PendingToolCard
import me.rerere.rikkahub.ui.assistant.UnifiedAssistantOverlayCard
import me.rerere.rikkahub.ui.assistant.UnifiedFloatingMiniOrb
import me.rerere.rikkahub.ui.assistant.overlayFailureText
import me.rerere.rikkahub.ui.components.richtext.MaterialMarkdown
import me.rerere.rikkahub.ui.hooks.rememberCustomTtsState

/** 悬浮窗展示的会话状态 */
data class FloatingChatUiState(
    val conversationId: Uuid,
    val title: String,
    val generating: Boolean,
    /** 网络重试等临时提示 */
    val processingStatus: String?,
    /** 本轮回复在做什么 */
    val phase: GenerationPhase,
    /** 本轮是否已经有回复 */
    val hasReply: Boolean,
    /** 本轮回复的正文（Markdown），还没写正文时是思考内容 */
    val preview: String,
    val previewIsReasoning: Boolean,
    val pendingTools: List<UIMessagePart.Tool>,
    val queuedCount: Int,
    val queuePaused: Boolean,
    /** 这一轮出现的错误 */
    val error: ChatError?,
    val images: List<String> = emptyList(),
) {
    val failed: Boolean get() = !generating && error != null
}

internal fun FloatingChatUiState.toOverlayActivity() = OverlayActivity(
    generating = generating,
    error = failed,
    pendingTools = pendingTools.isNotEmpty(),
    hasReply = hasReply,
)

@Composable
fun ChatFloatingBubble(state: FloatingChatUiState, onClick: () -> Unit) {
    UnifiedFloatingMiniOrb(activity = state.toOverlayActivity(), onClick = onClick)
}

@Composable
fun ChatFloatingPanel(
    state: FloatingChatUiState,
    maxHeight: Dp,
    onCollapse: () -> Unit,
    onDismiss: () -> Unit,
    onOpenConversation: () -> Unit,
    onToolApproval: (toolCallId: String, approved: Boolean) -> Unit,
    onStop: () -> Unit,
    onSend: (String) -> Unit,
    onTextOnly: (String) -> Unit,
    onMicClick: () -> Unit,
    onCancelListeningForTyping: () -> Unit,
    voicePhase: AssistantVoicePhase,
    audioLevel: Float,
    partialTranscript: String,
    voiceError: String?,
    onResumeQueue: () -> Unit,
    autoFocusRequestId: Long = 0L,
    modifier: Modifier = Modifier,
    keyboardOpen: Boolean = false,
    onCaptureScreen: (() -> Unit)? = {},
    attachedScreen: AttachedScreenSnapshot? = null,
    captureStatus: ScreenCaptureStatus = ScreenCaptureStatus.IDLE,
    onRemoveScreen: () -> Unit = {},
) {
    var draft by rememberSaveable(state.conversationId) { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    val window = LocalWindowInfo.current
    val view = LocalView.current
    LaunchedEffect(autoFocusRequestId, state.conversationId) {
        if (autoFocusRequestId == 0L) return@LaunchedEffect
        // FloatingX can re-show a retained view before the window has regained focus.
        snapshotFlow { window.isWindowFocused }.first { it }
        withFrameNanos { }
        focusRequester.requestFocus()
        withFrameNanos { }
        keyboard?.show()
        if (view.hasFocus()) {
            view.context.getSystemService(InputMethodManager::class.java)
                ?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }
    }
    fun hideKeyboard() {
        focus.clearFocus()
        keyboard?.hide()
    }
    val collapse by rememberUpdatedState { onCancelListeningForTyping(); hideKeyboard(); onCollapse() }
    val dragHandle = Modifier.pointerInput(Unit) {
        var distance = 0f
        detectVerticalDragGestures(
            onDragStart = { distance = 0f },
            onVerticalDrag = { change, delta -> change.consume(); distance += delta },
            onDragEnd = { if (distance > 36.dp.toPx()) collapse() },
        )
    }
    val tts = rememberCustomTtsState()
    val speaking by tts.isSpeaking.collectAsStateWithLifecycle()
    val ttsError by tts.error.collectAsStateWithLifecycle()
    val capturing = captureStatus == ScreenCaptureStatus.CAPTURING
    val listening = voicePhase == AssistantVoicePhase.CONNECTING || voicePhase == AssistantVoicePhase.LISTENING ||
        voicePhase == AssistantVoicePhase.FINALIZING_ASR
    val failedRetake = attachedScreen != null && captureStatus.failed
    fun submit(textOnly: Boolean) {
        tts.stop()
        onCancelListeningForTyping()
        if (textOnly) onTextOnly(draft.trim()) else onSend(draft.trim())
        draft = ""
        hideKeyboard()
    }
    // A failed retake leaves the old preview intact, not authorized for a new message.
    val attachmentReady = attachedScreen != null && captureStatus == ScreenCaptureStatus.ATTACHED
    val canSend = !capturing && (attachmentReady || (attachedScreen == null && draft.isNotBlank()))
    val primary = OverlayActionItem(
        "screen", stringResource(R.string.assistant_overlay_screen), HugeIcons.SmartPhone01,
        selected = attachedScreen != null, enabled = onCaptureScreen != null && !capturing,
    ) {
        hideKeyboard()
        onCancelListeningForTyping()
        onCaptureScreen?.invoke()
    }
    val secondary = listOf(
        OverlayActionItem(
            "read", stringResource(if (speaking) R.string.assistant_overlay_stop_read else R.string.assistant_overlay_read),
            if (speaking) HugeIcons.StopCircle else HugeIcons.VolumeHigh, selected = speaking,
            enabled = speaking || (!state.generating && !state.previewIsReasoning && state.preview.isNotBlank()),
        ) {
            onCancelListeningForTyping()
            if (speaking) tts.stop() else tts.speak(state.preview)
        },
        OverlayActionItem(
            "chat", stringResource(R.string.assistant_overlay_open_full_chat), HugeIcons.Fullscreen,
            onClick = onOpenConversation,
        ),
    )
    val status = state.statusText()
    UnifiedAssistantOverlayCard(
        title = state.title.ifBlank { stringResource(R.string.chat_page_new_chat) },
        subtitle = status, subtitleError = state.failed,
        activity = state.toOverlayActivity().copy(listening = listening, audioLevel = audioLevel),
        draft = draft, onDraftChange = { draft = it },
        canSend = canSend, hasAttachment = attachmentReady,
        onSend = { submit(textOnly = false) },
        onStop = onStop, onMinimize = collapse,
        onClose = { onCancelListeningForTyping(); hideKeyboard(); onDismiss() },
        modifier = modifier.heightIn(max = maxHeight), dragHandle = dragHandle,
        panelMaxHeight = maxHeight,
        keyboardOpen = keyboardOpen,
        hasConversation = state.hasReply || state.generating || state.pendingTools.isNotEmpty(),
        onMicClick = if (capturing || failedRetake) null else { { tts.stop(); onMicClick() } },
        micLabel = stringResource(if (listening) R.string.assistant_overlay_finish_speech else R.string.assistant_overlay_mic),
        onCancelListeningForTyping = onCancelListeningForTyping,
        partialTranscript = partialTranscript,
        primaryAction = primary, secondaryActions = secondary,
        queue = OverlayQueueState(state.queuedCount, state.queuePaused, onResumeQueue),
        focusRequester = focusRequester,
    ) {
        if (state.failed && !state.hasReply) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            ) {
                Text(status, Modifier.fillMaxWidth().padding(12.dp))
            }
        }
        voiceError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        ttsError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (state.preview.isNotEmpty()) MessagePreview(state.preview, state.previewIsReasoning, state.generating)
        state.images.forEach { OverlayReplyImage(it) }
        state.pendingTools.forEach { tool ->
            PendingToolCard(
                tool = tool,
                onApproval = { approved -> onToolApproval(tool.toolCallId, approved) },
                onOpenConversation = onOpenConversation,
            )
        }
        if (captureStatus != ScreenCaptureStatus.IDLE) {
            // A long completed reply may be scrolled to the top. Reveal the actual attachment or failure.
            val preview = remember { BringIntoViewRequester() }
            LaunchedEffect(captureStatus, attachedScreen) {
                withFrameNanos { }
                preview.bringIntoView()
            }
            Column(Modifier.bringIntoViewRequester(preview)) {
                OverlayCaptureStatus(captureStatus)
                if (failedRetake) {
                    val textOnly = draft.isNotBlank()
                    TextButton(onClick = { if (textOnly) submit(textOnly = true) else onRemoveScreen() }) {
                        Text(stringResource(if (textOnly) R.string.assistant_overlay_text_only else R.string.assistant_overlay_remove))
                    }
                }
                if (attachedScreen != null) {
                    OverlayScreenAttachment(
                        attachment = attachedScreen, enabled = !capturing,
                        onRetake = primary.onClick, onRemove = onRemoveScreen,
                    )
                }
            }
        }
    }
}

// The overlay has no Activity or navigation controller. Use the standalone renderer.
@Composable
private fun MessagePreview(text: String, isReasoning: Boolean, generating: Boolean) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        contentColor = if (isReasoning) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
    ) {
        MaterialMarkdown(
            content = text,
            style = MaterialTheme.typography.bodyMedium,
            streaming = generating,
            modifier = Modifier.fillMaxWidth().padding(12.dp),
        )
    }
}

@Composable
private fun FloatingChatUiState.statusText(): String {
    if (!generating) {
        return when {
            error != null -> error.overlayFailureText(stringResource(R.string.floating_chat_status_failed))
            pendingTools.any { it.toolName == ASK_USER_TOOL_NAME } -> stringResource(R.string.floating_chat_status_awaiting_answer)
            pendingTools.isNotEmpty() -> stringResource(R.string.floating_chat_status_awaiting_approval)
            hasReply -> stringResource(R.string.floating_chat_status_done)
            else -> stringResource(R.string.floating_chat_status_idle)
        }
    }
    // 网络重试等提示优先
    processingStatus?.let { return it }
    return when (phase) {
        is GenerationPhase.RunningTool -> stringResource(R.string.notification_live_update_tool, phase.displayName())
        is GenerationPhase.Thinking -> stringResource(R.string.notification_live_update_thinking)
        is GenerationPhase.Writing -> stringResource(R.string.notification_live_update_writing)
        GenerationPhase.Waiting -> stringResource(R.string.notification_live_update_title)
    }
}

// Phone Use 一轮要调用很多次同一个工具，带上动作名才看得出进行到哪一步
private fun GenerationPhase.RunningTool.displayName(): String {
    if (toolName != PHONE_USE_TOOL_NAME) return toolName
    return phoneUseActionOf(input)?.let { "$toolName · $it" } ?: toolName
}
