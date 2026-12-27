package me.rerere.rikkahub.data.ai.tools.selector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 同一轮重建上下文、以及相邻两轮之间，工具清单怎么延续 */
class ToolSelectionTurnTest {
    private val specs = registeredSpecs

    private fun input(
        id: String,
        text: String,
        forced: Set<String> = emptySet(),
        sticky: List<String> = emptyList(),
        available: List<ToolRoutingSpec> = specs,
        mcpServers: Set<String> = emptySet(),
        skill: Set<String> = emptySet(),
    ) = ToolSelectionInput(
        userMessageId = id,
        userText = text,
        availableSpecs = available,
        forcedToolNames = forced,
        stickyToolNames = sticky,
        usedToolNames = sticky.toSet(),
        mcpServerNames = mcpServers,
        skillToolNames = skill,
    )

    @Test
    fun `resuming after approval keeps the approved tool`() {
        val state = ToolSelectionSessionState()
        val first = state.select("c", input("m1", "你好呀"))
        assertFalse("shizuku_shell" in first.selectedNames)

        val resumed = state.select("c", input("m1", "你好呀", forced = setOf("shizuku_shell")))

        assertTrue("shizuku_shell" in resumed.selectedNames)
        assertTrue(resumed.selectedNames.containsAll(first.selectedNames))
    }

    @Test
    fun `resuming after restart keeps every approved tool even beyond the quota`() {
        // 自愈换成全量之后一轮里可能用过很多工具，会话状态丢失时只能靠历史里的调用还原
        val forced = specs.filterNot { it.core }.map { it.name }.take(12).toSet()

        val resumed = ToolSelectionSessionState().select("c", input("m1", "你好呀", forced = forced))

        assertEquals(emptySet<String>(), forced - resumed.selectedNames.toSet())
    }

    @Test
    fun `resuming after restart keeps the approved tool when a server is named`() {
        val pix = McpToolRouting.createSpec("pix", "search_illust", "Search illustrations")

        val resumed = ToolSelectionSessionState().select(
            "c",
            input("m1", "@pix 找图", setOf("weather", "phone_use"), available = specs + pix, mcpServers = setOf("pix")),
        )

        assertEquals(ToolInjectionMode.OVER_K, resumed.mode)
        assertTrue("weather" in resumed.selectedNames)
        assertSourcesMatchList(resumed)
    }

    @Test
    fun `resuming after restart keeps the approved tool when a skill declares too many tools`() {
        val skill = specs.filterNot { it.core || it.name == "weather" }.map { it.name }.take(9).toSet()

        val resumed = ToolSelectionSessionState().select(
            "c",
            input("m1", "你好呀", setOf("weather", skill.first()), skill = skill),
        )

        assertEquals(ToolInjectionMode.OVER_K, resumed.mode)
        assertTrue("weather" in resumed.selectedNames)
        assertSourcesMatchList(resumed)
    }

    @Test
    fun `forced tools outside the available pool are ignored`() {
        val state = ToolSelectionSessionState()
        state.select("c", input("m1", "你好呀"))

        val resumed = state.select("c", input("m1", "你好呀", forced = setOf("made_up_tool")))

        assertFalse("made_up_tool" in resumed.selectedNames)
    }

    @Test
    fun `tools added mid turn are restored in the same order`() {
        val state = ToolSelectionSessionState()
        val first = state.select("c", input("m1", "你好呀"))
        val afterRequest = first.selectedNames + listOf("weather", "chart_display")
        state.recordInjected("c", "m1", afterRequest, declaredNames = emptySet())

        val resumed = state.select("c", input("m1", "你好呀", forced = setOf("chart_display", "clipboard_tool")))
        val again = state.select("c", input("m1", "你好呀", forced = setOf("ask_user", "clipboard_tool")))

        assertEquals(afterRequest + "clipboard_tool", resumed.selectedNames)
        // 之后又调用了别的工具，已经发过的部分顺序不变
        assertEquals(afterRequest + "clipboard_tool" + "ask_user", again.selectedNames)
        assertEquals(first.mode, resumed.mode)
    }

    @Test
    fun `tools that became unavailable are dropped when a turn is restored`() {
        val state = ToolSelectionSessionState()
        val first = state.select("c", input("m1", "你好呀"))
        state.recordInjected("c", "m1", first.selectedNames + "weather", declaredNames = emptySet())

        val resumed = state.select("c", input("m1", "你好呀", available = specs.filter { it.name != "weather" }))

        assertEquals(first.selectedNames, resumed.selectedNames)
    }

    @Test
    fun `sources of a restored turn only count tools that are still injected`() {
        val state = ToolSelectionSessionState()
        state.select("c", input("m1", "明天天气怎么样，放首音乐"))

        val resumed = state.select(
            "c",
            input("m1", "明天天气怎么样，放首音乐", setOf("ask_user"), available = specs.filter { it.name != "weather" }),
        )

        assertSourcesMatchList(resumed)
    }

    @Test
    fun `the next turn is compared with the list that was last sent after a server disconnected`() {
        val withPix = specs + McpToolRouting.createSpec("pix", "search_illust", "Search illustrations")
        fun lostPixMidTurn() = ToolSelectionSessionState().also { state ->
            val first = state.select("c", input("m1", "明天天气怎么样，illust", available = withPix))
            assertTrue("mcp__pix__search_illust" in first.selectedNames)
        }

        val stillLost = lostPixMidTurn()
        val sent = stillLost.select("c", input("m1", "明天天气怎么样，illust"))
        val carried = stillLost.select("c", input("m2", "好的，谢谢"))
        assertTrue("weather" in sent.selectedNames)
        assertEquals(sent.selectedNames, carried.selectedNames)
        assertEquals(false, carried.toolListChanged)

        val reconnected = lostPixMidTurn()
        reconnected.select("c", input("m1", "明天天气怎么样，illust"))
        val back = reconnected.select(
            "c",
            input("m2", "好的，谢谢", sticky = listOf("mcp__pix__search_illust"), available = withPix),
        )
        assertTrue("mcp__pix__search_illust" in back.selectedNames)
        assertEquals(true, back.toolListChanged)
    }

    @Test
    fun `a call made before the server disconnected gets its tool back once it reconnects in the same turn`() {
        val pix = McpToolRouting.createSpec("pix", "search_illust", "Search illustrations")
        val state = ToolSelectionSessionState()
        state.select("c", input("m1", "illust", available = specs + pix))
        assertFalse(pix.name in state.select("c", input("m1", "illust", setOf(pix.name))).selectedNames)

        val resumed = state.select("c", input("m1", "illust", setOf(pix.name), available = specs + pix))

        assertTrue(pix.name in resumed.selectedNames)
    }

    @Test
    fun `every tool declared earlier in the turn is remembered when the turn is restored`() {
        val state = ToolSelectionSessionState()
        val first = state.select("c", input("m1", "放首音乐"))
        state.select("c", input("m1", "放首音乐", setOf("weather")))

        val disconnected =
            input("m1", "放首音乐", available = specs.filter { it.name != "weather" && it.name != "media_control" })
        // 首次选择的和恢复时带回的都声明过，后来断开了也要算，同一轮再恢复几次都一样
        repeat(2) {
            val resumed = state.select("c", disconnected)
            assertEquals(first.selectedNames.toSet() + "weather", resumed.declaredNames)
        }
    }

    @Test
    fun `restoring a turn does not consume an escalation round`() {
        val state = ToolSelectionSessionState()
        state.select("c", input("m1", "你好呀"))
        state.recordTurnOutcome("c", "m1", ToolInjectionMode.ROUTER, missCounted = false, truncatedDomainCount = 2)
        state.select("c", input("m2", "你好呀"))
        val remaining = state.debugSnapshot("c")?.escalationRemaining

        repeat(3) { state.select("c", input("m2", "你好呀", forced = setOf("weather"))) }

        assertEquals(ToolSelectionSessionState.ESCALATION_TURNS - 1, remaining)
        assertEquals(remaining, state.debugSnapshot("c")?.escalationRemaining)
    }

    @Test
    fun `a turn that needs nothing new keeps the previous tool list`() {
        val state = ToolSelectionSessionState()
        val first = state.select("c", input("m1", "明天天气怎么样，顺便放首音乐"))
        assertTrue("weather" in first.selectedNames && "media_control" in first.selectedNames)

        val second = state.select("c", input("m2", "天气会转凉吗"))
        val third = state.select("c", input("m3", "好的，谢谢"))

        assertEquals(first.selectedNames, second.selectedNames)
        assertEquals(first.selectedNames, third.selectedNames)
    }

    @Test
    fun `a turn that needs another tool changes the list`() {
        val state = ToolSelectionSessionState()
        val first = state.select("c", input("m1", "明天天气怎么样"))
        val second = state.select("c", input("m2", "放首音乐"))

        assertTrue("media_control" in second.selectedNames)
        assertEquals(null, first.toolListChanged)
        assertEquals(true, second.toolListChanged)
        assertEquals(false, state.select("c", input("m3", "好的")).toolListChanged)
        // 同一轮内重新选择没有“上一轮”可比
        assertEquals(null, state.select("c", input("m3", "好的")).toolListChanged)
    }

    @Test
    fun `tools requested mid turn are carried over while they fit the quota`() {
        val state = ToolSelectionSessionState()
        val first = state.select("c", input("m1", "你好呀"))
        val withWeather = first.selectedNames + "weather"
        state.recordInjected("c", "m1", withWeather, declaredNames = emptySet())

        assertEquals(withWeather, state.select("c", input("m2", "好的，谢谢")).selectedNames)
    }

    @Test
    fun `a full tool list is never carried into the next turn`() {
        val healed = ToolSelectionSessionState()
        healed.select("c", input("m1", "你好呀"))
        healed.recordInjected("c", "m1", specs.map { it.name }, declaredNames = emptySet())
        assertDynamicWithinQuota(healed.select("c", input("m2", "好的，谢谢")))

        val fallback = ToolSelectionSessionState()
        assertEquals(ToolInjectionMode.FULL_ESCAPE, fallback.select("c", input("m1", "整理一下")).mode)
        assertDynamicWithinQuota(fallback.select("c", input("m2", "好的，谢谢")))
    }

    @Test
    fun `the previous list is dropped once one of its tools is unavailable`() {
        val state = ToolSelectionSessionState()
        state.select("c", input("m1", "明天天气怎么样，顺便放首音乐"))

        val next = state.select("c", input("m2", "放首音乐", available = specs.filter { it.name != "weather" }))

        assertFalse("weather" in next.selectedNames)
        assertTrue("media_control" in next.selectedNames)
    }

    @Test
    fun `mcp fillers alone do not force a new list`() {
        val fillers = (1..6).map { index ->
            ToolRoutingSpec(
                name = "mcp__x${index}__ping",
                domain = "mcp:x$index",
                isMcp = true,
                serverName = "x$index",
                zeroCandidateFallback = true,
            )
        }
        val state = ToolSelectionSessionState()
        // 四个命中占掉名额，只剩四个空位给零候选工具；下一轮没有命中时空位变多，但它们不是这一轮需要的
        val first = state.select("c", input("m1", "明天天气怎么样，放首音乐，调低亮度，看看通知", available = specs + fillers))
        assertTrue(first.selectedBySource[ToolSelectionSource.MCP_FALLBACK].orEmpty().size < fillers.size)

        val next = state.select("c", input("m2", "好的", available = specs + fillers))

        assertEquals(first.selectedNames, next.selectedNames)
        // 按这一轮路由会多填两个，沿用之后它们并没有注入
        assertSourcesMatchList(next)
    }

    @Test
    fun `spare family tools alone do not force a new list`() {
        val memoryOnly = specs.filter { it.domain != "calendar" }
        val calendar = input("m1", "看看我的日历，明天有什么会议")
        val memory = input("m0", "帮我记住：我养了一只猫")
        val conversations = listOf(
            // 命中三个，记忆放不下全部六个
            listOf(memory, input("m2", "明天天气怎么样，放首音乐，看看通知")).map { it.copy(availableSpecs = memoryOnly) } to
                "weather",
            // 最近用过的占掉三个，命中的记忆也放不下
            listOf(
                input("m2", "记一下，我不喜欢下雨", sticky = listOf("weather", "media_control", "notifications")),
            ).map { it.copy(availableSpecs = memoryOnly) } to "memory_write",
            // 两族都记住之后又只说记忆，日历只剩两个
            listOf(memory, calendar, input("m2", "再记一下，它叫咪咪")) to "memory_write",
        )
        for ((turns, used) in conversations) {
            val state = ToolSelectionSessionState()
            val last = turns.map { state.select("c", it) }.last()

            val next = state.select(
                "c",
                turns.last().copy(userMessageId = "m3", userText = "好的，谢谢", stickyToolNames = listOf(used)),
            )

            assertEquals(turns.last().userText, last.selectedNames, next.selectedNames)
            assertEquals(turns.last().userText, false, next.toolListChanged)
            assertSourcesMatchList(next)
        }
    }

    @Test
    fun `a list that only had room to read a family is not carried over`() {
        val state = ToolSelectionSessionState()
        state.select("c", input("m1", "帮我记住：我养了一只猫"))
        val crowded = state.select("c", input("m2", "最近时间过得好快", sticky = listOf("weather")))
        assertTrue("memory_read" in crowded.selectedNames && "memory_write" !in crowded.selectedNames)

        val next = state.select("c", input("m3", "好的，谢谢", sticky = listOf("weather")))

        assertTrue("memory_write" in next.selectedNames)
    }

    @Test
    fun `a list without the family tool that was just used is not carried over`() {
        val state = ToolSelectionSessionState()
        state.select("c", input("m1", "帮我记住：我养了一只猫"))
        val crowded = state.select("c", input("m2", "明天天气怎么样，放首音乐，看看通知"))
        val missing = specs.first { it.domain == "memory" && !it.core && it.name !in crowded.selectedNames }.name

        // 没有注入也可能被模型直接调用，之后就算最近用过
        val next = state.select("c", input("m3", "好的，谢谢", sticky = listOf(missing)))

        assertTrue(missing in next.selectedNames)
    }

    private fun assertSourcesMatchList(result: ToolSelectionResult) {
        assertEquals(result.selectedNames.sorted(), result.selectedBySource.values.flatten().sorted())
    }

    private fun assertDynamicWithinQuota(result: ToolSelectionResult) {
        assertEquals(ToolInjectionMode.ROUTER, result.mode)
        val dynamic = result.selectedNames.filter { it !in BuiltInToolRouting.CORE_TOOL_NAMES }
        assertTrue("dynamic=$dynamic", dynamic.size <= ToolSelectionEngine.DEFAULT_K)
    }
}
