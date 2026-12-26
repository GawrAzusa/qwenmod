package me.rerere.rikkahub.data.ai.tools.selector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolSelectionSessionStateTest {
    private val tools = listOf(
        ToolRoutingSpec(name = "tool_a", domain = "a", keywords = listOf(ToolKeyword("测试"))),
        McpToolRouting.createSpec("pix", "search_illust", "Search illustrations"),
    )

    private fun input(id: String, text: String = "你好") = ToolSelectionInput(
        userMessageId = id,
        userText = text,
        availableSpecs = tools,
        usedToolNames = emptySet(),
        mcpServerNames = setOf("pix"),
    )

    @Test
    fun `same user message reuses selection and next message recomputes`() {
        val state = ToolSelectionSessionState()
        val first = state.select("c", input("m1"))
        val second = state.select("c", input("m1"))
        assertEquals(first, second)
        val third = state.select("c", input("m2"))
        assertTrue(third !== first)
    }

    @Test
    fun `one turn manual all override applies once`() {
        val state = ToolSelectionSessionState()
        state.registerTurnOverride("c", "m1", ExplicitToolCommand.All)
        val first = state.select("c", input("m1"))
        assertEquals(ToolInjectionMode.FULL_ESCAPE, first.mode)
        assertEquals(FullEscapeReason.MANUAL_ALL, first.fullEscapeReason)
        val second = state.select("c", input("m2"))
        assertEquals(ToolInjectionMode.ROUTER, second.mode)
    }

    @Test
    fun `pending next turn override applies to the next user request`() {
        val state = ToolSelectionSessionState()
        state.registerNextTurnOverride("c", ExplicitToolCommand.Server("pix"))
        val first = state.select("c", input("m1"))
        assertEquals(ToolInjectionMode.OVER_K, first.mode)
        assertEquals(setOf("pix"), first.namedServers)
        val second = state.select("c", input("m2"))
        assertEquals(ToolInjectionMode.ROUTER, second.mode)
    }

    @Test
    fun `two consecutive misses escalate three turns then return to router from zero`() {
        val state = ToolSelectionSessionState()
        val r1 = state.select("c", input("m1"))
        assertEquals(ToolInjectionMode.ROUTER, r1.mode)
        state.recordTurnOutcome("c", "m1", r1.mode, missCounted = true)
        assertEquals(1, state.debugSnapshot("c")?.consecutiveMisses)

        val r2 = state.select("c", input("m2"))
        state.recordTurnOutcome("c", "m2", r2.mode, missCounted = true)
        assertEquals(ToolSelectionSessionState.ESCALATION_TURNS, state.debugSnapshot("c")?.escalationRemaining)
        assertEquals(0, state.debugSnapshot("c")?.consecutiveMisses)

        for (i in 1..3) {
            val full = state.select("c", input("m${2 + i}"))
            assertEquals(ToolInjectionMode.FULL_ESCAPE, full.mode)
            assertEquals(FullEscapeReason.ESCALATION, full.fullEscapeReason)
            state.recordTurnOutcome("c", "m${2 + i}", full.mode, missCounted = false)
        }
        assertEquals(0, state.debugSnapshot("c")?.escalationRemaining)
        val after = state.select("c", input("m6"))
        assertEquals(ToolInjectionMode.ROUTER, after.mode)
    }

    @Test
    fun `uncounted miss keeps counter and self heal miss still counts to escalation`() {
        val state = ToolSelectionSessionState()
        val r1 = state.select("c", input("m1"))
        state.recordTurnOutcome("c", "m1", r1.mode, missCounted = true)
        assertEquals(1, state.debugSnapshot("c")?.consecutiveMisses)

        // 参数错误/不可用/编造：有 miss 但不计入，不能把已有连续计数清零
        val r2 = state.select("c", input("m2"))
        state.markTurnMiss("c", "m2", setOf(RouterMissKind.INVALID_PARAMS))
        state.recordTurnOutcome(
            "c", "m2", r2.mode,
            missCounted = state.hasCountedMiss("c", "m2"),
            hadMiss = state.hasAnyMiss("c", "m2"),
        )
        assertEquals(1, state.debugSnapshot("c")?.consecutiveMisses)

        // 自愈成功不改变“已发生路由 miss”这一事实：仍计 +1，两轮后进入升档
        val r3 = state.select("c", input("m3"))
        state.markTurnMiss("c", "m3", setOf(RouterMissKind.MISSING_INJECTED_TOOL))
        state.recordTurnOutcome(
            "c", "m3", r3.mode,
            missCounted = true,
            hadMiss = true,
        )
        assertEquals(ToolSelectionSessionState.ESCALATION_TURNS, state.debugSnapshot("c")?.escalationRemaining)
        assertEquals(0, state.debugSnapshot("c")?.consecutiveMisses)

        // 完全无 miss 的普通 router 轮清零（另起会话隔离验证）
        val state2 = ToolSelectionSessionState()
        val a = state2.select("c", input("a1"))
        state2.recordTurnOutcome("c", "a1", a.mode, missCounted = true)
        state2.recordTurnOutcome("c", "a2", ToolInjectionMode.ROUTER, missCounted = false)
        assertEquals(0, state2.debugSnapshot("c")?.consecutiveMisses)
    }

    @Test
    fun `truncation spanning two domains triggers three turn escalation`() {
        val state = ToolSelectionSessionState()
        val r = state.select("c", input("m1"))
        state.recordTurnOutcome("c", "m1", r.mode, missCounted = false, truncatedDomainCount = 2)
        assertEquals(ToolSelectionSessionState.ESCALATION_TURNS, state.debugSnapshot("c")?.escalationRemaining)
    }

    @Test
    fun `full escape and duplicate outcome do not reset or double count`() {
        val state = ToolSelectionSessionState()
        val r1 = state.select("c", input("m1"))
        state.recordTurnOutcome("c", "m1", r1.mode, missCounted = true)
        // 同一用户消息重复 finish 不重复累计
        state.recordTurnOutcome("c", "m1", r1.mode, missCounted = true)
        assertEquals(1, state.debugSnapshot("c")?.consecutiveMisses)

        // 手动全量轮不累计也不清零
        state.registerTurnOverride("c", "m2", ExplicitToolCommand.All)
        val full = state.select("c", input("m2"))
        state.recordTurnOutcome("c", "m2", full.mode, missCounted = false)
        assertEquals(1, state.debugSnapshot("c")?.consecutiveMisses)
    }

    @Test
    fun `memory family stays sticky across follow up turns in same conversation`() {
        val state = ToolSelectionSessionState()
        val memoryInput = { id: String, text: String ->
            ToolSelectionInput(
                userMessageId = id,
                userText = text,
                availableSpecs = BuiltInToolRouting.specs,
                usedToolNames = emptySet(),
            )
        }
        val first = state.select("memory", memoryInput("m1", "帮我记住：我养了一只猫"))
        assertTrue(first.selectedNames.contains("memory_write"))
        assertEquals(setOf("memory"), state.debugSnapshot("memory")?.stickyFamilies)

        val followUp = state.select("memory", memoryInput("m2", "好的，谢谢"))
        assertTrue(followUp.selectedNames.contains("memory_write"))
        assertTrue(followUp.selectedNames.contains("memory_str_replace"))

        val otherConversation = state.select("other", memoryInput("m3", "好的，谢谢"))
        assertFalse(otherConversation.selectedNames.contains("memory_write"))
        assertEquals(emptySet<String>(), state.debugSnapshot("other")?.stickyFamilies)
    }

    @Test
    fun `miss classifier separates self healable unavailable hallucinated and invalid params`() {
        val missing = ToolRouterMissClassifier.classify(
            assistantText = "",
            toolCalls = listOf("mcp__pix__search_illust" to null),
            selectedNames = setOf("tool_a"),
            availableNames = setOf("tool_a", "mcp__pix__search_illust"),
        )
        assertTrue(missing.counted)
        assertTrue(missing.selfHealRequested)
        assertEquals(setOf(RouterMissKind.MISSING_INJECTED_TOOL), missing.kinds)

        val unavailable = ToolRouterMissClassifier.classify(
            assistantText = "",
            toolCalls = listOf("mcp__pix__search_illust" to null),
            selectedNames = setOf("tool_a"),
            availableNames = setOf("tool_a"),
            unavailableNames = setOf("mcp__pix__search_illust"),
        )
        assertFalse(unavailable.counted)
        assertFalse(unavailable.selfHealRequested)
        assertEquals(setOf(RouterMissKind.UNAVAILABLE_TOOL), unavailable.kinds)

        val hallucinated = ToolRouterMissClassifier.classify(
            assistantText = "",
            toolCalls = listOf("made_up_tool" to null),
            selectedNames = setOf("tool_a"),
            availableNames = setOf("tool_a"),
        )
        assertFalse(hallucinated.counted)
        assertFalse(hallucinated.selfHealRequested)
        assertEquals(setOf(RouterMissKind.HALLUCINATED_TOOL), hallucinated.kinds)

        val invalidParams = ToolRouterMissClassifier.classify(
            assistantText = "",
            toolCalls = listOf("tool_a" to "Invalid arguments: missing required field"),
            selectedNames = setOf("tool_a"),
            availableNames = setOf("tool_a"),
        )
        assertFalse(invalidParams.counted)
        assertFalse(invalidParams.selfHealRequested)
        assertEquals(setOf(RouterMissKind.INVALID_PARAMS), invalidParams.kinds)

        val noToolText = ToolRouterMissClassifier.classify(
            assistantText = "我现在无法访问工具，没法帮你操作。",
            toolCalls = emptyList(),
            selectedNames = setOf("tool_a"),
            availableNames = setOf("tool_a"),
        )
        assertTrue(noToolText.counted)
        assertTrue(noToolText.selfHealRequested)
        assertEquals(setOf(RouterMissKind.NO_TOOL_TEXT), noToolText.kinds)
    }

    @Test
    fun `pix subdomains split discovery detail download user`() {
        assertEquals("发现", McpToolRouting.pixSubDomain("search_illust"))
        assertEquals("发现", McpToolRouting.pixSubDomain("get_illust_ranking"))
        assertEquals("详情", McpToolRouting.pixSubDomain("get_illust_detail"))
        assertEquals("下载", McpToolRouting.pixSubDomain("download_illust"))
        assertEquals("用户", McpToolRouting.pixSubDomain("get_user_info"))
    }
}