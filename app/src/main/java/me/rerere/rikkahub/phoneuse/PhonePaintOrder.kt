package me.rerere.rikkahub.phoneuse

/** 遍历无障碍树时记下的一个节点；[id] 按遍历先后递增，窗口根节点的 [parentId] 为 -1 */
data class PhoneTreeNode(
    val id: Int,
    val parentId: Int,
    /** 在父节点子列表里的序号 */
    val childIndex: Int,
    /** AccessibilityNodeInfo.getDrawingOrder() */
    val drawingOrder: Int,
    val className: String,
)

/**
 * 还原一次遍历里各节点的绘制先后，[nodes] 里同一父节点的子节点要按遍历先后排列
 *
 * 子节点顺序不能当绘制顺序：ViewGroup 按屏幕位置重排无障碍子节点，全屏弹层会排在它盖住的列表前面。
 * drawingOrder 才反映绘制先后，但只在同一父节点内可比，所以两个节点要回到最近公共祖先，
 * 比较各自所在的那两个直接子节点
 */
class PhonePaintOrder(nodes: List<PhoneTreeNode>) {
    private val byId = nodes.associateBy { it.id }
    private val childrenOf = nodes.groupBy { it.parentId }
    private val ranks: Map<Int, Int> by lazy(::computeRanks)

    /** 按系统给的绘制顺序，[upper] 是否画在 [lower] 上面；两者是祖先关系、不在同一窗口或绘制顺序不可信时返回 false */
    fun isAbove(upper: Int, lower: Int): Boolean {
        val upperPath = pathOf(upper)
        val lowerPath = pathOf(lower)
        val fork = upperPath.indices.firstOrNull { it < lowerPath.size && upperPath[it] != lowerPath[it] }
        if (fork == null || fork == 0) return false
        val upperBranch = upperPath[fork]
        val lowerBranch = lowerPath[fork]
        return hasTrustedOrder(upperBranch) && hasTrustedOrder(lowerBranch) &&
            upperBranch.drawingOrder > lowerBranch.drawingOrder
    }

    /** 按绘制先后编的序号，越大越靠上，和 [isAbove] 的结论一致；绘制顺序不可信的节点留在遍历时的位置 */
    fun rankOf(id: Int): Int = ranks[id] ?: id

    private fun pathOf(id: Int): List<PhoneTreeNode> =
        generateSequence(byId[id]) { byId[it.parentId] }.toList().asReversed()

    /**
     * View 系统的 drawingOrder 从 1 开始，0 表示没有提供。
     * Compose、WebView 等的虚拟节点没有 ViewGroup 父节点：老版本 Compose 和 WebView 一律留 0，
     * 新版 Compose 从 0 递增，嵌在里面的 AndroidView 却仍用 View 系统的计数，放在一起比会得出错误结论，
     * 因此虚拟节点只认和子节点序号一致的值。
     *
     * 已知限制：父 View 自定义子节点绘制顺序时（如 React Native 旧架构的 zIndex），系统把“绘制位置到子序号”的映射
     * 反过来用，算出的 drawingOrder 可能是错的，而无障碍接口看不出父 View 用了自定义顺序。
     * 所以遮挡结论可能误判，对外要保留按坐标点按的出路，不能当成绝对结论
     */
    private fun hasTrustedOrder(node: PhoneTreeNode): Boolean =
        if (byId[node.parentId]?.className in VIRTUAL_PARENT_CLASSES) {
            node.drawingOrder == node.childIndex
        } else {
            node.drawingOrder > 0
        }

    private fun computeRanks(): Map<Int, Int> {
        val result = HashMap<Int, Int>()
        val pending = ArrayDeque(paintOrdered(childrenOf[ROOT_PARENT_ID].orEmpty()))
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            result[node.id] = result.size
            pending.addAll(0, paintOrdered(childrenOf[node.id].orEmpty()))
        }
        return result
    }

    /** 只在可信节点占的位置里重排，否则混进一个不可信的兄弟就会让序号和 [isAbove] 矛盾 */
    private fun paintOrdered(siblings: List<PhoneTreeNode>): List<PhoneTreeNode> {
        val trusted = siblings.filter(::hasTrustedOrder).sortedBy { it.drawingOrder }.iterator()
        return siblings.map { if (hasTrustedOrder(it)) trusted.next() else it }
    }

    private companion object {
        const val ROOT_PARENT_ID = -1

        // 普通 View 没有子节点，以它为类名的父节点通常是虚拟节点；个别 ViewGroup 也会报这个类名（如 React Native 设了 role 的容器），
        // 误当虚拟节点只会漏报遮挡。Compose 的 verticalScroll / horizontalScroll 报 ScrollView 类名，
        // 真正的 ScrollView 只有一个直接子节点，不存在兄弟比较，一并按虚拟节点处理没有影响
        val VIRTUAL_PARENT_CLASSES = setOf(
            "android.view.View",
            "android.widget.ScrollView",
            "android.widget.HorizontalScrollView",
        )
    }
}
