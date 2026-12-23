package me.rerere.rikkahub.vscreen

/**
 * r35 VF-2: 控件树语义缺失判定与截图/控件树坐标换算（纯逻辑，便于单测）。
 *
 * 约定：
 * - 截图 PNG 与控件树 bounds、tap/swipe 都是当前虚拟屏逻辑像素（origin top-left）。
 * - 视觉模型常把看到的图归一化成 0..1000 网格；换算公式：
 *   x_px = round(x_grid * width / 1000)，y_px = round(y_grid * height / 1000)。
 * - tap_node(index) 直接使用树里的真实像素 bounds，不需要也不应该再套网格换算。
 */
internal object ScreenGeometry {
    const val VISUAL_GRID = 1000

    /** 无语义节点面积达到参考窗口面积的 10% 才当“大盒子”，避免把零星装饰容器刷进树。 */
    const val OPAQUE_MIN_AREA_PERCENT = 10L

    fun isOpaqueCandidate(areaPx: Long, referenceAreaPx: Long): Boolean {
        if (areaPx <= 0L || referenceAreaPx <= 0L) return false
        return areaPx * 100L >= referenceAreaPx * OPAQUE_MIN_AREA_PERCENT
    }

    /** 给无语义大盒子一个人类可读的猜测，帮助调用方判断该不该走截图视觉通道。 */
    fun classifyOpaque(className: String): String {
        val c = className.lowercase()
        return when {
            "webview" in c -> "WebView"
            "flutter" in c -> "Flutter surface"
            "compose" in c -> "Compose canvas"
            "react" in c -> "React Native root"
            "textureview" in c -> "TextureView"
            "surfaceview" in c -> "SurfaceView"
            "videoview" in c -> "VideoView"
            "canvas" in c -> "custom canvas"
            else -> "custom/self-drawn view"
        }
    }

    /** 0..1000 视觉网格 -> 当前虚拟屏像素（四舍五入）。 */
    fun gridToPixel(grid: Int, sizePx: Int): Int {
        if (sizePx <= 0) return 0
        val g = grid.coerceIn(0, VISUAL_GRID)
        return ((g.toLong() * sizePx + VISUAL_GRID / 2) / VISUAL_GRID).toInt()
    }

    /** 当前虚拟屏像素 -> 0..1000 视觉网格（四舍五入），仅用于诊断/换算说明。 */
    fun pixelToGrid(px: Int, sizePx: Int): Int {
        if (sizePx <= 0) return 0
        val p = px.coerceIn(0, sizePx)
        return ((p.toLong() * VISUAL_GRID + sizePx / 2) / sizePx).toInt()
    }
}