package me.rerere.rikkahub.ui.assistant

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import me.rerere.rikkahub.ui.floating.floatingPanelLayout
import me.rerere.rikkahub.ui.floating.PanelDisplayInsets
import org.junit.Assert.assertEquals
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
    fun wakePresetsUseMeasuredHeightAndKeepBothSurfacesOffTheBottom() {
        val orb = IntSize(180, 180)
        for ((size, preset) in listOf(card to WakeCardAnchor, orb to MiniOrbAnchor)) {
            val p = space.resolveAnchor(preset, size, size == orb)
            assertEquals(p, space.clamp(p, size))
            assertTrue(p.y in (space.bars.top + 1) until space.bottomCenter(size).y)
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
    fun floatingPanelRetainsDraggedOffsetsThroughStreamingAndTemporaryImeClamps() {
        val display = PanelDisplayInsets(IntSize(1344, 2992), IntRect(0, 60, 0, 72), 0)
        val closed = display.layout(3f)
        val typing = display.copy(imeBottom = 1105).layout(3f)
        val dragged = IntOffset(84, 1090)
        assertEquals(Offset(0f, 108f), closed.offsets(null, 474))
        for (layout in listOf(closed, typing, closed)) {
            for (height in listOf(474, 630, 990, 474)) {
                val offsets = layout.offsets(dragged, height)
                assertEquals(36f, offsets.x, 0f)
                val top = display.size.height - height - offsets.y.toInt()
                assertEquals(minOf(dragged.y, display.size.height - layout.bottomOffsetPx - height), top)
            }
        }
        assertEquals(IntOffset(96, 60), closed.position(IntOffset(1200, -40), 474))
        assertEquals(dragged, closed.position(dragged, 474))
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
                assertEquals(left, phone.release(left.copy(x = left.x + scale), size, pill))
                assertEquals(right, phone.release(right.copy(x = right.x - scale), size, pill))
                val middle = center.copy(y = 250 * scale)
                assertEquals(middle, phone.clamp(middle, size))
                if (!pill) assertEquals(middle, phone.release(middle.copy(x = middle.x + scale), size, false))
            }
        }
    }

    @Test
    fun widthTiersUseSafeWidthBeforeApplyingOneSetOfMargins() {
        assertEquals(OverlayWidthTier.COMPACT, OverlayWidthTier.from(599.99f))
        assertEquals(OverlayWidthTier.MEDIUM, OverlayWidthTier.from(600f))
        assertEquals(OverlayWidthTier.MEDIUM, OverlayWidthTier.from(839.99f))
        assertEquals(OverlayWidthTier.EXPANDED, OverlayWidthTier.from(840f))
        val examples = listOf(
            Triple(360, 3, 1003), Triple(448, 3, 1248), Triple(599, 1, 563),
            Triple(600, 1, 528), Triple(673, 1, 592), Triple(768, 1, 600),
            Triple(839, 1, 600), Triple(840, 1, 600), Triple(1280, 1, 600),
        )
        for ((dp, density, expectedPx) in examples) {
            val window = space.copy(window = IntSize(dp * density + 50, 2992))
            for (mode in AssistantMode.entries) {
                val actual = window.surfaceWidth(mode, density.toFloat())
                assertEquals("$dp $mode", if (mode == AssistantMode.MINIMIZED_PILL) 60 * density else expectedPx, actual)
            }
        }
    }

    @Test
    fun insetsReserveOnlyOneBottomGapAboveTheHighestObstruction() {
        val size = IntSize(1344, 2992)
        val bars = IntRect(0, 60, 0, 72)
        for ((ime, gap) in listOf(0 to 36, 72 to 36, 73 to 24, 1024 to 24)) {
            val safe = AssistantDragPhysics.fromInsets(size, bars, ime, 3f)
            val panel = IntSize(safe.surfaceWidth(AssistantMode.EXPANDED_CARD, 3f), 600)
            val bottom = safe.bottomCenter(panel)
            assertEquals(48, bottom.x)
            assertEquals(size.height - maxOf(ime, bars.bottom) - gap, bottom.y + panel.height)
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
                    assertEquals(snap, anchor.horizontal)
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
    fun pillSnapsToEdgesAndLargerCardsAlsoSnapToCenter() {
        val pill = IntSize(120, 80)
        assertEquals(IntOffset(30, 180), space.release(IntOffset(430, 180), pill, true))
        assertEquals(IntOffset(940, 1200), space.release(IntOffset(520, 1900), pill, true))
        assertEquals(IntOffset(485, 260), space.release(IntOffset(520, 260), pill, false))
    }

    @Test
    fun transformedWindowBoundsIncludeFractionalPixelsAndDisappearDuringCapture() {
        val rect = Rect(10.4f, 25.8f, 320.1f, 558f)
        assertEquals(IntRect(10, 25, 321, 558), touchableBounds(rect, false))
        assertEquals(IntRect.Zero, touchableBounds(rect, true))
        assertEquals(IntRect.Zero, touchableBounds(Rect.Zero, false))
    }

    @Test
    fun floatingPanelUsesTheSameSafeWidthAndBottomEdgeThroughRotationAndUnfold() {
        for ((width, expected) in listOf(320 to 296, 360 to 334, 448 to 416, 600 to 528, 840 to 600, 1200 to 600)) {
            val bars = IntRect(24, 32, 8, 24)
            val size = IntSize(width + bars.left + bars.right, 800)
            val closed = floatingPanelLayout(size, bars, 0, 1f)
            assertEquals(expected, closed.width)
            assertEquals(8f, closed.horizontalShiftPx, 0f)
            assertTrue((width - closed.width) / 2 >= 12)
            assertEquals(36, closed.bottomOffsetPx)
            assertEquals(size.height, bars.top + closed.maxHeight + closed.bottomOffsetPx)
            val typing = floatingPanelLayout(size, bars, 330, 1f)
            assertEquals(closed.width, typing.width)
            assertTrue(typing.keyboardOpen)
            assertEquals(338, typing.bottomOffsetPx)
            assertEquals(size.height, bars.top + typing.maxHeight + typing.bottomOffsetPx)
        }
    }

    @Test
    fun panelAndVoiceSharePixelBoundsAsTheDraftGrowsAndDisplayUnfolds() {
        val phone = PanelDisplayInsets(IntSize(1344, 2992), IntRect(0, 60, 0, 72), 1105)
        val panel = phone.layout(3f)
        assertEquals(1248, panel.width)
        assertEquals(1803, panel.maxHeight)
        assertEquals(phone.copy(imeBottom = 0).layout(3f).width, panel.width)
        val voice = AssistantDragPhysics.fromInsets(phone.size, phone.bars, phone.imeBottom, 3f)
        assertEquals(panel.width, voice.surfaceWidth(AssistantMode.EXPANDED_CARD, 3f))
        for (height in listOf(474, 690, panel.maxHeight, 474)) {
            val position = voice.bottomCenter(IntSize(panel.width, height))
            assertEquals(48, position.x)
            assertEquals(1863, position.y + height)
            assertEquals(phone.size.height - panel.bottomOffsetPx, position.y + height)
        }
        val unfolded = phone.copy(size = IntSize(3072, 2992)).layout(3f)
        assertEquals(1800, unfolded.width)
        assertEquals(panel.maxHeight, unfolded.maxHeight)
    }

    @Test
    fun unfoldedCardsShareTheSixHundredDpCapAtFractionalDensity() {
        val display = PanelDisplayInsets(IntSize(2208, 1840), IntRect(0, 60, 0, 84), 0)
        val density = 2.625f
        val panel = display.layout(density)
        val voice = AssistantDragPhysics.fromInsets(display.size, display.bars, display.imeBottom, density)
        assertEquals(1575, panel.width)
        assertEquals(panel.width, voice.surfaceWidth(AssistantMode.EXPANDED_CARD, density))
        assertEquals(316, voice.bottomCenter(IntSize(panel.width, 474)).x)
    }

    @Test
    fun floatingPanelDoesNotDoubleSubtractTheKeyboardFromAResizedWindow() {
        val full = floatingPanelLayout(IntSize(1344, 2992), IntRect(0, 60, 0, 72), 1024, 3f)
        assertEquals(1248, full.width)
        assertEquals(1048, full.bottomOffsetPx)
        assertEquals(1884, full.maxHeight)
        val resized = floatingPanelLayout(IntSize(1344, 2992 - 60 - 1024), IntRect.Zero, 1024, 3f, resized = true)
        assertEquals(24, resized.bottomOffsetPx)
        assertEquals(full.maxHeight, resized.maxHeight)
        assertEquals(0, floatingPanelLayout(IntSize(600, 200), IntRect.Zero, 205, 1f).maxHeight)
    }

    @Test
    fun windowIsOnlyTheCardAndDisplayImeNeverDependsOnLiftedWindowOverlap() {
        val closed = PanelDisplayInsets(IntSize(1312, 360), IntRect(8, 24, 24, 24), 0)
        val open = closed.copy(imeBottom = 220)
        for (fraction in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            val frame = open.animatedFrom(0, fraction)
            assertEquals(frame, closed.animatedFrom(220, 1f - fraction))
            val layout = frame.layout(1f)
            assertEquals(600, layout.width)
            assertEquals(-8f, layout.horizontalShiftPx, 0f)
            val left = (frame.size.width - layout.width) / 2 + layout.horizontalShiftPx.toInt()
            assertEquals(340, left - frame.bars.left)
            assertEquals(340, frame.size.width - frame.bars.right - left - layout.width)
            val gap = if (fraction == 0f) 12 else 8
            assertEquals(maxOf(24, frame.imeBottom) + gap, layout.bottomOffsetPx)
            assertEquals(336 - layout.bottomOffsetPx, layout.maxHeight)
            assertEquals(0, (frame.imeBottom - layout.bottomOffsetPx).coerceAtLeast(0))
        }
    }
}
