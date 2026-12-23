package me.rerere.rikkahub.ui.assistant

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.shadow.DropShadowPainter
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.SubcomposeLayout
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
import androidx.compose.ui.unit.Constraints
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
import me.rerere.hugeicons.stroke.Mic01
import me.rerere.hugeicons.stroke.Remove01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AttachedScreenSnapshot
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import me.rerere.rikkahub.data.ai.tools.local.ASK_USER_TOOL_NAME
import me.rerere.rikkahub.ui.components.ui.drawAppLogo
import me.rerere.rikkahub.ui.components.ui.logoMorphShape
import me.rerere.rikkahub.ui.components.ui.rememberAppLogoLayers

internal data class OverlayActionItem(
    val id: String,
    val label: String,
    val icon: ImageVector,
    val selected: Boolean = false,
    val enabled: Boolean = true,
    val badgeDot: Boolean = false,
    val onClick: () -> Unit,
)

internal data class OverlayQueueState(val count: Int, val paused: Boolean, val onResume: () -> Unit)

internal data class OverlayActivity(
    val generating: Boolean = false,
    val listening: Boolean = false,
    val audioLevel: Float = 0f,
    val error: Boolean = false,
    val pendingTools: Boolean = false,
    val hasReply: Boolean = false,
)

internal fun showOverlaySend(generating: Boolean, supportsQueue: Boolean, draft: String, hasAttachment: Boolean = false) =
    !generating || supportsQueue && (draft.isNotBlank() || hasAttachment)

/** Budget the controls first. Message history and the queue use only the remaining height. */
internal class OverlayViewport(height: Dp, capsule: Boolean, trayOpen: Boolean) {
    val inlineControls = capsule || height < 240.dp || (trayOpen && height < 360.dp)
    val singleActionRow = inlineControls || trayOpen
    val maxLines = when {
        capsule -> 1
        inlineControls || trayOpen -> 2
        else -> 4
    }
    val actionReserve = if (singleActionRow) 40.dp else 80.dp
    private val trayReserve = if (trayOpen) 96.dp else 0.dp
    private val remaining = (height - actionReserve - trayReserve).coerceAtLeast(0.dp)
    val handleHeight = minOf(if (inlineControls) 14.dp else 20.dp, remaining)
    val bottom = minOf(if (inlineControls) 6.dp else 10.dp, remaining - handleHeight)
    val inputLimit = minOf(
        when {
            capsule -> 32.dp
            inlineControls -> 56.dp
            else -> 112.dp
        },
        (remaining - handleHeight - bottom - if (inlineControls) 0.dp else 48.dp).coerceAtLeast(0.dp),
    )
}

/** Both window hosts own placement and the draft. A non-null queue opts into sending during generation. */
@Composable
internal fun UnifiedAssistantOverlayCard(
    title: String,
    activity: OverlayActivity,
    draft: String,
    onDraftChange: (String) -> Unit,
    canSend: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onMinimize: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    subtitleError: Boolean = false,
    hasAttachment: Boolean = false,
    compact: Boolean = false,
    panelMaxHeight: Dp? = null,
    keyboardOpen: Boolean = false,
    hasConversation: Boolean = true,
    inputEnabled: Boolean = true,
    partialTranscript: String = "",
    onCancelListeningForTyping: () -> Unit = {},
    onMicClick: (() -> Unit)? = null,
    micLabel: String = stringResource(R.string.assistant_overlay_mic),
    stopLabel: String = stringResource(R.string.assistant_overlay_stop),
    primaryAction: OverlayActionItem? = null,
    secondaryActions: List<OverlayActionItem> = emptyList(),
    queue: OverlayQueueState? = null,
    focusRequester: FocusRequester = remember { FocusRequester() },
    body: @Composable ColumnScope.() -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    var plusMenuOpen by rememberSaveable { mutableStateOf(false) }
    val isCompactCapsule = compact && !keyboardOpen && !hasConversation && !plusMenuOpen && subtitle == null &&
        !activity.error && !hasAttachment && !activity.pendingTools && (queue?.count ?: 0) == 0
    val radius by animateDpAsState(
        if (isCompactCapsule) 38.dp else 28.dp,
        MaterialTheme.motionScheme.defaultSpatialSpec(), label = "card corners",
    )
    val alphas = rememberGlowAlphas(activity.listening, activity.generating, activity.audioLevel)
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val showSend = showOverlaySend(activity.generating, queue != null, draft, hasAttachment)
    val sendEnabled = inputEnabled && canSend && showSend
    Surface(
        modifier = modifier.geminiGlow(radius, activity.listening || activity.generating, alphas),
        shape = RoundedCornerShape(radius),
        color = colors.surfaceContainer.copy(alpha = 1f),
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.42f)),
        shadowElevation = 8.dp,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().geminiIllumination(alphas)) {
            // A wrap-content window can remeasure at its previous height. Keep the line budget
            // based on display insets, not the size of the draft that was just measured.
            val viewport = OverlayViewport(panelMaxHeight ?: maxHeight, isCompactCapsule, plusMenuOpen)
            val controls: @Composable () -> Unit = {
                val size = if (viewport.inlineControls) 32.dp else 40.dp
                IconButton(onClick = { focus.clearFocus(); keyboard?.hide(); onMinimize() }, Modifier.size(size)) {
                    Icon(HugeIcons.Remove01, stringResource(R.string.assistant_overlay_minimize))
                }
                IconButton(onClick = onClose, Modifier.size(size)) {
                    Icon(HugeIcons.Cancel01, stringResource(R.string.assistant_overlay_close))
                }
            }
            // Do not feed spring-interpolated text field heights back into the floating WM root.
            val sizeAnimation = if (panelMaxHeight != null && keyboardOpen) Modifier else {
                Modifier.animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec(), alignment = Alignment.BottomCenter)
            }
            Column(
                Modifier.fillMaxWidth().then(sizeAnimation)
                    .padding(horizontal = 14.dp).padding(bottom = viewport.bottom),
            ) {
                Box(Modifier.fillMaxWidth().height(viewport.handleHeight), contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.padding(top = 6.dp).size(36.dp, 3.dp)
                        .background(colors.onSurfaceVariant.copy(alpha = 0.52f), CircleShape))
                }
                if (!viewport.inlineControls) {
                    Row(Modifier.fillMaxWidth().heightIn(max = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (activity.generating) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(HugeIcons.Sparkles, null, Modifier.size(20.dp), tint = colors.primary)
                        }
                        Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                            Text(
                                title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleSmallEmphasized,
                            )
                            if (subtitle != null) {
                                Text(
                                    subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (subtitleError) colors.error else colors.onSurfaceVariant,
                                )
                            }
                        }
                        controls()
                    }
                }
                if (!isCompactCapsule) {
                    val bodyScroll = rememberScrollState()
                    LaunchedEffect(activity.generating) {
                        if (activity.generating) snapshotFlow { bodyScroll.maxValue }.collect { bodyScroll.scrollTo(it) }
                    }
                    Column(
                        Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(bodyScroll),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        body()
                        if (queue != null && queue.count > 0) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                val label = if (queue.paused) R.string.assistant_overlay_paused else R.string.assistant_overlay_queued
                                Text(stringResource(label, queue.count), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                if (queue.paused) TextButton(onClick = queue.onResume) {
                                    Text(stringResource(R.string.assistant_overlay_resume))
                                }
                            }
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().heightIn(max = viewport.inputLimit),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) {
                        OverlayInput(
                            draft, onDraftChange, inputEnabled, sendEnabled, onSend, focusRequester,
                            activity, partialTranscript, viewport, onCancelListeningForTyping,
                            placeholder = stringResource(when {
                                activity.generating && queue != null -> R.string.assistant_overlay_queue_prompt
                                hasConversation -> R.string.assistant_overlay_reply_prompt
                                else -> R.string.assistant_overlay_prompt
                            }),
                        )
                    }
                    if (viewport.inlineControls) controls()
                }
                OverlayActionBar(
                    primaryAction, secondaryActions, plusMenuOpen, viewport.singleActionRow,
                    onPlusMenuOpenChange = { open ->
                        if (open) {
                            focus.clearFocus()
                            keyboard?.hide()
                        }
                        plusMenuOpen = open
                    },
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (onMicClick != null) {
                            IconButton(
                                onClick = { focus.clearFocus(); keyboard?.hide(); onMicClick() },
                                modifier = Modifier.size(40.dp),
                                colors = IconButtonDefaults.iconButtonColors(
                                    containerColor = if (activity.listening) colors.secondaryContainer else Color.Transparent,
                                    contentColor = if (activity.listening) colors.onSecondaryContainer else colors.onSurface,
                                ),
                            ) { Icon(HugeIcons.Mic01, micLabel) }
                        }
                        if (activity.generating) {
                            FilledTonalIconButton(onClick = onStop, modifier = Modifier.size(40.dp)) {
                                Icon(HugeIcons.Stop, stopLabel)
                            }
                        }
                        if (showSend) {
                            FilledIconButton(
                                onClick = onSend, enabled = sendEnabled, modifier = Modifier.size(40.dp),
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = colors.primary, contentColor = colors.onPrimary,
                                    disabledContainerColor = colors.surfaceContainerHighest,
                                    disabledContentColor = colors.onSurfaceVariant.copy(alpha = 0.48f),
                                ),
                            ) { Icon(HugeIcons.ArrowUp02, stringResource(R.string.assistant_overlay_send)) }
                        }
                    }
                }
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
internal fun OverlayScreenAttachment(
    attachment: AttachedScreenSnapshot,
    enabled: Boolean,
    onRetake: () -> Unit,
    onRemove: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Row(Modifier.padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (attachment.isTextFallback) {
                Text(stringResource(R.string.assistant_wake_screen_text), Modifier.weight(1f))
            } else {
                AsyncImage(
                    attachment.thumbnailUri, stringResource(R.string.assistant_overlay_attached),
                    Modifier.size(56.dp).clip(RoundedCornerShape(14.dp)),
                )
            }
            TextButton(onClick = onRetake, enabled = enabled) { Text(stringResource(R.string.assistant_overlay_retake)) }
            TextButton(onClick = onRemove, enabled = enabled) { Text(stringResource(R.string.assistant_overlay_remove)) }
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
    viewport: OverlayViewport,
    onCancelListeningForTyping: () -> Unit,
    placeholder: String,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge.copy(fontSize = 18.sp, color = colors.onSurface)
    val keyboard = LocalSoftwareKeyboardController.current
    val preview = activity.listening
    val minHeight = if (viewport.inlineControls) 32.dp else 40.dp
    val padding = if (viewport.inlineControls) 0.dp else 4.dp
    Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = padding)) {
        BasicTextField(
            value = draft, onValueChange = onDraftChange, enabled = enabled,
            modifier = Modifier.fillMaxWidth().alpha(if (preview) 0f else 1f).focusRequester(focusRequester).onFocusChanged {
                if (it.isFocused) onCancelListeningForTyping()
            },
            textStyle = style, cursorBrush = SolidColor(colors.primary), maxLines = viewport.maxLines,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { if (canSend) onSend() }),
            decorationBox = { field ->
                Box(Modifier.heightIn(min = minHeight), contentAlignment = Alignment.CenterStart) {
                    if (draft.isEmpty() && !preview) {
                        Text(placeholder, style = style, color = colors.onSurfaceVariant, maxLines = minOf(viewport.maxLines, 2), overflow = TextOverflow.Ellipsis)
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
                    Modifier.weight(1f), style = style, maxLines = viewport.maxLines, overflow = TextOverflow.Ellipsis,
                    color = if (partialTranscript.isBlank()) colors.onSurfaceVariant else colors.onSurface,
                )
                GeminiWaveform(activity.audioLevel, Modifier.size(42.dp, 22.dp))
            }
        }
    }
}

/** Measure in pixels, keeping the original priority order even if a later action is shorter. */
internal fun inlineActionCount(
    available: Int,
    primary: Int?,
    secondary: List<Int>,
    plus: Int,
    spacing: Int,
    trayOpen: Boolean = false,
): Int {
    if (secondary.isEmpty()) return 0
    val initial = if (primary == null) 0 else primary + spacing
    val all = initial + secondary.sum() + (secondary.size - 1) * spacing
    if (!trayOpen && all <= available) return secondary.size
    var remaining = available - plus - initial
    for ((index, width) in secondary.withIndex()) {
        remaining -= spacing + width
        if (remaining < 0) return index
    }
    return if (trayOpen) secondary.lastIndex else secondary.size
}

internal fun overlayTrayColumns(itemCount: Int, wide: Boolean): Int =
    if (!wide && itemCount == 4) 2 else itemCount.coerceIn(1, if (wide) 4 else 3)

private enum class ActionSlot { RIGHT, PLUS, PRIMARY, DOT, TRAY }

@Composable
private fun OverlayActionBar(
    primaryAction: OverlayActionItem?,
    secondaryActions: List<OverlayActionItem>,
    plusMenuOpen: Boolean,
    singleRow: Boolean,
    onPlusMenuOpenChange: (Boolean) -> Unit,
    rightCluster: @Composable () -> Unit,
) {
    SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
        val width = constraints.maxWidth
        val loose = Constraints(maxWidth = width, maxHeight = constraints.maxHeight)
        val right = subcompose(ActionSlot.RIGHT, rightCluster).single().measure(loose)
        val plus = subcompose(ActionSlot.PLUS) {
            val rotation by animateFloatAsState(
                if (plusMenuOpen) 45f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "more",
            )
            IconButton(onClick = { onPlusMenuOpenChange(!plusMenuOpen) }, modifier = Modifier.size(40.dp)) {
                Icon(
                    HugeIcons.Add01,
                    stringResource(if (plusMenuOpen) R.string.assistant_overlay_less else R.string.assistant_overlay_more),
                    Modifier.rotate(rotation),
                )
            }
        }.single().measure(loose)
        val spacing = 6.dp.roundToPx()
        val available = width - right.width - 24.dp.roundToPx()
        val primary = primaryAction?.let { action ->
            val limit = ((if (singleRow) available else width) - plus.width - spacing).coerceAtLeast(0)
            val iconOnly = singleRow && limit < 80.dp.roundToPx()
            subcompose(ActionSlot.PRIMARY) {
                if (iconOnly) {
                    IconButton(onClick = action.onClick, enabled = action.enabled, modifier = Modifier.size(40.dp)) {
                        Icon(action.icon, action.label)
                    }
                } else ActionPill(action)
            }.single().measure(Constraints(maxWidth = limit))
        }
        val secondary = secondaryActions.map { action ->
            subcompose(action.id) { ActionPill(action) }.single().measure(Constraints())
        }
        // Preserve the promoted prefix and a reachable + even if hiding the IME changes the width.
        val count = inlineActionCount(available, primary?.width, secondary.map { it.width }, plus.width, spacing, plusMenuOpen)
        val overflow = secondaryActions.drop(count)
        val left = buildList {
            if (overflow.isNotEmpty()) add(plus)
            if (primary != null) add(primary)
            addAll(secondary.take(count))
        }
        // At unusually large font scales move the cluster down instead of clipping priority zero.
        val stacked = !singleRow && left.isNotEmpty() && left.sumOf { it.width } + spacing * (left.size - 1) > available
        val rowHeight = maxOf(plus.height, right.height)
        val barHeight = if (stacked) rowHeight * 2 else rowHeight
        val dot = if (overflow.any { it.selected || it.badgeDot }) {
            subcompose(ActionSlot.DOT) {
                Box(Modifier.size(6.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
            }.single().measure(loose)
        } else null
        val maxTray = 240.dp.roundToPx()
        val trayMaxH = if (constraints.hasBoundedHeight) {
            minOf(maxTray, (constraints.maxHeight - barHeight).coerceAtLeast(0))
        } else maxTray
        val columns = overlayTrayColumns(overflow.size, wide = width >= 360.dp.roundToPx())
        val tray = subcompose(ActionSlot.TRAY) {
            if (overflow.isEmpty()) LaunchedEffect(Unit) { onPlusMenuOpenChange(false) }
            val motion = MaterialTheme.motionScheme
            AnimatedVisibility(
                visible = plusMenuOpen && overflow.isNotEmpty(),
                enter = expandVertically(motion.defaultSpatialSpec(), expandFrom = Alignment.Top),
                exit = shrinkVertically(motion.defaultSpatialSpec(), shrinkTowards = Alignment.Top),
            ) {
                OverlayPlusTileTray(overflow, columns) { onPlusMenuOpenChange(false) }
            }
        }.singleOrNull()?.measure(Constraints(maxWidth = width, maxHeight = trayMaxH))
        layout(width, barHeight + (tray?.height ?: 0)) {
            var x = 0
            left.forEach { action ->
                action.placeRelative(x, (rowHeight - action.height) / 2)
                x += action.width + spacing
            }
            dot?.placeRelative(plus.width - dot.width - 3.dp.roundToPx(), 4.dp.roundToPx())
            right.placeRelative(width - right.width, barHeight - rowHeight + (rowHeight - right.height) / 2)
            tray?.placeRelative(0, barHeight)
        }
    }
}

private fun ColorScheme.actionContainer(action: OverlayActionItem) =
    (if (action.selected) secondaryContainer else surfaceContainerHighest).copy(alpha = 1f)

private fun ColorScheme.actionTint(action: OverlayActionItem) = when {
    !action.enabled -> onSurface.copy(alpha = 0.48f)
    action.selected -> onSecondaryContainer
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
                        Modifier.weight(1f).height(84.dp).clip(RoundedCornerShape(24.dp))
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
                            textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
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
    Box(modifier.systemGestureExclusion(), contentAlignment = Alignment.Center) {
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
    // Touch belongs to the host (Compose on Power, FxGesture on FloatingX). Keep accessibility.
    Box(Modifier.padding(6.dp).semantics(mergeDescendants = true) {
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
