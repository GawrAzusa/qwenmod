package me.rerere.rikkahub.phoneuse

/** [drawingOrder] 是在父节点里的绘制先后，从 1 开始 */
internal class FakeView(
    val name: String,
    val bounds: PhoneBounds,
    val drawingOrder: Int = 1,
    val clickable: Boolean = false,
    val viewId: String = "",
    val children: List<FakeView> = emptyList(),
)

/** 像两个采集器那样遍历一个窗口：无障碍子节点按屏幕位置排序，可交互控件和 touch_outside 遮罩算表面 */
internal class FakeViewTree(root: FakeView) {
    val views = mutableMapOf<String, FakeView>()
    val enters = mutableMapOf<String, Int>()
    private val nodes = mutableListOf<PhoneTreeNode>()
    val paintNodes = mutableListOf<PhonePaintNode>()
    private var sequence = 0

    init {
        visit(root, parentEnter = -1, childIndex = 0)
    }

    val paintOrder = PhonePaintOrder(nodes)

    private fun visit(view: FakeView, parentEnter: Int, childIndex: Int) {
        val enter = sequence++
        views[view.name] = view
        enters[view.name] = enter
        nodes += PhoneTreeNode(enter, parentEnter, childIndex, view.drawingOrder, "android.widget.FrameLayout")
        view.children
            .sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
            .forEachIndexed { index, child -> visit(child, enter, index) }
        paintNodes += PhonePaintNode(
            windowIndex = 0, enter = enter, bounds = view.bounds,
            surface = view.clickable || PhoneLayerPolicy.isTouchOutside(null, view.viewId),
        )
    }

    fun isCovered(name: String): Boolean = PhoneLayerPolicy.sameWindowCovered(
        windowIndex = 0,
        bounds = views.getValue(name).bounds,
        enter = enters.getValue(name),
        paintNodes = paintNodes,
        paintOrder = paintOrder,
    )

    fun listingOf(name: String): PhoneListing = PhoneLayerPolicy.listingOf(
        element = paintNodes.first { it.enter == enters.getValue(name) },
        layers = PhoneLayerPolicy.computeLayers(listOf(window)),
        paintNodes = paintNodes,
        paintOrder = paintOrder,
    )

    companion object {
        private val screen = PhoneBounds(0, 0, 1080, 2400)
        private val window = PhoneWindowSnapshot(
            id = 1, type = PhoneLayerPolicy.TYPE_APPLICATION, layer = 0, packageName = "com.example", title = "",
            focused = true, active = true, bounds = screen,
        )

        private fun activityWindow(vararg content: FakeView) = FakeViewTree(
            FakeView("decor", screen, drawingOrder = 0, children = listOf(
                FakeView("content", screen, children = listOf(
                    FakeView("pageRoot", screen, children = content.toList()),
                )),
            ))
        )

        /** 页面根布局直接放着 [列表, 遮罩, 底部面板] */
        fun pageWithSheet() = activityWindow(
            FakeView("list", PhoneBounds(0, 168, 1080, 2400), drawingOrder = 1, clickable = true, children = listOf(
                FakeView("caption", PhoneBounds(0, 400, 1080, 480)),
                FakeView("row", PhoneBounds(0, 600, 1080, 800), clickable = true),
            )),
            FakeView("mask", screen, drawingOrder = 2, clickable = true, viewId = "com.example:id/touch_outside"),
            FakeView("panel", PhoneBounds(0, 1500, 1080, 2400), drawingOrder = 3, children = listOf(
                FakeView("panelTitle", PhoneBounds(100, 1520, 900, 1580), drawingOrder = 1),
                FakeView("panelButton", PhoneBounds(100, 1600, 900, 1700), drawingOrder = 2, clickable = true),
            )),
        )

        /** 列表卡片 [标题, 价格, 购买按钮, 铺满的透明点击层]，点击层最后绘制，但按位置最先被遍历 */
        fun cardWithClickLayer() = activityWindow(
            FakeView("card", PhoneBounds(0, 200, 1080, 500), children = listOf(
                FakeView("title", PhoneBounds(40, 220, 900, 290), drawingOrder = 1),
                FakeView("price", PhoneBounds(40, 320, 400, 390), drawingOrder = 2),
                FakeView("buy", PhoneBounds(700, 320, 1000, 390), drawingOrder = 3, clickable = true),
                FakeView("clickLayer", PhoneBounds(0, 200, 1080, 500), drawingOrder = 4, clickable = true),
            )),
        )

        /** 页面上面是独立浮层容器 [遮罩, 下拉列表]；[maskTop] 决定遮罩先于还是后于下拉列表被遍历 */
        fun pageWithDropdown(maskTop: Int) = activityWindow(
            FakeView("page", screen, drawingOrder = 1, children = listOf(
                FakeView("row", PhoneBounds(0, 1400, 1080, 1600), clickable = true),
            )),
            FakeView("overlay", screen, drawingOrder = 2, children = listOf(
                FakeView(
                    "mask", PhoneBounds(0, maskTop, 1080, 2400), drawingOrder = 1, clickable = true,
                    viewId = "tv.danmaku.bili:id/touch_outside",
                ),
                FakeView("dropdown", PhoneBounds(0, 300, 1080, 1200), drawingOrder = 2, clickable = true, children = listOf(
                    FakeView("dropdownItem", PhoneBounds(0, 380, 1080, 480), clickable = true),
                )),
            )),
        )
    }
}
