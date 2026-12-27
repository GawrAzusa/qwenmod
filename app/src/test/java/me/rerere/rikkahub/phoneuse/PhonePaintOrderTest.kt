package me.rerere.rikkahub.phoneuse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhonePaintOrderTest {

    private fun node(
        id: Int,
        parentId: Int,
        childIndex: Int,
        drawingOrder: Int,
        className: String = "android.widget.FrameLayout",
    ) = PhoneTreeNode(id, parentId, childIndex, drawingOrder, className)

    private fun order(vararg nodes: PhoneTreeNode) = PhonePaintOrder(nodes.toList())

    @Test
    fun `sibling subtrees compare by drawing order at their common ancestor`() {
        // 弹层先被遍历但画在列表上面，弹层内部节点自己的 drawingOrder 比列表项小也不影响结论
        val order = order(
            node(0, parentId = -1, childIndex = 0, drawingOrder = 0),
            node(1, parentId = 0, childIndex = 0, drawingOrder = 2),
            node(2, parentId = 1, childIndex = 0, drawingOrder = 1),
            node(3, parentId = 0, childIndex = 1, drawingOrder = 1),
            node(4, parentId = 3, childIndex = 0, drawingOrder = 7),
        )
        assertTrue(order.isAbove(upper = 2, lower = 4))
        assertTrue(order.isAbove(upper = 1, lower = 4))
        assertFalse(order.isAbove(upper = 4, lower = 2))
    }

    @Test
    fun `ancestors and other windows are never above`() {
        val order = order(
            node(0, parentId = -1, childIndex = 0, drawingOrder = 0),
            node(1, parentId = 0, childIndex = 0, drawingOrder = 1),
            node(2, parentId = 1, childIndex = 0, drawingOrder = 1),
            node(10, parentId = -1, childIndex = 0, drawingOrder = 0),
            node(11, parentId = 10, childIndex = 0, drawingOrder = 5),
        )
        assertFalse(order.isAbove(upper = 1, lower = 2))
        assertFalse(order.isAbove(upper = 2, lower = 1))
        assertFalse(order.isAbove(upper = 2, lower = 2))
        assertFalse(order.isAbove(upper = 11, lower = 2))
        assertFalse(order.isAbove(upper = 99, lower = 2))
    }

    @Test
    fun `missing or equal drawing orders are not evidence of covering`() {
        val order = order(
            node(0, parentId = -1, childIndex = 0, drawingOrder = 0),
            // WebView 宿主节点不填 drawingOrder
            node(1, parentId = 0, childIndex = 0, drawingOrder = 0, className = "android.webkit.WebView"),
            node(2, parentId = 0, childIndex = 1, drawingOrder = 2),
            node(3, parentId = 0, childIndex = 2, drawingOrder = 2),
            node(4, parentId = 0, childIndex = 3, drawingOrder = 3),
        )
        assertFalse(order.isAbove(upper = 2, lower = 1))
        assertFalse(order.isAbove(upper = 3, lower = 2))
        // 个别兄弟节点缺信息不影响其余节点互相比较
        assertTrue(order.isAbove(upper = 4, lower = 2))
    }

    @Test
    fun `compose children count from zero in paint order`() {
        val order = order(
            node(0, parentId = -1, childIndex = 0, drawingOrder = 0, className = "android.view.View"),
            node(1, parentId = 0, childIndex = 0, drawingOrder = 0, className = "android.view.View"),
            node(2, parentId = 0, childIndex = 1, drawingOrder = 1, className = "android.widget.Button"),
        )
        assertTrue(order.isAbove(upper = 2, lower = 1))
        assertFalse(order.isAbove(upper = 1, lower = 2))
    }

    @Test
    fun `android view embedded in compose does not cover the buttons drawn over it`() {
        // 页面里另有两个 AndroidView，地图的计数因此是 3，而同级的 Compose 按钮按自己的序号是 1
        val current = order(
            node(0, parentId = -1, childIndex = 0, drawingOrder = 0, className = "android.view.View"),
            node(1, parentId = 0, childIndex = 0, drawingOrder = 3, className = "com.example.MapView"),
            node(2, parentId = 0, childIndex = 1, drawingOrder = 1, className = "android.widget.Button"),
        )
        assertFalse(current.isAbove(upper = 1, lower = 2))
        // 老版本 Compose 不填 drawingOrder
        val legacy = order(
            node(0, parentId = -1, childIndex = 0, drawingOrder = 0, className = "android.view.View"),
            node(1, parentId = 0, childIndex = 0, drawingOrder = 1, className = "com.example.MapView"),
            node(2, parentId = 0, childIndex = 1, drawingOrder = 0, className = "android.widget.Button"),
        )
        assertFalse(legacy.isAbove(upper = 1, lower = 2))
    }

    // verticalScroll / horizontalScroll 的语义节点报的是 ScrollView 类名，子节点仍是 Compose 的虚拟节点
    @Test
    fun `android view inside a compose scroll container does not cover the buttons drawn over it`() {
        for (scrollClass in listOf("android.widget.ScrollView", "android.widget.HorizontalScrollView")) {
            val order = order(
                node(0, parentId = -1, childIndex = 0, drawingOrder = 0, className = "android.view.View"),
                node(1, parentId = 0, childIndex = 0, drawingOrder = 0, className = scrollClass),
                node(2, parentId = 1, childIndex = 0, drawingOrder = 2, className = "android.webkit.WebView"),
                node(3, parentId = 1, childIndex = 1, drawingOrder = 1, className = "android.widget.Button"),
            )
            assertFalse(scrollClass, order.isAbove(upper = 2, lower = 3))
        }
    }

    // 真正的 ScrollView 只有一个直接子节点，分叉点总在它外面或内容容器里
    @Test
    fun `platform scroll view content still compares by drawing order`() {
        val order = order(
            node(0, parentId = -1, childIndex = 0, drawingOrder = 0),
            node(1, parentId = 0, childIndex = 0, drawingOrder = 2),
            node(2, parentId = 0, childIndex = 1, drawingOrder = 1, className = "android.widget.ScrollView"),
            node(3, parentId = 2, childIndex = 0, drawingOrder = 1, className = "android.widget.LinearLayout"),
            node(4, parentId = 3, childIndex = 0, drawingOrder = 2),
            node(5, parentId = 3, childIndex = 1, drawingOrder = 1),
        )
        assertTrue(order.isAbove(upper = 1, lower = 4))
        assertTrue(order.isAbove(upper = 4, lower = 5))
    }

    /** 输出里的 z 来自 rankOf，covered 来自 isAbove，两者对同一对节点不能得出相反结论 */
    private fun assertRanksAgree(order: PhonePaintOrder, ids: List<Int>) {
        for (upper in ids) for (lower in ids) {
            if (order.isAbove(upper, lower)) {
                assertTrue("$upper above $lower", order.rankOf(upper) > order.rankOf(lower))
            }
        }
    }

    @Test
    fun `ranks agree with covering when a sibling has no drawing order`() {
        val order = order(
            node(0, parentId = -1, childIndex = 0, drawingOrder = 0),
            // 按屏幕位置，全屏弹层先于列表被遍历
            node(1, parentId = 0, childIndex = 0, drawingOrder = 3),
            node(2, parentId = 1, childIndex = 0, drawingOrder = 1),
            node(3, parentId = 0, childIndex = 1, drawingOrder = 0, className = "android.webkit.WebView"),
            node(4, parentId = 0, childIndex = 2, drawingOrder = 2),
            node(5, parentId = 4, childIndex = 0, drawingOrder = 1),
        )
        assertTrue(order.isAbove(upper = 2, lower = 5))
        assertRanksAgree(order, ids = (0..5).toList())
    }

    @Test
    fun `ranks agree with covering when siblings share a drawing order`() {
        val order = order(
            node(0, parentId = -1, childIndex = 0, drawingOrder = 0),
            node(1, parentId = 0, childIndex = 0, drawingOrder = 2),
            node(2, parentId = 0, childIndex = 1, drawingOrder = 2),
            node(3, parentId = 0, childIndex = 2, drawingOrder = 1),
        )
        assertTrue(order.isAbove(upper = 1, lower = 3))
        assertRanksAgree(order, ids = (0..3).toList())
    }

    // 嵌入的 AndroidView 计数不可信，留在 Compose 子列表里原来的位置
    @Test
    fun `android view embedded in compose keeps its place among the ranks`() {
        val order = order(
            node(0, parentId = -1, childIndex = 0, drawingOrder = 0, className = "android.view.View"),
            node(1, parentId = 0, childIndex = 0, drawingOrder = 0),
            node(2, parentId = 0, childIndex = 1, drawingOrder = 1),
            node(3, parentId = 0, childIndex = 2, drawingOrder = 9, className = "com.example.MapView"),
            node(4, parentId = 0, childIndex = 3, drawingOrder = 3),
        )
        assertEquals(listOf(0, 1, 2, 3, 4), (0..4).sortedBy(order::rankOf))
    }

    @Test
    fun `ranks follow drawing order and fall back to traversal order`() {
        val sorted = order(
            node(0, parentId = -1, childIndex = 0, drawingOrder = 0),
            node(1, parentId = 0, childIndex = 0, drawingOrder = 2),
            node(2, parentId = 1, childIndex = 0, drawingOrder = 1),
            node(3, parentId = 0, childIndex = 1, drawingOrder = 1),
            node(4, parentId = 3, childIndex = 0, drawingOrder = 1),
        )
        assertEquals(listOf(0, 3, 4, 1, 2), listOf(0, 1, 2, 3, 4).sortedBy(sorted::rankOf))

        val unknown = order(
            node(0, parentId = -1, childIndex = 0, drawingOrder = 0),
            node(1, parentId = 0, childIndex = 0, drawingOrder = 0),
            node(2, parentId = 0, childIndex = 1, drawingOrder = 0),
        )
        assertEquals(listOf(0, 1, 2), listOf(0, 1, 2).sortedBy(unknown::rankOf))
    }
}
