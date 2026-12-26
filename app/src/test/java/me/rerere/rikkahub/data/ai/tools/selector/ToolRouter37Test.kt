package me.rerere.rikkahub.data.ai.tools.selector

import me.rerere.rikkahub.data.ai.prompts.EnvironmentPrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRouter37Test {

    @Test
    fun `skill mapping validates declared names and marks undeclared skills unmapped`() {
        val report = SkillToolMapping.resolve(
            enabledSkills = setOf("skill_mapped", "skill_unmapped"),
            declaredBySkill = mapOf(
                "skill_mapped" to listOf(" calendar_create ", "calendar_create", "calendar_delete", "missing_tool"),
                "skill_unmapped" to emptyList(),
            ),
            availableNames = setOf("calendar_create"),
            unavailableNames = setOf("calendar_delete"),
        )
        assertEquals(listOf("skill_mapped", "skill_unmapped"), report.entries.map { it.skillName })
        val mapped = report.entries.first { it.skillName == "skill_mapped" }
        assertEquals(SkillToolMapping.STATUS_MAPPED, mapped.status)
        assertEquals(listOf("calendar_create", "calendar_delete", "missing_tool"), mapped.declaredTools)
        assertEquals(listOf("calendar_create"), mapped.resolvedTools)
        assertEquals(listOf("calendar_delete"), mapped.unavailableTools)
        assertEquals(listOf("missing_tool"), mapped.unknownTools)
        val unmapped = report.entries.first { it.skillName == "skill_unmapped" }
        assertEquals(SkillToolMapping.STATUS_UNMAPPED, unmapped.status)
        assertEquals(listOf("skill_unmapped"), report.unmappedSkills)
        assertEquals(setOf("calendar_create"), report.resolvedToolNames)
        assertEquals(listOf("calendar_delete"), report.unavailableTools)
        assertEquals(listOf("missing_tool"), report.unknownTools)
        assertEquals(mapOf("skill_mapped" to "mapped", "skill_unmapped" to "unmapped"), report.statusBySkill)
    }

    @Test
    fun `provider invalid tool name referencing available uninjected tool self heals`() {
        val result = ToolRouterMissClassifier.classify(
            assistantText = "Provider error: unknown tool 'calendar_create'",
            toolCalls = emptyList(),
            selectedNames = setOf("phone_use"),
            availableNames = setOf("phone_use", "calendar_create"),
            unavailableNames = setOf("shizuku_shell"),
        )
        assertEquals(setOf(RouterMissKind.MISSING_INJECTED_TOOL), result.kinds)
        assertEquals(listOf("calendar_create"), result.missingTools)
        assertTrue(result.counted)
        assertTrue(result.selfHealRequested)
    }

    @Test
    fun `provider invalid params or schema is not counted and never self heals`() {
        val invalidSchema = ToolRouterMissClassifier.classify(
            assistantText = "Invalid schema for function 'calendar_create': parameters is not valid",
            toolCalls = emptyList(),
            selectedNames = setOf("calendar_create"),
            availableNames = setOf("phone_use", "calendar_create"),
        )
        assertEquals(setOf(RouterMissKind.INVALID_PARAMS), invalidSchema.kinds)
        assertFalse(invalidSchema.counted)
        assertFalse(invalidSchema.selfHealRequested)

        val invalidArgs = ToolRouterMissClassifier.classify(
            assistantText = "Provider returned invalid tool arguments: missing required field",
            toolCalls = emptyList(),
            selectedNames = setOf("calendar_create"),
            availableNames = setOf("phone_use", "calendar_create"),
        )
        assertEquals(setOf(RouterMissKind.INVALID_PARAMS), invalidArgs.kinds)
        assertFalse(invalidArgs.counted)
    }

    @Test
    fun `provider invalid name signal for already injected tool is invalid params`() {
        // 第四支：provider 报工具名无效，但该名字已在已注入集合中——名字本身有效，归参数/schema 边界，不计数、不自愈
        val result = ToolRouterMissClassifier.classify(
            assistantText = "Provider error: invalid tool name 'calendar_create'",
            toolCalls = emptyList(),
            selectedNames = setOf("phone_use", "calendar_create"),
            availableNames = setOf("phone_use", "calendar_create", "calendar_delete"),
            unavailableNames = setOf("shizuku_shell"),
        )
        assertEquals(setOf(RouterMissKind.INVALID_PARAMS), result.kinds)
        assertFalse(result.counted)
        assertFalse(result.selfHealRequested)
        assertTrue(result.missingTools.isEmpty())
    }

    @Test
    fun `provider invalid unknown name routes by availability pool`() {
        val unavailable = ToolRouterMissClassifier.classify(
            assistantText = "tool not found: shizuku_shell",
            toolCalls = emptyList(),
            selectedNames = setOf("phone_use"),
            availableNames = setOf("phone_use"),
            unavailableNames = setOf("shizuku_shell"),
        )
        assertEquals(setOf(RouterMissKind.UNAVAILABLE_TOOL), unavailable.kinds)
        assertFalse(unavailable.selfHealRequested)

        val unknown = ToolRouterMissClassifier.classify(
            assistantText = "unknown tool: made_up_tool",
            toolCalls = emptyList(),
            selectedNames = setOf("phone_use"),
            availableNames = setOf("phone_use"),
        )
        assertEquals(setOf(RouterMissKind.HALLUCINATED_TOOL), unknown.kinds)
        assertFalse(unknown.selfHealRequested)
    }

    @Test
    fun `stats counts not_injected and skill mapping diagnostics`() {
        val lines = sequenceOf(
            """{"type":"selection","mode":"router","skill_unmapped":["skill_a"],"skill_unavailable_tools":["calendar_delete"],"skill_unknown_tools":["typo_tool"]}""",
            """{"type":"router_miss","kinds":["MISSING_INJECTED_TOOL"],"not_injected":true,"missing_tools":["pix_search"],"not_injected_tools":["pix_search"],"counted":true}""",
            // 旧事件缺少 not_injected 字段时仍按 kinds 回填统计
            """{"type":"router_miss","kinds":["MISSING_INJECTED_TOOL"],"missing_tools":["old_tool"],"counted":true}""",
        )
        val summary = ToolRouterStats.summarize(lines)
        assertEquals(2, summary.notInjectedEvents)
        assertEquals(mapOf("pix_search" to 1, "old_tool" to 1), summary.notInjectedTools)
        assertEquals(1, summary.skillUnmappedSelections)
        assertEquals(1, summary.skillInvalidToolSelections)
        assertEquals(mapOf("skill_a" to 1), summary.skillUnmappedSkills)
        val text = summary.format()
        assertTrue(text.contains("not_injected 事件：2"))
        assertTrue(text.contains("skill_a=1"))
        assertTrue(text.contains("无声明 1 轮"))
    }

    @Test
    fun `tools json baseline matches each backend wrapper exactly`() {
        val metrics = listOf(ToolDefinitionMetrics(10, 4, 6, 2)) // name="ab", desc="cdef", schema={}
        val claudeExpected = """[{"name":"ab","description":"cdef","input_schema":{}}]"""
        val chatExpected = """[{"type":"function","function":{"name":"ab","description":"cdef","parameters":{}}}]"""
        val responsesExpected = """[{"type":"function","name":"ab","description":"cdef","parameters":{},"strict":false}]"""
        val geminiExpected = """[{"functionDeclarations":[{"name":"ab","description":"cdef","parameters":{}}]}]"""
        assertEquals(claudeExpected.length, ToolsJsonBaseline.estimateChars(ToolWireFormat.CLAUDE, metrics))
        assertEquals(chatExpected.length, ToolsJsonBaseline.estimateChars(ToolWireFormat.OPENAI_CHAT, metrics))
        assertEquals(responsesExpected.length, ToolsJsonBaseline.estimateChars(ToolWireFormat.OPENAI_RESPONSES, metrics))
        assertEquals(geminiExpected.length, ToolsJsonBaseline.estimateChars(ToolWireFormat.GEMINI, metrics))
        val all = ToolsJsonBaseline.estimateAll(metrics)
        assertEquals(ToolWireFormat.entries.map { it.wireName }.toSet(), all.keys)
        // 两个工具时增加一个逗号和第二条字段长度
        val two = ToolsJsonBaseline.estimateChars(ToolWireFormat.CLAUDE, metrics + metrics)
        // 第二个工具追加：分隔逗号 1 + 字段相对空占位多出的 (4-2)+(6-2)+(2-2)=6
        assertEquals(claudeExpected.length + 7, two)
    }

    @Test
    fun `environment prompt carries date and device timezone`() {
        val prompt = EnvironmentPrompt.build("2026年12月24日", "Asia/Shanghai", "+08:00")
        assertTrue(prompt.contains("Today is 2026年12月24日"))
        assertTrue(prompt.contains("Asia/Shanghai"))
        assertTrue(prompt.contains("+08:00"))
    }
}