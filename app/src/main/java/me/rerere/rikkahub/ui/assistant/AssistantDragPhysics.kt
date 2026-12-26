package me.rerere.rikkahub.ui.assistant

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal enum class AssistantMode { LISTENING_CAPSULE, EXPANDED_CARD, MINIMIZED_PILL }

internal enum class HorizontalSnap { START, CENTER, END }

internal data class AssistantAnchor(
    val horizontal: HorizontalSnap = HorizontalSnap.CENTER,
    val verticalBottomFraction: Float = 0f,
    // Presets use the fraction. A drag pins the top until rotation changes the display height.
    val releasedTop: Int = 0,
    val displayHeight: Int = 0,
    // Cards keep the exact drop point; normalized travel survives changes in width.
    val xFraction: Float? = null,
)

internal val WakeCardAnchor = AssistantAnchor()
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
            // Even a partially animated keyboard must never eat into the gesture clearance.
            val bottom = maxOf(bars.bottom + ceil(24f * density).toInt(), imeBottom + ceil(8f * density).toInt())
            // Only reserve vertical clearance here. The width policy owns the entire side margin.
            return AssistantDragPhysics(
                window, bars.copy(bottom = bottom), imeBottom,
            )
        }
    }

    fun orbDismissTargetCenter(density: Float): Offset = Offset(
        bars.left + width / 2f,
        (bars.top + height - 36f * density).coerceAtLeast(bars.top + 36f * density),
    )

    fun surfaceWidth(mode: AssistantMode, density: Float): Int {
        val safeWidthDp = width / density
        val dp = when (mode) {
            AssistantMode.LISTENING_CAPSULE -> (safeWidthDp * 0.82f).coerceIn(260f, 480f)
            AssistantMode.EXPANDED_CARD -> (safeWidthDp * 0.928f).coerceAtMost(580f)
            AssistantMode.MINIMIZED_PILL -> 60f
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
            !minimized && p.x == center.x -> HorizontalSnap.CENTER
            p.x - bars.left < end - p.x -> HorizontalSnap.START
            else -> HorizontalSnap.END
        }
        return AssistantAnchor(
            snap, (center.y - p.y).toFloat() / travelY(size).coerceAtLeast(1),
            releasedTop = p.y, displayHeight = window.height,
            xFraction = if (minimized || snap == HorizontalSnap.CENTER) null else (p.x - bars.left).toFloat() / travelX(size).coerceAtLeast(1),
        )
    }

    fun resolveAnchor(anchor: AssistantAnchor, size: IntSize, minimized: Boolean): IntOffset {
        val bottom = bottomCenter(size)
        if (anchor == AssistantAnchor()) return bottom
        val x = if (!minimized && anchor.xFraction != null) {
            bars.left + (travelX(size) * anchor.xFraction).roundToInt()
        } else when (anchor.horizontal) {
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

internal fun isWithinOrbDismissZone(orbCenter: Offset, targetCenter: Offset, captureRadiusPx: Float): Boolean =
    (orbCenter - targetCenter).getDistance() <= captureRadiusPx

internal fun lerpIntRect(start: IntRect, end: IntRect, fraction: Float): IntRect {
    fun interpolate(a: Int, b: Int) = (a + (b - a) * fraction).roundToInt()
    return IntRect(
        interpolate(start.left, end.left), interpolate(start.top, end.top),
        interpolate(start.right, end.right), interpolate(start.bottom, end.bottom),
    )
}

internal fun touchableBounds(rect: Rect, hidden: Boolean): IntRect {
    if (hidden || rect.isEmpty) return IntRect.Zero
    return IntRect(
        floor(rect.left).toInt(), floor(rect.top).toInt(),
        ceil(rect.right).toInt(), ceil(rect.bottom).toInt(),
    )
}

internal val AssistantHandleSize = DpSize(32.dp, 4.dp)

/** Keep disjoint targets separate: a bounding box would also grab both transparent shoulders. */
internal fun touchableRects(surface: Rect, handle: Rect = Rect.Zero): List<IntRect> = buildList {
    if (!surface.isEmpty) add(touchableBounds(surface, false))
    if (!handle.isEmpty) add(touchableBounds(handle, false))
}