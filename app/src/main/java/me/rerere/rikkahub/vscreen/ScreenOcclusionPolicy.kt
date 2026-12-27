package me.rerere.rikkahub.vscreen

import me.rerere.rikkahub.phoneuse.PhoneBounds
import me.rerere.rikkahub.phoneuse.PhoneCollectionPolicy
import me.rerere.rikkahub.phoneuse.PhoneLayerPolicy
import me.rerere.rikkahub.phoneuse.PhonePaintNode
import me.rerere.rikkahub.phoneuse.PhonePaintOrder

/**
 * r37.2 A11Y-4 / A11Y-6: 虚拟屏 inspect 树的纯逻辑判据（不依赖 Android 类，便于单测）。
 * - coveredIndices: 单窗口视图级遮挡。确定画在上层的 surface 节点（可交互控件/遮罩）
 *   若 bounds 包含某节点中心，该节点标 covered，不再报 clickable。
 * - inferCollection: 无系统 CollectionInfo 时按可见直接子节点 bounds 推断可见 item 数与列数。
 */
internal data class ScreenNodeSpan(
    val index: Int,
    val enter: Int,
    val bounds: PhoneBounds,
)

internal object ScreenOcclusionPolicy {
    fun isTouchOutside(className: String?, viewId: String?): Boolean =
        PhoneLayerPolicy.isTouchOutside(className, viewId)

    fun coveredIndices(
        spans: List<ScreenNodeSpan>,
        paint: List<PhonePaintNode>,
        paintOrder: PhonePaintOrder,
    ): Set<Int> {
        val out = linkedSetOf<Int>()
        for (s in spans) {
            if (s.index < 0) continue
            // 虚拟屏按窗口分别计算，windowIndex 固定 0
            if (PhoneLayerPolicy.sameWindowCovered(0, s.bounds, s.enter, paint, paintOrder)) {
                out += s.index
            }
        }
        return out
    }

    /** 返回 (可见 item 数, 列数)；有效子节点不足 2 个返回 null。 */
    fun inferCollection(childBounds: List<PhoneBounds>): Pair<Int, Int>? =
        PhoneCollectionPolicy.infer(childBounds)?.let { it.itemCount to it.columnCount }
}