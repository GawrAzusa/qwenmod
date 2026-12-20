package me.rerere.rikkahub.skill

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import me.rerere.rikkahub.phoneuse.isPhoneUseCheckedInSystem
import java.util.UUID

/**
 * 技能录制器：用户点开始后，通过 Phone Use 的 AccessibilityService 监听主屏上的点击/长按/输入事件，
 * 把每一步记成“选择器 + 屏幕坐标兜底”的 SkillStep。流程参考 Mika Teach（无障碍事件示范），
 * 针对本项目做了精简：不接大模型整理，直接保存可回放步骤。
 */
object SkillRecorder {
    private const val TAG = "SkillRecorder"

    data class FinishResult(val ok: Boolean, val message: String?, val skill: Skill? = null)

    private class Active(
        val name: String,
        val description: String,
        val startedAt: Long,
    ) {
        val steps = mutableListOf<SkillStep>()
        var lastClickAt = 0L
        var lastClickKey = ""
    }

    private val lock = Any()
    private var active: Active? = null

    fun isRecording(): Boolean = synchronized(lock) { active != null }

    fun statusText(): String = synchronized(lock) {
        val a = active ?: return "没有正在录制的技能。"
        "正在录制「${a.name}」，已录到 ${a.steps.size} 步：\n" + describeSteps(a.steps)
    }

    fun start(context: Context, name: String, description: String): String {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return "name 不能为空。"
        if (!isPhoneUseCheckedInSystem(context)) {
            return "Phone Use 无障碍服务没开启；请先在系统无障碍设置里勾选「千问大小姐」再录制。"
        }
        synchronized(lock) {
            if (active != null) return "已有正在录制的技能「${active?.name}」，先完成或放弃它。"
            active = Active(cleanName, description.trim(), System.currentTimeMillis())
        }
        SkillRecordNotifier.show(context, cleanName, 0)
        Log.i(TAG, "recording started: $cleanName")
        return "已开始录制技能「$cleanName」。现在请用户切到目标 App 正常操作一遍；录完点通知栏的「完成保存」或「放弃」，" +
            "或者回到对话里说“录完了”，AI 再调用 stop_recording。录制期间 AI 不要再操作手机。"
    }

    /** AccessibilityService 主线程回调；只处理点击/长按/文本变化，且忽略本应用自己的事件。 */
    fun onAccessibilityEvent(event: AccessibilityEvent, context: Context) {
        val a = synchronized(lock) { active } ?: return
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_VIEW_CLICKED &&
            type != AccessibilityEvent.TYPE_VIEW_LONG_CLICKED &&
            type != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        ) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == context.packageName) return
        val source: AccessibilityNodeInfo = runCatching { event.source }.getOrNull() ?: return
        try {
            val rect = Rect().also(source::getBoundsInScreen)
            if (rect.right <= rect.left || rect.bottom <= rect.top) return
            val password = source.isPassword || event.isPassword
            val cls = source.className?.toString().orEmpty()
            val resId = if (password) "" else source.viewIdResourceName.orEmpty()
            val text = if (password) "" else
                (source.text?.toString() ?: event.text?.joinToString(" ") ?: "").replace('\n', ' ').trim().take(120)
            val desc = if (password) "" else
                (source.contentDescription ?: event.contentDescription)?.toString()?.replace('\n', ' ')?.trim()?.take(120).orEmpty()
            val bounds = listOf(rect.left, rect.top, rect.right, rect.bottom)
            val now = SystemClock.uptimeMillis()
            synchronized(lock) {
                if (active !== a) return
                when (type) {
                    AccessibilityEvent.TYPE_VIEW_CLICKED, AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> {
                        val action = if (type == AccessibilityEvent.TYPE_VIEW_CLICKED) "click" else "long_click"
                        val key = "$pkg|$resId|$bounds"
                        if (action == "click" && key == a.lastClickKey && now - a.lastClickAt < 350) return
                        a.lastClickKey = key
                        a.lastClickAt = now
                        a.steps += SkillStep(
                            action = action,
                            packageName = pkg,
                            resourceId = resId.takeIf { it.isNotBlank() },
                            text = text.takeIf { it.isNotBlank() },
                            desc = desc.takeIf { it.isNotBlank() },
                            className = cls.takeIf { it.isNotBlank() },
                            bounds = bounds,
                        )
                    }
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                        val value = text
                        if (value.isEmpty()) return
                        val last = a.steps.lastOrNull()
                        val sameTarget = last?.action == "text" &&
                            last.packageName == pkg &&
                            (resId.isNotBlank() && last.resourceId == resId ||
                                resId.isBlank() && last.className == cls && near(last.bounds, bounds))
                        if (sameTarget && last != null) {
                            a.steps[a.steps.lastIndex] = last.copy(inputText = value)
                        } else {
                            // 点击输入框本身会多记一步 click，这里合并成一步 text（回放时会先点输入框）
                            if (last?.action == "click" && last.packageName == pkg &&
                                (resId.isNotBlank() && last.resourceId == resId && last.className == cls ||
                                    resId.isBlank() && last.className == cls && near(last.bounds, bounds))
                            ) {
                                a.steps.removeAt(a.steps.lastIndex)
                            }
                            a.steps += SkillStep(
                                action = "text",
                                packageName = pkg,
                                resourceId = resId.takeIf { it.isNotBlank() },
                                desc = desc.takeIf { it.isNotBlank() },
                                className = cls.takeIf { it.isNotBlank() },
                                bounds = bounds,
                                inputText = value,
                            )
                        }
                    }
                }
            }
            SkillRecordNotifier.show(context, a.name, synchronized(lock) { a.steps.size })
        } catch (t: Throwable) {
            Log.w(TAG, "record accessibility event failed", t)
        } finally {
            @Suppress("DEPRECATION")
            runCatching { source.recycle() }
        }
    }

    private fun near(a: List<Int>, b: List<Int>): Boolean {
        if (a.size != 4 || b.size != 4) return false
        val dx = ((a[0] + a[2]) / 2 - (b[0] + b[2]) / 2).let { kotlin.math.abs(it) }
        val dy = ((a[1] + a[3]) / 2 - (b[1] + b[3]) / 2).let { kotlin.math.abs(it) }
        return dx <= 24 && dy <= 24
    }

    fun finish(context: Context): FinishResult {
        val a = synchronized(lock) { active.also { active = null } } ?: return FinishResult(false, "没有正在录制的技能。")
        SkillRecordNotifier.cancel(context)
        if (a.steps.isEmpty()) {
            Log.w(TAG, "recording finished with 0 steps")
            return FinishResult(false, "这次没有录到任何点击/输入步骤，技能未保存。")
        }
        val pkg = a.steps.firstOrNull { it.packageName != null }?.packageName
        val skill = Skill(
            id = UUID.randomUUID().toString(),
            name = a.name,
            description = a.description,
            packageName = pkg,
            steps = a.steps.toList(),
            createdAt = a.startedAt,
        )
        return runCatching {
            SkillStore.add(context, skill)
            Log.i(TAG, "skill saved: ${skill.name} (${skill.steps.size} steps, pkg=$pkg)")
            FinishResult(true, "已保存技能「${skill.name}」（${skill.steps.size} 步）。之后对 AI 说要用这个技能即可回放。", skill)
        }.getOrElse {
            Log.w(TAG, "save skill failed", it)
            FinishResult(false, "保存技能失败：${it.message}")
        }
    }

    fun discard(context: Context) {
        val a = synchronized(lock) { active.also { active = null } } ?: return
        SkillRecordNotifier.cancel(context)
        Log.i(TAG, "recording discarded: ${a.name} (${a.steps.size} steps)")
    }

    fun describeSteps(steps: List<SkillStep>): String = steps.withIndex().joinToString("\n") { (i, s) ->
        val target = s.text?.takeIf { it.isNotBlank() }
            ?: s.desc?.takeIf { it.isNotBlank() }
            ?: s.resourceId?.substringAfterLast('/')
            ?: s.className?.substringAfterLast('.')
            ?: "element"
        val extra = if (s.action == "text") " ← 「${s.inputText.orEmpty()}」" else ""
        "${i + 1}. ${s.action} 「$target」${if (s.packageName != null) " @${s.packageName}" else ""}$extra"
    }
}