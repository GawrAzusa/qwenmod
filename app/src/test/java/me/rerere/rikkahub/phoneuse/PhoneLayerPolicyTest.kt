package me.rerere.rikkahub.phoneuse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneLayerPolicyTest {

    private fun window(
        id: Int,
        layer: Int,
        bounds: PhoneBounds,
        touchOutside: Boolean = false,
        type: Int = PhoneLayerPolicy.TYPE_APPLICATION,
        pkg: String = "tv.danmaku.bili",
    ) = PhoneWindowSnapshot(
        id = id,
        type = type,
        layer = layer,
        packageName = pkg,
        title = "window-$id",
        focused = false,
        active = true,
        bounds = bounds,
        touchOutside = touchOutside,
    )

    @Test
    fun `touch_outside marker matches class and view id`() {
        assertTrue(PhoneLayerPolicy.isTouchOutside("android.view.View", "tv.danmaku.bili:id/touch_outside"))
        assertTrue(PhoneLayerPolicy.isTouchOutside("android.widget.TouchOutsideView", null))
        assertTrue(PhoneLayerPolicy.isTouchOutside("View", "com.demo:id/touchOutside"))
        assertFalse(PhoneLayerPolicy.isTouchOutside("android.widget.Button", "com.demo:id/btn_send"))
        assertFalse(PhoneLayerPolicy.isTouchOutside(null, null))
    }

    @Test
    fun `window with touch_outside covers every lower window`() {
        val full = PhoneBounds(0, 0, 1080, 2400)
        val popup = PhoneBounds(0, 300, 1080, 900)
        val layers = PhoneLayerPolicy.computeLayers(
            listOf(
                window(1, layer = 10, bounds = full),
                window(2, layer = 20, bounds = popup, touchOutside = true),
            )
        )
        assertEquals(listOf(2, 1), layers.map { it.window.id })
        assertEquals(0, layers[0].z)
        assertEquals(1, layers[1].z)
        assertFalse(layers[0].covered)
        assertTrue(layers[1].covered)
        assertEquals(0, layers[1].coveredBy)
        assertEquals(
            PhoneCoverage.TOUCH_OUTSIDE,
            PhoneLayerPolicy.coverageOf(PhoneBounds(100, 1500, 900, 1600), 1, layers),
        )
    }

    @Test
    fun `split screen windows do not cover each other`() {
        val layers = PhoneLayerPolicy.computeLayers(
            listOf(
                window(1, layer = 10, bounds = PhoneBounds(0, 0, 1080, 1200)),
                window(2, layer = 11, bounds = PhoneBounds(0, 1200, 1080, 2400)),
            )
        )
        assertTrue(layers.none { it.covered })
        assertEquals(
            PhoneCoverage.NONE,
            PhoneLayerPolicy.coverageOf(PhoneBounds(100, 100, 500, 300), 1, layers),
        )
    }

    @Test
    fun `full screen dialog without marker covers lower window`() {
        val layers = PhoneLayerPolicy.computeLayers(
            listOf(
                window(1, layer = 10, bounds = PhoneBounds(0, 0, 1080, 2400)),
                window(2, layer = 30, bounds = PhoneBounds(40, 600, 1040, 1800)),
            )
        )
        // 弹窗只占 50% 高度，未达到 60% 整窗覆盖，不应把整窗判 covered
        assertFalse(layers[1].covered)
        // 但落在弹窗范围内的元素应被单元素覆盖判定拦掉
        assertEquals(
            PhoneCoverage.OVERLAP,
            PhoneLayerPolicy.coverageOf(PhoneBounds(100, 900, 500, 1000), 1, layers),
        )
        assertEquals(
            PhoneCoverage.NONE,
            PhoneLayerPolicy.coverageOf(PhoneBounds(100, 100, 500, 200), 1, layers),
        )
    }

    @Test
    fun `full screen overlay without marker marks lower window covered`() {
        val layers = PhoneLayerPolicy.computeLayers(
            listOf(
                window(1, layer = 10, bounds = PhoneBounds(0, 0, 1080, 2400)),
                window(2, layer = 30, bounds = PhoneBounds(0, 0, 1080, 2400)),
            )
        )
        assertTrue(layers[1].covered)
        assertEquals(0, layers[1].coveredBy)
    }

    @Test
    fun `small popup only covers elements underneath it`() {
        val layers = PhoneLayerPolicy.computeLayers(
            listOf(
                window(1, layer = 10, bounds = PhoneBounds(0, 0, 1080, 2400)),
                window(2, layer = 20, bounds = PhoneBounds(0, 300, 1080, 900)),
            )
        )
        assertNull(layers[1].coveredBy)
        // 正被列表盖住的元素
        assertEquals(
            PhoneCoverage.OVERLAP,
            PhoneLayerPolicy.coverageOf(PhoneBounds(100, 500, 500, 600), 1, layers),
        )
        // 列表外的元素仍可用
        assertEquals(
            PhoneCoverage.NONE,
            PhoneLayerPolicy.coverageOf(PhoneBounds(100, 1500, 500, 1600), 1, layers),
        )
        // 上层窗口自己的元素不受影响
        assertEquals(
            PhoneCoverage.NONE,
            PhoneLayerPolicy.coverageOf(PhoneBounds(100, 500, 500, 600), 0, layers),
        )
    }

    @Test
    fun `window type names`() {
        assertEquals("application", PhoneLayerPolicy.typeName(PhoneLayerPolicy.TYPE_APPLICATION))
        assertEquals("system", PhoneLayerPolicy.typeName(PhoneLayerPolicy.TYPE_SYSTEM))
        assertEquals("other(99)", PhoneLayerPolicy.typeName(99))
    }
}