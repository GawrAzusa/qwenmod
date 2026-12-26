package me.rerere.rikkahub.ui.assistant

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import me.rerere.rikkahub.service.isLightLuminanceSample
import me.rerere.rikkahub.service.sampleBarLuminance
import me.rerere.rikkahub.service.shouldDismissWakeOnSystemClose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerAssistantOverlayTest {
    @Test
    fun systemCloseOnlyDismissesAnExpandedSessionOutsidePicker() {
        assertTrue(shouldDismissWakeOnSystemClose(minimized = false, pickingAttachment = false))
        assertFalse(shouldDismissWakeOnSystemClose(minimized = true, pickingAttachment = false))
        assertFalse(shouldDismissWakeOnSystemClose(minimized = false, pickingAttachment = true))
        assertFalse(shouldDismissWakeOnSystemClose(minimized = true, pickingAttachment = true))
    }

    @Test
    fun barAppearanceWeightsChannelsAndAveragesTheWholeStrip() {
        assertTrue(isLightLuminanceSample(intArrayOf(0xff00ff00.toInt())))
        assertFalse(isLightLuminanceSample(intArrayOf(0xffff00ff.toInt())))
        assertFalse(isLightLuminanceSample(intArrayOf(0x8c8c8c)))
        assertTrue(isLightLuminanceSample(intArrayOf(0x8d8d8d)))
        assertFalse(isLightLuminanceSample(intArrayOf(0, -1)))
        assertTrue(isLightLuminanceSample(intArrayOf(-1, 0, -1)))
        assertFalse(isLightLuminanceSample(intArrayOf()))
    }

    @Test
    fun barSamplesReadOnlyEightFractionalCentersPerEdge() {
        val points = mutableListOf<Pair<Int, Int>>()
        val bars = sampleBarLuminance(160, 320) { x, y ->
            points.add(x to y)
            if (y == 20) -1 else 0
        }
        assertEquals(true to false, bars)
        assertEquals(listOf(20, 300).flatMap { y -> (10..150 step 20).map { x -> x to y } }, points)
    }

    @Test
    fun barSamplesStayInsideASinglePixelBitmap() {
        assertEquals(true to true, sampleBarLuminance(1, 1) { x, y ->
            assertEquals(0 to 0, x to y)
            -1
        })
    }

    @Test
    fun orbAndCardShareEndpointsAndMidpointInBothDirections() {
        val orb = IntRect(320, 100, 380, 160)
        val card = IntRect(16, 480, 384, 680)
        assertEquals(orb, lerpIntRect(orb, card, 0f))
        assertEquals(card, lerpIntRect(orb, card, 1f))
        assertEquals(IntRect(168, 290, 382, 420), lerpIntRect(orb, card, 0.5f))
        assertEquals(lerpIntRect(orb, card, 0.25f), lerpIntRect(card, orb, 0.75f))
    }

    @Test
    fun touchRegionExcludesTheSpaceBesideTheHandle() {
        val rects = with(Density(1f)) { assistantCardTouchableRects(IntRect(16, 480, 384, 680)) }
        assertEquals(listOf(IntRect(16, 494, 384, 680), IntRect(184, 485, 216, 489)), rects)
    }

    @Test
    fun dismissTargetRespectsAsymmetricInsetsKeyboardAndNavigationClearance() {
        val window = IntSize(1080, 2400)
        val bars = IntRect(60, 128, 24, 90)
        for (density in listOf(1f, 2.625f, 3f)) {
            for (ime in listOf(0, 820)) {
                val space = AssistantDragPhysics.fromInsets(window, bars, ime, density)
                val target = space.orbDismissTargetCenter(density)
                assertEquals(558f, target.x, 0f)
                assertEquals(bars.top + space.height - 36f * density, target.y, 0f)
                assertTrue(window.height - bars.bottom - (target.y + 28f * density) >= 32f * density)
                assertTrue(window.height - bars.bottom - (target.y + 34f * density) >= 24f * density)
            }
        }
        val short = AssistantDragPhysics.fromInsets(window, bars, 2220, 2f)
        assertEquals(200f, short.orbDismissTargetCenter(2f).y, 0f)
    }

    @Test
    fun magneticCaptureIsCircularAndIncludesTheBoundary() {
        val target = Offset(100f, 400f)
        assertTrue(isWithinOrbDismissZone(target, target, 74f))
        assertTrue(isWithinOrbDismissZone(Offset(26f, 400f), target, 74f))
        assertFalse(isWithinOrbDismissZone(Offset(26f, 401f), target, 74f))
        assertFalse(isWithinOrbDismissZone(Offset(160f, 460f), target, 74f))
    }
}
