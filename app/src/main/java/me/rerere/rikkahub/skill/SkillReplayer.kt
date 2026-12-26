package me.rerere.rikkahub.skill

import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.vscreen.VirtualScreenManager
import me.rerere.rikkahub.vscreen.VirtualScreenNode
import me.rerere.rikkahub.vscreen.VirtualScreenTree
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 技能回放器：不需要模型逐步决策，用虚拟屏读树 + 节点匹配自动执行录好的步骤。
 * 某一步对不上（找不到唯一目标 / 点击后界面没变化 / 注入失败）立刻停下，把当前屏信息交给模型接管。
 */
object SkillReplayer {
    suspend fun replay(skill: Skill, manager: VirtualScreenManager, context: Context): String {
        if (skill.steps.isEmpty()) return errorJson("技能没有步骤")
        return try {
            runReplay(skill, manager, context.applicationContext)
        } catch (t: Throwable) {
            errorJson(t.message ?: t.javaClass.simpleName)
        }
    }

    private suspend fun runReplay(skill: Skill, manager: VirtualScreenManager, context: Context): String {
        if (manager.session == null) {
            manager.create(0, 0, 0)
        }
        // r15.2: 回放时自动弹出浮窗预览，方便用户看到每一步在点哪里（没有悬浮窗权限时静默跳过）
        runCatching { manager.showPreview() }
        val firstPkg = skill.packageName ?: skill.steps.firstNotNullOfOrNull { it.packageName }
        var tree = manager.inspectTree()
        if (firstPkg != null && tree.packageName != firstPkg) {
            val launch = runCatching { manager.launch(firstPkg) }.getOrElse {
                return errorJson("打开应用 $firstPkg 失败：${it.message}")
            }
            if (launch.startsWith("REFUSED")) {
                return buildJsonObject {
                    put("status", "blocked")
                    put("skill", skill.name)
                    put("reason", launch)
                    put("hint", "技能回放需要虚拟屏后台运行；$firstPkg 正在用户主屏前台，请让用户先切到桌面/别的应用，或改用 phone_use 在主屏手动完成。")
                }.toString()
            }
            delay(2200)
            tree = manager.inspectTree()
            if (tree.packageName != firstPkg) {
                return diverged(skill, 0, skill.steps.first(), tree, "打开应用后前台不是 $firstPkg（当前 ${tree.packageName ?: "未知"}）")
            }
        }

        for ((i, step) in skill.steps.withIndex()) {
            if (step.packageName != null && tree.packageName != null && step.packageName != tree.packageName) {
                return diverged(skill, i, step, tree, "前台应用是 ${tree.packageName}，不是 ${step.packageName}")
            }
            val node = findNode(tree, step)
                ?: return diverged(skill, i, step, tree, "当前屏找不到与录制时匹配的目标（或匹配到多个无法区分）")

            when (step.action) {
                "click", "long_click" -> {
                    val preSig = tree.signature()
                    val result = if (step.action == "long_click") {
                        manager.swipe(node.cx, node.cy, node.cx, node.cy, 700L)
                    } else {
                        manager.tap(node.cx, node.cy)
                    }
                    if (!result.ok) return diverged(skill, i, step, tree, "点击注入失败", result.note)
                    delay(450)
                    var after = runCatching { manager.inspectTree() }.getOrNull()
                    var tries = 0
                    while (after != null && after.signature() == preSig && tries < 4) {
                        delay(400)
                        after = runCatching { manager.inspectTree() }.getOrNull()
                        tries++
                    }
                    if (after != null) tree = after
                    val nextIsText = skill.steps.getOrNull(i + 1)?.action == "text"
                    if (after != null && after.signature() == preSig && !nextIsText) {
                        return diverged(skill, i, step, tree, "点击「${node.label()}」后界面没有变化")
                    }
                }
                "text" -> {
                    val input = step.inputText.orEmpty()
                    val focus = manager.tap(node.cx, node.cy)
                    if (!focus.ok) return diverged(skill, i, step, tree, "点输入框失败", focus.note)
                    delay(250)
                    if (node.editable && !node.password && node.text.isNotEmpty() && node.text != input) {
                        manager.key(123) // KEYCODE_MOVE_END
                        repeat(minOf(node.text.length, 80)) { manager.key(67) } // KEYCODE_DEL
                        delay(150)
                    }
                    val typed = manager.text(input)
                    if (!typed.ok) {
                        return diverged(skill, i, step, tree, "文字输入失败（输入框可能没聚焦）", typed.note)
                    }
                    delay(400)
                    tree = runCatching { manager.inspectTree() }.getOrNull() ?: tree
                }
                else -> return diverged(skill, i, step, tree, "不支持的步骤类型 ${step.action}")
            }
        }

        SkillStore.recordReplayResult(context, skill.id, completed = true)
        return buildJsonObject {
            put("status", "completed")
            put("skill", skill.name)
            put("done", skill.steps.size)
            put("total", skill.steps.size)
            put("steps", skill.steps.joinToString("\n") { describe(it) })
        }.toString()
    }

    private fun findNode(tree: VirtualScreenTree, step: SkillStep): VirtualScreenNode? {
        val wantEditable = step.action == "text"
        fun dist(n: VirtualScreenNode): Double {
            if (step.bounds.size != 4) return 0.0
            val cx = (step.bounds[0] + step.bounds[2]) / 2.0
            val cy = (step.bounds[1] + step.bounds[3]) / 2.0
            return hypot(n.cx - cx, n.cy - cy)
        }
        fun score(n: VirtualScreenNode): Int {
            var s = 0
            if (!step.resourceId.isNullOrBlank() && n.resourceId == step.resourceId) s += 12
            if (!step.text.isNullOrBlank()) {
                if (n.text == step.text) s += 8
                else if (n.text.contains(step.text)) s += 5
            }
            if (!step.desc.isNullOrBlank()) {
                if (n.desc == step.desc) s += 7
                else if (n.desc.contains(step.desc)) s += 4
            }
            if (!step.className.isNullOrBlank() && n.className == step.className) s += 2
            if (wantEditable && n.editable) s += 3
            if (!wantEditable && n.clickable) s += 2
            if (step.bounds.size == 4) {
                val d = dist(n)
                if (d <= 80) s += 3 else if (d <= 160) s += 1
            }
            return s
        }
        val scored = tree.nodes.map { it to score(it) }
            .filter { it.second >= 6 }
            .sortedWith(compareByDescending<Pair<VirtualScreenNode, Int>> { it.second }.thenBy { dist(it.first) })
        val best = scored.firstOrNull() ?: return null
        val second = scored.getOrNull(1)
        val bestDist = dist(best.first)
        if (second != null && second.second == best.second) {
            val secondDist = dist(second.first)
            // 两个同分候选靠得很近才用位置消歧，否则目标不唯一
            if (bestDist > 80 || abs(bestDist - secondDist) < 40) return null
        }
        val hasStrongSelector = (!step.resourceId.isNullOrBlank() && best.first.resourceId == step.resourceId) ||
            (!step.text.isNullOrBlank() && best.first.text.contains(step.text)) ||
            (!step.desc.isNullOrBlank() && best.first.desc.contains(step.desc))
        if (!hasStrongSelector && bestDist > 120) return null
        if (wantEditable && !best.first.editable && !hasStrongSelector) return null
        return best.first
    }

    /** [note] 是失败操作带回的电源状态说明；没有时看读树那一刻屏是不是睡着，免得把熄屏当成录制过期 */
    internal fun diverged(
        skill: Skill,
        index: Int,
        step: SkillStep,
        tree: VirtualScreenTree,
        why: String,
        note: String? = null,
    ): String {
        val displayCause = note ?: tree.displayNote
        val remaining = skill.steps.drop(index).take(12).mapIndexed { i, s -> "${index + i + 1}. ${describe(s)}" }
        val seen = tree.nodes.asSequence()
            .map { it.label() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(24)
            .joinToString(" | ")
        return buildJsonObject {
            put("status", "diverged")
            put("skill", skill.name)
            put("done", index)
            put("total", skill.steps.size)
            put("reason", if (displayCause == null) why else "$why：$displayCause")
            put("expected", describe(step))
            put("seen_package", tree.packageName ?: "")
            put("seen_texts", seen)
            put("remaining_steps", remaining.joinToString("\n"))
            put("hint", "回放已在中途停止，没有继续盲点。请用 virtual_screen inspect/screenshot 看当前屏，" +
                "参考 remaining_steps 自己接管完成；如果确认录制过期，可以让用户重新录制或用 skill_manager delete 删除。")
        }.toString()
    }

    private fun describe(step: SkillStep): String {
        val target = step.text?.takeIf { it.isNotBlank() }
            ?: step.desc?.takeIf { it.isNotBlank() }
            ?: step.resourceId?.substringAfterLast('/')
            ?: step.className?.substringAfterLast('.')
            ?: "element"
        return when (step.action) {
            "text" -> "输入「${step.inputText.orEmpty()}」到「$target」"
            "long_click" -> "长按「$target」"
            else -> "点击「$target」"
        }
    }

    private fun errorJson(msg: String): String = buildJsonObject {
        put("status", "error")
        put("error", msg)
    }.toString()
}