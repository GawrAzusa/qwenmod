package me.rerere.rikkahub.vscreen

import me.rerere.rikkahub.phoneuse.PhoneBounds
import me.rerere.rikkahub.phoneuse.PhonePaintNode
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenOcclusionPolicyTest {

    /**
     * 最小复现：B 站 9.2 同一窗口（id=3185）结果页 + 联想下拉。
     * - i=29 "立即观看" [864,373,1048,436]，中心 (956,404)，DFS 在前
     * - i=32 follow_button [864,475,1048,538]，中心 y=506，在联想层下沿 476 之外
     * - i=93 联想层 ViewGroup [0,361,1080,476]，DFS 在后，bounds 包含 (956,404)
     */
    @Test
    fun `bilibili 9_2 sample - suggestion row covers click button below it`() {
        val playBounds = PhoneBounds(864, 373, 1048, 436)
        val followBounds = PhoneBounds(864, 475, 1048, 538)
        val suggestionBounds = PhoneBounds(0, 361, 1080, 476)
        val spans = listOf(
            ScreenNodeSpan(index = 29, enter = 100, exit = 101, bounds = playBounds),
            ScreenNodeSpan(index = 32, enter = 110, exit = 111, bounds = followBounds),
            ScreenNodeSpan(index = 93, enter = 500, exit = 501, bounds = suggestionBounds),
        )
        val paint = listOf(
            PhonePaintNode(0, enter = 100, exit = 101, bounds = playBounds, surface = true),
            PhonePaintNode(0, enter = 110, exit = 111, bounds = followBounds, surface = true),
            PhonePaintNode(0, enter = 500, exit = 501, bounds = suggestionBounds, surface = true),
        )
        assertEquals(setOf(29), ScreenOcclusionPolicy.coveredIndices(spans, paint))
    }

    @Test
    fun `node covering itself or painted earlier is not covered`() {
        val a = PhoneBounds(0, 0, 1080, 300)
        val b = PhoneBounds(0, 300, 1080, 600)
        val spans = listOf(
            ScreenNodeSpan(index = 0, enter = 10, exit = 11, bounds = a),
            ScreenNodeSpan(index = 1, enter = 20, exit = 21, bounds = b),
        )
        val paint = listOf(
            PhonePaintNode(0, enter = 10, exit = 11, bounds = a, surface = true),
            PhonePaintNode(0, enter = 20, exit = 21, bounds = b, surface = true),
        )
        // 兄弟节点不重叠时都不 covered；后节点不会覆盖先前节点之外的区域
        assertEquals(emptySet<Int>(), ScreenOcclusionPolicy.coveredIndices(spans, paint))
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