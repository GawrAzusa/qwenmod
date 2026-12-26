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

    private fun treeNode(id: Int, parentId: Int, childIndex: Int, drawingOrder: Int) =
        PhoneTreeNode(id, parentId, childIndex, drawingOrder, className = "android.widget.FrameLayout")

    private fun paintOrder(vararg nodes: PhoneTreeNode) = PhonePaintOrder(nodes.toList())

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
            windowIndex = 0, enter = 1,
            bounds = PhoneBounds(0, 0, 1080, 2400), surface = true,
        )
        val mainButton = PhonePaintNode(
            windowIndex = 0, enter = 10,
            bounds = PhoneBounds(100, 500, 600, 620), surface = true,
        )
        val dropdown = PhonePaintNode(
            windowIndex = 0, enter = 100,
            bounds = PhoneBounds(0, 300, 1080, 1200), surface = true,
        )
        val dropdownItem = PhonePaintNode(
            windowIndex = 0, enter = 101,
            bounds = PhoneBounds(0, 320, 1080, 420), surface = true,
        )
        val nodes = listOf(main, mainButton, dropdown, dropdownItem)
        val order = paintOrder(
            treeNode(0, parentId = -1, childIndex = 0, drawingOrder = 0),
            treeNode(1, parentId = 0, childIndex = 0, drawingOrder = 1),
            treeNode(10, parentId = 1, childIndex = 0, drawingOrder = 1),
            treeNode(20, parentId = 1, childIndex = 1, drawingOrder = 2),
            treeNode(100, parentId = 0, childIndex = 1, drawingOrder = 2),
            treeNode(101, parentId = 100, childIndex = 0, drawingOrder = 1),
        )
        // 底层"立即观看"按钮被后绘制的下拉列表盖住
        assertTrue(
            PhoneLayerPolicy.sameWindowCovered(
                0, PhoneBounds(100, 500, 600, 620), enter = 10, paintNodes = nodes, paintOrder = order,
            )
        )
        // 下拉自己的元素不被自身祖先/自身覆盖
        assertFalse(
            PhoneLayerPolicy.sameWindowCovered(
                0, PhoneBounds(0, 320, 1080, 420), enter = 101, paintNodes = nodes, paintOrder = order,
            )
        )
        // 没被下拉盖住的底部元素仍保留
        assertFalse(
            PhoneLayerPolicy.sameWindowCovered(
                0, PhoneBounds(100, 1600, 600, 1700), enter = 20, paintNodes = nodes, paintOrder = order,
            )
        )
        // 另一个窗口的节点不能拿来遮挡本窗口
        assertFalse(
            PhoneLayerPolicy.sameWindowCovered(
                1, PhoneBounds(100, 500, 600, 620), enter = 10, paintNodes = nodes, paintOrder = order,
            )
        )
    }

    @Test
    fun `touch_outside mask in the page root covers the list behind it but not the sheet above it`() {
        val tree = FakeViewTree.pageWithSheet()
        assertTrue(tree.isCovered("row"))
        assertTrue(tree.isCovered("list"))
        assertFalse(tree.isCovered("mask"))
        assertFalse(tree.isCovered("panelButton"))
    }

    // 遮罩比下拉列表靠上时先被遍历，靠下时后被遍历，绘制上始终垫在下拉列表下面
    @Test
    fun `touch_outside mask in an overlay container covers the page but not the dropdown`() {
        for (maskTop in listOf(0, 361)) {
            val tree = FakeViewTree.pageWithDropdown(maskTop)
            assertEquals("maskTop=$maskTop", maskTop == 0, tree.enters.getValue("mask") < tree.enters.getValue("dropdown"))
            assertTrue("maskTop=$maskTop", tree.isCovered("row"))
            assertFalse("maskTop=$maskTop", tree.isCovered("dropdownItem"))
        }
    }

    @Test
    fun `texts under a transparent click layer stay listed as covered`() {
        val tree = FakeViewTree.cardWithClickLayer()
        assertEquals(PhoneListing.COVERED_TEXT, tree.listingOf("title"))
        assertEquals(PhoneListing.COVERED_TEXT, tree.listingOf("price"))
        assertEquals(PhoneListing.HIDDEN_BY_VIEW, tree.listingOf("buy"))
        assertEquals(PhoneListing.VISIBLE, tree.listingOf("clickLayer"))
    }

    @Test
    fun `behind a sheet texts stay listed as covered while controls are hidden`() {
        val tree = FakeViewTree.pageWithSheet()
        assertEquals(PhoneListing.COVERED_TEXT, tree.listingOf("caption"))
        assertEquals(PhoneListing.HIDDEN_BY_VIEW, tree.listingOf("row"))
        assertEquals(PhoneListing.VISIBLE, tree.listingOf("panelTitle"))
        assertEquals(PhoneListing.VISIBLE, tree.listingOf("panelButton"))
    }

    @Test
    fun `a higher window hides texts and controls alike`() {
        val layers = PhoneLayerPolicy.computeLayers(
            listOf(
                window(id = 1, layer = 1, bounds = PhoneBounds(0, 0, 1080, 2400)),
                window(id = 2, layer = 2, bounds = PhoneBounds(0, 1500, 1080, 2400)),
            )
        )
        fun listing(top: Int, surface: Boolean): PhoneListing {
            val element = PhonePaintNode(windowIndex = 1, enter = 5, bounds = PhoneBounds(0, top, 1080, top + 100), surface)
            return PhoneLayerPolicy.listingOf(element, layers, listOf(element), PhonePaintOrder(emptyList()))
        }
        assertEquals(PhoneListing.HIDDEN_BY_WINDOW, listing(top = 1800, surface = false))
        assertEquals(PhoneListing.HIDDEN_BY_WINDOW, listing(top = 1800, surface = true))
        assertEquals(PhoneListing.VISIBLE, listing(top = 300, surface = false))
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