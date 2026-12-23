package me.rerere.rikkahub.ui.assistant

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Rect
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toOffset
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.hugeicons.stroke.Share03
import me.rerere.hugeicons.stroke.SmartPhone01
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantVoicePhase
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import me.rerere.rikkahub.ui.components.richtext.MaterialMarkdown
import me.rerere.rikkahub.ui.hooks.rememberCustomTtsState

private val AnchorSaver = listSaver<AssistantAnchor, Any>(
    save = { listOf(it.horizontal.name, it.verticalBottomFraction) },
    restore = { AssistantAnchor(HorizontalSnap.valueOf(it[0] as String), it[1] as Float) },
)

private val PanelSaver = listSaver<AssistantPanel, String>(
    save = { listOf(it.mode.name, it.previous.name) },
    restore = { AssistantPanel(AssistantMode.valueOf(it[0]), AssistantMode.valueOf(it[1])) },
)

@Composable
internal fun GeminiAssistantOverlay(
    state: GeminiAssistantUiState,
    driver: GeminiAssistantSessionDriver?,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    onOpenChat: () -> Unit,
    onTouchableBoundsChanged: (Rect) -> Unit,
    onMinimizedChanged: (Boolean) -> Unit = {},
) {
    var panel by rememberSaveable(stateSaver = PanelSaver) { mutableStateOf(AssistantPanel()) }
    var draft by rememberSaveable { mutableStateOf("") }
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
        if (state.awaitingScreenDecision) panel = panel.expand()
    }
    val pill = panel.mode == AssistantMode.MINIMIZED_PILL
    LaunchedEffect(pill) { onMinimizedChanged(pill) }
    val entrance = remember { Animatable(0f) }
    LaunchedEffect(Unit) { entrance.animateTo(1f, spring(dampingRatio = 0.72f, stiffness = 380f)) }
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
        val space = AssistantDragPhysics.fromInsets(
            IntSize(constraints.maxWidth, constraints.maxHeight),
            IntRect(
                bars.getLeft(density, direction), bars.getTop(density),
                bars.getRight(density, direction), bars.getBottom(density),
            ),
            ime, density.density,
        )
        val width = space.surfaceWidth(panel.mode, density.density)
        // Keep settled positions independent. Restoring an orb must not pin a centered card to its edge.
        var cardAnchor by rememberSaveable(stateSaver = AnchorSaver) { mutableStateOf(AssistantAnchor()) }
        var orbAnchor by rememberSaveable(stateSaver = AnchorSaver) { mutableStateOf(AssistantAnchor(HorizontalSnap.END)) }
        val anchor = if (pill) orbAnchor else cardAnchor
        var size by remember { mutableStateOf(IntSize.Zero) }
        var dragging by remember(space, pill) { mutableStateOf<Offset?>(null) }
        val targetX = dragging?.round()?.x ?: space.resolveAnchor(anchor, IntSize(width, 0), pill).x
        val animatedX by animateIntAsState(targetX, if (dragging != null) snap() else spring(0.8f, 420f), label = "snap")
        fun position(): IntOffset {
            val settled = space.resolveAnchor(anchor, size, pill).copy(x = animatedX)
            return space.clamp(dragging?.round() ?: settled, size)
        }
        val startPosition by rememberUpdatedState(::position)
        val drag = Modifier.pointerInput(space, pill) {
            detectDragGestures(
                onDragStart = { dragging = startPosition().toOffset() },
                onDragEnd = {
                    val released = space.captureAnchor(startPosition(), size, pill)
                    if (pill) orbAnchor = released else cardAnchor = released
                    dragging = null
                },
                onDragCancel = { dragging = null },
            ) { change, delta ->
                change.consume()
                val next = requireNotNull(dragging) + delta
                val rounded = next.round()
                dragging = next + (space.clamp(rounded, size) - rounded).toOffset()
            }
        }
        val surface = Modifier.absoluteOffset {
            // Read the measured height during placement: the tray and the IME can resize on every frame.
            val lift = ((1f - entrance.value) * (size.height + space.bars.bottom)).toInt()
            position() + IntOffset(0, lift)
        }.width(with(density) { width.toDp() })
            .heightIn(max = with(density) { space.height.toDp() })
            .onSizeChanged { size = it }
            .graphicsLayer {
                scaleX = 0.88f + 0.12f * entrance.value
                scaleY = scaleX
                alpha = entrance.value.coerceIn(0f, 1f)
            }
            .onGloballyPositioned { coordinates ->
                val r = touchableBounds(coordinates.boundsInWindow(), false)
                onTouchableBoundsChanged(Rect(r.left, r.top, r.right, r.bottom))
            }
        if (pill) {
            UnifiedFloatingMiniOrb(activity, onClick = { panel = panel.restore() }, modifier = surface.aspectRatio(1f).then(drag))
            return@BoxWithConstraints
        }
        val expanded = panel.mode == AssistantMode.EXPANDED_CARD || state.needsCard || keyboardOpen || draft.isNotEmpty()
        val playing = speaking || state.phase == AssistantPhase.SPEAKING
        val reply = remember(state.reply) { state.reply.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text } }
        val primary = driver?.let {
            OverlayActionItem(
                "screen", stringResource(R.string.assistant_overlay_screen), HugeIcons.SmartPhone01, enabled = !state.sending,
            ) {
                panel = panel.expand()
                driver.captureScreen(false)
            }
        }
        val secondary = if (driver == null) emptyList() else listOf(
            OverlayActionItem(
                "share", stringResource(if (state.isSharing) R.string.assistant_overlay_stop_share else R.string.assistant_overlay_share),
                HugeIcons.Share03, selected = state.isSharing,
            ) {
                panel = panel.expand()
                driver.setSharing(!state.isSharing)
            },
            OverlayActionItem("voice", stringResource(state.voiceReplyLabel), HugeIcons.VolumeHigh, selected = state.ttsEnabled) {
                tts.stop()
                driver.setTtsEnabled(!state.ttsEnabled)
            },
            OverlayActionItem(
                "read", stringResource(if (playing) R.string.assistant_overlay_stop_read else R.string.assistant_overlay_read),
                if (playing) HugeIcons.StopCircle else HugeIcons.VolumeHigh, selected = playing,
                enabled = playing || (!state.generating && state.error == null && reply.isNotBlank()),
            ) {
                when {
                    speaking -> tts.stop()
                    playing -> driver.stopGeneration()
                    else -> { driver.cancelListening(); tts.speak(reply) }
                }
            },
            OverlayActionItem("chat", stringResource(R.string.assistant_overlay_open), HugeIcons.Fullscreen, onClick = onOpenChat),
        )
        UnifiedAssistantOverlayCard(
            title = state.status(driver != null), activity = activity,
            draft = draft, onDraftChange = { draft = it },
            canSend = !state.sending && !state.voiceBusy && (draft.isNotBlank() || state.attachedScreen != null),
            onSend = {
                tts.stop()
                driver?.send(draft) {
                    draft = ""
                    focus.clearFocus()
                    keyboard?.hide()
                }
            },
            onStop = { driver?.stopGeneration() },
            onMinimize = { panel = panel.minimize() }, onClose = onClose,
            modifier = surface, dragHandle = drag, compact = !expanded && driver != null && ttsError == null,
            keyboardOpen = keyboardOpen, hasConversation = state.hasConversation,
            inputEnabled = driver != null,
            partialTranscript = state.partialTranscript,
            onCancelListeningForTyping = { driver?.cancelListening() },
            onMicClick = driver?.let { { tts.stop(); it.listen() } },
            micLabel = stringResource(when (state.voicePhase) {
                AssistantVoicePhase.LISTENING -> R.string.assistant_overlay_finish_speech
                AssistantVoicePhase.ERROR -> R.string.assistant_overlay_ask_again
                else -> R.string.assistant_overlay_mic
            }),
            stopLabel = stringResource(if (state.awaitingToolApproval) R.string.assistant_overlay_cancel_turn else R.string.assistant_overlay_stop),
            primaryAction = primary, secondaryActions = secondary,
        ) {
            (state.error ?: ttsError)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (driver == null) {
                if (state.error != null) TextButton(onClick = onRetry) { Text(stringResource(R.string.assistant_overlay_retry)) }
            } else {
                if (state.microphoneRequired) MicrophonePermission(onClose)
                if (expanded) Conversation(state, driver, onOpenChat)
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
    AnimatedContent(targetState = state.attachedScreen, label = "screenshot") { attachment ->
        if (attachment != null) {
            OverlayScreenAttachment(
                attachment = attachment, enabled = !state.sending,
                onRetake = { driver.captureScreen(true) }, onRemove = driver::removeScreenshot,
            )
        } else if (!state.awaitingScreenDecision && state.captureStatus == ScreenCaptureStatus.CAPTURE_FAILED) {
            TextButton(onClick = { driver.captureScreen(true) }) { Text(stringResource(R.string.assistant_overlay_accessibility_retake)) }
        }
    }
    if (!state.hasConversation) return
    if (state.transcript.isNotBlank()) {
        Surface(
            modifier = Modifier.align(Alignment.End),
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ) {
            Text(state.transcript, Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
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
