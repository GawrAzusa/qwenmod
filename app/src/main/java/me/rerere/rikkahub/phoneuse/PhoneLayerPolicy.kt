package me.rerere.rikkahub.phoneuse

/**
 * r37 A11Y-4: Phone Use 采集层的纯逻辑窗口分层/遮罩判据。
 *
 * Android 的 `AccessibilityService.windows` 把应用主窗、PopupWindow、对话框、分屏窗口混在一起，
 * 原实现把所有 root 的元素直接拍平成一个列表，既没有窗口/layer 标注，也会把被上层弹窗或
 * `touch_outside` 遮罩盖住的底层控件继续报成 clickable。这里用纯数据做排序、遮挡与覆盖判定，
 * 方便单测；Service 侧只负责把 AccessibilityWindowInfo / AccessibilityNodeInfo 映射进来。
 */

/** 屏幕矩形（逻辑像素）。纯数据，避免单测依赖 android.graphics.Rect。 */
data class PhoneBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Long get() = width.toLong() * height.toLong()
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

/** 参与采集的一个窗口快照（字段含义对应 AccessibilityWindowInfo）。 */
data class PhoneWindowSnapshot(
    val id: Int,
    val type: Int,
    val layer: Int,
    val packageName: String?,
    val title: String?,
    val focused: Boolean,
    val active: Boolean,
    val bounds: PhoneBounds,
    /** r37 A11Y-4: 该窗口的无障碍树里出现了 touch_outside 类遮罩节点。 */
    val touchOutside: Boolean = false,
)

/** 排好层级后的窗口；[z] 0 表示最上层。 */
data class PhoneWindowLayer(
    val window: PhoneWindowSnapshot,
    val z: Int,
    /** 该窗口整体被更高层的弹窗/遮罩压住，元素不应再列为可操作。 */
    val covered: Boolean,
    /** 压住它的更高层窗口的 z（0 为最上层）；未覆盖为 null。 */
    val coveredBy: Int? = null,
)

enum class PhoneCoverage { NONE, TOUCH_OUTSIDE, OVERLAP }

object PhoneLayerPolicy {
    // 对应 AccessibilityWindowInfo.TYPE_*，这里写成常量避免单测加载 Android 类。
    const val TYPE_APPLICATION = 1
    const val TYPE_INPUT_METHOD = 2
    const val TYPE_SYSTEM = 3
    const val TYPE_ACCESSIBILITY_OVERLAY = 4
    const val TYPE_SPLIT_SCREEN_DIVIDER = 5

    fun typeName(type: Int): String = when (type) {
        TYPE_APPLICATION -> "application"
        TYPE_INPUT_METHOD -> "ime"
        TYPE_SYSTEM -> "system"
        TYPE_ACCESSIBILITY_OVERLAY -> "accessibility_overlay"
        TYPE_SPLIT_SCREEN_DIVIDER -> "split_divider"
        else -> "other($type)"
    }

    /**
     * r37 A11Y-4: `touch_outside` 类节点是弹层/遮罩的零成本判据（B 站搜索联想下拉等）。
     * 同时看类名和资源 ID，大小写与下划线不敏感。
     */
    fun isTouchOutside(className: String?, viewId: String?): Boolean {
        fun hit(s: String?): Boolean {
            if (s.isNullOrBlank()) return false
            val n = s.lowercase().replace("-", "_")
            return n.contains("touch_outside") || n.contains("touchoutside")
        }
        return hit(className) || hit(viewId)
    }

    /**
     * 按 layer 从高到低（最上层在前）排序；同层保持稳定（按 id）。
     * 某窗口被压住：上方有 touch_outside 遮罩，或被上方窗口覆盖 ≥60% 面积。
     * 分屏两窗并排、互不重叠，因此不会被误判为 covered。
     */
    fun computeLayers(windows: List<PhoneWindowSnapshot>): List<PhoneWindowLayer> {
        val ordered = windows.sortedWith(
            compareByDescending<PhoneWindowSnapshot> { it.layer }.thenBy { it.id }
        )
        return ordered.mapIndexed { i, lower ->
            var coveredBy: Int? = null
            for (j in 0 until i) {
                val higher = ordered[j]
                if (higher.touchOutside || overlapRatio(higher.bounds, lower.bounds) >= 0.6) {
                    coveredBy = j
                    break
                }
            }
            PhoneWindowLayer(lower, i, coveredBy != null, coveredBy)
        }
    }

    /**
     * 单个元素是否被更高层覆盖：上方窗口带 touch_outside → 整个下层不可信；
     * 否则元素中心落在上方窗口内且自身一半以上面积被覆盖 → 该元素被遮住。
     */
    fun coverageOf(bounds: PhoneBounds, windowZ: Int, layers: List<PhoneWindowLayer>): PhoneCoverage {
        for (j in 0 until windowZ.coerceAtMost(layers.size)) {
            val higher = layers[j].window
            if (higher.touchOutside) return PhoneCoverage.TOUCH_OUTSIDE
            val inter = intersectionArea(higher.bounds, bounds)
            if (bounds.area > 0 && inter * 2 >= bounds.area &&
                bounds.centerX in higher.bounds.left..higher.bounds.right &&
                bounds.centerY in higher.bounds.top..higher.bounds.bottom
            ) {
                return PhoneCoverage.OVERLAP
            }
        }
        return PhoneCoverage.NONE
    }

    private fun intersectionArea(a: PhoneBounds, b: PhoneBounds): Long {
        val l = maxOf(a.left, b.left)
        val t = maxOf(a.top, b.top)
        val r = minOf(a.right, b.right)
        val bt = minOf(a.bottom, b.bottom)
        if (r <= l || bt <= t) return 0L
        return (r - l).toLong() * (bt - t)
    }

    private fun overlapRatio(higher: PhoneBounds, lower: PhoneBounds): Double {
        val area = lower.area
        if (area <= 0) return 0.0
        return intersectionArea(higher, lower).toDouble() / area
    }
}