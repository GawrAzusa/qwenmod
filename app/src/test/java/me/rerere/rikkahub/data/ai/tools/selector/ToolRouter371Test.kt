package me.rerere.rikkahub.data.ai.tools.selector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRouter371Test {
    private val wikiSpecs = listOf(
        McpToolRouting.createSpec("wiki", "wiki_search", "Search wiki"),
        McpToolRouting.createSpec("wiki", "wiki_page", "Read wiki page"),
        McpToolRouting.createSpec("wiki", "bgm_search", "Search bangumi"),
        McpToolRouting.createSpec("wiki", "bgm_detail", "Get bangumi detail"),
    )
    private val pixSpecs = listOf(
        McpToolRouting.createSpec("pix", "search_illust", "Search illustrations"),
        McpToolRouting.createSpec("pix", "get_illust_ranking", "Get ranking"),
    )
    private val available = BuiltInToolRouting.specs + wikiSpecs + pixSpecs

    private fun input(text: String) = ToolSelectionInput(
        userMessageId = "m1",
        userText = text,
        availableSpecs = available,
        usedToolNames = emptySet(),
        mcpServerNames = setOf("pix", "wiki", "so"),
    )

    @Test
    fun `file organize package injects search_files and does not fall back to full escape`() {
        val result = ToolSelectionEngine.select(input("整理昨晚的文件备份一下"))
        assertEquals(ToolInjectionMode.ROUTER, result.mode)
        assertTrue(result.matchedIntentPackages.contains("file_organize"))
        assertTrue(result.selectedNames.contains("search_files"))
        assertTrue(result.selectedBySource[ToolSelectionSource.INTENT_PACKAGE].orEmpty().contains("search_files"))
        assertEquals(ToolInjectionMode.ROUTER, result.mode)
        assertFalse(result.fullEscapeReason == FullEscapeReason.TASK_FALLBACK)
    }

    @Test
    fun `schedule package injects all four calendar tools plus alarm`() {
        val result = ToolSelectionEngine.select(input("明天下午三点开会"))
        assertTrue(result.matchedIntentPackages.contains("schedule"))
        listOf("calendar_query", "calendar_create", "calendar_update", "calendar_delete").forEach {
            assertTrue("missing $it", result.selectedNames.contains(it))
        }
        // alarm_reminder 已是 core，不重复出现在意图包来源里，但仍在注入集合
        assertTrue(result.selectedNames.contains("alarm_reminder"))
        assertEquals(
            setOf("calendar_query", "calendar_create", "calendar_update", "calendar_delete"),
            result.selectedBySource[ToolSelectionSource.INTENT_PACKAGE].orEmpty().toSet(),
        )
    }

    @Test
    fun `research package injects scrape_web and whole wiki family`() {
        val result = ToolSelectionEngine.select(input("帮我查一下维基百科资料"))
        assertEquals(ToolInjectionMode.ROUTER, result.mode)
        assertTrue(result.matchedIntentPackages.contains("research"))
        assertTrue(result.selectedNames.contains("scrape_web"))
        assertTrue(result.selectedNames.contains("mcp__wiki__wiki_search"))
        assertTrue(result.selectedNames.contains("mcp__wiki__wiki_page"))
        assertTrue(result.selectedNames.contains("mcp__wiki__bgm_search"))
        assertTrue(result.selectedNames.contains("mcp__wiki__bgm_detail"))
        val intentSelected = result.selectedBySource[ToolSelectionSource.INTENT_PACKAGE].orEmpty().toSet()
        assertTrue(intentSelected.contains("scrape_web"))
        assertTrue(intentSelected.contains("mcp__wiki__wiki_page"))
    }

    @Test
    fun `negative messages do not trigger intent packages`() {
        listOf("你好", "播放音乐", "查一下天气").forEach { text ->
            val result = ToolSelectionEngine.select(input(text))
            assertTrue("unexpected intent package for $text: ${result.matchedIntentPackages}", result.matchedIntentPackages.isEmpty())
        }
    }

    @Test
    fun `english bilingual keywords hit built-in and mcp tools`() {
        val time = ToolSelectionEngine.select(input("what time is it"))
        assertTrue(time.matchedKeywords["get_time_info"].orEmpty().contains("what time is it"))
        assertTrue(time.selectedNames.contains("get_time_info"))

        val alarm = ToolSelectionEngine.select(input("remind me to call mom"))
        assertTrue(alarm.matchedKeywords["alarm_reminder"].orEmpty().contains("remind me to"))
        assertTrue(alarm.selectedNames.contains("alarm_reminder"))

        val cancel = ToolSelectionEngine.select(input("cancel meeting"))
        assertTrue(cancel.matchedKeywords["calendar_delete"].orEmpty().contains("cancel meeting"))
        assertTrue(cancel.selectedNames.contains("calendar_delete"))

        val pix = ToolSelectionEngine.select(input("search illustrations"))
        assertTrue(pix.matchedKeywords["mcp__pix__search_illust"].orEmpty().contains("search illustrations"))
        assertTrue(pix.selectedNames.contains("mcp__pix__search_illust"))
    }

    @Test
    fun `calendar stays outside core after events review`() {
        val calendar = setOf("calendar_query", "calendar_create", "calendar_update", "calendar_delete")
        assertTrue(BuiltInToolRouting.CORE_TOOL_NAMES.intersect(calendar).isEmpty())
    }

    @Test
    fun `stats counts intent package selections`() {
        val lines = sequenceOf(
            """{"type":"selection","mode":"router","intent_packages":["file_organize","schedule"]}""",
            """{"type":"selection","mode":"router","intent_packages":["file_organize"]}""",
            """{"type":"selection","mode":"router","intent_packages":[]}""",
        )
        val summary = ToolRouterStats.summarize(lines)
        assertEquals(2, summary.intentPackageSelections)
        assertEquals(mapOf("file_organize" to 2, "schedule" to 1), summary.intentPackages)
        assertTrue(summary.format().contains("意图工具包：2 轮"))
    }
}