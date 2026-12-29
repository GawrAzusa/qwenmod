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
import me.rerere.ai.provider.providers.openai.ResponseApiStreamDecoder
import me.rerere.ai.provider.stream.SseEvent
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
            Tool("read$ms", "", isReadOnlySafe = true) {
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
    fun `parallel reads with empty IDs keep their own slots`() = verifyReadSlots("")

    @Test
    fun `parallel reads with duplicate IDs keep their own slots`() = verifyReadSlots("dup-1")

    private fun verifyReadSlots(id: String) = runTest {
        val completed = mutableListOf<String>()
        val read = Tool("search_files", "", isReadOnlySafe = true) { args ->
            val query = args.jsonObject.getValue("q").jsonPrimitive.content
            delay(if (query == "q1") 200L else 50L)
            completed += query
            result("found $query")
        }
        val calls = listOf("q1", "q2").map { call(read.name, """{"q":"$it"}""", id) }
        val events = runAgent(request(listOf(read), calls, stream = false), hooks).toList()
        assertEquals(200L, currentTime)
        assertEquals(listOf("q2", "q1"), completed)
        val final = events.finished().message.getTools()
        assertEquals(listOf("found q1", "found q2"), final.map { it.text() })
        val frames = events.filterIsInstance<AgentEvent.MessageUpdated>().map { it.message.getTools() }
        for (frame in frames + listOf(final)) {
            assertEquals(calls, frame.map { it.copy(startedAt = null, finishedAt = null, output = emptyList()) })
        }
        val states = frames.map { frame ->
            frame.map { call ->
                when {
                    call.isExecuted -> call.text()
                    call.startedAt != null -> "started"
                    else -> "idle"
                }
            }
        }.distinct()
        assertEquals(listOf(
            listOf("idle", "idle"), listOf("started", "idle"), listOf("started", "started"),
            listOf("found q1", "started"), listOf("found q1", "found q2"),
        ), states)
    }

    @Test
    fun `blank ID approval and truncated write stay local on resume in either order`() = runTest {
        val tools = listOf(
            Tool("file_write", "", needsApproval = { true }) { result("saved") },
            Tool("read", "") { result("auto") },
        )
        val valid = call("file_write", id = "")
        val broken = call("file_write", "{", "")
        for (writes in listOf(listOf(valid, broken), listOf(broken, valid))) {
            val request = request(tools, writes + call("read", id = ""), stream = false)
            val paused = runAgent(request, hooks).toList().finished()
            assertEquals(AgentFinishReason.AwaitingApproval(setOf("")), paused.reason)
            val pending = paused.message.getTools().single { it.isPending }
            assertEquals(valid.copy(approvalState = ToolApprovalState.Pending), pending)
            for (decision in listOf(ToolApprovalState.Denied("no"), ToolApprovalState.Answered("yes"), ToolApprovalState.Approved)) {
                val resumed = paused.message.copy(parts = listOf(UIMessagePart.Text("before")) + paused.message.parts.map {
                    if (it === pending) pending.copy(approvalState = decision) else it
                })
                val events = runAgent(request.copy(messages = request.messages + resumed), hooks).toList()
                val calls = events.finished().message.getTools()
                assertEquals(writes.map { it.input }, calls.take(2).map { it.input })
                val guarded = calls[writes.indexOf(broken)]
                assertTrue("截断" in guarded.error())
                assertNull(guarded.startedAt)
                val decided = calls[writes.indexOf(valid)]
                assertEquals(decision, decided.approvalState)
                assertNull(decided.metadata)
                when (decision) {
                    is ToolApprovalState.Denied -> assertTrue("denied" in decided.error())
                    is ToolApprovalState.Answered -> assertEquals("yes", decided.text())
                    else -> assertEquals("saved", decided.text())
                }
                assertEquals("auto", calls.last().text())
            }
        }
    }

    @Test
    fun `at most four reads run at once`() = runTest {
        val starts = mutableListOf<Long>()
        val tools = (1..5).map { index ->
            Tool("read$index", "", isReadOnlySafe = true) {
                starts += currentTime
                delay(100)
                result("ok")
            }
        }
        runAgent(request(tools), hooks).toList()
        assertEquals(listOf(0L, 0L, 0L, 0L, 100L), starts)
        assertEquals(200L, currentTime)
    }

    @Test
    fun `a write UI MCP or undeclared call serializes the entire batch`() = runTest {
        val reads = listOf("read1", "read2")
        for (other in listOf("write", "phone_use", "remote__mcp", "undeclared")) {
            for (names in listOf(reads + other, listOf(other) + reads)) {
                val events = mutableListOf<String>()
                val tools = names.filterNot { it == "undeclared" }.map { name ->
                    Tool(name, "", isReadOnlySafe = name in reads) {
                        events += "start $name"
                        delay(100)
                        events += "end $name"
                        result(name)
                    }
                }
                val calls = names.map { call(it) }
                val outputs = runAgent(request(tools, calls), hooks).toList().finished().message.getTools()
                assertEquals(names.toString(), tools.flatMap { listOf("start ${it.name}", "end ${it.name}") }, events)
                assertEquals(names, outputs.map { it.toolName })
                outputs.forEach {
                    if (it.toolName == "undeclared") assertTrue("not found" in it.error())
                    else assertEquals(it.toolName, it.text())
                }
            }
        }
    }

    @Test
    fun `read safety is an explicit opt in`() {
        val tool = Tool("unknown", "") { emptyList() }
        assertEquals(false, Tool::class.java.methods.singleOrNull { it.name == "isReadOnlySafe" }?.invoke(tool))
    }

    @Test
    fun `approved reads serialize the whole batch`() = checkSerialBatch(ToolApprovalState.Approved)

    @Test
    fun `denied writes serialize the whole batch`() = checkSerialBatch(ToolApprovalState.Denied())

    @Test
    fun `answered calls serialize the whole batch`() = checkSerialBatch(ToolApprovalState.Answered("yes"))

    @Test
    fun `output limit serializes even safe reads`() = checkSerialBatch(ToolApprovalState.Auto, reason = "length")

    @Test
    fun `incomplete read arguments serialize the whole batch`() = checkSerialBatch(ToolApprovalState.Auto, input = "{")

    private fun checkSerialBatch(state: ToolApprovalState, reason: String = "tool_calls", input: String = "{}") = runTest {
        var active = 0
        var maxConcurrent = 0
        val tools = listOf("first", "second", "other").map { name ->
            Tool(name, "", isReadOnlySafe = name != "other" || state !is ToolApprovalState.Denied) {
                maxConcurrent = maxOf(maxConcurrent, ++active)
                delay(100)
                active--
                result(name)
            }
        }
        val calls = listOf(call("first"), call("second"), call("other", input).copy(approvalState = state))
        val outputs = runAgent(request(tools, calls, reason, stream = false), hooks).toList().finished().message.getTools()
        assertEquals(1, maxConcurrent)
        assertEquals(listOf("first", "second"), outputs.take(2).map { it.text() })
        assertEquals(state, outputs.last().approvalState)
    }

    @Test
    fun `repeated concurrent calls still warn on three and stop before six`() = runTest {
        var executions = 0
        val read = Tool("read", "", isReadOnlySafe = true) {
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
        for (mixed in listOf(false, true)) {
            val started = mutableListOf<Int>()
            val tools = (1..6).map { index ->
                Tool("tool$index", "", isReadOnlySafe = !mixed || index < 6) {
                    started += index
                    delay(10)
                    if (index == 1) pending = true
                    result("ok")
                }
            }
            val message = runAgent(request(tools), steer).toList().finished().message
            assertEquals(if (mixed) listOf(1) else listOf(1, 2, 3, 4), started)
            assertTrue(message.getTools().drop(started.size).all { it.error().contains("跳过") && it.startedAt == null })
        }
    }

    @Test
    fun `default explicit and self managed timeouts are independent and the model continues`() = runTest {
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
    fun `hanging tools time out at the default or self managed ceiling and the turn completes`() = runTest {
        for ((timeout, expected) in listOf(null to 60_000L, 0L to 900_000L, -1L to 900_000L)) {
            val hanging = Tool("hang", "", timeoutMillis = timeout) { awaitCancellation() }
            val request = request(listOf(hanging, Tool("next", "") { result("ok") }))
            val start = currentTime
            val finished = withTimeout(expected + 1L) { runAgent(request, hooks).toList().finished() }
            assertEquals(expected, currentTime - start)
            assertEquals(AgentFinishReason.Completed, finished.reason)
            val outputs = (request.provider as ToolProvider).lastMessages.last().getTools()
            assertTrue(outputs.first().error().contains("tool timed out"))
            assertEquals("ok", outputs.last().text())
        }
    }

    @Test
    fun `explicit twenty minute timeout is capped at fifteen minutes and the turn completes`() = runTest {
        val hanging = Tool("hang", "", timeoutMillis = 1_200_000L) { awaitCancellation() }
        val request = request(listOf(hanging, Tool("next", "") { result("ok") }))
        val finished = runAgent(request, hooks).toList().finished()

        assertEquals(900_000L, currentTime)
        assertEquals(AgentFinishReason.Completed, finished.reason)
        val outputs = (request.provider as ToolProvider).lastMessages.last().getTools()
        assertTrue(outputs.first().error().contains("tool timed out"))
        assertEquals("ok", outputs.last().text())
    }

    @Test
    fun `cancelling the collector stops parallel reads and serial batches before a write`() = runTest {
        for (mixed in listOf(false, true)) {
            var running = 0
            var wrote = false
            val started = CompletableDeferred<Unit>()
            val reads = listOf(0L, 90_000L).mapIndexed { index, timeout ->
                Tool("read$index", "", isReadOnlySafe = true, timeoutMillis = timeout) {
                    running++
                    if (mixed || running == 2) started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        running--
                    }
                }
            }
            val write = Tool("write", "") { wrote = true; result("ok") }
            val tools = if (mixed) reads + write else reads
            val events = mutableListOf<AgentEvent>()
            val job = launch { runAgent(request(tools), hooks).toList(events) }
            withTimeout(100L) { started.await() }
            assertEquals(if (mixed) 1 else 2, running)
            job.cancelAndJoin()

            assertEquals(0L, currentTime)
            assertEquals(0, running)
            assertFalse(wrote)
            assertTrue(events.none { it is AgentEvent.Finished })
            assertTrue(events.filterIsInstance<AgentEvent.MessageUpdated>().none { it.message.getTools().any { t -> t.isExecuted } })
        }
    }

    @Test
    fun `length limited writes are refused even with complete JSON and reads still run`() = runTest {
        var writes = 0
        val tools = listOf(
            Tool("save", "", rejectOnTruncatedOutput = true) { writes++; result("saved") },
            Tool("workspace_edit_file", "") { writes++; result("edited") },
            Tool("read", "", isReadOnlySafe = true) { result("read") },
        )
        val reasons = listOf(
            "length" to true, "MAX_TOKENS" to false, "incomplete:max_output_tokens" to true,
            " incomplete " to false, "  InCOMPLETE:content_filter  " to false, "incomplete:other" to true,
        )
        for ((reason, stream) in reasons) {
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
            Tool("review", "", needsApproval = { true }, isReadOnlySafe = true) { result("approved") },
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

    @Test
    fun `content filtered response rejects writes after approval resumes`() = runTest {
        val decoded = ResponseApiStreamDecoder().accept(SseEvent(
            event = "response.incomplete",
            data = """{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"content_filter"}}}""",
        ))
        val reason = decoded.chunks.filterIsInstance<StreamChunk.Finish>().single().finishReason
        assertEquals("incomplete:content_filter", reason)
        var writes = 0
        val tools = listOf(
            Tool("save", "", rejectOnTruncatedOutput = true) { writes++; result("saved") },
            Tool("review", "", needsApproval = { true }) { result("approved") },
        )
        verifyApprovalGuard(tools, tools, requireNotNull(reason))
        assertEquals(0, writes)
    }

    private suspend fun verifyApprovalGuard(initial: List<Tool>, restored: List<Tool>, reason: String = "length") {
        val request = request(initial, restored.map { call(it.name) }, reason = reason)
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
