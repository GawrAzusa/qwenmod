package me.rerere.rikkahub.ui.assistant

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.first
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.FileAdd
import me.rerere.hugeicons.stroke.ImageAdd01
import me.rerere.hugeicons.stroke.MessageAdd01
import me.rerere.hugeicons.stroke.Share03
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import me.rerere.rikkahub.ui.assistant.AssistantAttachmentBridge.Mode
import me.rerere.rikkahub.ui.components.richtext.MaterialMarkdown
import me.rerere.rikkahub.ui.hooks.rememberCustomTtsState

private val AnchorSaver = listSaver<AssistantAnchor, Any>(
    save = { listOf(it.horizontal.name, it.verticalBottomFraction, it.releasedTop, it.displayHeight, it.xFraction ?: -1f) },
    restore = {
        AssistantAnchor(
            HorizontalSnap.valueOf(it[0] as String), it[1] as Float, it[2] as Int, it[3] as Int,
            (it[4] as Float).takeIf { fraction -> fraction >= 0f },
        )
    },
)

@Composable
internal fun GeminiAssistantOverlay(
    state: GeminiAssistantUiState,
    driver: GeminiAssistantSessionDriver?,
    draft: String,
    onDraftChange: (String) -> Unit,
    nativeInvocation: Boolean,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    onOpenChat: () -> Unit,
    onNewChat: () -> Unit,
    onPickAttachment: (Mode) -> Unit,
    onTouchableBoundsChanged: (List<IntRect>) -> Unit,
    onMinimizedChanged: (Boolean) -> Unit = {},
) {
    var minimized by rememberSaveable { mutableStateOf(false) }
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val tts = rememberCustomTtsState()
    val speaking by tts.isSpeaking.collectAsStateWithLifecycle()
    val ttsError by tts.error.collectAsStateWithLifecycle()
    val activity = OverlayActivity(
        generating = state.generating, listening = state.listening || state.voiceBusy, audioLevel = state.audioLevel,
        error = state.error != null || ttsError != null, pendingTools = state.pendingTools.isNotEmpty(),
        hasReply = state.reply.isNotEmpty(),
    )
    LaunchedEffect(state.awaitingScreenDecision) {
        if (state.awaitingScreenDecision) {
            minimized = false
            menuOpen = false
        }
    }
    val mode = state.mode(draft, menuOpen || ttsError != null, minimized)
    val pill = mode == AssistantMode.MINIMIZED_PILL
    LaunchedEffect(pill) { onMinimizedChanged(pill) }
    val motion = MaterialTheme.motionScheme
    val entrance = remember { Animatable(if (nativeInvocation) 1f else 0f) }
    LaunchedEffect(pill) {
        entrance.animateTo(1f, motion.defaultSpatialSpec())
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = AbsoluteAlignment.TopLeft) {
        val density = LocalDensity.current
        val direction = LocalLayoutDirection.current
        val bars = WindowInsets.systemBars.union(WindowInsets.displayCutout)
        val ime = WindowInsets.ime.getBottom(density)
        val view = LocalView.current
        // Recompute the input region after the final IME placement, even if the editor stays idle.
        LaunchedEffect(view, ime) {
            withFrameNanos { view.rootView.requestApplyInsets() }
        }
        val keyboardOpen = ime > bars.getBottom(density)
        // Keep the orb center clear of the system Back strip, even if exclusion is limited.
        val edgeGap = if (pill) with(density) { 8.dp.roundToPx() } else 0
        val space = AssistantDragPhysics.fromInsets(
            IntSize(constraints.maxWidth, constraints.maxHeight),
            IntRect(
                bars.getLeft(density, direction) + edgeGap, bars.getTop(density),
                bars.getRight(density, direction) + edgeGap, bars.getBottom(density),
            ),
            ime, density.density,
        )
        val usableHeight = with(density) { space.height.toDp() }
        val targetWidth = with(density) { space.surfaceWidth(mode, density.density).toDp() }
        // Never interpolate an orb through card-sized hit targets.
        val width by key(pill) { animateDpAsState(targetWidth, motion.defaultSpatialSpec(), label = "assistant width") }
        val bottom = remember { mutableIntStateOf(0) }
        if (!pill && !keyboardOpen) {
            val floor = space.bars.top + space.height
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .padding(bottom = with(density) { space.bars.bottom.toDp() })
                    .height(minOf(220.dp, usableHeight * 0.36f))
                    .drawBehind {
                        val distance = (floor - bottom.intValue).coerceAtLeast(0)
                        val opacity = (1f - distance / 108.dp.toPx()).coerceIn(0f, 1f) * 0.12f
                        if (opacity > 0f) drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = opacity))))
                    },
            )
        }
        // Keep settled positions independent. Restoring an orb must not pin a centered card to its edge.
        var cardAnchor by rememberSaveable(stateSaver = AnchorSaver) { mutableStateOf(WakeCardAnchor) }
        var orbAnchor by rememberSaveable(stateSaver = AnchorSaver) { mutableStateOf(MiniOrbAnchor) }
        var dragging by remember(pill) { mutableStateOf<IntOffset?>(null) }
        // Use a capturing lambda, not a local ::function reference: equality of the latter
        // ignores its captured mode/insets, leaving rememberUpdatedState on the old card.
        val position: (IntSize) -> IntOffset = { size ->
            dragging?.let { space.clamp(it, size) }
                ?: space.resolveAnchor(if (pill) orbAnchor else cardAnchor, size, pill)
        }

        val restore = { minimized = false }
        val drag = rememberAssistantDrag(
            position = position,
            onMove = { point, size ->
                dragging = point
                val anchor = space.captureAnchor(point, size, pill)
                if (pill) orbAnchor = anchor else cardAnchor = anchor
            },
            onRelease = { dragging = null },
            onTap = if (pill) restore else null,
        )
        // Place against this pass's measured size, including the first frame and every resize.
        val surface = Modifier.layout { measurable, constraints ->
            val child = measurable.measure(constraints)
            layout(constraints.maxWidth, constraints.maxHeight) {
                child.place(position(IntSize(child.width, child.height)))
            }
        }.width(width.coerceAtMost(with(density) { space.width.toDp() }))
            .heightIn(max = usableHeight)
            .graphicsLayer {
                val fraction = entrance.value.coerceIn(0f, 1f)
                alpha = fraction
                scaleX = 0.88f + 0.12f * fraction
                scaleY = scaleX
                transformOrigin = TransformOrigin(0.5f, 0f)
                translationY = minOf(10.dp.toPx(), size.height * 0.10f) * (1f - fraction)
            }
        if (pill) {
            UnifiedFloatingMiniOrb(
                activity, onClick = restore,
                modifier = surface.aspectRatio(1f).then(drag).onGloballyPositioned {
                    onTouchableBoundsChanged(touchableRects(it.boundsInWindow()))
                },
            )
            return@BoxWithConstraints
        }
        val compact = mode == AssistantMode.LISTENING_CAPSULE
        val playing = speaking || state.phase == AssistantPhase.SPEAKING
        val reply = remember(state.reply) { state.reply.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text } }
        fun pick(mode: Mode) {
            tts.stop()
            onPickAttachment(mode)
        }
        val secondary = if (driver == null) emptyList() else listOfNotNull(
            OverlayActionItem(stringResource(R.string.assistant_overlay_camera), HugeIcons.Camera01, enabled = !state.sending) { pick(Mode.CAMERA) },
            OverlayActionItem(stringResource(R.string.assistant_overlay_gallery), HugeIcons.ImageAdd01, enabled = !state.sending) { pick(Mode.GALLERY) },
            OverlayActionItem(stringResource(R.string.assistant_overlay_file), HugeIcons.FileAdd, enabled = !state.sending) { pick(Mode.DOCUMENT) },
            OverlayActionItem(
                stringResource(if (state.isSharing) R.string.assistant_overlay_stop_share else R.string.assistant_overlay_share),
                HugeIcons.Share03, selected = state.isSharing,
            ) { driver.setSharing(!state.isSharing) },
            OverlayActionItem(stringResource(state.voiceReplyLabel), HugeIcons.VolumeHigh, selected = state.ttsEnabled) {
                tts.stop()
                driver.setTtsEnabled(!state.ttsEnabled)
            },
            if (playing || reply.isNotBlank()) OverlayActionItem(
                stringResource(if (playing) R.string.assistant_overlay_stop_read else R.string.assistant_overlay_read),
                if (playing) HugeIcons.StopCircle else HugeIcons.VolumeHigh, selected = playing,
                enabled = playing || (!state.generating && state.error == null),
            ) {
                when {
                    speaking -> tts.stop()
                    playing -> driver.stopGeneration()
                    else -> { driver.cancelListening(); tts.speak(reply) }
                }
            } else null,
            OverlayActionItem(stringResource(R.string.assistant_overlay_new_chat), HugeIcons.MessageAdd01) {
                tts.stop()
                onNewChat()
            },
        )
        val focusRequester = remember { FocusRequester() }
        val window = LocalWindowInfo.current
        LaunchedEffect(driver) {
            if (driver == null) return@LaunchedEffect
            driver.requestInitialTypingFocus.first { it }
            // A retained session can compose before its window regains focus.
            snapshotFlow { window.isWindowFocused }.first { it }
            withFrameNanos { }
            if (!driver.requestInitialTypingFocus.value || driver.state.value.generating) return@LaunchedEffect
            // The field's focus callback consumes the request via cancelListening().
            if (focusRequester.requestFocus()) {
                withFrameNanos { }
                keyboard?.show()
            }
        }
        UnifiedAssistantOverlayCard(
            title = state.status(driver != null), activity = activity, state = state, driver = driver,
            draft = draft, onDraftChange = onDraftChange,
            onSend = {
                tts.stop()
                menuOpen = false
                driver?.send(draft) {
                    onDraftChange("")
                    focus.clearFocus()
                    keyboard?.hide()
                }
            },
            onOpenChat = onOpenChat,
            onMinimize = { menuOpen = false; minimized = true }, onClose = onClose,
            modifier = surface.then(drag), compact = compact, usableHeight = usableHeight,
            onBoundsChanged = { card, handle ->
                val bounds = touchableRects(card, handle)
                bottom.intValue = bounds.firstOrNull()?.bottom ?: 0
                onTouchableBoundsChanged(bounds)
            },
            replyText = reply, playing = playing, plusMenuOpen = menuOpen, onMenuChange = { menuOpen = it },
            focusRequester = focusRequester,
            onMicClick = { tts.stop(); driver?.listen() },
            micLabel = stringResource(when (state.voicePhase) {
                AssistantVoicePhase.LISTENING -> R.string.assistant_overlay_finish_speech
                AssistantVoicePhase.ERROR -> R.string.assistant_overlay_ask_again
                else -> R.string.assistant_overlay_mic
            }),
            stopLabel = stringResource(if (state.awaitingToolApproval) R.string.assistant_overlay_cancel_turn else R.string.assistant_overlay_stop),
            secondaryActions = secondary,
        ) {
            (state.error ?: ttsError)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (driver == null) {
                if (state.error != null) TextButton(onClick = onRetry) { Text(stringResource(R.string.assistant_overlay_retry)) }
            } else {
                if (state.microphoneRequired) MicrophonePermission(onClose)
                Conversation(state, driver, onOpenChat)
            }
        }
    }
}

@Composable
private fun MicrophonePermission(onClose: () -> Unit) {
    val context = LocalContext.current
    Text(stringResource(R.string.assistant_wake_microphone_hint), style = MaterialTheme.typography.bodyMedium)
    FilledTonalButton(onClick = {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
            onClose()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, R.string.assistant_wake_microphone_hint, Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            Toast.makeText(context, R.string.assistant_wake_microphone_hint, Toast.LENGTH_LONG).show()
        }
    }) { Text(stringResource(R.string.assistant_wake_microphone_action)) }
}

@Composable
private fun GeminiAssistantUiState.status(ready: Boolean): String = stringResource(when {
    !ready -> if (error == null) R.string.assistant_overlay_preparing else R.string.assistant_overlay_unavailable
    voicePhase == AssistantVoicePhase.CONNECTING -> R.string.assistant_wake_connecting
    voicePhase == AssistantVoicePhase.FINALIZING_ASR -> R.string.assistant_wake_finalizing
    pendingTools.isNotEmpty() -> R.string.assistant_overlay_approval
    awaitingScreenDecision -> R.string.assistant_overlay_confirm_screen
    phase == AssistantPhase.THINKING -> R.string.assistant_overlay_thinking
    phase == AssistantPhase.STREAMING -> R.string.assistant_overlay_generating
    phase == AssistantPhase.SPEAKING -> R.string.assistant_overlay_reading
    else -> R.string.assistant_overlay_title
})

@Composable
private fun ColumnScope.Conversation(state: GeminiAssistantUiState, driver: GeminiAssistantSessionDriver, onOpenChat: () -> Unit) {
    val context = LocalContext.current
    if (state.isSharing) {
        Surface(
            onClick = { driver.setSharing(false) },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ) {
            Text(stringResource(R.string.assistant_overlay_sharing), Modifier.padding(12.dp))
        }
    }
    OverlayCaptureStatus(state.captureStatus)
    if (state.awaitingScreenDecision) {
        val sharedTurn = state.captureStatus == ScreenCaptureStatus.IDLE && state.attachedScreen == null
        if (sharedTurn) {
            Text(
                if (state.isSharing) stringResource(R.string.assistant_overlay_share_failed) else stringResource(R.string.assistant_overlay_share_stopped),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        FlowRow(Modifier.fillMaxWidth()) {
            if (!sharedTurn || state.isSharing) {
                TextButton(onClick = { driver.captureScreen(true) }) { Text(if (sharedTurn) stringResource(R.string.assistant_overlay_retry) else stringResource(R.string.assistant_overlay_retry_capture)) }
            }
            state.attachedScreen?.let { previous ->
                TextButton(onClick = driver::sendExistingScreen) {
                    Text(if (previous.isTextFallback) stringResource(R.string.assistant_overlay_existing_text) else stringResource(R.string.assistant_overlay_existing_image))
                }
            }
            TextButton(onClick = driver::sendTextOnly) { Text(stringResource(R.string.assistant_overlay_text_only)) }
        }
    }
    if (state.attachedScreen == null && !state.awaitingScreenDecision && state.captureStatus == ScreenCaptureStatus.CAPTURE_FAILED) {
        TextButton(onClick = { driver.captureScreen(true) }) { Text(stringResource(R.string.assistant_overlay_accessibility_retake)) }
    }
    if (!state.hasConversation) return
    if (state.transcript.isNotBlank()) {
        var promptExpanded by rememberSaveable(state.userMessageId) { mutableStateOf(false) }
        var promptOverflows by remember(state.userMessageId, state.transcript) { mutableStateOf(false) }
        val toggle = if (promptExpanded || promptOverflows || '\n' in state.transcript) {
            Modifier.clickable { promptExpanded = !promptExpanded }
        } else Modifier
        Surface(
            modifier = Modifier.align(Alignment.End),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ) {
            Text(
                state.transcript, toggle.padding(horizontal = 10.dp, vertical = 5.dp),
                style = MaterialTheme.typography.bodySmall,
                maxLines = if (promptExpanded) Int.MAX_VALUE else 1,
                overflow = if (promptExpanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                onTextLayout = { result ->
                    if (!promptExpanded) promptOverflows = result.hasVisualOverflow
                },
            )
        }
    }
    state.reply.forEach { part ->
        when (part) {
            is UIMessagePart.Text -> MaterialMarkdown(
                part.text, style = MaterialTheme.typography.bodyMedium, streaming = state.generating,
                onLinkClick = { url ->
                    val uri = url.toUri()
                    if (uri.scheme == "https" || uri.scheme == "http") {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } catch (_: ActivityNotFoundException) {
                            Toast.makeText(context, R.string.assistant_overlay_no_browser, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
            )
            is UIMessagePart.Image -> OverlayReplyImage(part.url)
            is UIMessagePart.Tool -> if (!part.isPending) {
                Text(part.toolName, style = MaterialTheme.typography.labelMedium)
            }
            is UIMessagePart.ServerTool -> Text(part.toolName, style = MaterialTheme.typography.labelMedium)
            else -> Unit
        }
    }
    state.pendingTools.forEach { tool ->
        PendingToolCard(
            tool = tool,
            onApproval = { approved -> driver.approve(tool.toolCallId, approved) },
            onOpenConversation = onOpenChat,
        )
    }
}