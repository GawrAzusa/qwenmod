package me.rerere.rikkahub.ui.assistant

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.round
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal enum class OverlayWidthTier {
    COMPACT, MEDIUM, EXPANDED;

    companion object {
        // Same breakpoints as WindowWidthSizeClass, but usable in a service without an Activity.
        fun from(safeWidthDp: Float) = when {
            safeWidthDp < 600f -> COMPACT
            safeWidthDp < 840f -> MEDIUM
            else -> EXPANDED
        }
    }
}

internal enum class HorizontalSnap { START, CENTER, END }

internal data class AssistantAnchor(
    val horizontal: HorizontalSnap = HorizontalSnap.CENTER,
    val verticalBottomFraction: Float = 0f,
    // Presets use the fraction. A drag pins the top until rotation changes the display height.
    val releasedTop: Int = 0,
    val displayHeight: Int = 0,
)

internal val WakeCardAnchor = AssistantAnchor(verticalBottomFraction = 0.35f)
internal val MiniOrbAnchor = AssistantAnchor(HorizontalSnap.END, verticalBottomFraction = 0.45f)

/** Measure from DOWN, never from a previous local point on the moving surface. */
internal class AssistantDragOrigin(private val surface: IntOffset, private val down: Offset) {
    fun position(pointer: Offset) = surface + (pointer - down).round()
}

/** All coordinates are physical window pixels, including in RTL. bars holds inset widths. */
internal data class AssistantDragPhysics(val window: IntSize, val bars: IntRect, val imeBottom: Int) {
    val width = (window.width - bars.left - bars.right).coerceAtLeast(0)
    val height = (window.height - bars.top - maxOf(bars.bottom, imeBottom)).coerceAtLeast(0)

    companion object {
        fun fromInsets(window: IntSize, bars: IntRect, imeBottom: Int, density: Float): AssistantDragPhysics {
            val gap = ((if (imeBottom > bars.bottom) 8 else 12) * density).roundToInt()
            // Only reserve vertical clearance here. The width policy owns the entire side margin.
            return AssistantDragPhysics(
                window, bars.copy(bottom = maxOf(bars.bottom, imeBottom) + gap), imeBottom,
            )
        }
    }

    fun surfaceWidth(mode: AssistantMode, density: Float): Int {
        val safeWidthDp = width / density
        val dp = if (mode == AssistantMode.MINIMIZED_PILL) 60f else when (OverlayWidthTier.from(safeWidthDp)) {
            OverlayWidthTier.COMPACT -> safeWidthDp - 2 * (safeWidthDp * 0.0357f).coerceIn(12f, 18f)
            OverlayWidthTier.MEDIUM -> minOf(600f, safeWidthDp * 0.88f)
            OverlayWidthTier.EXPANDED -> minOf(600f, safeWidthDp * 0.78f)
        }
        return (dp * density).roundToInt().coerceIn(0, width)
    }

    private fun travelX(size: IntSize) = (width - size.width).coerceAtLeast(0)
    private fun travelY(size: IntSize) = (height - size.height).coerceAtLeast(0)

    fun bottomCenter(size: IntSize) = IntOffset(bars.left + travelX(size) / 2, bars.top + travelY(size))

    fun clamp(position: IntOffset, size: IntSize) = IntOffset(
        position.x.coerceIn(bars.left, bars.left + travelX(size)),
        position.y.coerceIn(bars.top, bars.top + travelY(size)),
    )

    fun captureAnchor(releasedPosition: IntOffset, size: IntSize, minimized: Boolean): AssistantAnchor {
        val p = clamp(releasedPosition, size)
        val end = bars.left + travelX(size)
        val center = bottomCenter(size)
        val snap = when {
            !minimized && abs(p.x - center.x) <= minOf(p.x - bars.left, end - p.x) -> HorizontalSnap.CENTER
            p.x - bars.left < end - p.x -> HorizontalSnap.START
            else -> HorizontalSnap.END
        }
        return AssistantAnchor(
            snap, (center.y - p.y).toFloat() / travelY(size).coerceAtLeast(1),
            releasedTop = p.y, displayHeight = window.height,
        )
    }

    fun resolveAnchor(anchor: AssistantAnchor, size: IntSize, minimized: Boolean): IntOffset {
        val bottom = bottomCenter(size)
        if (anchor == AssistantAnchor()) return bottom
        val x = when (anchor.horizontal) {
            HorizontalSnap.START -> bars.left
            HorizontalSnap.END -> bars.left + travelX(size)
            HorizontalSnap.CENTER -> if (minimized) bars.left + travelX(size) else bottom.x
        }
        val y = if (anchor.displayHeight > 0 && anchor.displayHeight == window.height) {
            anchor.releasedTop
        } else {
            bottom.y - (travelY(size) * anchor.verticalBottomFraction.coerceIn(0f, 1f)).roundToInt()
        }
        return clamp(IntOffset(x, y), size)
    }

    fun release(position: IntOffset, size: IntSize, minimized: Boolean): IntOffset =
        resolveAnchor(captureAnchor(position, size, minimized), size, minimized)
}

internal fun touchableBounds(rect: Rect, hidden: Boolean): IntRect {
    if (hidden || rect.isEmpty) return IntRect.Zero
    return IntRect(
        floor(rect.left).toInt(), floor(rect.top).toInt(),
        ceil(rect.right).toInt(), ceil(rect.bottom).toInt(),
    )
}
