package me.rerere.rikkahub.vscreen

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.os.Build
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkahub.phoneuse.PhoneBounds
import me.rerere.rikkahub.phoneuse.PhoneCollectionInfo
import me.rerere.rikkahub.phoneuse.PhonePaintNode
import me.rerere.rikkahub.phoneuse.PhonePaintOrder
import me.rerere.rikkahub.phoneuse.PhoneTreeNode
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/** r32 VR-2 / r36 VR-7: 移交前整理结果，供 finishDisplay 摘要输出。 */
internal data class HandoffCleanupResult(
    val idleOk: Boolean,
    val dialogsClosed: Int,
    val scrollActions: Int,
    val backUsed: Int,
    val note: String,
) {
    fun summary(): String = buildString {
        append("idle=")
        append(if (idleOk) "ok" else "unavailable")
        append(",dialogs=$dialogsClosed")
        if (backUsed > 0) append(",back=$backUsed")
        append(",scroll_top=")
        append(if (scrollActions > 0) "yes($scrollActions)" else "none")
        if (note.isNotEmpty()) append(",note=$note")
    }
}

/**
 * Ported/adapted from Mika (Apache-2.0, github.com/wangzan101/Mika) ScreenInspect + ScreenInspectTree.
 *
 * 在 shell uid 的 Shizuku UserService 里用 UiAutomation 读取指定虚拟屏的控件树。
 * 只读；连接时一定带 FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES，避免把用户自己的 Phone Use 无障碍服务踢掉；
 * 密码框不输出文字/描述；控件数量、深度、文字长度都有上限，输出是扁平 JSON，方便模型按 index 点按。
 */
internal object ScreenInspect {
    private const val MAX_NODES = 220
    private const val MAX_DEPTH = 50
    private const val MAX_TEXT = 160
    private const val MAX_FOCUS_TEXT = 20_000
    /** r35 VF-2: 每次读树最多附带多少个无语义大盒子提示，避免大量自定义控件撑爆输出。 */
    private const val MAX_OPAQUE = 12
    private const val IDLE_MS = 150L
    private const val IDLE_TIMEOUT_MS = 700L
    private const val WATCHDOG_MS = 12_000L

    fun inspect(displayId: Int, rotation: Int, displayState: Int, hasOwnDisplayGroup: Boolean): String {
        val result = AtomicReference<String?>(null)
        val worker = Thread({
            val thread = HandlerThread("qianwen-inspect").apply { start() }
            try {
                result.set(inspectInternal(thread.looper, displayId, rotation, displayState, hasOwnDisplayGroup))
            } catch (t: Throwable) {
                result.set(failure("screen_unavailable"))
            } finally {
                runCatching { thread.quitSafely() }
            }
        }, "qianwen-inspect-run").apply {
            isDaemon = true
            start()
        }
        worker.join(WATCHDOG_MS)
        return result.get() ?: failure("timeout")
    }

    /**
     * r36 VR-9: 主屏人工占用探测——焦点输入框 / IME / 通知栏。任何检测失败返回 available=false，
     * 由 HandoffPolicy 按 fail-closed 处理（拒绝移交、静默销毁虚拟屏）。
     */
    fun mainScreenState(): HandoffPolicy.MainState {
        val result = AtomicReference<HandoffPolicy.MainState?>(null)
        val worker = Thread({
            val thread = HandlerThread("qianwen-mainguard").apply { start() }
            try {
                result.set(mainScreenStateInternal(thread.looper))
            } catch (t: Throwable) {
                result.set(HandoffPolicy.MainState(available = false))
            } finally {
                runCatching { thread.quitSafely() }
            }
        }, "qianwen-mainguard-run").apply {
            isDaemon = true
            start()
        }
        worker.join(3_000L)
        return result.get() ?: HandoffPolicy.MainState(available = false)
    }

    private fun mainScreenStateInternal(looper: Looper): HandoffPolicy.MainState {
        val access = UiAutomationAccess.detect()
            ?: return HandoffPolicy.MainState(available = false)
        val automation = try {
            access.create(looper)
        } catch (t: Throwable) {
            return HandoffPolicy.MainState(available = false)
        }
        try {
            try {
                access.connect(automation)
            } catch (e: Exception) {
                return HandoffPolicy.MainState(available = false)
            }
            automation.serviceInfo = automation.serviceInfo.apply {
                this.flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
            runCatching { automation.waitForIdle(120L, 350L) }
            var windows = windowsOn(automation, 0)
            if (windows.isEmpty()) {
                val deadline = SystemClock.uptimeMillis() + 600L
                while (windows.isEmpty() && SystemClock.uptimeMillis() < deadline) {
                    Thread.sleep(80L)
                    windows = windowsOn(automation, 0)
                }
            }
            if (windows.isEmpty()) return HandoffPolicy.MainState(available = false)
            val roots = windows.map { w -> runCatching { w.root }.getOrNull() }
            try {
                val sigs = windows.mapIndexed { idx, w ->
                    windowSig(w, roots[idx]?.packageName?.toString().orEmpty())
                }
                val maxArea = sigs.maxOfOrNull { it.area } ?: 0L
                var focusField = false
                var imeVisible = false
                var shadeVisible = false
                for (i in windows.indices) {
                    val sig = sigs[i]
                    if (HandoffPolicy.isImeWindow(sig)) {
                        imeVisible = true
                        continue
                    }
                    if (HandoffPolicy.isShadeWindow(sig, maxArea)) {
                        shadeVisible = true
                        continue
                    }
                    if (HandoffPolicy.isSystemUiWindow(sig.packageName)) continue
                    val root = roots[i] ?: continue
                    val focus = runCatching {
                        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    }.getOrNull()
                    if (focus != null) {
                        try {
                            if (focus.isEditable && focus.isVisibleToUser) focusField = true
                        } finally {
                            recycle(focus)
                        }
                    }
                }
                return HandoffPolicy.MainState(
                    available = true,
                    splitAmbiguous = false,
                    focusField = focusField,
                    imeVisible = imeVisible,
                    shadeVisible = shadeVisible,
                )
            } finally {
                roots.forEach { recycle(it) }
            }
        } finally {
            access.disconnect(automation)
        }
    }

    /**
     * r32 VR-2: 移交前整理虚拟屏——等 idle、关掉弹窗/权限框/广告、把可滚动页面滚回顶部。
     * 全部走 UiAutomation；`back` 仅在确认有对话框类窗口且找不到关闭按钮时作为兜底，
     * 按键注入仍由 UserService 定向到虚拟屏 displayId。
     */
    fun handoffCleanup(
        displayId: Int,
        flags: Int,
        back: () -> Boolean,
        swipe: (Int, Int, Int, Int) -> Boolean = { _, _, _, _ -> false },
    ): HandoffCleanupResult {
        val result = AtomicReference<HandoffCleanupResult?>(null)
        val worker = Thread({
            val thread = HandlerThread("qianwen-handoff").apply { start() }
            try {
                result.set(handoffCleanupInternal(thread.looper, displayId, flags, back, swipe))
            } catch (t: Throwable) {
                result.set(HandoffCleanupResult(false, 0, 0, 0, "failed:${t.javaClass.simpleName}"))
            } finally {
                runCatching { thread.quitSafely() }
            }
        }, "qianwen-handoff-run").apply {
            isDaemon = true
            start()
        }
        worker.join(8_000L)
        return result.get() ?: HandoffCleanupResult(false, 0, 0, 0, "timeout")
    }

    private fun handoffCleanupInternal(
        looper: Looper,
        displayId: Int,
        flags: Int,
        back: () -> Boolean,
        swipe: (Int, Int, Int, Int) -> Boolean,
    ): HandoffCleanupResult {
        val access = UiAutomationAccess.detect()
            ?: return HandoffCleanupResult(false, 0, 0, 0, "unsupported")
        val automation = try {
            access.create(looper)
        } catch (t: Throwable) {
            return HandoffCleanupResult(false, 0, 0, 0, "unsupported")
        }
        try {
            try {
                access.connect(automation)
            } catch (e: Exception) {
                return HandoffCleanupResult(false, 0, 0, 0, "connect_failed")
            }
            // r36 VR-7: 这里只设置 AccessibilityServiceInfo 需要的 flags；HandoffPolicy 的位标记不能直接塞进来
            automation.serviceInfo = automation.serviceInfo.apply {
                this.flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
            var idleOk = true
            if ((flags and HandoffPolicy.FLAG_IDLE) != 0) {
                idleOk = runCatching {
                    automation.waitForIdle(250L, 1_000L)
                    true
                }.getOrDefault(false)
            }
            // r36 VR-7: 新连接的 UiAutomation 有时尚未上报窗口列表；短轮询等窗口就绪再干活动作
            val windowsReady = awaitWindows(automation, displayId)
            var dialogsClosed = 0
            var backUsed = 0
            if ((flags and HandoffPolicy.FLAG_DISMISS_DIALOGS) != 0) {
                for (i in 0 until 3) {
                    when (dismissOneDialog(automation, displayId, back)) {
                        DismissOutcome.CLICKED -> dialogsClosed++
                        DismissOutcome.BACK -> {
                            dialogsClosed++
                            backUsed++
                        }
                        DismissOutcome.NONE -> break
                    }
                    Thread.sleep(220L)
                }
            }
            var scrollActions = 0
            if ((flags and HandoffPolicy.FLAG_SCROLL_TOP) != 0) {
                for (i in 0 until 8) {
                    if (!scrollTopOnce(automation, displayId, swipe)) break
                    scrollActions++
                    Thread.sleep(110L)
                }
            }
            if ((flags and HandoffPolicy.FLAG_IDLE) != 0) {
                runCatching { automation.waitForIdle(120L, 350L) }
            }
            return HandoffCleanupResult(
                idleOk = idleOk,
                dialogsClosed = dialogsClosed,
                scrollActions = scrollActions,
                backUsed = backUsed,
                note = if (windowsReady) "" else "no_windows",
            )
        } finally {
            access.disconnect(automation)
        }
    }

    private enum class DismissOutcome { NONE, CLICKED, BACK }

    private fun awaitWindows(automation: UiAutomation, displayId: Int, timeoutMs: Long = 800L): Boolean {
        if (windowsOn(automation, displayId).isNotEmpty()) return true
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(80L)
            if (windowsOn(automation, displayId).isNotEmpty()) return true
        }
        return false
    }

    private fun windowSig(window: AccessibilityWindowInfo, packageName: String): HandoffPolicy.WindowSig =
        HandoffPolicy.WindowSig(
            type = window.type,
            packageName = packageName,
            title = runCatching { window.title?.toString() }.getOrNull().orEmpty(),
            area = windowArea(window),
            focused = runCatching { window.isFocused }.getOrDefault(false),
            active = runCatching { window.isActive }.getOrDefault(false),
        )

    /**
     * r36 VR-7: 弹层判据改为“有遮罩语义的独立 window”：
     * 先按 type/包名/title 排除 IME，再排除主窗口和 SystemUI（状态栏/导航栏/通知栏），
     * 剩下的 application/system/accessibility overlay 且聚焦/活跃/够大才当弹层。
     */
    private fun dismissOneDialog(
        automation: UiAutomation,
        displayId: Int,
        back: () -> Boolean,
    ): DismissOutcome {
        val windows = windowsOn(automation, displayId)
        if (windows.isEmpty()) return DismissOutcome.NONE
        val roots = windows.map { w -> runCatching { w.root }.getOrNull() }
        try {
            val sigs = windows.mapIndexed { idx, w ->
                windowSig(w, roots[idx]?.packageName?.toString().orEmpty())
            }
            val overlayIndices = windows.indices.filter { HandoffPolicy.isOverlayWindow(sigs, it) }
            if (overlayIndices.isNotEmpty()) {
                // 先处理有遮罩语义的独立弹窗；绝不在弹窗背后去点主页面的按钮
                for (i in overlayIndices) {
                    val root = roots[i] ?: continue
                    val clicked = clickMatching(root, Budget()) { node ->
                        HandoffPolicy.isDismissLabel(
                            node.text?.toString(),
                            node.contentDescription?.toString(),
                            node.viewIdResourceName,
                        )
                    }
                    if (clicked) return DismissOutcome.CLICKED
                }
                if (runCatching { back() }.getOrDefault(false)) return DismissOutcome.BACK
                return DismissOutcome.NONE
            }
            // 没有独立弹窗时，主页面只点明确的跳过广告入口，避免误点普通关闭/取消按钮
            val mainIdx = HandoffPolicy.mainWindowIndex(sigs) ?: return DismissOutcome.NONE
            val mainRoot = roots[mainIdx] ?: return DismissOutcome.NONE
            val clicked = clickMatching(mainRoot, Budget()) { node ->
                HandoffPolicy.isStrongDismissLabel(
                    node.text?.toString(),
                    node.contentDescription?.toString(),
                    node.viewIdResourceName,
                )
            }
            return if (clicked) DismissOutcome.CLICKED else DismissOutcome.NONE
        } finally {
            roots.forEach { recycle(it) }
        }
    }

    private fun scrollTopOnce(
        automation: UiAutomation,
        displayId: Int,
        swipe: (Int, Int, Int, Int) -> Boolean,
    ): Boolean {
        val windows = windowsOn(automation, displayId)
        if (windows.isEmpty()) return false
        val roots = windows.map { w -> runCatching { w.root }.getOrNull() }
        try {
            val sigs = windows.mapIndexed { idx, w ->
                windowSig(w, roots[idx]?.packageName?.toString().orEmpty())
            }
            val mainIdx = HandoffPolicy.mainWindowIndex(sigs)
            for (i in windows.indices) {
                // 只整理主页面，不滚弹窗/键盘/系统栏
                if (i != mainIdx) continue
                val root = roots[i] ?: continue
                val best = ScrollBest()
                findLargestScrollable(root, 0, Budget(), best)
                val node = best.node ?: continue
                try {
                    val rect = Rect().also(node::getBoundsInScreen)
                    val scrolled = runCatching {
                        node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                    }.getOrDefault(false)
                    if (scrolled) return true
                    // 仅 WebView/Compose/Flutter 这类可能不实现 ACTION_SCROLL_BACKWARD 的容器补一次下滑；
                    // 标准 RecyclerView/ScrollView 返回 false 通常就是到顶了，不能再滑以免触发 refresh。
                    val cls = node.className?.toString().orEmpty().lowercase()
                    val mayNeedSwipe = "webview" in cls || "compose" in cls || "flutter" in cls
                    if (mayNeedSwipe && rect.width() > 0 && rect.height() > 0 && !isLikelyAtTop(node, rect)) {
                        val x = rect.left + rect.width() / 2
                        val y1 = rect.top + rect.height() / 4
                        val y2 = rect.top + rect.height() * 3 / 4
                        return swipe(x, y1, x, y2)
                    }
                    return false
                } finally {
                    recycle(node)
                }
            }
            return false
        } finally {
            roots.forEach { recycle(it) }
        }
    }

    private class ScrollBest {
        var node: AccessibilityNodeInfo? = null
        var area: Long = 0L
    }

    private fun findLargestScrollable(
        node: AccessibilityNodeInfo,
        depth: Int,
        budget: Budget,
        best: ScrollBest,
    ) {
        if (depth >= MAX_DEPTH || budget.nodes >= MAX_NODES) return
        budget.nodes++
        if (node.isScrollable && node.isVisibleToUser) {
            val rect = Rect().also(node::getBoundsInScreen)
            val area = rect.width().toLong() * rect.height().toLong()
            if (area > best.area) {
                recycle(best.node)
                @Suppress("DEPRECATION")
                best.node = AccessibilityNodeInfo.obtain(node)
                best.area = area
            }
        }
        val count = node.childCount
        for (idx in 0 until count) {
            val child = runCatching { node.getChild(idx) }.getOrNull() ?: continue
            try {
                findLargestScrollable(child, depth + 1, budget, best)
            } finally {
                recycle(child)
            }
        }
    }

    private fun isLikelyAtTop(node: AccessibilityNodeInfo, container: Rect): Boolean {
        if (node.childCount <= 0) return false
        val first = runCatching { node.getChild(0) }.getOrNull() ?: return false
        try {
            val r = Rect().also(first::getBoundsInScreen)
            val slack = maxOf(4, container.height() / 20)
            return r.top >= container.top - slack
        } finally {
            recycle(first)
        }
    }

    private fun clickMatching(
        node: AccessibilityNodeInfo,
        budget: Budget,
        match: (AccessibilityNodeInfo) -> Boolean,
    ): Boolean {
        if (budget.nodes >= MAX_NODES) return false
        budget.nodes++
        if (node.isVisibleToUser && match(node) && clickNodeOrParent(node)) return true
        val count = node.childCount
        for (idx in 0 until count) {
            val child = runCatching { node.getChild(idx) }.getOrNull() ?: continue
            val ok = try {
                clickMatching(child, budget, match)
            } finally {
                recycle(child)
            }
            if (ok) return true
        }
        return false
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        if (node.isEnabled && node.isClickable &&
            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
        ) return true
        var parent = runCatching { node.parent }.getOrNull()
        var depth = 0
        while (parent != null && depth < 3) {
            val current = parent
            if (current.isEnabled && current.isClickable &&
                runCatching { current.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
            ) {
                recycle(current)
                return true
            }
            parent = runCatching { current.parent }.getOrNull().also { recycle(current) }
            depth++
        }
        recycle(parent)
        return false
    }

    private fun windowsOn(automation: UiAutomation, displayId: Int): List<AccessibilityWindowInfo> =
        runCatching {
            automation.windowsOnAllDisplays[displayId].orEmpty().filterNotNull()
                .sortedWith(compareBy({ if (it.isFocused) 0 else 1 }, { if (it.isActive) 0 else 1 }))
        }.getOrDefault(emptyList())

    private fun windowArea(window: AccessibilityWindowInfo): Long = runCatching {
        val rect = Rect()
        window.getBoundsInScreen(rect)
        rect.width().toLong() * rect.height().toLong()
    }.getOrDefault(0L)

    /**
     * r33 VF-1: 读取当前焦点输入框的 inputType/multiline 和未截断、保留换行/制表符的原文，
     * 供文本注入前判定换行策略、注入后回读校验。
     */
    fun focusInfo(displayId: Int): String {
        val result = AtomicReference<String?>(null)
        val worker = Thread({
            val thread = HandlerThread("qianwen-focus").apply { start() }
            try {
                result.set(focusInfoInternal(thread.looper, displayId))
            } catch (t: Throwable) {
                result.set(failure("focus_unavailable"))
            } finally {
                runCatching { thread.quitSafely() }
            }
        }, "qianwen-focus-run").apply {
            isDaemon = true
            start()
        }
        worker.join(6_000L)
        return result.get() ?: failure("timeout")
    }

    private fun focusInfoInternal(looper: Looper, displayId: Int): String {
        val access = UiAutomationAccess.detect() ?: return failure("unsupported")
        val automation = try {
            access.create(looper)
        } catch (t: Throwable) {
            return failure("unsupported")
        }
        try {
            try {
                access.connect(automation)
            } catch (e: Exception) {
                return failure("connect_failed")
            }
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
            runCatching { automation.waitForIdle(120L, 450L) }
            var fallback: JsonObject? = null
            for (window in windowsOn(automation, displayId)) {
                if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
                val root = runCatching { window.root }.getOrNull() ?: continue
                val windowFocused = runCatching { window.isFocused }.getOrDefault(false)
                val windowActive = runCatching { window.isActive }.getOrDefault(false)
                try {
                    // r34.1 VF-8: 区分真实 input focus 与 fallback 节点；fallback 即使节点 isFocused=true
                    // 也可能只是切后台恢复后的残留标记，不能当成可粘贴的实时焦点。
                    for ((focusMode, source) in listOf(
                        AccessibilityNodeInfo.FOCUS_INPUT to "input_focus",
                        AccessibilityNodeInfo.FOCUS_ACCESSIBILITY to "accessibility_focus",
                    )) {
                        val focus = runCatching { root.findFocus(focusMode) }.getOrNull() ?: continue
                        try {
                            if (focus.isEditable && focus.isVisibleToUser) {
                                return focusJson(focus, source, windowFocused, windowActive).toString()
                            }
                        } finally {
                            recycle(focus)
                        }
                    }
                    if (fallback == null) {
                        fallback = findFirstEditableJson(root, 0, Budget(), windowFocused, windowActive)
                    }
                } finally {
                    recycle(root)
                }
            }
            if (fallback != null) return fallback.toString()
            return JsonObject(mapOf("status" to JsonPrimitive("ok"), "found" to JsonPrimitive(false))).toString()
        } finally {
            access.disconnect(automation)
        }
    }

    private fun findFirstEditableJson(
        node: AccessibilityNodeInfo,
        depth: Int,
        budget: Budget,
        windowFocused: Boolean,
        windowActive: Boolean,
    ): JsonObject? {
        if (depth >= MAX_DEPTH || budget.nodes >= MAX_NODES) return null
        budget.nodes++
        if (node.isVisibleToUser && node.isEditable) {
            return focusJson(node, "fallback_editable", windowFocused, windowActive)
        }
        val count = node.childCount
        for (idx in 0 until count) {
            val child = runCatching { node.getChild(idx) }.getOrNull() ?: continue
            try {
                val found = findFirstEditableJson(child, depth + 1, budget, windowFocused, windowActive)
                if (found != null) return found
            } finally {
                recycle(child)
            }
        }
        return null
    }

    private fun focusJson(
        node: AccessibilityNodeInfo,
        focusSource: String,
        windowFocused: Boolean,
        windowActive: Boolean,
    ): JsonObject {
        val password = node.isPassword
        val inputType = runCatching { node.inputType }.getOrDefault(0)
        val raw = if (password) "" else node.text?.toString().orEmpty()
        val truncated = raw.length > MAX_FOCUS_TEXT
        val text = if (truncated) raw.take(MAX_FOCUS_TEXT) else raw
        val selectionStart = runCatching { node.textSelectionStart }.getOrDefault(-1)
        val selectionEnd = runCatching { node.textSelectionEnd }.getOrDefault(-1)
        val rect = Rect().also(node::getBoundsInScreen)
        return buildJsonObject {
            put("status", "ok")
            put("found", true)
            put("focused", node.isFocused)
            // 只有真正由 FOCUS_INPUT 找到且所属窗口 focused+active 才算实时输入焦点
            put("live_focus", focusSource == "input_focus" && windowFocused && windowActive)
            put("focus_source", focusSource)
            put("window_focused", windowFocused)
            put("window_active", windowActive)
            put("bounds", buildJsonArray {
                add(JsonPrimitive(rect.left)); add(JsonPrimitive(rect.top))
                add(JsonPrimitive(rect.right)); add(JsonPrimitive(rect.bottom))
            })
            put("editable", node.isEditable)
            put("password", password)
            put("input_type", inputType)
            // r41 #10: inputType=0 且节点也不认多行时按未知处理（省掉字段），不再误报单行把换行压空格
            val flagMultiline = inputType != 0 && (inputType and TextInputPolicy.TYPE_TEXT_FLAG_MULTI_LINE) != 0
            val nodeMultiline = runCatching { node.isMultiLine }.getOrDefault(false)
            if (inputType != 0 || nodeMultiline) put("multiline", flagMultiline || nodeMultiline)
            put("class", shortClass(node.className?.toString().orEmpty()))
            put("id", node.viewIdResourceName.orEmpty())
            put("text", text)
            put("text_length", raw.length)
            put("truncated", truncated)
            put("selection_start", selectionStart)
            put("selection_end", selectionEnd)
            put("has_newline", raw.contains('\n'))
            put("has_tab", raw.contains('\t'))
        }
    }

    private fun inspectInternal(
        looper: Looper,
        displayId: Int,
        rotation: Int,
        displayState: Int,
        hasOwnDisplayGroup: Boolean,
    ): String {
        val access = UiAutomationAccess.detect() ?: return failure("unsupported")
        val automation = try {
            access.create(looper)
        } catch (t: Throwable) {
            return failure("unsupported")
        }
        try {
            try {
                access.connect(automation)
            } catch (e: Exception) {
                return failure("connect_failed")
            }
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
            try {
                automation.waitForIdle(IDLE_MS, IDLE_TIMEOUT_MS)
            } catch (e: TimeoutException) {
                // 界面一直在动也照读当前的样子
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return failure("unsupported")
            val all = automation.windowsOnAllDisplays
            val windows = all[displayId].orEmpty()
                .filterNotNull()
                .sortedWith(compareBy({ if (it.isFocused) 0 else 1 }, { if (it.isActive) 0 else 1 }))
            val budget = Budget()
            val windowReads = windows.map { readWindow(it, budget) }
            val outWindows = buildJsonArray {
                windowReads.forEach { add(it.json) }
            }
            val overlayWindows = windowReads.count { it.overlay }
            val coveredNodes = windowReads.sumOf { it.covered }
            val overlayReasons = windowReads.mapNotNull { it.overlayReason }.flatMap { it.split('+') }.distinct()
            val ok = buildJsonObject {
                put("status", "ok")
                put("display_id", displayId)
                put("rotation", rotation)
                put("display_state", DisplayPowerPolicy.stateLabel(displayState))
                if (DisplayPowerPolicy.isAsleep(displayState)) {
                    // 睡着的屏控件树还能读，但内容可能过时，点按会失败
                    put("display_note", DisplayPowerPolicy.asleepReason(hasOwnDisplayGroup))
                }
                put("captured_at_uptime_ms", SystemClock.uptimeMillis())
                put("node_count", budget.nodes)
                put("opaque_containers", budget.opaqueContainers)
                if (budget.nodes == 0 || budget.opaqueContainers > 0) {
                    put("recommend", "screenshot")
                }
                put("truncated", budget.truncated)
                put("truncated_by", buildJsonArray { budget.truncatedBy.forEach { add(it) } })
                // r37.2 A11Y-4: 顶层也给出遮挡摘要，调用方不用自己汇总窗口；始终输出布尔值便于观测
                put("overlay", overlayWindows > 0)
                put("covered_nodes", coveredNodes)
                if (overlayWindows > 0) {
                    put("overlay_windows", overlayWindows)
                    put("overlay_reason", overlayReasons.joinToString("+"))
                }
                put("windows", outWindows)
            }
            return ok.toString()
        } finally {
            access.disconnect(automation)
        }
    }

    private data class WindowRead(
        val json: JsonObject,
        val overlay: Boolean,
        val overlayReason: String?,
        val covered: Int,
    )

    private fun readWindow(window: AccessibilityWindowInfo, budget: Budget): WindowRead {
        val root = runCatching { window.root }.getOrNull()
        val pkg = root?.packageName?.toString().orEmpty()
        val title = clip(window.title?.toString())
        val nodes = mutableListOf<JsonObject>()
        val paint = mutableListOf<PhonePaintNode>()
        val spans = mutableListOf<ScreenNodeSpan>()
        val treeNodes = mutableListOf<PhoneTreeNode>()
        val seq = intArrayOf(0)
        var sawTouchOutside = false
        if (root != null) {
            try {
                val rootRect = Rect().also(root::getBoundsInScreen)
                val referenceArea = (rootRect.width().toLong() * rootRect.height().toLong()).coerceAtLeast(1L)
                collect(
                    root, nodes, budget, depth = 0, inSecret = false, referenceAreaPx = referenceArea,
                    seq = seq, paint = paint, spans = spans, treeNodes = treeNodes,
                    parentEnter = -1, childIndex = 0, onTouchOutside = { sawTouchOutside = true },
                )
            } finally {
                recycle(root)
            }
        }
        // r37.2 A11Y-4: 同窗口视图级遮挡——B 站 9.2 结果是同一个 window id 内，
        // 联想层 ViewGroup 画在结果页上面且 bounds 覆盖底层按钮中心。
        val paintOrder = PhonePaintOrder(treeNodes)
        val covered = ScreenOcclusionPolicy.coveredIndices(spans, paint, paintOrder)
        val reason = buildList {
            if (sawTouchOutside) add("touch_outside")
            if (covered.isNotEmpty()) add("view_overlap")
        }.joinToString("+").takeIf { it.isNotEmpty() }
        val overlay = reason != null
        val annotated = nodes.map { obj ->
            val i = obj["i"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            val isCovered = i != null && i in covered
            val z = if (overlay && i != null) spans.firstOrNull { it.index == i }?.let { paintOrder.rankOf(it.enter) } else null
            annotateNode(obj, isCovered, z)
        }
        val json = buildJsonObject {
            put("id", window.id)
            put("type", window.type)
            put("active", window.isActive)
            put("focused", window.isFocused)
            put("package", pkg)
            put("title", title)
            // r37.2 A11Y-4: 窗口级遮挡标注，单窗口浮层也能看出来
            put("overlay", overlay)
            if (overlay) {
                put("overlay_reason", reason)
                put("covered_count", covered.size)
            }
            put("nodes", buildJsonArray { addAll(annotated) })
        }
        return WindowRead(json, overlay, reason, covered.size)
    }

    /**
     * r37.2 A11Y-4: 给节点补遮挡标注。被盖住的节点保留结构与文字便于理解页面，
     * 但去掉 click（置 false）并加 covered=true；有遮挡的窗口给所有元素加 z=绘制序号，越大越靠上层。
     */
    private fun annotateNode(obj: JsonObject, covered: Boolean, z: Int?): JsonObject {
        if (!covered && z == null) return obj
        return buildJsonObject {
            var wroteCovered = false
            obj.forEach { (k, v) ->
                if (covered && k == "click") {
                    put("click", JsonPrimitive(false))
                    put("covered", JsonPrimitive(true))
                    wroteCovered = true
                } else {
                    put(k, v)
                }
            }
            if (covered && !wroteCovered) {
                put("click", JsonPrimitive(false))
                put("covered", JsonPrimitive(true))
            }
            if (z != null) put("z", JsonPrimitive(z))
        }
    }

    /** r37.2 A11Y-6: 系统 CollectionInfo 缺失时，对可滚动容器按可见直接子节点 bounds 推断 */
    private fun inferCollection(info: AccessibilityNodeInfo): Pair<Int, Int>? {
        val bounds = ArrayList<PhoneBounds>()
        val count = minOf(info.childCount, 40)
        for (idx in 0 until count) {
            val child = runCatching { info.getChild(idx) }.getOrNull() ?: continue
            try {
                if (!child.isVisibleToUser) continue
                val r = Rect().also(child::getBoundsInScreen)
                if (r.width() > 0 && r.height() > 0) {
                    bounds += PhoneBounds(r.left, r.top, r.right, r.bottom)
                }
            } finally {
                recycle(child)
            }
        }
        return ScreenOcclusionPolicy.inferCollection(bounds)
    }

    private fun collectionOf(info: AccessibilityNodeInfo): PhoneCollectionInfo? {
        info.collectionInfo?.let { c ->
            if (c.rowCount > 0 || c.columnCount > 0) {
                return PhoneCollectionInfo(c.rowCount, c.columnCount, c.isHierarchical)
            }
        }
        if (!info.isScrollable) return null
        return inferCollection(info)?.let { PhoneCollectionInfo(it.first, it.second, false) }
    }

    /**
     * r35 VF-2: 返回本子树是否输出了可操作的语义节点。
     * 一个可见但自身无语义的大盒子，如果其子树也没有任何语义节点（WebView/Flutter/自绘等），
     * 就追加一条不带 i 的 opaque_container 诊断节点，并建议调用方改走截图通道。
     */
    private fun collect(
        info: AccessibilityNodeInfo,
        out: MutableList<JsonObject>,
        budget: Budget,
        depth: Int,
        inSecret: Boolean,
        referenceAreaPx: Long,
        seq: IntArray,
        paint: MutableList<PhonePaintNode>,
        spans: MutableList<ScreenNodeSpan>,
        treeNodes: MutableList<PhoneTreeNode>,
        parentEnter: Int,
        childIndex: Int,
        onTouchOutside: () -> Unit,
    ): Boolean {
        if (budget.nodes >= MAX_NODES) {
            budget.cut("nodes")
            return false
        }
        if (depth >= MAX_DEPTH) {
            budget.cut("depth")
            return false
        }
        val enter = seq[0]++
        val password = inSecret || info.isPassword
        // r33.1 VF-6: 原文长度与截断标志显式输出，避免把 inspect 的裁剪文本当成完整内容
        val rawText = if (password) "" else info.text?.toString().orEmpty()
        val flatText = rawText.replace('\n', ' ').trim()
        val textTruncated = flatText.length > MAX_TEXT
        val text = if (textTruncated) flatText.substring(0, MAX_TEXT) else flatText
        val desc = if (password) "" else clip(info.contentDescription?.toString())
        val resId = if (password) "" else info.viewIdResourceName.orEmpty()
        val cls = info.className?.toString().orEmpty()
        treeNodes += PhoneTreeNode(enter, parentEnter, childIndex, info.drawingOrder, cls)
        val rect = Rect().also(info::getBoundsInScreen)
        val visible = info.isVisibleToUser && rect.right > rect.left && rect.bottom > rect.top
        val clickable = info.isClickable
        val longClickable = info.isLongClickable
        val editable = info.isEditable
        val scrollable = info.isScrollable
        val checkable = info.isCheckable
        val checked = if (checkable) info.isChecked else null
        val focused = info.isFocused
        val enabled = info.isEnabled
        val touch = visible && ScreenOcclusionPolicy.isTouchOutside(cls, resId)
        if (touch) onTouchOutside()
        val meaningful = password || text.isNotEmpty() || desc.isNotEmpty() ||
            clickable || longClickable || editable || scrollable || checkable
        var selfSemantic = false
        var emittedIndex = -1
        if (visible && meaningful && budget.charge(80L + text.length + desc.length + resId.length)) {
            val i = budget.nodes++
            selfSemantic = true
            emittedIndex = i
            val collection = collectionOf(info)
            val itemInfo = info.collectionItemInfo
            out.add(buildJsonObject {
                if (rawText.isNotEmpty()) put("text_len", rawText.length)
                if (textTruncated) {
                    put("text_truncated", true)
                    budget.cut("text")
                }
                put("i", i)
                put("class", shortClass(cls))
                put("text", text)
                put("desc", desc)
                put("id", resId)
                put("bounds", buildJsonArray {
                    add(JsonPrimitive(rect.left)); add(JsonPrimitive(rect.top))
                    add(JsonPrimitive(rect.right)); add(JsonPrimitive(rect.bottom))
                })
                put("click", clickable)
                if (longClickable) put("long_click", true)
                if (editable) put("editable", true)
                if (scrollable) put("scroll", true)
                // r37.2 A11Y-6: 虚拟屏树输出 items/cols 与 row/col，供网格定位
                collection?.let { c ->
                    if (c.itemCount > 0 || c.columnCount > 0) {
                        put("items", c.itemCount)
                        if (c.columnCount > 0) put("cols", c.columnCount)
                    }
                }
                itemInfo?.let { item ->
                    put("row", item.rowIndex)
                    put("col", item.columnIndex)
                    if (item.rowSpan > 1) put("row_span", item.rowSpan)
                    if (item.columnSpan > 1) put("col_span", item.columnSpan)
                    if (item.isHeading) put("heading", true)
                }
                if (checked != null) put("checked", checked)
                if (focused) put("focused", true)
                if (!enabled) put("enabled", false)
                if (password) put("password", true)
            })
        }
        var childSemantic = false
        val count = info.childCount
        for (idx in 0 until count) {
            if (budget.nodes >= MAX_NODES || budget.output > 28_000L) {
                budget.cut(if (budget.nodes >= MAX_NODES) "nodes" else "output")
                break
            }
            val child = runCatching { info.getChild(idx) }.getOrNull() ?: continue
            try {
                if (collect(
                        child, out, budget, depth + 1, password, referenceAreaPx,
                        seq, paint, spans, treeNodes, enter, idx, onTouchOutside,
                    )
                ) {
                    childSemantic = true
                }
            } finally {
                recycle(child)
            }
        }
        if (emittedIndex >= 0) {
            spans += ScreenNodeSpan(
                index = emittedIndex,
                enter = enter,
                bounds = PhoneBounds(rect.left, rect.top, rect.right, rect.bottom),
            )
        }
        // r41 #11: 只有可交互控件/遮罩算遮挡表面；普通 childCount>0 的布局容器不算，避免整屏容器误伤下方节点
        if (visible && (clickable || longClickable || scrollable || checkable || editable || touch)) {
            paint += PhonePaintNode(
                windowIndex = 0,
                enter = enter,
                bounds = PhoneBounds(rect.left, rect.top, rect.right, rect.bottom),
                surface = true,
            )
        }
        if (!selfSemantic && !childSemantic && visible && !meaningful &&
            budget.nodes < MAX_NODES && budget.output <= 28_000L &&
            budget.opaqueContainers < MAX_OPAQUE &&
            ScreenGeometry.isOpaqueCandidate(
                rect.width().toLong() * rect.height().toLong(), referenceAreaPx
            ) &&
            budget.charge(180L)
        ) {
            budget.opaqueContainers++
            out.add(buildJsonObject {
                put("class", shortClass(cls))
                if (resId.isNotEmpty()) put("id", resId)
                put("bounds", buildJsonArray {
                    add(JsonPrimitive(rect.left)); add(JsonPrimitive(rect.top))
                    add(JsonPrimitive(rect.right)); add(JsonPrimitive(rect.bottom))
                })
                put("opaque_container", true)
                put("likely", ScreenGeometry.classifyOpaque(cls))
                put("recommend", "screenshot")
            })
        }
        return selfSemantic || childSemantic
    }

    private fun clip(s: String?): String {
        if (s == null) return ""
        val t = s.replace('\n', ' ').trim()
        return if (t.length <= MAX_TEXT) t else t.substring(0, MAX_TEXT)
    }

    private fun shortClass(cls: String): String = cls.substringAfterLast('.')

    @Suppress("DEPRECATION")
    private fun recycle(node: AccessibilityNodeInfo?) {
        if (node == null) return
        runCatching { node.recycle() }
    }

    private fun failure(code: String): String =
        JsonObject(mapOf("status" to JsonPrimitive("error"), "code" to JsonPrimitive(code))).toString()

    private class Budget {
        var nodes = 0
        var opaqueContainers = 0
        var output = 0L
        val truncatedBy = LinkedHashSet<String>()
        val truncated: Boolean get() = truncatedBy.isNotEmpty()
        fun cut(reason: String) { truncatedBy += reason }
        fun charge(chars: Long): Boolean {
            if (output + chars > 30_000L) {
                cut("output")
                return false
            }
            output += chars
            return true
        }
    }
}

@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
private class UiAutomationAccess(
    private val connection: Class<*>,
    private val connectionInterface: Class<*>,
    private val connect: java.lang.reflect.Method,
    private val disconnect: java.lang.reflect.Method?,
) {
    fun create(looper: Looper): UiAutomation {
        @Suppress("DEPRECATION")
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        val instance = connection.getConstructor().newInstance()
        runCatching { UiAutomation::class.java.getConstructor(Looper::class.java, connectionInterface) }.getOrNull()
            ?.let { return it.newInstance(looper, instance) as UiAutomation }
        val byContext = UiAutomation::class.java.getConstructor(Context::class.java, connectionInterface)
        val context = object : ContextWrapper(ShellContext.create()) {
            override fun getMainLooper(): Looper = looper
        }
        return byContext.newInstance(context, instance) as UiAutomation
    }

    fun connect(automation: UiAutomation) {
        try {
            connect.invoke(automation, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw (e.cause as? Exception) ?: e
        }
    }

    fun disconnect(automation: UiAutomation) {
        runCatching { disconnect?.invoke(automation) }
    }

    companion object {
        fun detect(): UiAutomationAccess? = runCatching {
            val connection = Class.forName("android.app.UiAutomationConnection")
            val connectionInterface = Class.forName("android.app.IUiAutomationConnection")
            val connect = UiAutomation::class.java.getMethod("connect", Int::class.javaPrimitiveType)
            val disconnect = runCatching { UiAutomation::class.java.getMethod("disconnect") }.getOrNull()
            UiAutomationAccess(connection, connectionInterface, connect, disconnect)
        }.getOrNull()
    }
}