package me.rerere.rikkahub.vscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenGeometryTest {
    @Test
    fun `r35 opaque container requires a large visible area`() {
        // 1080x2400 = 2,592,000; 10% = 259,200
        val screen = 1080L * 2400L
        assertTrue(ScreenGeometry.isOpaqueCandidate(1080L * 300L, screen))
        assertFalse(ScreenGeometry.isOpaqueCandidate(1080L * 200L, screen))
        assertFalse(ScreenGeometry.isOpaqueCandidate(0L, screen))
        assertFalse(ScreenGeometry.isOpaqueCandidate(100L, 0L))
    }

    @Test
    fun `r35 opaque container classification is human readable`() {
        assertEquals("WebView", ScreenGeometry.classifyOpaque("android.webkit.WebView"))
        assertEquals("Flutter surface", ScreenGeometry.classifyOpaque("io.flutter.embedding.android.FlutterView"))
        assertEquals("Compose canvas", ScreenGeometry.classifyOpaque("androidx.compose.ui.platform.AndroidComposeView"))
        assertEquals("React Native root", ScreenGeometry.classifyOpaque("com.facebook.react.ReactRootView"))
        assertEquals("SurfaceView", ScreenGeometry.classifyOpaque("android.view.SurfaceView"))
        assertEquals("custom/self-drawn view", ScreenGeometry.classifyOpaque("android.view.View"))
    }

    @Test
    fun `r35 1000 grid and logical pixels convert deterministically`() {
        assertEquals(0, ScreenGeometry.gridToPixel(0, 1080))
        assertEquals(540, ScreenGeometry.gridToPixel(500, 1080))
        assertEquals(1080, ScreenGeometry.gridToPixel(1000, 1080))
        // y: 500/1000 * 2400 = 1200
        assertEquals(1200, ScreenGeometry.gridToPixel(500, 2400))
        // out-of-range grid values clamp
        assertEquals(1080, ScreenGeometry.gridToPixel(1200, 1080))
        assertEquals(0, ScreenGeometry.gridToPixel(-5, 1080))

        assertEquals(0, ScreenGeometry.pixelToGrid(0, 1080))
        assertEquals(500, ScreenGeometry.pixelToGrid(540, 1080))
        assertEquals(1000, ScreenGeometry.pixelToGrid(1080, 1080))
        // conversion is reversible for representative points
        for (g in listOf(1, 123, 500, 777, 999)) {
            val px = ScreenGeometry.gridToPixel(g, 1080)
            assertTrue(kotlin.math.abs(ScreenGeometry.pixelToGrid(px, 1080) - g) <= 1)
        }
    }
}