package me.rerere.rikkahub.phoneuse

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import androidx.core.graphics.scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.service.ScreenPeekNotifier
import me.rerere.rikkahub.service.VolumeChordWatcher
import org.koin.android.ext.android.inject
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "PhoneUseService"
private const val MAX_ELEMENTS = 150
private const val MAX_LABEL_CHARS = 80

// GestureDescription 一次手势最多允许 10 根手指
private const val MAX_GESTURE_FINGERS = 10
// 节点自己不接受动作时最多往上找几层父节点
private const val NODE_ACTION_ANCESTOR_DEPTH = 4
private const val UI_IDLE_POLL_MS = 80L

// 没有自己文字的可点击容器，用里面的前几段文字当名字
private const val MAX_LABEL_PARTS = 3
private const val SCREENSHOT_RETRY_DELAY_MS = 1000L
private const val JPEG_QUALITY = 80

/**
 * Phone Use 的执行端：用户在系统无障碍设置里开启后，把自己登记到 [PhoneUseManager]。
 * 收到窗口和内容变化事件只记下最后变动时间，用来判断界面是否还在变化；读取窗口、派发手势仍只在工具调用时进行。
 */
class PhoneUseAccessibilityService : AccessibilityService(), PhoneController {
    private val manager: PhoneUseManager by inject()
    private val indicator by lazy { GestureIndicator(this) }

    // 和最近一次 captureScreen 返回的元素一一对应，节点动作和 setText 靠它找到节点
    @Volatile
    private var nodes: List<AccessibilityNodeInfo> = emptyList()

    // 最近一次来自别家应用的界面变化时间（uptimeMillis），用来等界面稳定
    @Volatile
    private var lastUiEventAt: Long = 0L

    override fun onServiceConnected() {
        Log.i(TAG, "onServiceConnected")
        manager.attach(this)
        // MOD r14: 无障碍连上后挂出通知栏读屏快捷入口（用户没主动隐藏时）
        runCatching {
            if (isPhoneUseCheckedInSystem(applicationContext)) {
                ScreenPeekNotifier.showQuickEntry(applicationContext)
            }
        }.onFailure { Log.w(TAG, "show quick peek entry failed", it) }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        manager.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        manager.detach(this)
        indicator.dismiss()
        // r13: 释放持有的无障碍节点
        val old = nodes
        nodes = emptyList()
        old.forEach { recycleQuietly(it) }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun recycleQuietly(node: AccessibilityNodeInfo) {
        runCatching { node.recycle() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // 自己的窗口（悬浮窗、界面）引起的变化不算
        val pkg = event.packageName?.toString()
        if (pkg == null || pkg == packageName) return
        lastUiEventAt = SystemClock.uptimeMillis()
        if (me.rerere.rikkahub.skill.SkillRecorder.isRecording()) {
            me.rerere.rikkahub.skill.SkillRecorder.onAccessibilityEvent(event, applicationContext)
        }
    }

    override suspend fun awaitUiIdle(quietMs: Long, timeoutMs: Long): Boolean {
        return withContext(Dispatchers.Default) {
            val deadline = SystemClock.uptimeMillis() + timeoutMs
            var quiet = false
            while (true) {
                val now = SystemClock.uptimeMillis()
                val last = lastUiEventAt
                if (last == 0L || now - last >= quietMs) {
                    quiet = true
                    break
                }
                if (now >= deadline) break
                delay(minOf(UI_IDLE_POLL_MS, deadline - now).coerceAtLeast(1L))
            }
            quiet
        }
    }

    override fun onInterrupt() {}

    // MOD r18.6: 组合键小窗的无障碍兜底；只旁路喂给监听器，不消费音量键，系统音量调节照常
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                    VolumeChordWatcher.onKey(event.keyCode, down = true)
                }
                KeyEvent.ACTION_UP -> VolumeChordWatcher.onKey(event.keyCode, down = false)
            }
        }
        return super.onKeyEvent(event)
    }

    // ---- 读取屏幕 ----

    override fun visiblePackages(): Set<String> = targetRoots().packages()

    private fun List<AccessibilityNodeInfo>.packages(): Set<String> =
        mapNotNullTo(mutableSetOf()) { it.packageName?.toString() }

    override suspend fun captureScreen(): PhoneScreen = withContext(Dispatchers.Default) {
        val size = screenSize()
        val screenBounds = Rect(0, 0, size.x, size.y)
        val roots = targetRoots()
        val elements = mutableListOf<PhoneElement>()
        val collected = mutableListOf<AccessibilityNodeInfo>()
        // r13: 只保留要跨工具调用复用的节点（collected），遍历过程中拿到但没列出的临时节点用完即回收
        val kept = Collections.newSetFromMap(IdentityHashMap<AccessibilityNodeInfo, Boolean>())
        var truncated = false

        fun visit(node: AccessibilityNodeInfo, absorbed: Boolean) {
            if (elements.size >= MAX_ELEMENTS) {
                truncated = true
                return
            }
            var childrenAbsorbed = absorbed
            if (node.isVisibleToUser) {
                val bounds = Rect().also(node::getBoundsInScreen)
                val interactive = node.isClickable || node.isLongClickable || node.isEditable ||
                    node.isScrollable || node.isCheckable
                var label = node.ownLabel()
                if (label.isEmpty() && node.isClickable) {
                    label = node.descendantLabels().joinToString(" ")
                    // 文字已经算进这个容器了，子节点里的纯文字不再单独列一遍
                    childrenAbsorbed = label.isNotEmpty()
                }
                val listed = interactive || (label.isNotEmpty() && !absorbed)
                if (listed && bounds.intersect(screenBounds)) {
                    elements += PhoneElement(
                        index = elements.size,
                        className = node.className?.toString()?.substringAfterLast('.') ?: "View",
                        label = label.clean(),
                        // 形如 com.example:id/btn_send，只留名字
                        resourceId = node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotBlank() },
                        left = bounds.left,
                        top = bounds.top,
                        right = bounds.right,
                        bottom = bounds.bottom,
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        scrollable = node.isScrollable,
                        checked = if (node.isCheckable) node.isChecked else null,
                        focused = node.isEditable && node.isFocused,
                        enabled = node.isEnabled,
                        selected = node.isSelected,
                        focusable = node.isFocusable,
                        password = node.isPassword,
                        inputType = if (node.isEditable) inputTypeName(node.inputType) else null,
                        maxLength = if (node.isEditable) node.maxTextLength.takeIf { it > 0 } else null,
                        // r13: getStateDescription 是 API 30 新增的，低版本直接读会崩溃
                        stateDescription = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            @Suppress("NewApi") node.stateDescription?.toString()?.takeIf { it.isNotBlank() }
                        } else {
                            null
                        },
                        error = node.error?.toString()?.takeIf { it.isNotBlank() },
                        range = node.rangeInfo?.let { info ->
                            PhoneRangeInfo(rangeTypeName(info.type), info.min, info.max, info.current)
                        },
                        collection = node.collectionInfo?.let { info ->
                            PhoneCollectionInfo(info.rowCount, info.columnCount, info.isHierarchical)
                        },
                        collectionItem = node.collectionItemInfo?.let { info ->
                            PhoneCollectionItemInfo(
                                row = info.rowIndex,
                                rowSpan = info.rowSpan,
                                column = info.columnIndex,
                                columnSpan = info.columnSpan,
                                heading = info.isHeading,
                            )
                        },
                        actions = node.actionList.mapNotNull { actionName(it.id) },
                    )
                    collected += node
                    kept += node
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { child ->
                    visit(child, childrenAbsorbed)
                    if (child !in kept) recycleQuietly(child)
                }
            }
        }
        roots.forEach { root ->
            visit(root, absorbed = false)
            if (root !in kept) recycleQuietly(root)
        }
        val previousNodes = nodes
        nodes = collected
        previousNodes.forEach { recycleQuietly(it) }
        kept.clear()

        val topPackage = roots.firstOrNull()?.packageName?.toString()
        PhoneScreen(
            packageName = topPackage,
            appLabel = topPackage?.let(::appLabel),
            packages = roots.packages(),
            width = size.x,
            height = size.y,
            keyboardVisible = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD },
            elements = elements,
            truncated = truncated,
        )
    }

    /**
     * 要读取的窗口根节点，最上层的在前。只看应用窗口和拿着焦点的系统窗口（比如下拉的通知栏），
     * 状态栏、导航栏、输入法的按键不列出来；本应用自己的窗口（悬浮窗）也跳过。
     */
    private fun targetRoots(): List<AccessibilityNodeInfo> {
        val roots = windows
            .filter {
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                    (it.type == AccessibilityWindowInfo.TYPE_SYSTEM && it.isFocused)
            }
            .mapNotNull { it.root }
        // 个别系统拿不到窗口列表，退回当前活动窗口
        return roots.ifEmpty { listOfNotNull(rootInActiveWindow) }.filter { it.packageName != packageName }
    }

    private fun AccessibilityNodeInfo.ownLabel(): String =
        text?.toString()?.takeIf { it.isNotBlank() }
            ?: contentDescription?.toString()?.takeIf { it.isNotBlank() }
            ?: hintText?.toString()?.takeIf { it.isNotBlank() }
            ?: ""

    private fun rangeTypeName(type: Int): String = when (type) {
        AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT -> "int"
        AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT -> "float"
        AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT -> "percent"
        else -> "unknown"
    }

    private fun inputTypeName(inputType: Int): String? {
        val klass = inputType and InputType.TYPE_MASK_CLASS
        if (klass == InputType.TYPE_NULL) return null
        return when (klass) {
            InputType.TYPE_CLASS_TEXT -> when (inputType and InputType.TYPE_MASK_VARIATION) {
                InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD -> "password"
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> "email"
                InputType.TYPE_TEXT_VARIATION_URI -> "uri"
                else -> if (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0) "multiline" else "text"
            }
            InputType.TYPE_CLASS_NUMBER -> "number"
            InputType.TYPE_CLASS_PHONE -> "phone"
            InputType.TYPE_CLASS_DATETIME -> "datetime"
            else -> null
        }
    }

    private fun actionName(id: Int): String? {
        // ACTION_IME_ENTER 等是 API 30 才有的静态字段，低版本访问会 NoSuchFieldError，按系统版本分支
        val imeEnterId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            @Suppress("NewApi") AccessibilityAction.ACTION_IME_ENTER.id
        } else {
            Int.MIN_VALUE
        }
        return when (id) {
            AccessibilityAction.ACTION_CLICK.id -> "click"
        AccessibilityAction.ACTION_LONG_CLICK.id -> "long_click"
        AccessibilityAction.ACTION_SCROLL_FORWARD.id -> "scroll_forward"
        AccessibilityAction.ACTION_SCROLL_BACKWARD.id -> "scroll_backward"
        AccessibilityAction.ACTION_EXPAND.id -> "expand"
        AccessibilityAction.ACTION_COLLAPSE.id -> "collapse"
        AccessibilityAction.ACTION_SELECT.id -> "select"
        AccessibilityAction.ACTION_CLEAR_SELECTION.id -> "clear_selection"
        AccessibilityAction.ACTION_DISMISS.id -> "dismiss"
            AccessibilityAction.ACTION_SET_TEXT.id -> "set_text"
            imeEnterId -> "ime_enter"
            else -> null
        }
    }

    private fun AccessibilityNodeInfo.descendantLabels(): List<String> {
        val labels = mutableListOf<String>()
        fun collect(node: AccessibilityNodeInfo) {
            for (i in 0 until node.childCount) {
                if (labels.size >= MAX_LABEL_PARTS) return
                val child = node.getChild(i) ?: continue
                // 可点击的子节点自己会单独列出
                if (child.isClickable) {
                    recycleQuietly(child)
                    continue
                }
                child.ownLabel().takeIf { it.isNotEmpty() }?.let(labels::add)
                collect(child)
                recycleQuietly(child)
            }
        }
        collect(this)
        return labels
    }

    private fun String.clean() = replace('\n', ' ').trim().let {
        if (it.length > MAX_LABEL_CHARS) it.take(MAX_LABEL_CHARS) + "…" else it
    }

    private fun screenSize(): Point {
        val windowManager = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            return Point(bounds.width(), bounds.height())
        }
        @Suppress("DEPRECATION")
        return Point().also { windowManager.defaultDisplay.getRealSize(it) }
    }

    private fun appLabel(packageName: String): String? = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
    }.getOrNull()

    // ---- 截图 ----

    @SuppressLint("NewApi") // 下面 check() 已保证 Android 11+ 才会调用 takeScreenshot()
    override suspend fun screenshot(maxSide: Int): ByteArray {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { "Screenshots need Android 11 or later." }
        val bitmap = try {
            takeScreenshot()
        } catch (e: ScreenshotIntervalException) {
            // 系统限制了两次截图的最小间隔
            delay(SCREENSHOT_RETRY_DELAY_MS)
            takeScreenshot()
        }
        // 一张全屏位图十几 MB，连续截图时等 GC 回收来不及，用完立刻释放
        return try {
            withContext(Dispatchers.Default) {
                val ratio = maxSide.toFloat() / maxOf(bitmap.width, bitmap.height)
                val scaled = if (ratio < 1f) {
                    bitmap.scale((bitmap.width * ratio).toInt(), (bitmap.height * ratio).toInt())
                } else {
                    bitmap
                }
                try {
                    ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
                        .toByteArray()
                } finally {
                    if (scaled !== bitmap) scaled.recycle()
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private class ScreenshotIntervalException : IllegalStateException("Screenshot requested too frequently.")

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun takeScreenshot(): Bitmap = suspendCancellableCoroutine { continuation ->
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    // 硬件位图不能缩放和压缩，转成普通位图；硬件位图自己还引用着屏幕缓冲区，拷完就释放
                    val bitmap = screenshot.hardwareBuffer.use { buffer ->
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        try {
                            hardware?.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            hardware?.recycle()
                        }
                    }
                    if (bitmap != null) {
                        continuation.resume(bitmap)
                    } else {
                        continuation.resumeWithException(IllegalStateException("Screenshot failed."))
                    }
                }

                override fun onFailure(errorCode: Int) {
                    continuation.resumeWithException(
                        if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                            ScreenshotIntervalException()
                        } else {
                            IllegalStateException("Screenshot failed (code $errorCode).")
                        }
                    )
                }
            },
        )
    }

    // ---- 操作 ----

    override suspend fun gesture(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long): Boolean {
        // 坐标不能为负；点击也补一段到原地的线，保证路径不为空
        val path = Path().apply {
            moveTo(fromX.coerceAtLeast(0f), fromY.coerceAtLeast(0f))
            lineTo(toX.coerceAtLeast(0f), toY.coerceAtLeast(0f))
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        // 效果和手势同时开始；覆盖层不接收触摸，不会挡住手势
        withContext(Dispatchers.Main) { indicator.show(fromX, fromY, toX, toY, durationMs) }
        return dispatchAndWait(gesture)
    }

    override suspend fun strokeGesture(segments: List<PhoneGestureSegment>): Boolean {
        if (segments.isEmpty()) return false
        val fingerCount = segments.first().strokes.size
        if (fingerCount <= 0 || fingerCount > MAX_GESTURE_FINGERS) return false
        if (segments.any { it.strokes.size != fingerCount }) return false
        if (segments.any { segment -> segment.strokes.any { it.durationMs <= 0 } }) return false
        if (segments.first().strokes.any { it.points.isEmpty() }) return false

        // 用第一根手指的起点和终点给用户看个大概轨迹
        val firstStart = segments.first().strokes.first().points.first()
        val firstEnd = segments.asReversed().firstNotNullOfOrNull { it.strokes.first().points.lastOrNull() } ?: firstStart
        val totalDuration = segments.sumOf { it.strokes.first().durationMs }
        return withContext(Dispatchers.Main) {
            indicator.show(firstStart.x, firstStart.y, firstEnd.x, firstEnd.y, totalDuration)
            suspendCancellableCoroutine { continuation ->
                // 在 onCompleted 回调里立刻派发下一段，手指保持按下状态继续走
                fun dispatch(
                    index: Int,
                    previousStrokes: List<GestureDescription.StrokeDescription>,
                    endpoints: List<PhonePoint>?,
                ) {
                    if (!continuation.isActive) return
                    val segment = segments[index]
                    val willContinue = index < segments.lastIndex
                    val nextEndpoints = ArrayList<PhonePoint>(fingerCount)
                    val strokes = segment.strokes.mapIndexed { finger, stroke ->
                        val previousEnd = endpoints?.get(finger)
                        val built = strokePath(stroke.points, previousEnd)
                        nextEndpoints += built.end
                        if (previousStrokes.isEmpty()) {
                            GestureDescription.StrokeDescription(built.path, 0, stroke.durationMs, willContinue)
                        } else {
                            previousStrokes[finger].continueStroke(built.path, 0, stroke.durationMs, willContinue)
                        }
                    }
                    val gesture = GestureDescription.Builder().apply {
                        strokes.forEach { addStroke(it) }
                    }.build()
                    val accepted = dispatchGesture(
                        gesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                val next = index + 1
                                if (next >= segments.size) {
                                    if (continuation.isActive) continuation.resume(true)
                                } else {
                                    dispatch(next, strokes, nextEndpoints)
                                }
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (continuation.isActive) continuation.resume(false)
                            }
                        },
                        null,
                    )
                    if (!accepted && continuation.isActive) continuation.resume(false)
                }
                dispatch(0, emptyList(), null)
            }
        }
    }

    private data class BuiltStroke(val path: Path, val end: PhonePoint)

    /**
     * 把一段手指的轨迹点交给 Path；有 [start] 时从上一段手指停下的位置起步，[points] 为空表示原地不动。
     * 路径完全没移动时会往屏幕内侧挪 1 像素：连续手势（willContinue / continueStroke）的路径不移动时
     * 系统会立刻回调 onCompleted，长按就会失效。
     */
    private fun strokePath(points: List<PhonePoint>, start: PhonePoint?): BuiltStroke {
        val first = start ?: points.first()
        val startX = first.x.coerceAtLeast(0f)
        val startY = first.y.coerceAtLeast(0f)
        val path = Path()
        path.moveTo(startX, startY)
        var moved = false
        var endX = startX
        var endY = startY
        points.forEach { point ->
            val x = point.x.coerceAtLeast(0f)
            val y = point.y.coerceAtLeast(0f)
            path.lineTo(x, y)
            if (x != startX || y != startY) moved = true
            endX = x
            endY = y
        }
        if (!moved) {
            val nudgedX = if (startX > 0f) startX - 1f else startX + 1f
            path.lineTo(nudgedX, startY)
            endX = nudgedX
            endY = startY
        }
        return BuiltStroke(path, PhonePoint(endX, endY))
    }

    private suspend fun dispatchAndWait(gesture: GestureDescription): Boolean = suspendCancellableCoroutine { continuation ->
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) continuation.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) continuation.resume(false)
                }
            },
            null,
        )
        if (!dispatched && continuation.isActive) continuation.resume(false)
    }

    override suspend fun nodeAction(elementIndex: Int, action: PhoneNodeAction): Boolean = withContext(Dispatchers.Default) {
        val node = nodes.getOrNull(elementIndex) ?: return@withContext false
        val actionId = action.accessibilityActionId()
        if (node.performAction(actionId)) return@withContext true
        // 模型可能选中了容器里的文字节点：可交互控件的点击不走父节点，免得点到整行把输入框挡住
        val climb = when (action) {
            PhoneNodeAction.CLICK, PhoneNodeAction.LONG_CLICK -> !node.isEditable
            else -> true
        }
        if (!climb) return@withContext false
        var parent = node.parent
        var depth = 0
        while (parent != null && depth < NODE_ACTION_ANCESTOR_DEPTH) {
            if (parent.performAction(actionId)) return@withContext true
            parent = parent.parent
            depth++
        }
        false
    }

    private fun PhoneNodeAction.accessibilityActionId(): Int = when (this) {
        PhoneNodeAction.CLICK -> AccessibilityAction.ACTION_CLICK.id
        PhoneNodeAction.LONG_CLICK -> AccessibilityAction.ACTION_LONG_CLICK.id
        PhoneNodeAction.SCROLL_FORWARD -> AccessibilityAction.ACTION_SCROLL_FORWARD.id
        PhoneNodeAction.SCROLL_BACKWARD -> AccessibilityAction.ACTION_SCROLL_BACKWARD.id
        PhoneNodeAction.EXPAND -> AccessibilityAction.ACTION_EXPAND.id
        PhoneNodeAction.COLLAPSE -> AccessibilityAction.ACTION_COLLAPSE.id
        PhoneNodeAction.SELECT -> AccessibilityAction.ACTION_SELECT.id
        PhoneNodeAction.DISMISS -> AccessibilityAction.ACTION_DISMISS.id
    }

    override suspend fun setText(elementIndex: Int?, text: String): Boolean = withContext(Dispatchers.Default) {
        val target = if (elementIndex != null) nodes.getOrNull(elementIndex) else focusedInput()
        // 模型可能选中了输入框外面的容器
        val input = target?.let { if (it.isEditable) it else it.firstEditableDescendant() }
            ?: return@withContext false
        // 拿到输入焦点，之后按回车才会落在这个输入框上
        input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        input.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) },
        )
    }

    private fun focusedInput(): AccessibilityNodeInfo? =
        targetRoots().firstNotNullOfOrNull { it.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }

    private fun AccessibilityNodeInfo.firstEditableDescendant(): AccessibilityNodeInfo? {
        for (i in 0 until childCount) {
            val child = getChild(i) ?: continue
            if (child.isEditable) return child
            child.firstEditableDescendant()?.let { return it }
        }
        return null
    }

    private fun performGlobalActionIfSupported(action: Int, minApi: Int): Boolean =
        Build.VERSION.SDK_INT >= minApi && performGlobalAction(action)

    @SuppressLint("NewApi") // 各分支已用 performGlobalActionIfSupported / SDK 判断保护
    override suspend fun pressKey(key: PhoneKey): Boolean = when (key) {
        PhoneKey.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
        PhoneKey.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
        PhoneKey.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        PhoneKey.NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        PhoneKey.QUICK_SETTINGS -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        PhoneKey.POWER_DIALOG -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
        PhoneKey.LOCK_SCREEN -> performGlobalActionIfSupported(GLOBAL_ACTION_LOCK_SCREEN, Build.VERSION_CODES.P)
        PhoneKey.TAKE_SCREENSHOT -> performGlobalActionIfSupported(GLOBAL_ACTION_TAKE_SCREENSHOT, Build.VERSION_CODES.S)
        PhoneKey.TOGGLE_SPLIT_SCREEN -> performGlobalActionIfSupported(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN, Build.VERSION_CODES.S)
        PhoneKey.ACCESSIBILITY_SHORTCUT -> performGlobalActionIfSupported(GLOBAL_ACTION_ACCESSIBILITY_SHORTCUT, Build.VERSION_CODES.S)
        PhoneKey.ENTER -> withContext(Dispatchers.Default) {
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                "Enter needs Android 11 or later. Tap the search or send button on screen instead."
            }
            focusedInput()?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
        }
    }

    // ---- 应用 ----

    override fun listApps(): List<PhoneApp> {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(launcher, 0)
            .map { PhoneApp(it.activityInfo.packageName, it.loadLabel(packageManager).toString()) }
            .filter { it.packageName != packageName }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    // 开启了无障碍服务的应用可以从后台启动 Activity
    override fun openApp(packageName: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }
}
