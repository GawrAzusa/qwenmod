package me.rerere.rikkahub.ui.assistant

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** All coordinates are physical window pixels, including in RTL. bars holds inset widths. */
internal data class AssistantDragPhysics(val window: IntSize, val bars: IntRect, val imeBottom: Int) {
    val width = (window.width - bars.left - bars.right).coerceAtLeast(0)
    val height = (window.height - bars.top - maxOf(bars.bottom, imeBottom)).coerceAtLeast(0)

    fun surfaceWidth(mode: AssistantMode, density: Float): Int {
        val maxPx = when (mode) {
            AssistantMode.LISTENING_CAPSULE -> minOf(296 * density, width * 0.78f)
            AssistantMode.EXPANDED_CARD -> minOf(340 * density, width * 0.86f)
            AssistantMode.MINIMIZED_PILL -> minOf(160 * density, width.toFloat())
        }
        return maxPx.toInt()
    }

    fun bottomCenter(size: IntSize) = IntOffset(
        bars.left + (width - size.width) / 2,
        bars.top + height - size.height,
    )

    fun clamp(position: IntOffset, size: IntSize): IntOffset = IntOffset(
        position.x.coerceIn(bars.left, bars.left + (width - size.width).coerceAtLeast(0)),
        position.y.coerceIn(bars.top, bars.top + (height - size.height).coerceAtLeast(0)),
    )

    fun release(position: IntOffset, size: IntSize, minimized: Boolean): IntOffset {
        val p = clamp(position, size)
        val end = bars.left + (width - size.width).coerceAtLeast(0)
        val edge = if (p.x - bars.left < end - p.x) bars.left else end
        val center = bars.left + (end - bars.left) / 2
        return p.copy(x = if (!minimized && abs(p.x - center) < abs(p.x - edge)) center else edge)
    }
}

internal fun touchableBounds(rect: Rect, hidden: Boolean): IntRect {
    if (hidden || rect.isEmpty) return IntRect.Zero
    return IntRect(
        floor(rect.left).toInt(), floor(rect.top).toInt(),
        ceil(rect.right).toInt(), ceil(rect.bottom).toInt(),
    )
}
