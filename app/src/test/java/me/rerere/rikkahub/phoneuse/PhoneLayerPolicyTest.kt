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
    fun `same window overlay covers elements painted below it`() {
        val main = PhonePaintNode(
            windowIndex = 0, enter = 1, exit = 90,
            bounds = PhoneBounds(0, 0, 1080, 2400), surface = true,
        )
        val mainButton = PhonePaintNode(
            windowIndex = 0, enter = 10, exit = 11,
            bounds = PhoneBounds(100, 500, 600, 620), surface = true,
        )
        val dropdown = PhonePaintNode(
            windowIndex = 0, enter = 100, exit = 140,
            bounds = PhoneBounds(0, 300, 1080, 1200), surface = true,
        )
        val dropdownItem = PhonePaintNode(
            windowIndex = 0, enter = 101, exit = 102,
            bounds = PhoneBounds(0, 320, 1080, 420), surface = true,
        )
        val nodes = listOf(main, mainButton, dropdown, dropdownItem)
        // 底层"立即观看"按钮被后绘制的下拉列表盖住
        assertTrue(
            PhoneLayerPolicy.sameWindowCovered(
                0, PhoneBounds(100, 500, 600, 620), enter = 10, exit = 11, paintNodes = nodes,
            )
        )
        // 下拉自己的元素不被自身祖先/自身覆盖
        assertFalse(
            PhoneLayerPolicy.sameWindowCovered(
                0, PhoneBounds(0, 320, 1080, 420), enter = 101, exit = 102, paintNodes = nodes,
            )
        )
        // 没被下拉盖住的底部元素仍保留
        assertFalse(
            PhoneLayerPolicy.sameWindowCovered(
                0, PhoneBounds(100, 1600, 600, 1700), enter = 20, exit = 21, paintNodes = nodes,
            )
        )
        // 另一个窗口的节点不能拿来遮挡本窗口
        assertFalse(
            PhoneLayerPolicy.sameWindowCovered(
                1, PhoneBounds(100, 500, 600, 620), enter = 10, exit = 11, paintNodes = nodes,
            )
        )
    }

    @Test
    fun `same window touch_outside mask hides main content but not overlay content after it`() {
        val mainButton = PhoneBounds(100, 500, 600, 620)
        val dropdownItem = PhoneBounds(100, 340, 900, 420)
        val mask = PhonePaintNode(
            windowIndex = 0, enter = 100, exit = 101,
            bounds = PhoneBounds(0, 0, 1080, 2400), surface = true, touchOutside = true,
        )
        val dropdownContainer = PhonePaintNode(
            windowIndex = 0, enter = 102, exit = 150,
            bounds = PhoneBounds(0, 300, 1080, 1200), surface = true,
        )
        val nodes = listOf(mask, dropdownContainer)
        assertTrue(
            PhoneLayerPolicy.sameWindowCovered(
                0, mainButton, enter = 10, exit = 11, paintNodes = nodes,
            )
        )
        // 下拉元素在遮罩之后绘制，enter(102) <= exit(151)? 这里元素 enter 110、exit 111，
        // mask.enter=100 <= 111 所以 mask 不盖住它；容器 enter=102 <= 111 也不算盖住
        assertFalse(
            PhoneLayerPolicy.sameWindowCovered(
                0, dropdownItem, enter = 110, exit = 111, paintNodes = nodes,
            )
        )
    }

    @Test
    fun `touch_outside inside overlay container does not hide overlay content painted before it`() {
        val mask = PhonePaintNode(
            windowIndex = 0, enter = 100, exit = 101,
            bounds = PhoneBounds(0, 0, 1080, 2400), surface = true, touchOutside = true,
            depth = 2, parentEnter = 50, parentExit = 200,
        )
        val nodes = listOf(mask)
        // 主页面元素在浮层容器区间之外，被遮罩盖住
        assertTrue(
            PhoneLayerPolicy.sameWindowCovered(
                0, PhoneBounds(100, 500, 600, 620), enter = 10, exit = 11, paintNodes = nodes,
            )
        )
        // 浮层容器内部的元素（enter=60 在 parent 50..200 内）不被自身遮罩误杀
        assertFalse(
            PhoneLayerPolicy.sameWindowCovered(
                0, PhoneBounds(100, 400, 900, 500), enter = 60, exit = 61, paintNodes = nodes,
            )
        )
    }

    @Test
    fun `collection inference counts visible items and columns from bounds`() {
        // 2 列网格，5 个可见 item（最后一行 1 个）
        val grid = listOf(
            PhoneBounds(0, 0, 500, 300),
            PhoneBounds(540, 0, 1040, 300),
            PhoneBounds(0, 320, 500, 620),
            PhoneBounds(540, 320, 1040, 620),
            PhoneBounds(0, 640, 500, 940),
        )
        val inferred = PhoneCollectionPolicy.infer(grid)
        assertEquals(5, inferred?.itemCount)
        assertEquals(2, inferred?.columnCount)

        // 单列列表，4 个 item
        val list = listOf(
            PhoneBounds(0, 0, 1080, 200),
            PhoneBounds(0, 220, 1080, 420),
            PhoneBounds(0, 440, 1080, 640),
            PhoneBounds(0, 660, 1080, 860),
        )
        val listInfo = PhoneCollectionPolicy.infer(list)
        assertEquals(4, listInfo?.itemCount)
        assertEquals(1, listInfo?.columnCount)

        // 少于 2 个可见子节点或子节点无尺寸时不输出
        assertNull(PhoneCollectionPolicy.infer(emptyList()))
        assertNull(PhoneCollectionPolicy.infer(listOf(PhoneBounds(0, 0, 0, 0), PhoneBounds(0, 0, 100, 100))))
    }

    @Test
    fun `window type names`() {
        assertEquals("application", PhoneLayerPolicy.typeName(PhoneLayerPolicy.TYPE_APPLICATION))
        assertEquals("system", PhoneLayerPolicy.typeName(PhoneLayerPolicy.TYPE_SYSTEM))
        assertEquals("other(99)", PhoneLayerPolicy.typeName(99))
    }
}