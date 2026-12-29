package me.rerere.rikkahub.ui.assistant

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.AbsoluteRoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.OrbStage
import me.rerere.rikkahub.assistant.ToolOutcome
import me.rerere.rikkahub.assistant.clockAction
import me.rerere.rikkahub.assistant.clockFields
import me.rerere.rikkahub.assistant.isClockTool
import me.rerere.rikkahub.assistant.outcome
import me.rerere.rikkahub.data.ai.tools.local.ALARM_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.SELF_WAKE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.SentSystemAlarms
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.sign

private val fence = Regex("""(?m)^\h*```[^`\r\n]*(?:\n|$)""")
private val heading = Regex("""(?m)^\h*#{1,6}\h+""")
private val link = Regex("""!?\[([^]\r\n]+)]\([^\r\n)]*\)""")
private val emphasis = Regex("""(?<!\w)_([^_\n]+)_(?!\w)|\*(?!\s)([^*\n]+)(?<!\s)\*""")
private val horizontalSpace = Regex("""\h+""")
private val blankLines = Regex("""\n{3,}""")

internal fun cleanOrbReplyPreview(raw: String, maxChars: Int = Int.MAX_VALUE): String {
    if (maxChars <= 0) return ""
    val text = raw.replace("\r\n", "\n").replace('\r', '\n')
        .replace(fence, "").replace(heading, "").replace(link, "$1")
        .replace("`", "").replace("**", "").replace("__", "").replace(emphasis, "$1$2")
        .replace(horizontalSpace, " ").replace(" \n", "\n").replace("\n ", "\n")
        .replace(blankLines, "\n\n").trim()
    if (text.length <= maxChars) return text
    return text.take(maxChars - 1).dropLastWhile { it.isHighSurrogate() || it.isWhitespace() } + "…"
}

internal data class OrbReplyDigest(
    val kind: Kind,
    val text: String,
    val key: String,
    val stringRes: Int? = null,
) {
    enum class Kind { TOOL, ERROR, REPLY, RUNNING, DONE }

    val stage get() = when (kind) {
        Kind.RUNNING -> OrbStage.TOOL_RUNNING
        Kind.DONE -> OrbStage.TOOL_DONE
        Kind.REPLY -> OrbStage.FINAL_REPLY
        else -> null
    }
}

private fun UIMessagePart.Tool.progressDigest(
    turn: String,
    zone: ZoneId,
    sentAlarms: SentSystemAlarms?,
): OrbReplyDigest? {
    val result = outcome(sentAlarms)
    val kind = orbProgressKind(result)
    fun status(res: Int, arg: String = "") = OrbReplyDigest(kind, arg, "${kind.name}:$turn$toolCallId", res)

    fun failed() = OrbReplyDigest(OrbReplyDigest.Kind.ERROR, "", "err:$turn$toolCallId", R.string.assistant_orb_call_failed)
    val wake = toolName == SELF_WAKE_TOOL_NAME
    if (!isClockTool(toolName)) {
        val name = toolName.substringAfterLast("__").replace('_', ' ').take(48)
        if (isExecuted) return when {
            kind == OrbReplyDigest.Kind.ERROR -> failed()
            toolName == "get_time_info" -> status(R.string.assistant_orb_time_done)
            toolName == "search_web" -> status(R.string.assistant_orb_search_done)
            else -> status(R.string.assistant_orb_call_done, name)
        }
        return when (toolName) {
            "get_time_info" -> status(R.string.assistant_orb_time)
            "search_web" -> status(R.string.assistant_orb_search)
            "phone_use" -> status(R.string.assistant_orb_phone)
            "system_settings" -> status(R.string.assistant_orb_settings)
            "weather" -> status(R.string.assistant_orb_weather)
            else -> status(R.string.assistant_orb_call, name)
        }
    }

    val args = inputAsJson() as? JsonObject
    val action = args.clockAction(wake)
    if (action != "set" && (wake || action != "set_timer")) {
        if (!isExecuted) return status(R.string.assistant_orb_manage)
        if (result == ToolOutcome.Failure) return failed()
        if (result == ToolOutcome.Unconfirmed) return null
        return when (action) {
            "list" -> status(R.string.assistant_orb_tasks_listed)
            "cancel" -> status(R.string.assistant_orb_task_cancelled)
            "open_system_alarms" -> status(R.string.assistant_orb_clock_requested)
            else -> null
        }
    }
    // Proposed arguments may describe progress but cannot confirm a schedule.
    val data = if (isExecuted) result.clock ?: return null else args
    val fields = data.clockFields(action)
    val reminder = fields.kind == "reminder"
    val timer = fields.kind == "timer"
    val at = fields.clockTime(zone)
    val seconds = fields.seconds
    val minutes = fields.minutes
    if (!isExecuted) return when {
        wake -> status(R.string.assistant_orb_wake)
        timer -> status(R.string.assistant_orb_timer)
        reminder -> status(R.string.assistant_orb_reminder)
        minutes != null -> status(R.string.assistant_orb_alarm_minutes, minutes.toString())
        seconds != null -> status(R.string.assistant_orb_alarm_seconds, seconds.toString())
        at != null -> status(R.string.assistant_orb_alarm_at, at)
        else -> status(R.string.assistant_orb_alarm)
    }
    if (data?.get("status") == JsonPrimitive("intent_sent")) return when {
        timer && minutes != null -> status(R.string.assistant_orb_timer_sent_minutes, minutes.toString())
        timer && seconds != null -> status(R.string.assistant_orb_timer_sent_seconds, seconds.toString())
        !timer && !reminder && at != null -> status(R.string.assistant_orb_alarm_sent_at, at)
        else -> null
    }
    return when {
        wake && at != null -> status(R.string.assistant_orb_wake_done_at, at)
        wake -> status(R.string.assistant_orb_wake_done)
        reminder && at != null -> status(R.string.assistant_orb_reminder_done_at, at)
        reminder -> status(R.string.assistant_orb_reminder_done)
        at != null -> status(R.string.assistant_orb_alarm_done_at, at)
        fields.kind == "alarm" -> status(R.string.assistant_orb_alarm_done)
        minutes != null -> status(R.string.assistant_orb_timer_done_minutes, minutes.toString())
        seconds != null -> status(R.string.assistant_orb_timer_done_seconds, seconds.toString())
        timer -> null
        else -> status(R.string.assistant_orb_alarm_done)
    }
}

internal fun GeminiAssistantUiState.replyText() = reply.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

internal fun orbReplyDigest(
    state: GeminiAssistantUiState,
    zone: ZoneId = ZoneId.systemDefault(),
    toolPromptFormatter: (Int, String) -> String,
): OrbReplyDigest? {
    val tools = state.pendingTools
    if (tools.isNotEmpty()) return OrbReplyDigest(
        OrbReplyDigest.Kind.TOOL, toolPromptFormatter(tools.size, tools.first().toolName),
        "tool:${tools.joinToString(",") { it.toolCallId }}",
    )
    val turn = state.userMessageId?.let { "$it:" }.orEmpty()
    val tool = state.currentOrbTool()
    // Dismissing one call must not dismiss the next one with the same provider ID.
    fun UIMessagePart.Tool.progress(): OrbReplyDigest? {
        val sentAlarms = if (isExecuted && toolName == ALARM_TOOL_NAME) SentSystemAlarms() else null
        var ordinal = 0
        for (part in state.reply) {
            if (part === this) break
            if (part is UIMessagePart.Tool) {
                ordinal++
                sentAlarms?.recordFromToolPart(part)
            }
        }
        return progressDigest("$turn$ordinal:", zone, sentAlarms)
    }
    if (state.generating) return tool?.progress()
    state.error?.trim()?.let { return OrbReplyDigest(OrbReplyDigest.Kind.ERROR, it, "err:$turn$it") }
    // A pre-tool sentence is not a final reply. Keep a confirmed action until new text arrives.
    val confirmed = tool?.takeIf { it.isExecuted }?.progress()
    val reply = if (confirmed == null) state.replyText() else state.reply.takeLastWhile { it !== tool }
        .filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    if (reply.isBlank()) return confirmed
    val preview = cleanOrbReplyPreview(reply)
    if (preview.isEmpty()) return confirmed
    return OrbReplyDigest(OrbReplyDigest.Kind.REPLY, preview, "reply:$turn${reply.hashCode()}:${reply.length}")
}

internal data class OrbReplyState(
    val wasPill: Boolean = false,
    val lastExpandedDigestKey: String? = null,
    val dismissedKey: String? = null,
    val dismissedErrorKey: String? = null,
) {
    fun advance(pill: Boolean, state: GeminiAssistantUiState, digest: OrbReplyDigest?): OrbReplyState {
        if (!pill) return OrbReplyState(lastExpandedDigestKey = digest?.key)
        // Only the previous expanded frame was seen. Capture alone is not a new turn.
        val baseline = if (wasPill) dismissedKey else lastExpandedDigestKey
        return copy(
            wasPill = true,
            dismissedKey = when {
                state.generating && digest == null -> baseline?.takeIf {
                    it.startsWith("RUNNING:") || it.startsWith("DONE:")
                }
                baseline?.startsWith("err:") == true && baseline != digest?.key -> null
                else -> baseline
            },
            dismissedErrorKey = dismissedErrorKey?.takeIf { it == digest?.key },
        )
    }

    fun active(digest: OrbReplyDigest?) = digest?.takeIf {
        wasPill && it.key != dismissedKey && it.key != dismissedErrorKey
    }

    // An ASR error temporarily covers the previous reply. Swiping it must not unhide that reply.
    fun dismiss(digest: OrbReplyDigest) = if (digest.kind == OrbReplyDigest.Kind.ERROR) {
        copy(dismissedErrorKey = digest.key)
    } else {
        copy(dismissedKey = digest.key)
    }
}

/** The orb space already includes the outer edge margin, cutouts and IME clearance. */
internal class OrbBubbleLayout(val orb: IntRect, private val space: AssistantDragPhysics, gap: Int) {
    val onRight = orb.center.x >= space.window.width / 2
    private val anchor = if (onRight) orb.left - gap else orb.right + gap
    val availableWidth = (if (onRight) anchor - space.bars.left else space.window.width - space.bars.right - anchor)
        .coerceAtLeast(0)

    fun position(size: IntSize) = IntOffset(
        if (onRight) anchor - size.width else anchor,
        (orb.center.y - size.height / 2).coerceIn(space.bars.top, space.bars.top + (space.height - size.height).coerceAtLeast(0)),
    )

    fun touchableRects(size: IntSize, scale: Float = 1f, translationX: Float = 0f): List<IntRect> {
        if (size == IntSize.Zero || scale == 0f) return listOf(orb)
        val point = position(size)
        val left = point.x + translationX + if (onRight) size.width * (1f - scale) else 0f
        val top = point.y + size.height * (1f - scale) / 2f
        val bounds = Rect(left, top, left + size.width * scale, top + size.height * scale)
        return listOf(orb, touchableBounds(bounds, hidden = false))
    }
}

internal fun orbSwipeDirection(offset: Float, velocity: Float, density: Float): Float = when {
    abs(offset) >= 48f * density -> offset.sign
    abs(velocity) >= 520f * density -> velocity.sign
    else -> 0f
}

@Composable
internal fun AssistantOrbReplyBubble(
    digest: OrbReplyDigest,
    layout: OrbBubbleLayout,
    onTouchableBoundsChanged: (List<IntRect>) -> Unit,
    onExpand: () -> Unit,
    onDismiss: () -> Unit,
    onVisible: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val onRight = layout.onRight
    val displayDensity = LocalDensity.current
    val maxWidth = minOf(248.dp, with(displayDensity) { layout.availableWidth.toDp() })
    var bubbleSize by remember { mutableStateOf(IntSize.Zero) }
    val scrollState = key(digest.key) { rememberScrollState() }
    val pop = remember { Animatable(0f) }
    LaunchedEffect(Unit) { pop.animateTo(1f, spring(Spring.DampingRatioNoBouncy, 420f)) }
    var swipe by remember(digest.key) { mutableFloatStateOf(0f) }
    val scale = 0.76f + 0.24f * pop.value
    val translation = swipe + (if (onRight) 1f else -1f) * with(displayDensity) { 8.dp.toPx() } * (1f - pop.value)
    val opacity = pop.value * (1f - abs(swipe) / with(displayDensity) { 220.dp.toPx() }).coerceIn(0f, 1f)
    if (opacity > 0f && bubbleSize != IntSize.Zero) {
        LaunchedEffect(digest.key) { onVisible() }
    }
    SideEffect {
        onTouchableBoundsChanged(if (opacity == 0f) listOf(layout.orb) else layout.touchableRects(bubbleSize, scale, translation))
    }
    val colors = MaterialTheme.colorScheme
    val error = digest.kind == OrbReplyDigest.Kind.ERROR
    Surface(
        onClick = onExpand,
        modifier = modifier.absoluteOffset { layout.position(bubbleSize) }
            .widthIn(min = minOf(84.dp, maxWidth), max = maxWidth)
            .heightIn(max = 116.dp)
            .onSizeChanged { bubbleSize = it }
            .pointerInput(digest.key) {
                coroutineScope {
                    val tracker = VelocityTracker()
                    var motion: Job? = null
                    fun settle(direction: Float) {
                        motion = launch {
                            val target = direction * 220.dp.toPx()
                            animate(swipe, target, animationSpec = if (direction == 0f) spring() else tween(140)) { x, _ ->
                                swipe = x
                            }
                            if (direction != 0f) onDismiss()
                        }
                    }
                    detectHorizontalDragGestures(
                        onDragStart = {
                            motion?.cancel()
                            tracker.resetTracking()
                        },
                        onHorizontalDrag = { change, dx ->
                            tracker.addPosition(change.uptimeMillis, change.position)
                            swipe += dx
                        },
                        onDragEnd = { settle(orbSwipeDirection(swipe, tracker.calculateVelocity().x, density)) },
                        onDragCancel = { settle(0f) },
                    )
                }
            }.graphicsLayer {
                transformOrigin = TransformOrigin(if (onRight) 1f else 0f, 0.5f)
                scaleX = scale
                scaleY = scale
                translationX = translation
                alpha = opacity
            },
        shape = AbsoluteRoundedCornerShape(
            topLeft = 18.dp, topRight = 18.dp,
            bottomRight = if (onRight) 5.dp else 18.dp, bottomLeft = if (onRight) 18.dp else 5.dp,
        ),
        color = if (error) colors.errorContainer else colors.surfaceContainerHigh,
        contentColor = if (error) colors.onErrorContainer else colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f)),
        shadowElevation = 6.dp,
    ) {
        Column(
            Modifier.drawWithContent {
                drawContent()
                val max = scrollState.maxValue
                if (max > 0) {
                    val track = (size.height - 20.dp.toPx()).coerceAtLeast(0f)
                    val thumb = (track * size.height / (size.height + max)).coerceIn(minOf(track, 12.dp.toPx()), track)
                    val top = 10.dp.toPx() + (track - thumb) * scrollState.value / max
                    val x = size.width - 6.dp.toPx()
                    drawLine(
                        colors.onSurfaceVariant.copy(alpha = 0.38f), Offset(x, top), Offset(x, top + thumb),
                        strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round,
                    )
                }
            }.verticalScroll(scrollState).padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            if (digest.kind == OrbReplyDigest.Kind.TOOL) {
                Box(Modifier.padding(bottom = 5.dp).size(24.dp, 4.dp).background(colors.primary, CircleShape))
            }
            val message = digest.stringRes?.let { stringResource(it, digest.text) } ?: digest.text
            Text(message, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
