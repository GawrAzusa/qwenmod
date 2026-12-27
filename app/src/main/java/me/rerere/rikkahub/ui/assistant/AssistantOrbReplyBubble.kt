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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.AbsoluteRoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import kotlin.math.abs
import kotlin.math.sign

private val fence = Regex("""(?m)^\h*```[^`\r\n]*$""")
private val heading = Regex("""(?m)^\h*#{1,6}\h+""")
private val link = Regex("""!?\[([^]\r\n]+)]\([^\r\n)]*\)""")
private val emphasis = Regex("""(?<!\w)_([^_\n]+)_(?!\w)|\*(?!\s)([^*\n]+)(?<!\s)\*""")
private val whitespace = Regex("""\s+""")

internal fun cleanOrbReplyPreview(raw: String, maxChars: Int = 140): String {
    if (maxChars <= 0) return ""
    val text = raw.replace(fence, "").replace(heading, "").replace(link, "$1")
        .replace("`", "").replace("**", "").replace("__", "").replace(emphasis, "$1$2")
        .replace(whitespace, " ").trim()
    if (text.length <= maxChars) return text
    return text.take(maxChars - 1).dropLastWhile { it.isHighSurrogate() || it.isWhitespace() } + "…"
}

internal data class OrbReplyDigest(val kind: Kind, val text: String, val key: String) {
    enum class Kind { TOOL, ERROR, REPLY }
}

internal fun GeminiAssistantUiState.replyText() = reply.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

internal fun orbReplyDigest(state: GeminiAssistantUiState, toolPromptFormatter: (Int, String) -> String): OrbReplyDigest? {
    val tools = state.pendingTools
    if (tools.isNotEmpty()) return OrbReplyDigest(
        OrbReplyDigest.Kind.TOOL, toolPromptFormatter(tools.size, tools.first().toolName),
        "tool:${tools.joinToString(",") { it.toolCallId }}",
    )
    if (state.generating) return null
    val turn = state.userMessageId?.let { "$it:" }.orEmpty()
    state.error?.trim()?.let { return OrbReplyDigest(OrbReplyDigest.Kind.ERROR, it, "err:$turn$it") }
    val reply = state.replyText()
    if (reply.isBlank()) return null
    val preview = cleanOrbReplyPreview(reply)
    if (preview.isEmpty()) return null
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
                state.generating && digest == null -> null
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

    fun touchableRects(size: IntSize) = if (size == IntSize.Zero) listOf(orb) else listOf(orb, IntRect(position(size), size))
}

internal fun orbSwipeDirection(offset: Float, velocity: Float, density: Float): Float = when {
    abs(offset) >= 48f * density -> offset.sign
    abs(velocity) >= 520f * density -> velocity.sign
    else -> 0f
}

@Composable
internal fun AssistantOrbReplyBubble(
    digest: OrbReplyDigest,
    onRight: Boolean,
    onExpand: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pop = remember { Animatable(0f) }
    LaunchedEffect(Unit) { pop.animateTo(1f, spring(Spring.DampingRatioNoBouncy, 420f)) }
    var swipe by remember { mutableFloatStateOf(0f) }
    val colors = MaterialTheme.colorScheme
    val error = digest.kind == OrbReplyDigest.Kind.ERROR
    Surface(
        onClick = onExpand,
        modifier = modifier.pointerInput(digest.key) {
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
            scaleX = 0.76f + 0.24f * pop.value
            scaleY = scaleX
            translationX = swipe + (if (onRight) 1f else -1f) * 8.dp.toPx() * (1f - pop.value)
            alpha = pop.value * (1f - abs(swipe) / 220.dp.toPx()).coerceIn(0f, 1f)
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
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            if (digest.kind == OrbReplyDigest.Kind.TOOL) {
                Box(Modifier.padding(bottom = 5.dp).size(24.dp, 4.dp).background(colors.primary, CircleShape))
            }
            Text(digest.text, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
    }
}
