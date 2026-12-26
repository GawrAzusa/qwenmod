package me.rerere.rikkahub.skill

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.vscreen.VirtualScreenTree
import org.junit.Assert.assertEquals
import org.junit.Test

class SkillReplayerTest {

    private val step = SkillStep(action = "click", text = "提交")
    private val skill = Skill(id = "1", name = "打卡", steps = listOf(step))

    private fun reason(treeNote: String?, resultNote: String?): String {
        val tree = VirtualScreenTree(
            raw = "", displayId = 7, rotation = 0, packageName = "com.example", nodeCount = 0,
            truncatedBy = emptyList(), nodes = emptyList(), windowTitles = emptyList(), displayNote = treeNote,
        )
        val output = SkillReplayer.diverged(skill, 0, step, tree, "点击注入失败", resultNote)
        return Json.parseToJsonElement(output).jsonObject.getValue("reason").jsonPrimitive.content
    }

    @Test
    fun `failure reason carries why the display is asleep`() {
        assertEquals("点击注入失败：display_state=OFF (asleep)", reason(treeNote = null, resultNote = "display_state=OFF (asleep)"))
        assertEquals("点击注入失败：the display was asleep", reason(treeNote = "the display was asleep", resultNote = null))
        assertEquals("点击注入失败：from action", reason(treeNote = "from tree", resultNote = "from action"))
    }

    @Test
    fun `failure on an awake display keeps the plain reason`() {
        assertEquals("点击注入失败", reason(treeNote = null, resultNote = null))
    }
}
