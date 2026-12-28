package me.rerere.ai.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentLoopUpgradeTest {
    private val hooks = object : AgentHooks {
        override suspend fun prepareStep(messages: List<UIMessage>) =
            StepRequest(messages, TextGenerationParams(model = Model(modelId = "test")))
    }

    private fun request(
        tools: List<Tool>,
        calls: List<UIMessagePart.Tool> = tools.map { call(it.name) },
        reason: String = "tool_calls",
        stream: Boolean = true,
    ) = AgentRequest(
        provider = ToolProvider(calls, reason),
        providerSetting = ProviderSetting.OpenAI(),
        messages = listOf(UIMessage.user("test")),
        tools = { tools },
        stream = stream,
    )

    private fun call(name: String, input: String = "{}", id: String = name) = UIMessagePart.Tool(id, name, input)
    private fun result(text: String) = listOf(UIMessagePart.Text(text))
    private fun UIMessagePart.Tool.text() = (output.single() as UIMessagePart.Text).text
    private fun UIMessagePart.Tool.error() = Json.parseToJsonElement(text()).jsonObject.getValue("error").jsonPrimitive.content
    private fun List<AgentEvent>.finished() = last() as AgentEvent.Finished

    @Test
    fun `outer deadline cancels the turn instead of publishing a tool error`() = runTest {
        val events = mutableListOf<AgentEvent>()
        val wait = Tool("wait", "", timeoutMillis = 500L) { awaitCancellation() }
        val failure = runCatching {
            withTimeout(10L) { runAgent(request(listOf(wait)), hooks).toList(events) }
        }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.TimeoutCancellationException)
        assertEquals(10L, currentTime)
        val calls = events.filterIsInstance<AgentEvent.MessageUpdated>().flatMap { it.message.getTools() }
        assertTrue(calls.any { it.startedAt != null })
        assertTrue(calls.none { it.isExecuted })
    }

    @Test
    fun `reads overlap but results are published in call order`() = runTest {
        val completed = mutableListOf<String>()
        val tools = listOf(300L, 200L, 100L).map { ms ->
            Tool("read$ms", "", readOnly = true) {
                delay(ms)
                completed += "$ms"
                result("$ms")
            }
        }
        val events = runAgent(request(tools), hooks).toList()

        assertEquals(300L, currentTime)
        assertEquals(listOf("100", "200", "300"), completed)
        val updates = events.filterIsInstance<AgentEvent.MessageUpdated>().map { event ->
            event.message.getTools().filter { it.isExecuted }.map { it.text() }
        }.distinct()
        assertEquals(listOf(emptyList(), listOf("300"), listOf("300", "200"), listOf("300", "200", "100")), updates)
    }

    @Test
    fun `at most four reads run and consecutive writes are exclusive barriers`() = runTest {
        val starts = mutableListOf<Pair<String, Long>>()
        val names = listOf("a", "b", "c", "d", "e", "write1", "write2", "f", "g")
        val tools = names.map { name ->
            Tool(name, "", readOnly = !name.startsWith("write")) {
                starts += name to currentTime
                delay(100)
                result(name)
            }
        }
        val finished = runAgent(request(tools), hooks).toList().finished()

        assertEquals(names.zip(listOf(0L, 0L, 0L, 0L, 100L, 200L, 300L, 400L, 400L)), starts)
        assertEquals(names, finished.message.getTools().map { it.text() })
        assertEquals(500L, currentTime)
    }

    @Test
    fun `repeated concurrent calls still warn on three and stop before six`() = runTest {
        var executions = 0
        val read = Tool("read", "", readOnly = true) {
            executions++
            delay(50)
            result("ok")
        }
        val request = request(listOf(read), List(6) { call("read", id = "$it") })
        val message = runAgent(request, hooks).toList().finished().message

        assertEquals(100L, currentTime)
        assertEquals(5, executions)
        assertTrue(message.parts.filterIsInstance<UIMessagePart.Notice>().any { it.title == "进度提醒" })
        assertTrue(message.getTools().last().error().contains("防死胡同"))
        assertTrue((request.provider as ToolProvider).lastTools.isEmpty())
    }

    @Test
    fun `steer skips reads still waiting for a permit and the next write`() = runTest {
        var pending = false
        val steer = object : AgentHooks by hooks {
            override suspend fun hasPendingInput() = pending
            override suspend fun pendingParts(): List<UIMessagePart> {
                if (!pending) return emptyList()
                pending = false
                return listOf(UIMessagePart.Notice("steer", "change plans"))
            }
        }
        val started = mutableListOf<Int>()
        val tools = (1..6).map { index ->
            Tool("tool$index", "", readOnly = index <= 5) {
                started += index
                delay(10)
                if (index == 1) pending = true
                result("ok")
            }
        }
        val message = runAgent(request(tools), steer).toList().finished().message
        assertEquals(listOf(1, 2, 3, 4), started)
        assertTrue(message.getTools().takeLast(2).all { it.error().contains("跳过") && it.startedAt == null })
    }

    @Test
    fun `default timeout override and opt out are independent and the model continues`() = runTest {
        val tools = listOf(
            Tool("default", "") { delay(61_000); result("late") },
            Tool("short", "", timeoutMillis = 80L) { delay(100); result("late") },
            Tool("long", "", timeoutMillis = 90_000L) { delay(61_000); result("long") },
            Tool("own", "", timeoutMillis = 0L) { delay(61_000); result("own") },
            Tool("inner", "", timeoutMillis = -1L) { withTimeout(20L) { awaitCancellation() } },
            Tool("next", "") { result("ok") },
        )
        val request = request(tools)
        val finished = runAgent(request, hooks).toList().finished()
        val outputs = (request.provider as ToolProvider).lastMessages.last().getTools()

        assertEquals(182_100L, currentTime)
        assertEquals(AgentFinishReason.Completed, finished.reason)
        listOf(0, 1, 4).forEach { assertTrue(outputs[it].error().contains("超时")) }
        assertEquals(listOf("long", "own", "ok"), listOf(2, 3, 5).map { outputs[it].text() })
    }

    @Test
    fun `cancelling the collector cancels both reads without executing the write`() = runTest {
        var running = 0
        var wrote = false
        val started = CompletableDeferred<Unit>()
        val reads = (1..2).map { index ->
            Tool("read$index", "", readOnly = true, timeoutMillis = 500L) {
                if (++running == 2) started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    running--
                }
            }
        }
        val write = Tool("write", "") { wrote = true; result("ok") }
        val events = mutableListOf<AgentEvent>()
        val job = launch { runAgent(request(reads + write), hooks).toList(events) }
        withTimeout(100L) { started.await() }
        job.cancelAndJoin()

        assertEquals(0L, currentTime)
        assertEquals(0, running)
        assertFalse(wrote)
        assertTrue(events.none { it is AgentEvent.Finished })
        assertTrue(events.filterIsInstance<AgentEvent.MessageUpdated>().none { it.message.getTools().any { t -> t.isExecuted } })
    }

    @Test
    fun `length limited writes are refused even with complete JSON and reads still run`() = runTest {
        var writes = 0
        val tools = listOf(
            Tool("save", "", rejectOnTruncatedOutput = true) { writes++; result("saved") },
            Tool("workspace_edit_file", "") { writes++; result("edited") },
            Tool("read", "", readOnly = true) { result("read") },
        )
        for ((reason, stream) in listOf("length" to true, "MAX_TOKENS" to false, "incomplete:max_output_tokens" to true)) {
            val request = request(tools, reason = reason, stream = stream)
            val finished = runAgent(request, hooks).toList().finished()
            assertEquals(AgentFinishReason.Completed, finished.reason)
            assertEquals(0, writes)
            val calls = (request.provider as ToolProvider).lastMessages.last().getTools()
            calls.take(2).forEach {
                assertTrue(it.error().contains("截断"))
                assertTrue(it.error().contains("分段重试"))
                assertNull(it.startedAt)
            }
            assertEquals("read", calls.last().text())
        }
    }

    @Test
    fun `broken arguments cannot reach a protected writer but complete arguments can`() = runTest {
        var writes = 0
        val tool = Tool("save", "", rejectOnTruncatedOutput = true) { writes++; result("saved") }
        val broken = request(listOf(tool), listOf(call("save", "{\"content\":\"partial")))
        val failed = runAgent(broken, hooks).toList().finished().message.getTools().single()
        assertEquals(0, writes)
        assertTrue(failed.error().contains("截断"))
        assertTrue(failed.error().contains("分段重试"))
        val valid = request(listOf(tool), listOf(call("save", """{"content":"ok"}""")))
        assertEquals("saved", runAgent(valid, hooks).toList().finished().message.getTools().single().text())
        assertEquals(1, writes)
    }

    @Test
    fun `approval on another tool cannot lose a truncated write guard on resume`() = runTest {
        var writes = 0
        val tools = listOf(
            Tool("workspace_write_file", "") { writes++; result("saved") },
            Tool("review", "", needsApproval = { true }, readOnly = true) { result("approved") },
        )
        verifyApprovalGuard(tools, tools)
        assertEquals(0, writes)
    }

    @Test
    fun `a writer unavailable until approval is still protected by the step limit`() = runTest {
        var writes = 0
        val review = Tool("review", "", needsApproval = { true }) { result("approved") }
        val writer = Tool("save", "", rejectOnTruncatedOutput = true) { writes++; result("saved") }
        verifyApprovalGuard(listOf(review), listOf(writer, review))
        assertEquals(0, writes)
    }

    private suspend fun verifyApprovalGuard(initial: List<Tool>, restored: List<Tool>) {
        val request = request(initial, restored.map { call(it.name) }, reason = "length")
        val waiting = runAgent(request, hooks).toList().finished()
        assertEquals(AgentFinishReason.AwaitingApproval(setOf("review")), waiting.reason)
        val approved = waiting.message.copy(parts = waiting.message.parts.map {
            if (it is UIMessagePart.Tool && it.toolName == "review") it.copy(approvalState = ToolApprovalState.Approved) else it
        })
        val resume = request.copy(messages = request.messages + approved, tools = { restored })
        val resumed = runAgent(resume, hooks).toList().finished()
        val failure = resumed.message.getTools().first().error()
        assertTrue("截断" in failure && "分段重试" in failure)
        assertEquals("approved", resumed.message.getTools().last().text())
    }

    private class ToolProvider(
        val calls: List<UIMessagePart.Tool>,
        val reason: String,
    ) : Provider<ProviderSetting> {
        var lastMessages = emptyList<UIMessage>()
        var lastTools = emptyList<Tool>()

        override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()

        override suspend fun generateText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult {
            val first = lastMessages.isEmpty()
            lastMessages = messages
            lastTools = params.tools
            val message = if (first) UIMessage(role = MessageRole.ASSISTANT, parts = calls) else UIMessage.assistant("done")
            return TextGenerationResult("test", "test", message, if (first) reason else "stop")
        }

        override suspend fun streamText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ) = flow {
            val step = generateText(providerSetting, messages, params)
            for (call in step.message.getTools()) {
                emit(StreamChunk.ToolCallStart(call.toolCallId, call.toolName))
                emit(StreamChunk.ToolCallDelta(call.toolCallId, inputDelta = call.input))
                emit(StreamChunk.ToolCallEnd(call.toolCallId))
            }
            if (step.message.toText().isNotEmpty()) emit(StreamChunk.TextDelta("t", step.message.toText()))
            emit(StreamChunk.Finish(step.finishReason))
        }
    }
}
