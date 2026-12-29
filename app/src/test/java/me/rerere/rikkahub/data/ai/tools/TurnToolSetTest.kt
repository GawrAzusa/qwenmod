package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.prepareChatMessages
import me.rerere.rikkahub.data.ai.tools.local.withLocalExecutionPolicy
import me.rerere.rikkahub.data.ai.tools.selector.ConversationToolSelectionExtractor
import me.rerere.rikkahub.data.ai.tools.selector.RequestToolsProtocol
import me.rerere.rikkahub.data.ai.tools.selector.RouterMissKind
import me.rerere.rikkahub.data.ai.tools.selector.ToolKeyword
import me.rerere.rikkahub.data.ai.tools.selector.ToolRouterMissClassifier
import me.rerere.rikkahub.data.ai.tools.selector.ToolRoutingSpec
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionInput
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionSessionState
import me.rerere.rikkahub.data.ai.withChatExecutionPolicy
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.utils.toLocalString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.uuid.Uuid

/** 选择、会话状态、工具集和 agent 循环接在一起：中途补入的工具要真的发给模型，批准后要真的能执行 */
class TurnToolSetTest {
    private val specs = listOf(
        ToolRoutingSpec(name = "phone_use", domain = "screen", core = true),
        ToolRoutingSpec(name = "weather", domain = "weather"),
        ToolRoutingSpec(name = "shizuku_shell", domain = "shell"),
        ToolRoutingSpec(name = "chart_display", domain = "chart"),
    )
    private val executed = mutableListOf<String>()
    private val allTools = toolsFor(specs)

    private fun toolsFor(specs: List<ToolRoutingSpec>) = specs.map { spec ->
        Tool(
            name = spec.name,
            description = spec.name,
            needsApproval = { spec.name == "shizuku_shell" },
            execute = {
                executed += spec.name
                listOf(UIMessagePart.Text("ok"))
            },
        )
    }
    private val user = UIMessage.user("你好呀")
    private val provider = ScriptedProvider()

    /** 和创建请求上下文时一样：从会话推导输入、选择、组出工具集 */
    private fun toolSetFor(
        state: ToolSelectionSessionState,
        vararg messages: UIMessage,
        specs: List<ToolRoutingSpec> = this.specs,
        tools: List<Tool> = toolsFor(specs),
    ): TurnToolSet {
        val snapshot = checkNotNull(
            ConversationToolSelectionExtractor.extract(
                conversation = Conversation(
                    assistantId = Uuid.random(),
                    messageNodes = messages.map { it.toMessageNode() },
                ),
                enabledSkillNames = emptySet(),
            )
        )
        val selection = state.select(
            "c",
            ToolSelectionInput(
                userMessageId = snapshot.userMessageId,
                userText = snapshot.userText,
                availableSpecs = specs,
                stickyToolNames = snapshot.stickyToolNames,
                usedToolNames = snapshot.usedToolNames,
                forcedToolNames = snapshot.forcedToolNames,
            ),
        )
        return TurnToolSet(
            selection = selection,
            allTools = tools,
            availableSpecs = specs,
            onInjected = { names, declared, selfHealed -> state.recordInjected("c", snapshot.userMessageId, names, declared, selfHealed) },
            onRequested = { _, _, _ -> },
        )
    }

    @Test
    fun `turn freezes transformed system bytes until local date or zone changes`() = runTest {
        val turn = toolSetFor(ToolSelectionSessionState(), user)
        suspend fun step(utc: String, local: String, zone: String = "Asia/Shanghai"): String {
            val clock = Clock.fixed(Instant.parse(utc), ZoneId.of(zone))
            val request = prepareChatMessages(listOf(user), 0, clock, { append("base") }, toolSet = turn) { messages ->
                val system = messages.first()
                val marker = UIMessagePart.Text("transformed at $utc in $zone")
                listOf(system.copy(parts = system.parts + marker)) + messages.drop(1)
            }
            val date = LocalDate.parse(local.substringBefore(' '))
            val stamped = request.last().toText()
            assertTrue("<current_local_time>$local (" in stamped && ", $zone," in stamped)
            val system = request.first().toText()
            assertTrue(system, "Today is ${date.toLocalString(true)}." in system)
            return system
        }

        val first = step("2026-12-28T15:58:00Z", "2026-12-28 23:58")
        val late = step("2026-12-28T15:59:00Z", "2026-12-28 23:59")
        assertArrayEquals(first.toByteArray(), late.toByteArray())
        val next = step("2026-12-28T16:01:00Z", "2026-12-29 00:01")
        val later = step("2026-12-28T16:02:00Z", "2026-12-29 00:02")
        assertArrayEquals(next.toByteArray(), later.toByteArray())
        val moved = step("2026-12-28T16:02:00Z", "2026-12-29 00:02", "Asia/Singapore")
        assertTrue("Asia/Singapore" in moved)
    }

    private suspend fun run(toolSet: TurnToolSet, vararg messages: UIMessage): AgentEvent.Finished {
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) =
                StepRequest(messages, TextGenerationParams(model = Model(modelId = "m")))

            override suspend fun recoverStep(
                message: UIMessage,
                base: UIMessage,
                activeTools: List<Tool>,
            ): Boolean {
                val activeNames = activeTools.map { it.name }
                if (message.getTools().all { it.isExecuted || it.toolName in activeNames }) return false
                toolSet.injectAll()
                return true
            }
        }
        return runAgent(
            AgentRequest(
                provider = provider,
                providerSetting = ProviderSetting.OpenAI(),
                messages = messages.toList(),
                tools = { toolSet.tools },
            ),
            hooks,
        ).toList().last() as AgentEvent.Finished
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `local and chat policies preserve shell image and MCP deadlines past sixty seconds`() = runTest {
        val deadlines = mapOf(
            "get_device_info" to null,
            "weather" to null,
            "shizuku_shell" to 90_000L,
            "workspace_shell" to 660_000L,
            "workspace_shell_output" to 660_000L,
            "generate_image" to 720_000L,
            "mcp__test__slow" to 660_000L,
        )
        for ((name, expectedTimeout) in deadlines) {
            val spec = ToolRoutingSpec(name, domain = "test", core = true, isMcp = name == "mcp__test__slow")
            val tool = Tool(name, "") {
                delay(61_000)
                listOf(UIMessagePart.Text("done"))
            }.withLocalExecutionPolicy().withChatExecutionPolicy(spec.isMcp)
            val set = toolSetFor(ToolSelectionSessionState(), user, specs = listOf(spec), tools = listOf(tool))
            val start = testScheduler.currentTime
            provider.call(name)
            provider.reply("done")
            val output = run(set, user).message.getTools().single().output.single() as UIMessagePart.Text
            assertEquals(name, expectedTimeout, tool.timeoutMillis)
            assertEquals(name, name == "weather" || name == "get_device_info", tool.isReadOnlySafe)
            if (expectedTimeout == null) {
                assertEquals(60_000L, testScheduler.currentTime - start)
                assertTrue("超时" in output.text)
            } else {
                assertEquals(name, "done", output.text)
                assertEquals(name, 61_000L, testScheduler.currentTime - start)
                provider.call(name)
                assertNull(name, withTimeoutOrNull(10L) { run(set, user) })
                assertEquals(name, 61_010L, testScheduler.currentTime - start)
            }
        }
    }

    private fun UIMessage.approveAll() = copy(
        parts = parts.map { part ->
            if (part is UIMessagePart.Tool && part.isPending) {
                part.copy(approvalState = ToolApprovalState.Approved)
            } else {
                part
            }
        }
    )

    @Test
    fun `a requested tool is declared runs after approval and stays for the rest of the turn`() = runTest {
        val state = ToolSelectionSessionState()
        provider.call(RequestToolsProtocol.NAME, """{"tools":["shizuku_shell"]}""")
        provider.call("shizuku_shell")
        val waiting = run(toolSetFor(state, user), user)

        assertEquals(listOf("phone_use", RequestToolsProtocol.NAME), provider.declared[0])
        assertEquals(listOf("phone_use", "shizuku_shell", RequestToolsProtocol.NAME), provider.declared[1])
        assertTrue(waiting.reason is AgentFinishReason.AwaitingApproval)

        val approved = waiting.message.approveAll()
        provider.reply("done")
        val finished = run(toolSetFor(state, user, approved), user, approved)

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("shizuku_shell"), executed)
        // 恢复后的声明和审批前完全一致，提示词缓存才能接上
        assertEquals(provider.declared[1], provider.declared[2])
    }

    @Test
    fun `a tool reached through self heal runs after approval`() = runTest {
        val state = ToolSelectionSessionState()
        provider.call("shizuku_shell")
        provider.call("shizuku_shell")
        val waiting = run(toolSetFor(state, user), user)
        assertTrue(waiting.reason is AgentFinishReason.AwaitingApproval)

        val approved = waiting.message.approveAll()
        provider.reply("done")
        run(toolSetFor(state, user, approved), user, approved)

        assertEquals(listOf("shizuku_shell"), executed)
        assertEquals(specs.map { it.name }, provider.declared[1])
        assertEquals(provider.declared[1], provider.declared[2])
    }

    @Test
    fun `an approved tool still runs after the process restarted`() = runTest {
        provider.call(RequestToolsProtocol.NAME, """{"tools":["shizuku_shell"]}""")
        provider.call("shizuku_shell")
        val waiting = run(toolSetFor(ToolSelectionSessionState(), user), user)

        val approved = waiting.message.approveAll()
        provider.reply("done")
        run(toolSetFor(ToolSelectionSessionState(), user, approved), user, approved)

        assertEquals(listOf("shizuku_shell"), executed)
    }

    @Test
    fun `requesting every remaining tool is not mistaken for a made up tool`() = runTest {
        val state = ToolSelectionSessionState()
        val firstRun = toolSetFor(state, user)
        provider.call(RequestToolsProtocol.NAME, """{"domains":["weather","shell","chart"]}""")
        provider.call("shizuku_shell")
        val waiting = run(firstRun, user)
        // 全部补完后不再声明 request_tools，审批后重建的上下文里也没有它
        val approved = waiting.message.approveAll()
        val resumedRun = toolSetFor(state, user, approved)
        assertFalse(resumedRun.tools.any { it.name == RequestToolsProtocol.NAME })
        provider.reply("done")
        val finished = run(resumedRun, user, approved)

        for ((toolSet, message) in listOf(firstRun to waiting.message, resumedRun to finished.message)) {
            val classification = ToolRouterMissClassifier.classify(
                assistantText = "",
                toolCalls = message.getTools().map { it.toolName to null },
                selectedNames = toolSet.declaredNames,
                availableNames = allTools.map { it.name }.toSet(),
            )
            assertEquals(emptySet<RouterMissKind>(), classification.kinds)
        }
    }

    @Test
    fun `a tool whose server disconnected after a successful call is not counted as a miss`() = runTest {
        val greeting = listOf(ToolKeyword("你好"))
        val shell = ToolRoutingSpec(name = "shizuku_shell", domain = "shell", keywords = greeting)
        val pix = ToolRoutingSpec(name = "mcp__pix__search", domain = "mcp:pix", keywords = greeting, isMcp = true)
        val state = ToolSelectionSessionState()
        provider.call(pix.name)
        provider.call("shizuku_shell")
        val waiting = run(toolSetFor(state, user, specs = listOf(shell, pix)), user)
        assertTrue(waiting.reason is AgentFinishReason.AwaitingApproval)

        // 等审批时服务器断开，批准后重建的工具集里没有它了
        val approved = waiting.message.approveAll()
        val resumedRun = toolSetFor(state, user, approved, specs = listOf(shell))
        provider.reply("done")
        val finished = run(resumedRun, user, approved)

        assertEquals(listOf(pix.name, "shizuku_shell"), executed)
        assertFalse(resumedRun.tools.any { it.name == pix.name })
        val classification = ToolRouterMissClassifier.classify(
            assistantText = "done",
            toolCalls = finished.message.getTools().map { it.toolName to "ok" },
            selectedNames = resumedRun.declaredNames,
            availableNames = setOf("shizuku_shell"),
            unavailableNames = setOf(pix.name),
        )
        assertEquals(emptySet<RouterMissKind>(), classification.kinds)
    }

    @Test
    fun `the manifest always lists exactly the tools that are not injected`() {
        val toolSet = toolSetFor(ToolSelectionSessionState(), user)
        assertEquals(3, toolSet.manifest.toolCount)

        toolSet.injectAll()

        // 全部注入后不能再让模型去点菜
        assertFalse(toolSet.manifest.injected)
        assertEquals(specs.map { it.name }, toolSet.tools.map { it.name })
    }
}

/** 按顺序返回预设的工具调用或文本，并记录每次请求声明的工具名 */
private class ScriptedProvider : Provider<ProviderSetting> {
    val declared = mutableListOf<List<String>>()
    private val responses = ArrayDeque<List<StreamChunk>>()

    fun call(name: String, input: String = "{}") {
        val id = "call-${declared.size}-${responses.size}"
        responses += listOf(
            StreamChunk.ToolCallStart(id, name),
            StreamChunk.ToolCallDelta(id, inputDelta = input),
            StreamChunk.ToolCallEnd(id),
            StreamChunk.Finish("tool_calls"),
        )
    }

    fun reply(text: String) {
        responses += listOf(
            StreamChunk.TextStart("text"),
            StreamChunk.TextDelta("text", text),
            StreamChunk.TextEnd("text"),
            StreamChunk.Finish("stop"),
        )
    }

    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

    override suspend fun generateText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult = error("not used")

    override suspend fun streamText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        declared += params.tools.map { it.name }
        val chunks = responses.removeFirst()
        return flow { chunks.forEach { emit(it) } }
    }
}
