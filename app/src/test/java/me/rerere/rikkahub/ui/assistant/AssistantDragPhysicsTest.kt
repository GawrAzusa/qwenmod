package me.rerere.rikkahub.ui.assistant

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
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
                assertTrue("$dp $mode", right.x - left.x >= 45 * scale)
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
}
