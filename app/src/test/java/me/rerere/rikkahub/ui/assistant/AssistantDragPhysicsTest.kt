package me.rerere.rikkahub.ui.assistant

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantDragPhysicsTest {
    private val space = AssistantDragPhysics(
        window = IntSize(1080, 1920),
        bars = IntRect(30, 72, 20, 90),
        imeBottom = 640,
    )
    private val card = IntSize(880, 480)

    @Test
    fun cardStartsAboveNavigationAndOrbStartsOnTheRight() {
        val orb = IntSize(180, 180)
        for ((size, preset) in listOf(card to WakeCardAnchor, orb to MiniOrbAnchor)) {
            val p = space.resolveAnchor(preset, size, size == orb)
            assertEquals(p, space.clamp(p, size))
            if (size == orb) assertTrue(p.y in (space.bars.top + 1) until space.bottomCenter(size).y)
            else assertEquals(space.bottomCenter(size), p)
        }
        assertEquals(0.45f, MiniOrbAnchor.verticalBottomFraction, 0f)
        assertEquals(HorizontalSnap.END, MiniOrbAnchor.horizontal)
    }

    @Test
    fun dragUsesScreenDisplacementAcrossInsetChangesAndPinsReleasedTop() {
        val open = space
        val closed = open.copy(imeBottom = 0)
        val drag = AssistantDragOrigin(closed.bottomCenter(card), Offset(540f, 1380f))
        val pointer = Offset(540f, 620f)
        val point = drag.position(pointer)
        assertEquals(IntOffset(105, 590), point)
        assertEquals(point, open.clamp(drag.position(pointer), card))
        val released = open.captureAnchor(point, card, false)
        for (frame in listOf(open, closed, open.copy(imeBottom = 1100), closed)) {
            for (height in listOf(480, 660, 270)) {
                val size = IntSize(card.width, height)
                assertEquals(frame.clamp(point, size), frame.resolveAnchor(released, size, false))
            }
        }
    }

    @Test
    fun orbGesturePreservesTheFingerOffsetOnAnOppositeEdgeRelease() {
        val display = AssistantDragPhysics(IntSize(1344, 2992), IntRect(24, 151, 24, 108), 0)
        val size = IntSize(180, 180)
        val orb = display.resolveAnchor(MiniOrbAnchor, size, true)
        val drag = AssistantDragOrigin(orb, Offset(orb.x + 90f, orb.y + 90f))
        val moved = drag.position(Offset(151f, 718f))
        assertEquals(IntOffset(24, 628), display.release(moved, size, true))
    }

    @Test
    fun orbOnlySnapsHorizontallyAndRetainsReleasedYAfterImeAndRepeatDrags() {
        val size = IntSize(180, 180)
        var anchor = MiniOrbAnchor
        for ((x, y) in listOf(100 to 233, 830 to 920, 130 to 360)) {
            val start = space.resolveAnchor(anchor, size, true)
            val drag = AssistantDragOrigin(start, Offset(start.x + 50f, start.y + 60f))
            val point = drag.position(Offset(x + 50f, y + 60f))
            anchor = space.captureAnchor(point, size, true)
            val edge = if (x < 500) 30 else 880
            assertEquals(IntOffset(edge, y), space.copy(imeBottom = 0).resolveAnchor(anchor, size, true))
        }
    }

    @Test
    fun clampRespectsCutoutStatusNavigationAndKeyboard() {
        assertEquals(IntOffset(30, 72), space.clamp(IntOffset(-50, -80), card))
        assertEquals(IntOffset(180, 800), space.clamp(IntOffset(800, 1600), card))
        assertEquals(1350, space.copy(imeBottom = 0).clamp(IntOffset(0, 1600), card).y)
        assertEquals(IntOffset(30, 72), space.clamp(IntOffset.Zero, IntSize(1200, 2000)))
    }

    @Test
    fun portraitSurfacesHaveRealTwoDimensionalTravelAndStableAnchors() {
        for (dp in listOf(360, 411)) for (scale in listOf(1, 3)) {
            val phone = AssistantDragPhysics(
                IntSize(dp * scale, 800 * scale), IntRect(10 * scale, 32 * scale, 10 * scale, 24 * scale), 0,
            )
            for (mode in AssistantMode.entries) {
                val size = IntSize(phone.surfaceWidth(mode, scale.toFloat()), 100 * scale)
                val left = phone.clamp(IntOffset.Zero, size)
                val right = phone.clamp(IntOffset(dp * scale, 800 * scale), size)
                val center = phone.bottomCenter(size)
                val pill = mode == AssistantMode.MINIMIZED_PILL
                assertTrue("$dp $mode", right.x - left.x >= 24 * scale)
                assertTrue(right.y > left.y)
                assertEquals((left.x + right.x) / 2, center.x)
                assertEquals(right.y, center.y)
                val nearLeft = left.copy(x = left.x + scale)
                val nearRight = right.copy(x = right.x - scale)
                assertEquals(if (pill) left else left.copy(x = center.x), phone.release(nearLeft, size, pill))
                assertEquals(if (pill) right else center, phone.release(nearRight, size, pill))
                val middle = center.copy(y = 250 * scale)
                assertEquals(middle, phone.clamp(middle, size))
                if (!pill) {
                    val offCenter = middle.copy(x = middle.x + scale)
                    assertEquals(middle, phone.release(offCenter, size, false))
                }
            }
        }
    }

    @Test
    fun emptyAndActiveCardsShareWidthAcrossInsetsAndCaps() {
        for ((safeWidth, cardWidth) in listOf(
            300 to 278, 320 to 297, 360 to 334, 448 to 416, 600 to 557, 840 to 580, 1280 to 580,
        )) {
            val display = space.copy(window = IntSize(safeWidth + 50, 1920))
            assertEquals(cardWidth, display.surfaceWidth(AssistantMode.LISTENING_CAPSULE, 1f))
            assertEquals(cardWidth, display.surfaceWidth(AssistantMode.EXPANDED_CARD, 1f))
            assertEquals(60, display.surfaceWidth(AssistantMode.MINIMIZED_PILL, 1f))
        }
        val tiny = space.copy(window = IntSize(230, 600))
        assertEquals(167, tiny.surfaceWidth(AssistantMode.LISTENING_CAPSULE, 2f))
        val tablet = space.copy(window = IntSize(2258, 1840))
        assertEquals(1523, tablet.surfaceWidth(AssistantMode.EXPANDED_CARD, 2.625f))
    }

    @Test
    fun gestureClearanceSurvivesEveryImeFrameAndFractionalDensity() {
        val size = IntSize(1344, 2992)
        val bars = IntRect(0, 60, 0, 72)
        for (density in listOf(1f, 2.61f, 3f)) for (ime in listOf(0, 72, 73, 120, 1024)) {
            val safe = AssistantDragPhysics.fromInsets(size, bars, ime, density)
            for (mode in AssistantMode.entries) {
                val surface = IntSize(safe.surfaceWidth(mode, density), 400)
                val end = safe.release(IntOffset(1300, 2992), surface, mode == AssistantMode.MINIMIZED_PILL)
                val clearance = size.height - end.y - surface.height
                assertTrue(clearance >= bars.bottom + 24f * density)
                assertTrue(clearance >= ime + 8f * density)
            }
        }
    }

    @Test
    fun anchorsRoundTripAcrossFoldRotationImeAndContentGrowth() {
        val spaces = listOf(space, space.copy(window = IntSize(2200, 1800), imeBottom = 0),
            space.copy(window = IntSize(1920, 1080), imeBottom = 310))
        for (mode in AssistantMode.entries) {
            val minimized = mode == AssistantMode.MINIMIZED_PILL
            for (snap in HorizontalSnap.entries) {
                if (minimized && snap == HorizontalSnap.CENTER) continue
                val initial = AssistantAnchor(snap, 0.37f)
                var anchor = initial
                for ((i, area) in spaces.withIndex()) {
                    val size = IntSize(area.surfaceWidth(mode, 2f), if (minimized) 120 else 280 + 50 * i)
                    assertEquals(area.bottomCenter(size), area.resolveAnchor(AssistantAnchor(), size, minimized))
                    val resolved = area.resolveAnchor(anchor, size, minimized)
                    assertEquals(resolved, area.clamp(resolved, size))
                    assertEquals(resolved, area.release(resolved, size, minimized))
                    anchor = area.captureAnchor(resolved, size, minimized)
                    assertEquals(if (minimized) snap else HorizontalSnap.CENTER, anchor.horizontal)
                    assertEquals(initial.verticalBottomFraction, anchor.verticalBottomFraction, 0.003f)
                }
            }
        }
    }

    @Test
    fun normalizedBottomDistanceIsClampedEvenWithoutTravel() {
        assertEquals(1f, space.captureAnchor(IntOffset.Zero, card, false).verticalBottomFraction, 0f)
        assertEquals(space.bottomCenter(card), space.resolveAnchor(AssistantAnchor(verticalBottomFraction = -1f), card, false))
        assertEquals(space.bars.top, space.resolveAnchor(AssistantAnchor(verticalBottomFraction = 2f), card, false).y)
        val tiny = space.copy(window = IntSize(48, 80))
        assertEquals(0, tiny.surfaceWidth(AssistantMode.LISTENING_CAPSULE, 3f))
        assertEquals(0f, tiny.captureAnchor(IntOffset.Zero, card, false).verticalBottomFraction, 0f)
        assertEquals(IntOffset(30, 72), tiny.resolveAnchor(AssistantAnchor(HorizontalSnap.END, 1f), card, true))
    }

    @Test
    fun orbDocksToNearestEdgeButCardsAlwaysReturnToCenter() {
        val pill = IntSize(120, 80)
        assertEquals(IntOffset(30, 180), space.release(IntOffset(430, 180), pill, true))
        assertEquals(IntOffset(940, 1200), space.release(IntOffset(520, 1900), pill, true))
        for (x in 30..940 step 7) {
            val point = IntOffset(x, 260)
            assertEquals(IntOffset(485, 260), space.release(point, pill, false))
        }
    }

    @Test
    fun dragChromeMatchesHandleSpacerAndHeader() {
        assertEquals(AssistantHandleSpacerHeight + AssistantHeaderTopPadding + AssistantHeaderHeight, AssistantDragChromeHeight)
        assertEquals(56.dp, AssistantDragChromeHeight)
        assertEquals(56, Density(1f).assistantDragChromeHeightPx())
        assertEquals(148, Density(2.625f).assistantDragChromeHeightPx())
    }

    @Test
    fun onlyTheCenteredHandleIsTouchableAboveTheCardAndTheOrbHasNoHandle() {
        val surface = Rect(10f, 114f, 344f, 400f)
        val halfWidth = AssistantHandleSize.width.value / 2
        val halfHeight = AssistantHandleSize.height.value / 2
        val centerY = surface.top - AssistantHandleSpacerHeight.value / 2
        val handle = Rect(
            surface.center.x - halfWidth, centerY - halfHeight,
            surface.center.x + halfWidth, centerY + halfHeight,
        )
        val region = touchableRects(surface, handle)
        val handleBounds = IntRect(161, 105, 193, 109)
        assertEquals(listOf(IntRect(10, 114, 344, 400), handleBounds), region)
        fun hit(x: Int, y: Int) = region.any { it.contains(IntOffset(x, y)) }
        assertTrue(hit(161, 105))
        assertTrue(hit(177, 107))
        assertTrue(hit(192, 108))
        assertFalse(hit(153, 100))
        assertFalse(hit(160, 107))
        assertFalse(hit(193, 107))
        assertFalse(hit(177, 104))
        assertFalse(hit(177, 109))
        assertTrue(hit(50, 114))
        assertTrue(hit(320, 350))
        assertFalse(hit(50, 108))
        assertFalse(hit(152, 113))
        assertFalse(hit(201, 113))
        assertFalse(hit(320, 108))
        assertFalse(hit(177, 99))
        // Independently reported bounds must also preserve a one-pixel gap above the card.
        assertEquals(
            listOf(IntRect(10, 110, 344, 400), handleBounds),
            touchableRects(Rect(10f, 110f, 344f, 400f), handle),
        )
        assertEquals(listOf(IntRect(250, 120, 310, 180)), touchableRects(Rect(250f, 120f, 310f, 180f)))
    }

    @Test
    fun transformedWindowBoundsIncludeFractionalPixelsAndDisappearDuringCapture() {
        val rect = Rect(10.4f, 25.8f, 320.1f, 558f)
        assertEquals(IntRect(10, 25, 321, 558), touchableBounds(rect, false))
        assertEquals(IntRect.Zero, touchableBounds(rect, true))
        assertEquals(IntRect.Zero, touchableBounds(Rect.Zero, false))
    }
}