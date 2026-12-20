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
import kotlinx.serialization.json.put
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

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
    private const val IDLE_MS = 150L
    private const val IDLE_TIMEOUT_MS = 700L
    private const val WATCHDOG_MS = 12_000L

    fun inspect(displayId: Int, rotation: Int): String {
        val result = AtomicReference<String?>(null)
        val worker = Thread({
            val thread = HandlerThread("qianwen-inspect").apply { start() }
            try {
                result.set(inspectInternal(thread.looper, displayId, rotation))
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

    private fun inspectInternal(looper: Looper, displayId: Int, rotation: Int): String {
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
            val outWindows = buildJsonArray {
                for (window in windows) {
                    add(readWindow(window, budget))
                }
            }
            val ok = buildJsonObject {
                put("status", "ok")
                put("display_id", displayId)
                put("rotation", rotation)
                put("captured_at_uptime_ms", SystemClock.uptimeMillis())
                put("node_count", budget.nodes)
                put("truncated", budget.truncated)
                put("truncated_by", buildJsonArray { budget.truncatedBy.forEach { add(it) } })
                put("windows", outWindows)
            }
            return ok.toString()
        } finally {
            access.disconnect(automation)
        }
    }

    private fun readWindow(window: AccessibilityWindowInfo, budget: Budget): JsonObject {
        val root = runCatching { window.root }.getOrNull()
        val pkg = root?.packageName?.toString().orEmpty()
        val title = clip(window.title?.toString())
        val nodes = mutableListOf<kotlinx.serialization.json.JsonElement>()
        if (root != null) {
            try {
                collect(root, nodes, budget, depth = 0, inSecret = false)
            } finally {
                recycle(root)
            }
        }
        return buildJsonObject {
            put("id", window.id)
            put("type", window.type)
            put("active", window.isActive)
            put("focused", window.isFocused)
            put("package", pkg)
            put("title", title)
            put("nodes", buildJsonArray { addAll(nodes) })
        }
    }

    private fun collect(
        info: AccessibilityNodeInfo,
        out: MutableList<kotlinx.serialization.json.JsonElement>,
        budget: Budget,
        depth: Int,
        inSecret: Boolean,
    ) {
        if (budget.nodes >= MAX_NODES) {
            budget.cut("nodes")
            return
        }
        if (depth >= MAX_DEPTH) {
            budget.cut("depth")
            return
        }
        val password = inSecret || info.isPassword
        val text = if (password) "" else clip(info.text?.toString())
        val desc = if (password) "" else clip(info.contentDescription?.toString())
        val resId = if (password) "" else info.viewIdResourceName.orEmpty()
        val cls = info.className?.toString().orEmpty()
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
        val meaningful = password || text.isNotEmpty() || desc.isNotEmpty() ||
            clickable || longClickable || editable || scrollable || checkable
        if (visible && meaningful && budget.charge(80L + text.length + desc.length + resId.length)) {
            val i = budget.nodes++
            out.add(buildJsonObject {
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
                if (checked != null) put("checked", checked)
                if (focused) put("focused", true)
                if (!enabled) put("enabled", false)
                if (password) put("password", true)
            })
        }
        val count = info.childCount
        for (idx in 0 until count) {
            if (budget.nodes >= MAX_NODES || budget.output > 28_000L) {
                budget.cut(if (budget.nodes >= MAX_NODES) "nodes" else "output")
                break
            }
            val child = runCatching { info.getChild(idx) }.getOrNull() ?: continue
            try {
                collect(child, out, budget, depth + 1, password)
            } finally {
                recycle(child)
            }
        }
    }

    private fun clip(s: String?): String {
        if (s == null) return ""
        val t = s.replace('\n', ' ').trim()
        return if (t.length <= MAX_TEXT) t else t.substring(0, MAX_TEXT)
    }

    private fun shortClass(cls: String): String = cls.substringAfterLast('.')

    @Suppress("DEPRECATION")
    private fun recycle(node: AccessibilityNodeInfo) {
        runCatching { node.recycle() }
    }

    private fun failure(code: String): String =
        JsonObject(mapOf("status" to JsonPrimitive("error"), "code" to JsonPrimitive(code))).toString()

    private class Budget {
        var nodes = 0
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