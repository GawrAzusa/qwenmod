package me.rerere.rikkahub.data.ai.tools.selector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSelectionEngineTest {
    private fun pixSpecs() = listOf(
        McpToolRouting.createSpec("pix", "search_illust", "Search illustrations"),
        McpToolRouting.createSpec("pix", "get_illust_ranking", "Get ranking"),
        McpToolRouting.createSpec("pix", "get_illust_detail", "Get detail"),
        McpToolRouting.createSpec("pix", "download_illust", "Download image"),
        McpToolRouting.createSpec("pix", "get_user_info", "Get user info"),
    )

    private fun baseInput(
        text: String,
        available: List<ToolRoutingSpec> = BuiltInToolRouting.specs + pixSpecs(),
        messageId: String = "m1",
        sticky: List<String> = emptyList(),
        skill: Set<String> = emptySet(),
        attachments: Set<AttachmentKind> = emptySet(),
        mcpServers: Set<String> = setOf("pix", "so"),
    ) = ToolSelectionInput(
        userMessageId = messageId,
        userText = text,
        attachments = attachments,
        availableSpecs = available,
        skillToolNames = skill,
        stickyToolNames = sticky,
        usedToolNames = sticky.toSet(),
        mcpServerNames = mcpServers,
    )

    @Test
    fun `core tools always injected first and do not consume K`() {
        val result = ToolSelectionEngine.select(baseInput("你好"), k = 1)
        assertEquals(ToolInjectionMode.ROUTER, result.mode)
        val core = result.selectedNames.take(BuiltInToolRouting.CORE_TOOL_NAMES.size)
        assertEquals(BuiltInToolRouting.CORE_TOOL_NAMES, core)
        assertTrue(result.selectedBySource[ToolSelectionSource.CORE].orEmpty().isNotEmpty())
    }

    @Test
    fun `draw an illustration hits pix search_illust`() {
        val result = ToolSelectionEngine.select(baseInput("帮我画一张插画"))
        assertTrue(result.selectedNames.contains("mcp__pix__search_illust"))
        assertTrue(result.matchedKeywords["mcp__pix__search_illust"].orEmpty().contains("插画"))
        assertFalse(result.selectedNames.contains("mcp__pix__get_illust_detail"))
    }

    @Test
    fun `pix get_illust_related is classified as detail and search_illust always matches discovery`() {
        val related = McpToolRouting.createSpec("pix", "get_illust_related", "Get related illustrations")
        assertEquals("详情", related.subDomain)
        assertEquals("mcp:pix/sub:详情", related.quotaGroup)
        assertTrue(related.tags.contains("sub:详情"))

        val search = McpToolRouting.createSpec("pix", "search_illust", "Search illustrations")
        assertEquals("发现", search.subDomain)
        assertEquals("mcp:pix/sub:发现", search.quotaGroup)
        val result = ToolSelectionEngine.select(baseInput("帮我画一张插画"))
        assertTrue(result.selectedNames.contains("mcp__pix__search_illust"))
        assertTrue(result.matchedKeywords.getValue("mcp__pix__search_illust").contains("插画"))
        assertFalse(result.selectedNames.contains("mcp__pix__get_illust_related"))
    }

    @Test
    fun `domain quota caps keyword candidates to three`() {
        val tools = (1..6).map { i ->
            ToolRoutingSpec(
                name = "tool_$i",
                domain = "same",
                keywords = listOf(ToolKeyword("测试")),
            )
        }
        val result = ToolSelectionEngine.select(
            baseInput(text = "测试", available = tools, mcpServers = emptySet()),
            k = 8,
        )
        assertEquals(3, result.selectedNames.size)
        assertEquals(3, result.truncatedByDomain.size)
    }

    @Test
    fun `K caps selected tools and sorts dynamic by name`() {
        val tools = (1..12).map { i ->
            ToolRoutingSpec(
                name = "tool_${i.toString().padStart(2, '0')}",
                domain = "d$i",
                keywords = listOf(ToolKeyword("测试")),
            )
        }
        val result = ToolSelectionEngine.select(
            baseInput(text = "测试", available = tools, mcpServers = emptySet()),
            k = 5,
        )
        assertEquals(listOf("tool_01", "tool_02", "tool_03", "tool_04", "tool_05"), result.selectedNames)
        assertEquals(7, result.truncatedByK.size)
    }

    @Test
    fun `priority forced skill sticky before keyword and sticky limited to recent eight`() {
        val names = (1..10).map { "sticky_$it" } + "skill_a" + "forced_a" + "kw_a"
        val tools = names.map { name ->
            ToolRoutingSpec(name = name, domain = "d_$name", keywords = listOf(ToolKeyword("测试")))
        }
        val sticky = (1..10).map { "sticky_$it" }
        val result = ToolSelectionEngine.select(
            ToolSelectionInput(
                userMessageId = "m1",
                userText = "测试",
                availableSpecs = tools,
                stickyToolNames = sticky,
                usedToolNames = sticky.toSet(),
                forcedToolNames = setOf("forced_a"),
                skillToolNames = setOf("skill_a"),
                mcpServerNames = emptySet(),
            ),
            k = 8,
        )
        assertEquals(8, result.selectedNames.size)
        assertTrue("forced_a" in result.selectedNames)
        assertTrue("skill_a" in result.selectedNames)
        // 10 个粘滞只保留最近 8 个，再被 K 截断：forced + skill 占 2，只剩 sticky_1..sticky_6，关键词候选拿不到槽位
        assertTrue((1..6).all { "sticky_$it" in result.selectedNames })
        assertFalse("sticky_7" in result.selectedNames)
        assertFalse("kw_a" in result.selectedNames)
        assertEquals(result.selectedNames.sorted(), result.selectedNames)
    }

    @Test
    fun `server name boundaries do not false match also sorry pixel`() {
        val result = ToolSelectionEngine.select(baseInput("also sorry pixel"))
        assertTrue(result.namedServers.isEmpty())
        assertEquals(ToolInjectionMode.ROUTER, result.mode)
        assertFalse(result.selectedNames.any { it.startsWith("mcp__pix__") })
    }

    @Test
    fun `at server mentions override to all tools of that server`() {
        val result = ToolSelectionEngine.select(baseInput("@pix 画一张插画"))
        assertEquals(ToolInjectionMode.OVER_K, result.mode)
        assertTrue(result.overK)
        assertEquals(setOf("pix"), result.namedServers)
        assertTrue(result.selectedNames.containsAll(pixSpecs().map { it.name }))
    }

    @Test
    fun `attachment maps to file domain without keywords`() {
        val result = ToolSelectionEngine.select(baseInput("看看", attachments = setOf(AttachmentKind.IMAGE)))
        assertTrue(result.selectedNames.contains("search_files"))
    }

    @Test
    fun `zero candidate MCP tool fills spare K and is recorded`() {
        val fallback = ToolRoutingSpec(
            name = "mcp__x__ping",
            domain = "mcp:x",
            quotaGroup = "mcp:x",
            isMcp = true,
            serverName = "x",
            zeroCandidateFallback = true,
        )
        val result = ToolSelectionEngine.select(
            baseInput(text = "随便", available = listOf(fallback), mcpServers = setOf("x")),
            k = 8,
        )
        assertEquals(listOf("mcp__x__ping"), result.selectedNames)
        assertTrue(result.noKeywordTools.contains("mcp__x__ping"))
    }

    @Test
    fun `tool command parser recognizes all and server forms`() {
        val all = ToolCommandParser.parse("/tools all 帮我查天气")
        assertEquals(ExplicitToolCommand.All, all?.command)
        assertEquals("帮我查天气", all?.remainder)

        val server = ToolCommandParser.parse("  /tools pix")
        assertEquals(ExplicitToolCommand.Server("pix"), server?.command)
        assertEquals("", server?.remainder)

        assertEquals(null, ToolCommandParser.parse("帮我 /tools all"))
    }

    @Test
    fun `workspace six are resident core regardless of message intent`() {
        val workspaceTools = BuiltInToolRouting.specs.filter { it.domain == "workspace" }.map { it.name }
        assertEquals(6, workspaceTools.size)
        // 任意无关消息下，工作区六件也必须随 core 无条件出现在前面，不占 K
        val result = ToolSelectionEngine.select(baseInput("你好"))
        assertEquals(workspaceTools.toSet(), result.selectedBySource[ToolSelectionSource.CORE].orEmpty().toSet().intersect(workspaceTools.toSet()))
        assertTrue(workspaceTools.all { it in result.selectedNames })
        assertTrue(result.selectedBySource[ToolSelectionSource.CORE].orEmpty().size >= BuiltInToolRouting.CORE_TOOL_NAMES.size)
    }

    @Test
    fun `get device info is resident core for app version lookup`() {
        assertTrue("get_device_info" in BuiltInToolRouting.CORE_TOOL_NAMES)
        val result = ToolSelectionEngine.select(baseInput("你好"))
        assertTrue("get_device_info" in result.selectedBySource[ToolSelectionSource.CORE].orEmpty())
        assertTrue("get_device_info" in result.selectedNames)
    }

    @Test
    fun `memory write intent expands memory family including write append and replace`() {
        val result = ToolSelectionEngine.select(baseInput("帮我记住这个偏好"))
        val memoryTools = BuiltInToolRouting.specs
            .filter { it.domain == "memory" && it.name !in BuiltInToolRouting.CORE_TOOL_NAMES }
            .map { it.name }
        assertEquals(6, memoryTools.size)
        assertTrue(memoryTools.all { it in result.selectedNames })
        assertEquals(setOf("memory"), result.expandedFamilies)
    }

    @Test
    fun `shizuku shell matches terminal command when workspace is not available`() {
        val withoutWorkspace = BuiltInToolRouting.specs.filter { it.domain != "workspace" }
        val result = ToolSelectionEngine.select(baseInput("用终端命令查一下", available = withoutWorkspace))
        assertTrue(result.selectedNames.contains("shizuku_shell"))
    }

    @Test
    fun `declared skill tools over K inject as over_k`() {
        val skill = (1..9).map { "tool_$it" }.toSet()
        val tools = skill.map { name -> ToolRoutingSpec(name = name, domain = "d_$name") }
        val result = ToolSelectionEngine.select(
            baseInput(text = "继续", available = tools, skill = skill, mcpServers = emptySet()),
            k = 8,
        )
        assertEquals(ToolInjectionMode.OVER_K, result.mode)
        assertTrue(result.overK)
        assertTrue(skill.all { it in result.selectedNames })
    }

    @Test
    fun `router stats summarizes modes families and misses`() {
        val lines = listOf(
            """{"type":"selection","mode":"ROUTER","expanded_families":["workspace"],"truncated_by_k":[]}""",
            """{"type":"selection","mode":"FULL_ESCAPE","full_escape_reason":"self_heal","no_keyword_tool":["mcp__x__ping"]}""",
            """{"type":"router_miss","counted":true}""",
            """{"type":"self_heal"}""",
        ).asSequence()
        val summary = ToolRouterStats.summarize(lines)
        assertEquals(2, summary.totalSelections)
        assertEquals(1, summary.selectionByMode["ROUTER"])
        assertEquals(1, summary.fullEscapeByReason["self_heal"])
        assertEquals(1, summary.expandedFamilies["workspace"])
        assertEquals(1, summary.noKeywordTools["mcp__x__ping"])
        assertEquals(1, summary.countMissTurns)
        assertEquals(1, summary.selfHealEvents)
    }

    @Test
    fun `router stats separate dropped calls by reason`() {
        val summary = ToolRouterStats.summarize(
            sequenceOf(
                """{"type":"tool_call_dropped","tool":"weather","reason":"not_injected"}""",
                """{"type":"tool_call_dropped","tool":"weather","reason":"tools_disabled"}""",
                """{"type":"tool_call_dropped","tool":"weather","reason":"tools_disabled"}""",
            )
        )
        assertEquals(3, summary.toolCallDroppedEvents)
        assertEquals(mapOf("not_injected" to 1, "tools_disabled" to 2), summary.toolCallDroppedByReason)
    }

    @Test
    fun `router stats count turns whose tool list changed`() {
        val summary = ToolRouterStats.summarize(
            sequenceOf(
                """{"type":"selection","mode":"router","tools_changed":null}""",
                """{"type":"selection","mode":"router","tools_changed":true}""",
                """{"type":"selection","mode":"router","tools_changed":false}""",
                """{"type":"selection","mode":"router"}""",
            )
        )
        assertEquals(2, summary.toolListComparedTurns)
        assertEquals(1, summary.toolListChangedTurns)
        assertTrue(summary.format().contains("工具列表较上一轮变化：1 / 2 轮"))
        assertTrue(summary.format().contains("没有计入工具列表变化造成的提示词缓存失效"))
    }

    @Test
    fun `all builtin keywords obey minimum length`() {
        BuiltInToolRouting.specs.forEach { spec ->
            spec.keywords.forEach { keyword -> assertTrue(keyword.text.length >= 2) }
        }
    }
}