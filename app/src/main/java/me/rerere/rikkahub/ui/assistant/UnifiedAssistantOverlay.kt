package me.rerere.rikkahub.ui.assistant

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.shadow.DropShadowPainter
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import coil3.compose.AsyncImage
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.File01
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.hugeicons.stroke.Mic01
import me.rerere.hugeicons.stroke.Refresh
import me.rerere.hugeicons.stroke.SmartPhone01
import me.rerere.hugeicons.stroke.Remove01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.ui.components.ui.drawAppLogo
import me.rerere.rikkahub.ui.components.ui.logoMorphShape
import me.rerere.rikkahub.ui.components.ui.rememberAppLogoLayers

internal data class OverlayActionItem(
    val label: String,
    val icon: ImageVector,
    val selected: Boolean = false,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

internal data class OverlayActivity(
    val generating: Boolean = false,
    val listening: Boolean = false,
    val audioLevel: Float = 0f,
    val error: Boolean = false,
    val pendingTools: Boolean = false,
    val hasReply: Boolean = false,
)

/** The root includes the external handle, not the backdrop or the rest of the window. */
@Composable
internal fun UnifiedAssistantOverlayCard(
    title: String,
    activity: OverlayActivity,
    state: GeminiAssistantUiState,
    driver: GeminiAssistantSessionDriver?,
    draft: String,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onMicClick: () -> Unit,
    onOpenChat: () -> Unit,
    onMinimize: () -> Unit,
    onClose: () -> Unit,
    compact: Boolean,
    usableHeight: Dp,
    replyText: String,
    playing: Boolean,
    plusMenuOpen: Boolean,
    onMenuChange: (Boolean) -> Unit,
    secondaryActions: List<OverlayActionItem>,
    focusRequester: FocusRequester,
    micLabel: String,
    stopLabel: String,
    onBoundsChanged: (card: Rect, handle: Rect) -> Unit,
    modifier: Modifier = Modifier,
    body: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val radius by animateDpAsState(if (compact) 58.dp else 28.dp, motion.defaultSpatialSpec(), label = "corners")
    val sidePadding by animateDpAsState(if (compact) 18.dp else 12.dp, motion.defaultSpatialSpec(), label = "sidePadding")
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val canSend = driver != null && state.canSend(draft)
    val phase = when {
        playing -> AssistantPhase.SPEAKING
        activity.listening -> AssistantPhase.LISTENING
        else -> state.phase
    }
    fun dismissKeyboard() {
        focus.clearFocus()
        keyboard?.hide()
    }
    var cardBounds by remember { mutableStateOf(Rect.Zero) }
    var handleBounds by remember { mutableStateOf(Rect.Zero) }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.height(16.dp), contentAlignment = Alignment.Center) {
            Box(
                Modifier.size(AssistantHandleSize)
                    .onGloballyPositioned {
                        handleBounds = it.boundsInWindow()
                        onBoundsChanged(cardBounds, handleBounds)
                    }
                    .background(colors.onSurfaceVariant.copy(alpha = 0.72f), CircleShape)
            )
        }
        Surface(
            modifier = Modifier.onGloballyPositioned {
                cardBounds = it.boundsInWindow()
                onBoundsChanged(cardBounds, handleBounds)
            },
            shape = RoundedCornerShape(radius), color = colors.surfaceContainer, contentColor = colors.onSurface,
            shadowElevation = 6.dp,
        ) {
            Column(Modifier.fillMaxWidth().geminiGlow(phase, activity.audioLevel).padding(horizontal = sidePadding)) {
                Row(Modifier.fillMaxWidth().height(40.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (activity.generating) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(HugeIcons.Sparkles, null, Modifier.size(18.dp), tint = colors.primary)
                    }
                    Text(
                        title, Modifier.weight(1f).padding(horizontal = 6.dp), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmallEmphasized,
                    )
                    IconButton(onClick = onOpenChat, enabled = driver != null, modifier = Modifier.size(36.dp)) {
                        Icon(HugeIcons.Fullscreen, stringResource(R.string.assistant_overlay_open_full_chat), Modifier.size(19.dp))
                    }
                    IconButton(onClick = { dismissKeyboard(); onMinimize() }, modifier = Modifier.size(36.dp)) {
                        Icon(HugeIcons.Remove01, stringResource(R.string.assistant_overlay_minimize), Modifier.size(20.dp))
                    }
                    IconButton(onClick = onClose, modifier = Modifier.size(36.dp)) {
                        Icon(HugeIcons.Cancel01, stringResource(R.string.assistant_overlay_close), Modifier.size(19.dp))
                    }
                }
                // In landscape with the IME up, allow scrolling rather than clipping the input controls.
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val short = maxHeight < (if (state.hasAttachments) 248.dp else 196.dp)
                    val outerScroll = if (short) Modifier.verticalScroll(rememberScrollState()) else Modifier
                    val maxLines = if (compact) 1 else if (short || plusMenuOpen) 2 else 4
                    val columns = if (maxWidth >= 400.dp) 4 else 3
                    val trayHeight = (maxHeight - if (state.hasAttachments) 168.dp else 120.dp).coerceIn(88.dp, 258.dp)
                    Column(outerScroll.padding(bottom = 8.dp)) {
                        if (!compact) {
                            val viewport = if (short) Modifier else Modifier.weight(1f, fill = false)
                            ReplyViewport(state, replyText, usableHeight, viewport, body)
                        }
                        if (state.hasAttachments && driver != null) AttachmentStrip(state, driver)
                        OverlayInput(
                            draft, onDraftChange, driver != null, canSend, onSend, focusRequester,
                            activity, state.partialTranscript, maxLines,
                            onCancelListeningForTyping = { onMenuChange(false); driver?.cancelListening() },
                            placeholder = stringResource(if (state.hasConversation) R.string.assistant_overlay_reply_prompt else R.string.assistant_overlay_prompt),
                        )
                        Row(Modifier.fillMaxWidth().height(42.dp), verticalAlignment = Alignment.CenterVertically) {
                            val rotation by animateFloatAsState(
                                if (plusMenuOpen) 45f else 0f, motion.defaultSpatialSpec(), label = "more",
                            )
                            IconButton(
                                onClick = { dismissKeyboard(); onMenuChange(!plusMenuOpen) },
                                enabled = driver != null, modifier = Modifier.size(40.dp),
                            ) {
                                Icon(
                                    HugeIcons.Add01,
                                    stringResource(if (plusMenuOpen) R.string.assistant_overlay_less else R.string.assistant_overlay_more),
                                    Modifier.rotate(rotation),
                                )
                            }
                            Box(Modifier.weight(1f)) {
                                ActionPill(OverlayActionItem(
                                    stringResource(R.string.assistant_overlay_screen), HugeIcons.SmartPhone01,
                                    enabled = driver != null && !state.sending,
                                ) { onMenuChange(false); driver?.captureScreen(false) })
                            }
                            IconButton(
                                onClick = { dismissKeyboard(); onMenuChange(false); onMicClick() },
                                enabled = driver != null && !state.voiceBusy, modifier = Modifier.size(40.dp),
                                colors = IconButtonDefaults.iconButtonColors(
                                    containerColor = if (activity.listening) colors.secondaryContainer else Color.Transparent,
                                    contentColor = if (activity.listening) colors.onSecondaryContainer else colors.onSurface,
                                ),
                            ) { Icon(HugeIcons.Mic01, micLabel) }
                            FilledIconButton(
                                onClick = { if (activity.generating) driver?.stopGeneration() else onSend() },
                                enabled = activity.generating || canSend, modifier = Modifier.size(40.dp), shape = CircleShape,
                            ) {
                                if (activity.generating) Icon(HugeIcons.Stop, stopLabel)
                                else Icon(HugeIcons.ArrowUp02, stringResource(R.string.assistant_overlay_send))
                            }
                        }
                        AnimatedVisibility(
                            visible = plusMenuOpen,
                            enter = expandVertically(motion.defaultSpatialSpec(), expandFrom = Alignment.Top) + fadeIn(motion.defaultEffectsSpec()),
                            exit = shrinkVertically(motion.defaultSpatialSpec(), shrinkTowards = Alignment.Top) + fadeOut(motion.fastEffectsSpec()),
                        ) {
                            Box(Modifier.heightIn(max = trayHeight)) {
                                OverlayPlusTileTray(secondaryActions, columns) { onMenuChange(false) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReplyViewport(
    state: GeminiAssistantUiState,
    text: String,
    usableHeight: Dp,
    modifier: Modifier,
    body: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    val compactPx = with(LocalDensity.current) { replyHeightDp(usableHeight.value, false).dp.roundToPx() }
    var contentHeight by remember { mutableIntStateOf(0) }
    var expanded by rememberSaveable(state.userMessageId) { mutableStateOf(false) }
    val expandable = canExpandReply(text, contentHeight > compactPx)
    val limit by animateDpAsState(
        replyHeightDp(usableHeight.value, expandable && expanded).dp,
        MaterialTheme.motionScheme.defaultSpatialSpec(), label = "reply viewport",
    )
    LaunchedEffect(state.generating, state.userMessageId) {
        if (state.generating) snapshotFlow { scroll.maxValue }.collect { scroll.scrollTo(it) }
    }
    Column(modifier.fillMaxWidth().heightIn(max = limit + 34.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        // Measure inside the scroller; expansion must not hide the collapse button.
        Column(
            Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(max = limit)
                .verticalScroll(scroll).onSizeChanged { contentHeight = it.height },
            verticalArrangement = Arrangement.spacedBy(10.dp), content = body,
        )
        if (expandable) {
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.height(34.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
                Text(stringResource(if (expanded) R.string.assistant_overlay_collapse_reply else R.string.assistant_overlay_expand_reply))
            }
        }
    }
}

@Composable
internal fun OverlayCaptureStatus(status: ScreenCaptureStatus) {
    val statusMessage = when (status) {
        ScreenCaptureStatus.CAPTURING -> R.string.assistant_wake_capturing
        ScreenCaptureStatus.NO_PERMISSION -> R.string.assistant_wake_capture_permission
        ScreenCaptureStatus.PROTECTED_SCREEN -> R.string.assistant_wake_capture_protected
        ScreenCaptureStatus.CAPTURE_FAILED -> R.string.assistant_wake_capture_failed
        else -> null
    }
    statusMessage?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyMedium) }
}

@Composable
private fun AttachmentStrip(state: GeminiAssistantUiState, driver: GeminiAssistantSessionDriver) {
    val colors = MaterialTheme.colorScheme
    val enabled = !state.sending
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        state.attachedScreen?.let { screen ->
            AttachmentChip(enabled, driver::removeScreenshot) {
                if (screen.isTextFallback) {
                    Text(stringResource(R.string.assistant_wake_screen_text), Modifier.widthIn(max = 112.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else {
                    AsyncImage(
                        screen.thumbnailUri, stringResource(R.string.assistant_overlay_attached),
                        Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.Crop,
                    )
                }
                IconButton(onClick = { driver.captureScreen(true) }, enabled = enabled, modifier = Modifier.size(34.dp)) {
                    Icon(HugeIcons.Refresh, stringResource(R.string.assistant_overlay_retake), Modifier.size(17.dp))
                }
            }
        }
        state.userAttachments.forEach { part ->
            AttachmentChip(enabled, { driver.removeUserAttachment(part) }) {
                when (part) {
                    is UIMessagePart.Image -> AsyncImage(
                        part.url, stringResource(R.string.assistant_overlay_photo_attached),
                        Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.Crop,
                    )
                    is UIMessagePart.Document -> {
                        Icon(HugeIcons.File01, null, Modifier.padding(horizontal = 6.dp).size(20.dp), tint = colors.primary)
                        Text(part.fileName, Modifier.widthIn(max = 136.dp), style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    else -> Unit
                }
            }
        }
    }
}

@Composable
private fun AttachmentChip(enabled: Boolean, remove: () -> Unit, content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(16.dp)).padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        content()
        IconButton(onClick = remove, enabled = enabled, modifier = Modifier.size(34.dp)) {
            Icon(HugeIcons.Cancel01, stringResource(R.string.assistant_overlay_remove), Modifier.size(16.dp))
        }
    }
}

@Composable
internal fun OverlayReplyImage(url: String) {
    AsyncImage(
        url, stringResource(R.string.assistant_overlay_image),
        Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(RoundedCornerShape(18.dp)),
    )
}

@Composable
internal fun PendingToolCard(
    tool: UIMessagePart.Tool,
    onApproval: (approved: Boolean) -> Unit,
    onOpenConversation: () -> Unit,
) {
    val isAskUser = tool.toolName == ASK_USER_TOOL_NAME
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (isAskUser) {
                    stringResource(R.string.floating_chat_ask_user)
                } else {
                    stringResource(R.string.floating_chat_tool_request, tool.toolName.substringAfterLast("__"))
                },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            if (!isAskUser && tool.input.isNotBlank()) {
                Text(
                    text = tool.input.take(300),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                if (isAskUser) {
                    Button(onClick = onOpenConversation) { Text(stringResource(R.string.assistant_overlay_answer)) }
                } else {
                    OutlinedButton(onClick = { onApproval(false) }) { Text(stringResource(R.string.assistant_overlay_reject)) }
                    Button(onClick = { onApproval(true) }) { Text(stringResource(R.string.assistant_overlay_allow)) }
                }
            }
        }
    }
}

@Composable
private fun OverlayInput(
    draft: String,
    onDraftChange: (String) -> Unit,
    enabled: Boolean,
    canSend: Boolean,
    onSend: () -> Unit,
    focusRequester: FocusRequester,
    activity: OverlayActivity,
    partialTranscript: String,
    maxLines: Int,
    onCancelListeningForTyping: () -> Unit,
    placeholder: String,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge.copy(fontSize = 18.sp, color = colors.onSurface)
    val keyboard = LocalSoftwareKeyboardController.current
    val preview = activity.listening
    val minHeight = if (maxLines == 1) 32.dp else 40.dp
    val padding = if (maxLines == 1) 0.dp else 4.dp
    Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = padding)) {
        BasicTextField(
            value = draft, onValueChange = onDraftChange, enabled = enabled,
            modifier = Modifier.fillMaxWidth().alpha(if (preview) 0f else 1f).focusRequester(focusRequester).onFocusChanged {
                if (it.isFocused) onCancelListeningForTyping()
            },
            textStyle = style, cursorBrush = SolidColor(colors.primary), maxLines = maxLines,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { if (canSend) onSend() }),
            decorationBox = { field ->
                Box(Modifier.heightIn(min = minHeight), contentAlignment = Alignment.CenterStart) {
                    if (draft.isEmpty() && !preview) {
                        Text(placeholder, style = style, color = colors.onSurfaceVariant, maxLines = minOf(maxLines, 2), overflow = TextOverflow.Ellipsis)
                    }
                    field()
                }
            },
        )
        // Keep the real field mounted so the same tap can transfer focus after cancelling ASR.
        if (preview) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = minHeight).clickable(enabled = enabled) {
                    onCancelListeningForTyping()
                    focusRequester.requestFocus()
                    keyboard?.show()
                },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    partialTranscript.ifBlank { stringResource(R.string.assistant_overlay_listening) },
                    Modifier.weight(1f), style = style, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
                    color = if (partialTranscript.isBlank()) colors.onSurfaceVariant else colors.onSurface,
                )
                GeminiWaveform(activity.audioLevel, Modifier.size(42.dp, 22.dp))
            }
        }
    }
}

private fun ColorScheme.actionContainer(action: OverlayActionItem) =
    if (action.selected) surfaceContainerHighest else surfaceContainerHigh

private fun ColorScheme.actionTint(action: OverlayActionItem) = when {
    !action.enabled -> onSurface.copy(alpha = 0.48f)
    action.selected -> primary
    else -> onSurface
}

@Composable
private fun ActionPill(action: OverlayActionItem) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.height(36.dp).clip(CircleShape)
            .background(colors.actionContainer(action))
            .semantics { selected = action.selected }
            .clickable(enabled = action.enabled, role = Role.Button, onClick = action.onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val tint = colors.actionTint(action)
        Icon(action.icon, null, Modifier.size(18.dp), tint = tint)
        Text(action.label, color = tint, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun OverlayPlusTileTray(actions: List<OverlayActionItem>, columns: Int, close: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 10.dp, bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        actions.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { action ->
                    val tint = colors.actionTint(action)
                    Column(
                        Modifier.weight(1f).height(76.dp).clip(RoundedCornerShape(24.dp))
                            .background(colors.actionContainer(action))
                            .semantics { selected = action.selected }
                            .clickable(enabled = action.enabled, role = Role.Button) { close(); action.onClick() }
                            .padding(horizontal = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                    ) {
                        Icon(action.icon, null, Modifier.size(24.dp), tint = tint)
                        Text(
                            action.label, style = MaterialTheme.typography.labelMedium, color = tint,
                            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

private val OrbShadow = Shadow(radius = 6.dp, offset = DpOffset(0.dp, 2.dp), alpha = 0.3f)

/** The host controls the hit region (60dp on the wake window); never intercept its drag with Surface. */
@Composable
internal fun UnifiedFloatingMiniOrb(activity: OverlayActivity, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        UnifiedAssistantMiniOrb(activity, onClick)
    }
}

@Composable
private fun UnifiedAssistantMiniOrb(activity: OverlayActivity, onClick: () -> Unit) {
    val layers = rememberAppLogoLayers()
    val position = remember { Animatable(0f) }
    val spin = remember { Animatable(0f) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val resumed = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val morphing = resumed && (activity.generating || activity.listening)
    LaunchedEffect(morphing) {
        val morphSpring = spring<Float>(dampingRatio = 0.6f, stiffness = 200f, visibilityThreshold = 0.1f)
        if (!morphing) {
            position.animateTo(ceil(position.value), morphSpring)
            return@LaunchedEffect
        }
        launch {
            spin.animateTo(spin.value + 360f, infiniteRepeatable(tween(4666, easing = LinearEasing)))
        }
        while (true) {
            val step = launch { position.animateTo(floor(position.value) + 1f, morphSpring) }
            delay(650)
            step.join()
        }
    }
    val shape = logoMorphShape(position.value, spin.value)
    val colors = MaterialTheme.colorScheme
    val status = when {
        activity.error -> R.string.assistant_overlay_error
        activity.pendingTools -> R.string.assistant_overlay_approval
        activity.listening -> R.string.assistant_overlay_listening
        activity.generating -> R.string.assistant_overlay_generating
        activity.hasReply -> R.string.assistant_overlay_reply_ready
        else -> null
    }
    val description = stringResource(status ?: R.string.assistant_overlay_restore)
    val restoreLabel = stringResource(R.string.assistant_overlay_restore)
    // Physical taps are handled together with drag. Keep an accessibility click action.
    Box(Modifier.padding(4.dp).semantics(mergeDescendants = true) {
        role = Role.Button
        contentDescription = description
        onClick(label = restoreLabel) { onClick(); true }
    }) {
        Box(
            Modifier.requiredSize(52.dp)
                // The window shadow cache retains each unique morph outline. Paint it directly instead.
                .drawBehind { with(DropShadowPainter(shape, OrbShadow)) { draw(size) } }
                .clip(shape)
                .drawAppLogo(layers),
        )
        if (status != null) {
            val alert = activity.error || activity.pendingTools
            val tint = if (alert) colors.onError else colors.onPrimary
            Box(
                Modifier.align(Alignment.TopEnd).size(22.dp).border(2.dp, colors.surface, CircleShape)
                    .padding(2.dp).background(if (alert) colors.error else colors.primary, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                val icon = when {
                    activity.error -> HugeIcons.Alert01
                    activity.pendingTools -> HugeIcons.Wrench01
                    activity.listening -> HugeIcons.Mic01
                    activity.generating -> HugeIcons.Sparkles
                    else -> HugeIcons.Tick01
                }
                if (activity.listening && resumed && !alert) {
                    GeminiWaveform(activity.audioLevel, Modifier.size(12.dp), tint, bars = 5)
                } else {
                    Icon(icon, null, Modifier.size(12.dp), tint = tint)
                }
            }
        }
    }
}