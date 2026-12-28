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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.OrbStage
import me.rerere.rikkahub.data.ai.tools.local.ALARM_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.SELF_WAKE_TOOL_NAME
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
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

private fun String.toolObject(): JsonObject? = try {
    Json.parseToJsonElement(this) as? JsonObject
} catch (_: IllegalArgumentException) {
    null
}

private fun JsonObject?.field(key: String) = (this?.get(key) as? JsonPrimitive)?.contentOrNull

private val clockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

private fun JsonObject?.clockTime(zone: ZoneId): String? {
    val hour = field("hour")?.toIntOrNull()
    val minute = field("minute")?.toIntOrNull()
    if (hour != null && hour in 0..23 && minute != null && minute in 0..59) {
        return "%02d:%02d".format(Locale.ROOT, hour, minute)
    }
    val trigger = field("trigger_at") ?: return null
    return try {
        val instant = trigger.toLongOrNull()?.let { Instant.ofEpochMilli(it) } ?: Instant.parse(trigger)
        clockFormat.format(instant.atZone(zone))
    } catch (_: DateTimeException) {
        null
    }
}

private fun JsonObject.indicatesFailure(): Boolean =
    "error" in this || field("ok") == "false" || field("success") == "false" ||
        field("cancelled") == "true" || field("canceled") == "true" || field("isError") == "true" ||
        when (field("status")?.lowercase()) {
            "error", "failed", "failure", "denied", "cancelled", "canceled", "not_found" -> true
            else -> false
        }

private fun UIMessagePart.isFailedResult(): Boolean = when (this) {
    is UIMessagePart.Text -> text.startsWith("Failed to execute MCP tool:") ||
        (text.firstOrNull { !it.isWhitespace() } == '{' && text.toolObject()?.indicatesFailure() == true)
    is UIMessagePart.ServerTool -> status == ServerToolStatus.FAILED
    is UIMessagePart.ToolResult -> (content as? JsonObject)?.indicatesFailure() == true
    else -> false
}

private fun UIMessagePart.Tool.progressDigest(turn: String, zone: ZoneId): OrbReplyDigest? {
    val kind = if (isExecuted) OrbReplyDigest.Kind.DONE else OrbReplyDigest.Kind.RUNNING
    fun status(res: Int, arg: String = "") = OrbReplyDigest(kind, arg, "${kind.name}:$turn$toolCallId", res)

    fun failed() = OrbReplyDigest(OrbReplyDigest.Kind.ERROR, "", "err:$turn$toolCallId", R.string.assistant_orb_call_failed)
    val wake = toolName == SELF_WAKE_TOOL_NAME
    if (!wake && toolName != ALARM_TOOL_NAME) {
        val name = toolName.substringAfterLast("__").replace('_', ' ').take(48)
        if (isExecuted) return when {
            output.any { it.isFailedResult() } -> failed()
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

    val args = input.toolObject()
    val action = args.field("action") ?: "set"
    if (action != "set" && (wake || action != "set_timer")) {
        if (!isExecuted) return status(R.string.assistant_orb_manage)
        val result = (output.singleOrNull() as? UIMessagePart.Text)?.text?.toolObject() ?: return null
        return when {
            result.indicatesFailure() -> failed()
            action == "list" && result["entries"] is JsonArray -> status(R.string.assistant_orb_tasks_listed)
            action == "cancel" && result.field("cancelled")?.toIntOrNull() != null -> status(R.string.assistant_orb_task_cancelled)
            action == "open_system_alarms" && result.field("status") == "intent_sent" -> status(R.string.assistant_orb_clock_requested)
            else -> null
        }
    }
    // Only the local result, never a proposed argument or model text, may confirm an action.
    val data = if (isExecuted) {
        val result = (output.singleOrNull() as? UIMessagePart.Text)?.text?.toolObject() ?: return null
        if (result.indicatesFailure() || "entries" in result || "cancelled" in result) return null
        result
    } else args
    val clockKind = data.field("kind") ?: if (action == "set_timer") "timer" else args.field("kind")
    val reminder = clockKind == "reminder"
    val timer = clockKind == "timer"
    val at = if (timer) null else data.clockTime(zone)
    val seconds = (data.field("duration_seconds") ?: data.field("delay_seconds"))?.toIntOrNull()?.takeIf { it > 0 }
    val minutes = data.field("after_minutes")?.toIntOrNull()?.takeIf { it > 0 }
        ?: seconds?.takeIf { it % 60 == 0 }?.div(60)
    if (!isExecuted) return when {
        wake -> status(R.string.assistant_orb_wake)
        timer -> status(R.string.assistant_orb_timer)
        reminder -> status(R.string.assistant_orb_reminder)
        minutes != null -> status(R.string.assistant_orb_alarm_minutes, minutes.toString())
        seconds != null -> status(R.string.assistant_orb_alarm_seconds, seconds.toString())
        at != null -> status(R.string.assistant_orb_alarm_at, at)
        else -> status(R.string.assistant_orb_alarm)
    }
    val outcome = data.field("status")
    if (outcome == "intent_sent") return when {
        timer && minutes != null -> status(R.string.assistant_orb_timer_sent_minutes, minutes.toString())
        timer && seconds != null -> status(R.string.assistant_orb_timer_sent_seconds, seconds.toString())
        !timer && !reminder && at != null -> status(R.string.assistant_orb_alarm_sent_at, at)
        else -> null
    }
    if (data.field("target") == "system_clock" || (outcome != null && outcome != "scheduled")) return null
    if (at == null && minutes == null && seconds == null && data.field("label").isNullOrBlank()) return null
    return when {
        wake && at != null -> status(R.string.assistant_orb_wake_done_at, at)
        wake -> status(R.string.assistant_orb_wake_done)
        reminder && at != null -> status(R.string.assistant_orb_reminder_done_at, at)
        reminder -> status(R.string.assistant_orb_reminder_done)
        at != null -> status(R.string.assistant_orb_alarm_done_at, at)
        clockKind == "alarm" -> status(R.string.assistant_orb_alarm_done)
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
    if (state.generating) return tool?.progressDigest(turn, zone)
    state.error?.trim()?.let { return OrbReplyDigest(OrbReplyDigest.Kind.ERROR, it, "err:$turn$it") }
    // A pre-tool sentence is not a final reply. Keep a confirmed action until new text arrives.
    val confirmed = tool?.takeIf { it.isExecuted }?.progressDigest(turn, zone)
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
