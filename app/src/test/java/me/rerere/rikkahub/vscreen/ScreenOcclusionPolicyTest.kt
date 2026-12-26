package me.rerere.rikkahub.vscreen

import me.rerere.rikkahub.phoneuse.FakeViewTree
import me.rerere.rikkahub.phoneuse.PhoneBounds
import me.rerere.rikkahub.phoneuse.PhonePaintNode
import me.rerere.rikkahub.phoneuse.PhonePaintOrder
import me.rerere.rikkahub.phoneuse.PhoneTreeNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenOcclusionPolicyTest {

    /**
     * 最小复现：B 站 9.2 同一窗口（id=3185）结果页 + 联想下拉。
     * - i=29 "立即观看" [864,373,1048,436]，中心 (956,404)，绘制在前
     * - i=32 follow_button [864,475,1048,538]，中心 y=506，在联想层下沿 476 之外
     * - i=93 联想层 ViewGroup [0,361,1080,476]，绘制在后，bounds 包含 (956,404)
     */
    @Test
    fun `bilibili 9_2 sample - suggestion row covers click button below it`() {
        val playBounds = PhoneBounds(864, 373, 1048, 436)
        val followBounds = PhoneBounds(864, 475, 1048, 538)
        val suggestionBounds = PhoneBounds(0, 361, 1080, 476)
        val spans = listOf(
            ScreenNodeSpan(index = 29, enter = 100, bounds = playBounds),
            ScreenNodeSpan(index = 32, enter = 110, bounds = followBounds),
            ScreenNodeSpan(index = 93, enter = 500, bounds = suggestionBounds),
        )
        val paint = listOf(
            PhonePaintNode(0, enter = 100, bounds = playBounds, surface = true),
            PhonePaintNode(0, enter = 110, bounds = followBounds, surface = true),
            PhonePaintNode(0, enter = 500, bounds = suggestionBounds, surface = true),
        )
        val order = PhonePaintOrder(
            listOf(
                PhoneTreeNode(0, parentId = -1, childIndex = 0, drawingOrder = 0, className = "FrameLayout"),
                PhoneTreeNode(1, parentId = 0, childIndex = 0, drawingOrder = 1, className = "RecyclerView"),
                PhoneTreeNode(100, parentId = 1, childIndex = 0, drawingOrder = 1, className = "Button"),
                PhoneTreeNode(110, parentId = 1, childIndex = 1, drawingOrder = 2, className = "Button"),
                PhoneTreeNode(500, parentId = 0, childIndex = 1, drawingOrder = 2, className = "ViewGroup"),
            )
        )
        assertEquals(setOf(29), ScreenOcclusionPolicy.coveredIndices(spans, paint, order))
    }

    @Test
    fun `node covering itself or painted earlier is not covered`() {
        val a = PhoneBounds(0, 0, 1080, 300)
        val b = PhoneBounds(0, 300, 1080, 600)
        val spans = listOf(
            ScreenNodeSpan(index = 0, enter = 10, bounds = a),
            ScreenNodeSpan(index = 1, enter = 20, bounds = b),
        )
        val paint = listOf(
            PhonePaintNode(0, enter = 10, bounds = a, surface = true),
            PhonePaintNode(0, enter = 20, bounds = b, surface = true),
        )
        val order = PhonePaintOrder(
            listOf(
                PhoneTreeNode(0, parentId = -1, childIndex = 0, drawingOrder = 0, className = "FrameLayout"),
                PhoneTreeNode(10, parentId = 0, childIndex = 0, drawingOrder = 1, className = "Button"),
                PhoneTreeNode(20, parentId = 0, childIndex = 1, drawingOrder = 2, className = "Button"),
            )
        )
        // 兄弟节点不重叠时都不 covered；后节点不会覆盖先前节点之外的区域
        assertEquals(emptySet<Int>(), ScreenOcclusionPolicy.coveredIndices(spans, paint, order))
    }

    // 无障碍子节点按屏幕位置排序：全屏弹层 y=0 先于列表 y=168 被遍历，实际弹层画在上面
    @Test
    fun `popup traversed before the list it covers stays clickable`() {
        val overlay = PhoneBounds(0, 0, 1080, 2400)
        val button = PhoneBounds(600, 1400, 900, 1500)
        val list = PhoneBounds(0, 168, 1080, 2400)
        val row = PhoneBounds(0, 1350, 1080, 1550)
        val paint = listOf(
            PhonePaintNode(0, enter = 2, bounds = button, surface = true),
            PhonePaintNode(0, enter = 1, bounds = overlay, surface = true),
            PhonePaintNode(0, enter = 6, bounds = row, surface = true),
            PhonePaintNode(0, enter = 5, bounds = list, surface = true),
        )
        val spans = listOf(
            ScreenNodeSpan(index = 10, enter = 2, bounds = button),
            ScreenNodeSpan(index = 20, enter = 6, bounds = row),
        )
        val order = PhonePaintOrder(
            listOf(
                PhoneTreeNode(0, parentId = -1, childIndex = 0, drawingOrder = 0, className = "FrameLayout"),
                PhoneTreeNode(1, parentId = 0, childIndex = 0, drawingOrder = 2, className = "FrameLayout"),
                PhoneTreeNode(2, parentId = 1, childIndex = 0, drawingOrder = 1, className = "Button"),
                PhoneTreeNode(5, parentId = 0, childIndex = 1, drawingOrder = 1, className = "RecyclerView"),
                PhoneTreeNode(6, parentId = 5, childIndex = 0, drawingOrder = 1, className = "ViewGroup"),
            )
        )
        assertEquals(setOf(20), ScreenOcclusionPolicy.coveredIndices(spans, paint, order))
    }

    @Test
    fun `touch_outside mask in the page root covers the list behind it but not the sheet above it`() {
        val tree = FakeViewTree.pageWithSheet()
        val names = listOf("list", "row", "mask", "panelButton")
        val spans = names.mapIndexed { index, name ->
            ScreenNodeSpan(index, tree.enters.getValue(name), tree.views.getValue(name).bounds)
        }
        val covered = ScreenOcclusionPolicy.coveredIndices(spans, tree.paintNodes.filter { it.surface }, tree.paintOrder)
        assertEquals(listOf("list", "row"), covered.map(names::get))
    }

    // 遮挡判断可能出错，拒绝时要给出按坐标点按的出路
    @Test
    fun `refusing a covered node tells how to tap it by coordinates`() {
        val node = VirtualScreenNode(
            index = 29, text = "立即观看", desc = "", resourceId = "", className = "Button",
            left = 864, top = 373, right = 1048, bottom = 436,
            clickable = false, longClickable = false, editable = false, scrollable = false,
            checked = null, focused = false, enabled = true, password = false, covered = true,
        )
        val refusal = coveredNodeRefusal(node)
        assertTrue(refusal, "Node #29" in refusal)
        assertTrue(refusal, "screenshot" in refusal)
        assertTrue(refusal, "action=tap with x=956, y=404" in refusal)
    }

    @Test
    fun `collection inference returns items and columns`() {
        val grid = listOf(
            PhoneBounds(0, 0, 500, 300),
            PhoneBounds(540, 0, 1040, 300),
            PhoneBounds(0, 320, 500, 620),
            PhoneBounds(540, 320, 1040, 620),
            PhoneBounds(0, 640, 500, 940),
        )
        assertEquals(5 to 2, ScreenOcclusionPolicy.inferCollection(grid))
        assertEquals(null, ScreenOcclusionPolicy.inferCollection(emptyList()))
    }
}