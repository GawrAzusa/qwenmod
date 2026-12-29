package me.rerere.rikkahub.data.ai

import io.modelcontextprotocol.kotlin.sdk.types.AudioContent
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.TOOL_OUTPUT_FAILED
import me.rerere.rikkahub.assistant.TOOL_PREVIEW_SHA256
import me.rerere.rikkahub.data.ai.tools.local.SELF_WAKE_TOOL_NAME
import me.rerere.rikkahub.ui.assistant.orbProgressKind
import me.rerere.rikkahub.data.ai.mcp.toToolOutput
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import android.provider.AlarmClock
import android.content.ContextWrapper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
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
import me.rerere.rikkahub.data.ai.tools.TurnToolSet
import me.rerere.rikkahub.data.ai.tools.withOutputTruncation
import me.rerere.rikkahub.data.ai.tools.local.ALARM_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.local.SYSTEM_ALARM_RECEIPT
import me.rerere.rikkahub.data.ai.tools.local.SystemAlarmReceipt
import me.rerere.rikkahub.data.ai.tools.local.SystemClockIntent
import me.rerere.rikkahub.data.ai.tools.local.TimeSpecResolver
import me.rerere.rikkahub.data.ai.tools.local.buildAlarmTool
import me.rerere.rikkahub.data.ai.tools.local.setAlarm
import me.rerere.rikkahub.data.ai.tools.selector.ConversationToolSelectionExtractor
import me.rerere.rikkahub.data.ai.tools.selector.ToolRoutingSpec
import me.rerere.rikkahub.service.replyTargetOf
import me.rerere.rikkahub.assistant.AssistantStageLatencyLogger
import me.rerere.rikkahub.assistant.OrbStage
import me.rerere.rikkahub.data.ai.tools.local.SystemClockLauncher
import me.rerere.rikkahub.data.ai.tools.local.withLocalExecutionPolicy
import me.rerere.rikkahub.data.ai.tools.selector.BuiltInToolRouting
import me.rerere.rikkahub.data.ai.tools.selector.ExplicitToolCommand
import me.rerere.rikkahub.data.ai.tools.selector.ToolCommandParser
import me.rerere.rikkahub.data.ai.tools.selector.ToolInjectionMode
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionResult
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionInput
import me.rerere.rikkahub.data.ai.tools.selector.ToolSelectionSessionState
import me.rerere.rikkahub.data.ai.transformers.applyTimeReminder
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.FakeConversationStore
import me.rerere.rikkahub.service.NextTurnToolOverrides
import me.rerere.rikkahub.service.QueueHint
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.service.TurnResult
import me.rerere.rikkahub.service.deliverTurnResult
import me.rerere.rikkahub.service.launchToolApproval
import me.rerere.rikkahub.service.tryRelativeAlarmTurn
import me.rerere.rikkahub.ui.assistant.OrbReplyDigest
import me.rerere.rikkahub.ui.assistant.OrbReplyState
import me.rerere.rikkahub.ui.assistant.assistantState
import me.rerere.rikkahub.ui.assistant.currentOrbTool
import me.rerere.rikkahub.ui.assistant.orbReplyDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentEngineIntegrationTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-28T02:07:00Z"), ZoneId.of("Asia/Shanghai"))
    private val latency = AssistantStageLatencyLogger(clockMs = { 42L }, log = { _, _ -> })

    private suspend fun TestScope.alarmTurn(
        assistant: Assistant = Assistant(),
        customPrompt: String? = null,
        text: String = "5分钟后叫我",
        conversationId: Uuid = Uuid.random(),
        queuedId: Uuid = Uuid.random(),
        overrides: NextTurnToolOverrides? = null,
        launcher: SystemClockLauncher = SystemClockLauncher { error("must use the model") },
    ): UIMessage? {
        val user = UIMessage.user(text).copy(id = queuedId)
        val initial = Conversation.ofId(conversationId).copy(
            customSystemPrompt = customPrompt, messageNodes = listOf(user.toMessageNode()),
        )
        val store = FakeConversationStore()
        val session = ConversationSession(initial.id, initial, backgroundScope, store, {})
        session.initialize(load = { initial })
        val queued = QueuedMessage(id = user.id, parts = user.parts)
        var local: UIMessage? = null
        val job = launch(start = CoroutineStart.LAZY) {
            val bound = overrides?.bind(session.id, queued, null) == true
            local = session.tryRelativeAlarmTurn(queued, assistant, latency, bound, clock, launcher)
        }
        session.setJob(job, message = queued)
        job.join()
        if (local != null) {
            assertEquals(local, checkNotNull(store.persisted).currentMessages.last())
        } else {
            assertNull(session.replyMessageId.value)
            assertEquals(listOf(user), session.state.value.currentMessages)
        }
        return local
    }

    @Test
    fun disabledAlarmsAndConversationOverridesStillGoThroughTheModel() = runTest {
        assertNull(alarmTurn(Assistant(localTools = emptyList())))
        assertNull(alarmTurn(Assistant(allowConversationSystemPrompt = true), "Never use the clock"))
        assertTrue(latency.snapshots().isEmpty())
    }

    @Test
    fun customPersonaUsesLocalClockOnlyForStandaloneAlarms() = runTest {
        val persona = Assistant(systemPrompt = "你是小夏，回答简短。", localTools = listOf(LocalToolOption.Alarms))
        var starts = 0
        val local = checkNotNull(alarmTurn(persona, text = "五分钟后叫我") { starts++; true })
        assertEquals(1, starts)
        assertEquals(0, local.stepCount)
        assertEquals(ALARM_TOOL_NAME, local.getTools().single().toolName)
        assertTrue(latency.snapshots().single().events.last().contains("turn_summary rounds=0"))

        val compound = "五分钟后叫我并讲个笑话"
        assertNull(alarmTurn(persona, text = compound))
        val request = AgentRequest(
            provider = scriptedProvider().apply { reply("笑话") }, providerSetting = ProviderSetting.OpenAI(),
            messages = listOf(UIMessage.user(compound)), tools = { emptyList() },
        )
        val finished = runAgent(request, object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) =
                StepRequest(messages, TextGenerationParams(model = Model(modelId = "m")))
        }).toList().last() as AgentEvent.Finished
        assertEquals("笑话", finished.message.toText())
        assertEquals(1, finished.message.stepCount)
    }

    @Test
    fun standaloneToolsOverrideIsConsumedByTheAlarmNotTheFollowingMessage() = runTest {
        val selection = ToolSelectionSessionState()
        val command = checkNotNull(ToolCommandParser.parse("/tools all")).command
        val conversation = Uuid.random()
        val alarmId = Uuid.random()
        val overrides = NextTurnToolOverrides(selection)
        overrides.register(conversation, command)
        fun select(id: String, text: String) = selection.select(conversation.toString(), ToolSelectionInput(
            userMessageId = id, userText = text, usedToolNames = emptySet(),
            availableSpecs = listOf(BuiltInToolRouting.specByName.getValue("alarm_reminder")),
        )).explicitCommand
        val local = alarmTurn(conversationId = conversation, queuedId = alarmId, overrides = overrides) { true }
        val alarm = if (local == null) select(alarmId.toString(), "5分钟后叫我") else null
        val ordinary = QueuedMessage(parts = listOf(UIMessagePart.Text("你好")))
        assertFalse(overrides.bind(conversation, ordinary, null))
        assertNull(select(ordinary.id.toString(), "你好"))
        assertEquals(ExplicitToolCommand.All, alarm)
        assertTrue(latency.snapshots().isEmpty())
    }

    @Test
    fun clockDispatchFailuresArePersistedOnceAndNeverFallThrough() = runTest {
        for (failure in listOf("NO_CLOCK_APP", "CLOCK_PERMISSION_DENIED")) {
            var starts = 0
            val message = checkNotNull(alarmTurn {
                starts++
                if (failure == "CLOCK_PERMISSION_DENIED") throw SecurityException()
                false
            })
            assertEquals(1, starts)
            assertEquals(0, message.stepCount)
            assertTrue("未设置" in message.toText())
            val payload = message.getTools().single().output.single() as UIMessagePart.Text
            assertTrue(failure in payload.text)
            val trace = latency.snapshots().last()
            assertTrue(trace.finished && trace.events.last().contains("turn_summary rounds=0"))
            assertTrue(trace.events.single { "tool_end" in it }.endsWith("ok=false"))
        }
    }

    @Test
    fun fileSearchIsSafeOnlyForLocalTools() {
        val search = Tool("search_files", "") { emptyList() }
        assertTrue(search.withLocalExecutionPolicy().isReadOnlySafe)
        assertTrue(search.withChatExecutionPolicy(false).isReadOnlySafe)
        assertFalse(search.withLocalExecutionPolicy().withChatExecutionPolicy(true).isReadOnlySafe)
    }

    @Test
    fun executionPoliciesSurviveInstrumentationAndDoNotTrustRemoteNames() {
        val trace = latency.start(voice = false)
        fun policy(name: String, mcp: Boolean = false): Tool {
            val tool = Tool(name, "") { emptyList() }.withLocalExecutionPolicy().withChatExecutionPolicy(mcp)
            return trace.instrument(tool)
        }
        for (name in listOf("get_time_info", "get_device_info", "calendar_query", "search_files", "weather", "search_web", "memory_search")) {
            assertTrue(name, policy(name).isReadOnlySafe)
        }
        for (name in listOf("alarm_reminder", "phone_use", "calendar", "calendar_create", "calendar_update",
            "calendar_delete", "workspace_read_file", "unknown")) {
            assertFalse(name, policy(name).isReadOnlySafe)
        }
        for (name in listOf("workspace_write_file", "workspace_edit_file", "memory_write", "memory_str_replace")) {
            assertTrue(name, policy(name).rejectOnTruncatedOutput)
            assertFalse(name, policy(name).isReadOnlySafe)
        }
        for ((tool, timeout) in listOf(
            policy("shizuku_shell") to 90_000L,
            policy("generate_image") to 720_000L,
            policy("workspace_shell") to 660_000L,
            policy("workspace_shell_output") to 660_000L,
            policy("external__slow", true) to 660_000L,
            policy("get_time_info", true) to 660_000L,
            policy("weather", true) to 660_000L,
        )) {
            assertEquals(tool.name, timeout, tool.timeoutMillis)
            assertFalse(tool.name, tool.isReadOnlySafe)
        }
        assertNull(policy("get_time_info").timeoutMillis)
    }

    @Test
    fun weatherOverlapsTimeAndDeviceReadsButPublishesInCallOrder() = runTest {
        val names = listOf("weather", "get_time_info", "get_device_info")
        val completed = mutableListOf<String>()
        val tools = names.mapIndexed { index, name ->
            Tool(name, "") {
                delay((names.size - index) * 100L)
                completed += name
                listOf(UIMessagePart.Text(name))
            }.withLocalExecutionPolicy().withChatExecutionPolicy(false)
        }
        val provider = scriptedProvider().apply {
            call(*names.map { it to "{}" }.toTypedArray())
            reply("done")
        }
        val request = AgentRequest(
            provider = provider, providerSetting = ProviderSetting.OpenAI(),
            messages = listOf(UIMessage.user("test")), tools = { tools },
        )
        val events = runAgent(request, object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) =
                StepRequest(messages, TextGenerationParams(model = Model(modelId = "m")))
        }).toList()
        assertEquals(300L, testScheduler.currentTime)
        assertEquals(names.reversed(), completed)
        val updates = events.filterIsInstance<AgentEvent.MessageUpdated>().map { event ->
            event.message.getTools().filter { it.isExecuted }.map { (it.output.single() as UIMessagePart.Text).text }
        }.distinct()
        assertEquals((0..names.size).map { names.take(it) }, updates)
    }

    @Test
    fun offloadAndRemindersPreserveOnlyOneLiveTimestampWithoutMutatingHistory() = runTest {
        val image = UIMessagePart.Image("file:///old.jpg")
        val old = UIMessage.user("old").copy(parts = listOf(image))
        val huge = UIMessagePart.Text("x".repeat(5000))
        val tool = UIMessagePart.Tool("id", "query", "{}", output = listOf(huge))
        val result = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool))
        val latest = UIMessage.user("now")
        val history = listOf(old, result, UIMessage.user("next"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("ok"))),
            latest, result.copy(id = Uuid.random()))
        suspend fun project(at: Clock) = prepareChatMessages(history, 0, at, { append("stable") }) {
            applyTimeReminder(it) + UIMessage.user("injected").copy(isSynthetic = true)
        }
        val request = project(clock)
        val system = request.first().toText()
        assertEquals(MessageRole.SYSTEM, request.first().role)
        assertEquals(system, project(Clock.offset(clock, Duration.ofMinutes(5))).first().toText())
        assertNotEquals(system, project(Clock.offset(clock, Duration.ofDays(1))).first().toText())
        assertFalse(Regex("""\d\d:\d\d""").containsMatchIn(system))
        assertTrue(request.single { it.id == old.id }.toText().contains("Historical image offloaded"))
        val compact = request.single { it.id == result.id }.parts.single() as UIMessagePart.Tool
        assertTrue((compact.output.single() as UIMessagePart.Text).text.contains("Tool output offloaded"))
        assertTrue(request.any { "<time_reminder>" in it.toText() })
        val stamped = request.single { "<current_local_time>" in it.toText() }
        assertEquals(latest.id, stamped.id)
        assertTrue(stamped.toText().contains("2026-12-28 10:07 (Mon, Asia/Shanghai, +08:00)"))
        assertEquals(listOf(image), old.parts)
        assertEquals(listOf(huge), (result.parts.single() as UIMessagePart.Tool).output)
        assertEquals("now", latest.toText())
    }

    @Test
    fun fastAlarmPersistsCompletedToolDeliversVoiceAndUsesSameZeroRoundTrace() = runTest {
        val initial = Conversation.ofId(Uuid.random())
        val store = FakeConversationStore()
        val session = ConversationSession(initial.id, initial, backgroundScope, store, {})
        session.initialize(load = { initial })
        val user = UIMessage.user("5分钟后叫我")
        val reply = CompletableDeferred<String?>()
        val queued = QueuedMessage(id = user.id, parts = user.parts, assistantOwned = true, reply = reply)
        val trace = latency.start(voice = true).also { it.enqueued(user.id) }
        fun driverState() = session.state.value.assistantState(session.replyMessageId.value, session.getJob() != null)
        fun digest() = orbReplyDigest(driverState(), clock.zone) { _, _ -> "approval" }
        lateinit var running: UIMessage
        var completedStage: OrbStage? = null
        var launches = 0
        val job = launch(start = CoroutineStart.LAZY) {
            session.update { it.copy(messageNodes = it.messageNodes + user.toMessageNode()) }
            session.flush()
            checkNotNull(session.tryRelativeAlarmTurn(queued, Assistant(), latency, clock = clock) {
                launches++
                running = session.state.value.currentMessages.last()
                assertEquals(MessageRole.ASSISTANT, running.role)
                assertNull(running.finishedAt)
                val tool = checkNotNull(driverState().currentOrbTool())
                assertNotNull(tool.startedAt)
                assertNull(tool.finishedAt)
                assertTrue(tool.output.isEmpty())
                assertEquals(OrbStage.TOOL_RUNNING, digest()?.stage)
                true
            })
            completedStage = digest()?.stage
            session.deliverTurnResult(queued, TurnResult.Finished(AgentFinishReason.Completed), MutableSharedFlow())
        }
        session.setJob(job, message = queued)
        job.join()
        assertEquals(1, launches)
        val history = checkNotNull(store.persisted).currentMessages
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), history.map { it.role })
        assertEquals(user, history.first())
        val message = history.last()
        assertEquals(0, message.stepCount)
        assertNotNull(message.finishedAt)
        val tool = message.parts.first() as UIMessagePart.Tool
        assertEquals("alarm_reminder", tool.toolName)
        assertTrue(tool.isExecuted && !tool.isPending && tool.finishedAt != null)
        assertTrue((tool.output.single() as UIMessagePart.Text).text.contains("trigger_at"))
        val confirmation = (message.parts.last() as UIMessagePart.Text).text
        assertEquals(confirmation, reply.await())
        assertEquals(running.id, message.id)
        val started = running.getTools().single()
        assertEquals(started.toolCallId, tool.toolCallId)
        assertEquals(started.startedAt, tool.startedAt)
        assertEquals(OrbStage.TOOL_DONE, completedStage)
        assertEquals(OrbReplyDigest.Kind.REPLY, digest()?.kind)
        assertFalse(trace.snapshot().finished)
        trace.firstAudio()
        trace.finish()
        val events = latency.snapshots().single().events
        assertTrue(events.any { "tool_start round=0 tool=alarm_reminder" in it })
        assertTrue(events.any { "tool_end round=0 tool=alarm_reminder" in it && "ok=true" in it })
        assertTrue(events.last().contains("turn_summary rounds=0 tools=[alarm_reminder]"))
        assertFalse(events.any { "llm_round" in it || user.toText() in it || confirmation in it })
    }

    @Test
    fun nonStandaloneOrAmbiguousInputFallsThroughWithoutTraceOrDispatch() = runTest {
        val initial = Conversation.ofId(Uuid.random())
        val session = ConversationSession(initial.id, initial, backgroundScope, FakeConversationStore(), {})
        session.initialize(load = { initial })
        val plain = QueuedMessage(parts = listOf(UIMessagePart.Text("5分钟后叫我")))
        val job = launch(start = CoroutineStart.LAZY) {
            for (queued in listOf(plain.copy(parts = plain.parts + UIMessagePart.Image("file:///photo.jpg")),
                plain.copy(isEditing = true), plain.copy(answer = false), plain.copy(queueHint = QueueHint.STEER_FALLBACK),
                plain.copy(parts = listOf(UIMessagePart.Text("你好"))),
                plain.copy(parts = listOf(UIMessagePart.Text("25小时后叫我"))),
                plain.copy(parts = listOf(UIMessagePart.Text("5分钟后叫我可以吗？"))),
                plain.copy(parts = listOf(UIMessagePart.Text("5分钟后叫我，然后查天气"))))) {
                val user = UIMessage(id = queued.id, role = MessageRole.USER, parts = queued.parts)
                session.update { it.copy(messageNodes = listOf(user.toMessageNode())) }
                assertNull(session.tryRelativeAlarmTurn(queued, Assistant(), latency) { error("unexpected dispatch") })
                assertEquals(listOf(user), session.state.value.currentMessages)
                assertNull(session.replyMessageId.value)
                assertTrue(session.steerGateOpen.value)
            }
        }
        session.setJob(job, message = plain)
        job.join()
        assertTrue(latency.snapshots().isEmpty())
    }

    @get:Rule val outputFolder = TemporaryFolder()
    private val stdout = "private-output-".padEnd(40_000, 'x')

    @Test
    fun truncatedShellSuccessConfirmsCompletion() = runTest {
        verifyTruncated("workspace_shell", """{"exitCode":0,"stdout":"$stdout","stderr":"","timedOut":false}""", true)
    }

    @Test
    fun truncatedShellFailureNeverConfirmsCompletion() = runTest {
        verifyTruncated("workspace_shell", """{"exitCode":1,"stdout":"$stdout","stderr":"","timedOut":false}""", false)
    }

    @Test
    fun truncatedShellTrailingExitCodeNeverConfirmsCompletion() = runTest {
        verifyTruncated("workspace_shell", """{"stdout":"$stdout","stderr":"","exitCode":1,"timedOut":false}""", false)
    }

    @Test
    fun truncatedShellTimeoutNeverConfirmsCompletion() = runTest {
        verifyTruncated("workspace_shell", """{"exitCode":0,"stdout":"$stdout","stderr":"","timedOut":true}""", false)
    }

    @Test
    fun truncatedLocalAndMcpErrorsKeepTheirOutcome() = runTest {
        verifyTruncated("shizuku_shell", """{"error":"denied","data":"$stdout"}""", false)
        verifyTruncated("demo__read", """{"data":"$stdout","error":"denied"}""", false)
        verifyTruncated("demo__read", "Failed to execute MCP tool: $stdout", false)
        verifyTruncated("demo__read", """{"data":"$stdout","error":null}""", true)
    }

    private suspend fun sdkParts(result: CallToolResult) = result.toToolOutput { UIMessagePart.Image("file:///test.png") }

    @Test
    fun sdkMultipleAndNonTextFailuresRetainTheProtocolFlag() = runTest {
        for (content in listOf(
            listOf(TextContent("first"), TextContent(stdout)),
            listOf(ImageContent(data = "", mimeType = "image/png")),
            listOf(AudioContent(data = "", mimeType = "audio/wav")),
        )) {
            val parts = sdkParts(CallToolResult(content = content, isError = true))
            val texts = parts.filterIsInstance<UIMessagePart.Text>()
            assertTrue(texts.isNotEmpty() && texts.all { it.metadata?.get(TOOL_OUTPUT_FAILED) == JsonPrimitive(true) })
            if (content.first() is ImageContent) assertTrue(parts.any { it is UIMessagePart.Image })
            verifyOutput("demo__read", parts, false)
        }
    }

    @Test
    fun sdkProtocolErrorSurvivesTruncation() = runTest {
        val result = CallToolResult(content = listOf(TextContent("quota exhausted: " + "x".repeat(40_000))), isError = true)
        verifyOutput("demo__read", sdkParts(result), false)
    }

    @Test
    fun sdkShortDiagnosticIsNotSuccess() = runTest {
        val result = CallToolResult(content = listOf(TextContent("""{"detail":"rate_limited"}""")), isError = true)
        verifyOutput("demo__read", sdkParts(result), false)
    }

    @Test
    fun sdkEmptyFailureCarriesItsOutcome() = runTest {
        val parts = sdkParts(CallToolResult(content = emptyList(), isError = true))
        assertTrue(parts.isNotEmpty())
        verifyOutput("demo__read", parts, false)
        assertEquals(JsonPrimitive(true), (parts.single() as UIMessagePart.Text).metadata?.get(TOOL_OUTPUT_FAILED))
    }

    @Test
    fun sdkSuccessFlagDoesNotOverridePayloadErrors() = runTest {
        for (flag in listOf(false, null)) {
            val clean = CallToolResult(content = listOf(TextContent("result: " + "x".repeat(40_000))), isError = flag)
            verifyOutput("demo__read", sdkParts(clean), true)
            val failed = CallToolResult(content = listOf(TextContent("""{"error":"denied"}""")), isError = flag)
            verifyOutput("demo__read", sdkParts(failed), false)
        }
    }

    private suspend fun verifyClock(
        name: String,
        action: String,
        fields: String,
        res: Int,
        argument: String = "",
        input: String? = null,
    ) {
        val payload = """{"note":"$stdout","prompt":"private-output",$fields}"""
        verifyOutput(name, listOf(UIMessagePart.Text(payload)), true, action, res, argument, input)
    }

    @Test
    fun overlongManagementResultsKeepLocalizedConfirmation() = runTest {
        for (name in listOf(ALARM_TOOL_NAME, SELF_WAKE_TOOL_NAME)) {
            verifyClock(name, "list", """"entries":[{"label":"$stdout"}]""", R.string.assistant_orb_tasks_listed)
            verifyClock(name, "cancel", """"cancelled":7""", R.string.assistant_orb_task_cancelled)
        }
        verifyClock(ALARM_TOOL_NAME, "open_system_alarms", """"status":"intent_sent"""", R.string.assistant_orb_clock_requested)
    }

    @Test
    fun overlongScheduledResultsKeepLocalizedConfirmation() = runTest {
        val scheduled = """"status":"scheduled","trigger_at":"2026-12-28T02:07:00Z","label":"$stdout""""
        verifyClock(SELF_WAKE_TOOL_NAME, "set", scheduled, R.string.assistant_orb_wake_done_at, "10:07",
            input = """{"action":"set","after_minutes":5,"reason":"check in"}""")
        verifyClock(SELF_WAKE_TOOL_NAME, "schedule", scheduled, R.string.assistant_orb_wake_done_at, "10:07",
            input = """{"action":"schedule","after_minutes":5,"reason":"check in"}""")
        verifyClock(ALARM_TOOL_NAME, "set", scheduled, R.string.assistant_orb_alarm_done_at, "10:07",
            input = """{"action":"set","target":"app"}""")
        verifyClock(ALARM_TOOL_NAME, "set", """$scheduled,"kind":"reminder"""", R.string.assistant_orb_reminder_done_at, "10:07",
            input = """{"action":"set","kind":"reminder"}""")
        suspend fun verifySystemClock(argsJson: String, res: Int, argument: String) {
            val args = Json.parseToJsonElement(argsJson).jsonObject
            val payload = setAlarm(args, TimeSpecResolver(clock), { true }, null) { error("unexpected app registration") }
            verifyOutput(
                ALARM_TOOL_NAME,
                listOf(UIMessagePart.Text(payload.toString())),
                true,
                args.getValue("action").jsonPrimitive.content,
                res,
                argument,
                argsJson,
            )
        }
        verifySystemClock("""{"action":"set","hour":7,"minute":1,"label":"$stdout"}""",
            R.string.assistant_orb_alarm_sent_at, "07:01")
        verifySystemClock("""{"action":"set_timer","delay_seconds":120,"label":"$stdout"}""",
            R.string.assistant_orb_timer_sent_minutes, "2")
        verifySystemClock("""{"action":"set","kind":"timer","delay_seconds":25,"label":"$stdout"}""",
            R.string.assistant_orb_timer_sent_seconds, "25")
    }

    @Test
    fun unverifiedClockResultsFailClosed() = runTest {
        for (payload in listOf("", "{", "{}", """{"entries":42}""", """{"note":"$stdout"}""", """{"entries":[],"note":"$stdout"""")) {
            verifyOutput(ALARM_TOOL_NAME, listOf(UIMessagePart.Text(payload)), false, "list")
        }
        verifyOutput(ALARM_TOOL_NAME, listOf(UIMessagePart.Text("""{"entries":[],"note":"$stdout"}""")), false, "set")
    }

    @Test
    fun skillReplayRejectionsAndPhoneFailuresSurviveCompaction() = runTest {
        for (status in listOf("blocked", "diverged", "error")) {
            verifyTruncated("skill_manager", """{"message":"$stdout","status":"$status"}""", false)
        }
        verifyTruncated("skill_manager", """{"message":"$stdout","status":"completed"}""", true)
        verifyTruncated("use_skill", stdout, true)
        verifyTruncated("phone_use", "tap failed: $stdout", false)
        verifyTruncated("phone_use", "tap done. $stdout", true)
    }

    private suspend fun verifyTruncated(name: String, payload: String, success: Boolean) =
        verifyOutput(name, listOf(UIMessagePart.Text(payload)), success)

    private suspend fun runTool(
        tool: Tool,
        input: String,
        user: UIMessage,
        trace: AssistantStageLatencyLogger.Turn,
        reason: String = "tool_calls",
    ): UIMessage {
        val provider = scriptedProvider().apply { call(tool.name to input, reason = reason) }
        val request = AgentRequest(
            provider = provider,
            providerSetting = ProviderSetting.OpenAI(),
            messages = listOf(user),
            tools = { listOf(tool).withToolLatency(trace) },
        )
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) =
                StepRequest(messages, TextGenerationParams(model = Model(modelId = "m")))

            override suspend fun shouldPause(message: UIMessage) = true
        }
        return (runAgent(request, hooks).toList().last() as AgentEvent.Finished).message
    }

    @Test
    fun agentTimeoutExceptionAndTruncatedWriteNeverConfirm() = runTest {
        for (name in listOf("use_skill", "weather", "workspace_write_file")) {
            val truncated = name == "workspace_write_file"
            val tool = Tool(name, "", timeoutMillis = 100L) {
                if (name == "weather") kotlinx.coroutines.awaitCancellation()
                error("execution failed")
            }.withChatExecutionPolicy(isMcp = false)
            val user = UIMessage.user("test")
            val trace = latency.start(voice = false).also { it.enqueued(user.id) }
            val reply = runTool(tool, "{}", user, trace, if (truncated) "length" else "tool_calls")
            val output = reply.getTools().single().output.single() as UIMessagePart.Text
            assertTrue("\"error\"" in output.text)
            if (name == "weather") assertTrue("tool timed out" in output.text)
            val projected = ContextOffloadPolicy.apply(listOf(reply) + List(4) { UIMessage.user("later") }).first()
            for (message in listOf(reply, Json.decodeFromString<UIMessage>(Json.encodeToString(projected)))) {
                val state = Conversation.ofId(Uuid.random()).copy(
                    messageNodes = listOf(user.toMessageNode(), message.toMessageNode()),
                ).assistantState(message.id, generating = true)
                assertEquals(OrbReplyDigest.Kind.ERROR, state.currentOrbTool()?.orbProgressKind())
                val bubble = orbReplyDigest(state, clock.zone) { _, _ -> "approval" }
                assertEquals(OrbReplyDigest.Kind.ERROR, bubble?.kind)
                bubble?.stage?.let { trace.bubbleVisible(it) }
            }
            trace.finish()
            val events = trace.snapshot().events
            assertFalse(events.any { "stage=tool_done" in it })
            val ends = events.filter { "event=tool_end" in it }
            if (truncated) assertTrue(ends.isEmpty()) else assertTrue(ends.single().endsWith("ok=false"))
        }
    }

    private suspend fun verifyOutput(
        name: String,
        parts: List<UIMessagePart>,
        success: Boolean,
        action: String? = null,
        res: Int? = null,
        argument: String = "",
        inputOverride: String? = null,
    ) {
        val input = inputOverride ?: if (action == null) "{}" else """{"action":"$action"}"""
        val context = object : ContextWrapper(null) {
            override fun getFilesDir() = outputFolder.root
        }
        val raw = Tool(name, "") { parts }
        val tool = raw.withOutputTruncation(context).withChatExecutionPolicy(isMcp = "__" in name)
        val user = UIMessage.user("private-prompt")
        val trace = latency.start(voice = false).also { it.enqueued(user.id) }
        val reply = runTool(tool, input, user, trace)
        val call = reply.getTools().single()
        val text = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        if (text.length > 32_768) {
            val preview = call.output.filterIsInstance<UIMessagePart.Text>().single()
            assertTrue(preview.text.startsWith("[Tool output truncated:") && preview.text.length < 32_768)
            assertTrue(preview.text.endsWith(text.take(4096)))
            assertEquals(JsonPrimitive(!success), preview.metadata?.get(TOOL_OUTPUT_FAILED))
        }

        fun digest(message: UIMessage): OrbReplyDigest? {
            val history = Conversation.ofId(Uuid.random()).copy(
                messageNodes = listOf(user.toMessageNode(), message.toMessageNode()),
            )
            val state = history.assistantState(message.id, generating = true)
            val current = requireNotNull(state.currentOrbTool())
            val expected = if (success) OrbReplyDigest.Kind.DONE else OrbReplyDigest.Kind.ERROR
            assertEquals(expected, current.orbProgressKind())
            val bubble = orbReplyDigest(state, clock.zone) { _, _ -> "approval" }
            if (success || action == null) assertEquals(expected, bubble?.kind)
            assertEquals(success, bubble?.stage == OrbStage.TOOL_DONE)
            if (success) assertNotNull(bubble?.stringRes)
            if (success && name == "demo__read") {
                assertEquals(R.string.assistant_orb_call_done, bubble?.stringRes)
                assertEquals("read", bubble?.text)
            }
            if (res != null) {
                assertEquals(res, bubble?.stringRes)
                assertEquals(argument, bubble?.text)
            }
            for (part in current.output.filterIsInstance<UIMessagePart.Text>()) {
                val metadata = part.metadata ?: continue
                val limit = if (SYSTEM_ALARM_RECEIPT in metadata) 1024 else 256
                assertTrue(metadata.toString().encodeToByteArray().size < limit)
                assertFalse("private-output" in metadata.toString())
                if (!success) assertEquals(setOf(TOOL_OUTPUT_FAILED), metadata.keys)
            }
            return bubble
        }
        val bubble = digest(reply)
        bubble?.stage?.let { trace.bubbleVisible(it) }
        trace.finish()
        val events = trace.snapshot().events
        assertFalse(events.any { "private-output" in it || user.toText() in it })
        assertEquals(success, events.any { "stage=tool_done" in it })
        assertTrue(events.single { "event=tool_end" in it }.endsWith("ok=$success"))
        assertEquals(!success, events.last().endsWith("confirm_visible_ms=-1"))
        val restored = Json.decodeFromString<UIMessage>(Json.encodeToString(reply))
        assertEquals(bubble, digest(restored))
        val rawReply = reply.copy(parts = listOf(call.copy(output = parts)))
        for (message in listOf(restored, rawReply)) {
            val original = digest(message)
            if (success || action == null) assertEquals(bubble, original)
            val offloaded = ContextOffloadPolicy.apply(listOf(message) + List(4) { UIMessage.user("later") }).first()
            if (text.length > 1200) assertNotEquals(message, offloaded)
            val projected = digest(Json.decodeFromString<UIMessage>(Json.encodeToString(offloaded)))
            if (success || action == null) assertEquals(bubble, projected)
        }
    }

    @Test
    fun approvalNeverChangesSiblingsOrAuthorizesAmbiguousIds() = runTest {
        val pending = UIMessagePart.Tool("", "review", "{}", approvalState = ToolApprovalState.Pending)
        val other = UIMessagePart.Tool("", "read", "{}")
        val done = other.copy(output = listOf(UIMessagePart.Text("done")))
        for (sibling in listOf(other, pending.copy(toolName = "another"))) {
            for (decision in listOf(ToolApprovalState.Approved, ToolApprovalState.Denied(), ToolApprovalState.Answered("ok"))) {
                val reply = UIMessage.assistant("").copy(parts = listOf(done, pending, sibling))
                val initial = Conversation.ofId(Uuid.random(), messages = listOf(reply.toMessageNode()))
                val session = ConversationSession(initial.id, initial, backgroundScope, FakeConversationStore(), {})
                session.initialize(load = { initial })
                var resumed = false
                session.launchToolApproval(
                    "", decision, MutableSharedFlow(), appInForeground = { true },
                    createJob = { _, block -> backgroundScope.launch(start = CoroutineStart.LAZY) { block() } },
                    initialize = {}, continueTurn = { resumed = true; TurnResult.Finished(AgentFinishReason.Completed) },
                    onFailure = { throw it },
                )
                session.getJob()?.join()
                val expected = if (sibling.isPending) pending else pending.copy(approvalState = decision)
                assertEquals(listOf(done, expected, sibling), session.state.value.currentMessages.single().parts)
                assertEquals(!sibling.isPending, resumed)
            }
        }
    }

    @Test
    fun dismissingOrbProgressDoesNotHideTheNextBlankIdCall() {
        val user = UIMessage.user("read")
        val first = UIMessagePart.Tool("", "search_files", "{}", startedAt = kotlin.time.Clock.System.now())
        fun progress(vararg calls: UIMessagePart.Tool): OrbReplyDigest {
            val reply = UIMessage.assistant("").copy(parts = calls.toList())
            val conversation = Conversation.ofId(Uuid.random(), messages = listOf(user.toMessageNode(), reply.toMessageNode()))
            val state = conversation.assistantState(reply.id, true)
            assertEquals(calls.last(), state.currentOrbTool())
            return checkNotNull(orbReplyDigest(state, clock.zone) { _, _ -> "approval" })
        }
        val dismissed = OrbReplyState(wasPill = true).dismiss(progress(first))
        assertNotNull(dismissed.active(progress(first, first.copy(input = """{"q":"next"}"""))))
    }

    private fun scriptedProvider() =
        object : Provider<ProviderSetting> {
            private val responses = ArrayDeque<List<StreamChunk>>()
            val generated = ArrayDeque<UIMessage>()
            private var seq = 0

            fun call(vararg calls: Pair<String, String>, reason: String = "tool_calls") {
                val chunks = buildList {
                    for ((name, input) in calls) {
                        val id = "call-${seq++}"
                        add(StreamChunk.ToolCallStart(id, name))
                        add(StreamChunk.ToolCallDelta(id, inputDelta = input))
                        add(StreamChunk.ToolCallEnd(id))
                    }
                    add(StreamChunk.Finish(reason))
                }
                responses += chunks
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
            ): TextGenerationResult = TextGenerationResult("step", params.model.modelId, generated.removeFirst())

            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> {
                val chunks = responses.removeFirst()
                return flow { chunks.forEach { emit(it) } }
            }
        }

    @Test
    fun truncatedSystemAlarmSurvivesApprovalAndOffload() = runTest {
        verifyAlarmResume()
    }

    @Test
    fun nonStreamingEmptyAlarmIdSurvivesApprovalWithEmptyRetryId() = runTest {
        verifyAlarmResume(retryId = "")
    }

    @Test
    fun nonStreamingEmptyAlarmIdSurvivesApprovalWithNewRetryId() = runTest {
        verifyAlarmResume(retryId = "retry")
    }

    @Test
    fun twoBlankIdAlarmsSurviveApprovalWithBlankRetries() = runTest {
        verifyAlarmResume(retryId = "", pair = true)
    }

    @Test
    fun twoBlankIdAlarmsSurviveApprovalWithFreshRetries() = runTest {
        verifyAlarmResume(retryId = "retry", pair = true)
    }

    private suspend fun verifyAlarmResume(retryId: String? = null, pair: Boolean = false) {
        val context = object : ContextWrapper(null) {
            override fun getFilesDir() = outputFolder.root
        }
        var now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
        val launches = mutableListOf<SystemClockIntent>()
        val provider = scriptedProvider()
        val label = "a".repeat(33_000)
        fun relative(name: String) = """{"action":"set","after_minutes":5,"label":"$name"}"""
        val labels = if (pair) listOf(label, "b".repeat(33_000)) else listOf(label)
        val inputs = labels.map(::relative)
        val input = inputs.first()
        val user = UIMessage.user("5分钟后叫我，并检查后台")
        val results = mutableListOf<UIMessagePart.Text>()
        val trace = latency.start(voice = false)

        suspend fun run(history: List<UIMessage>): AgentEvent.Finished {
            val alarm = buildAlarmTool(context, clockProvider = { now }) { launches.add(it) }
            // Observe the actual duplicate response before the wrapper truncates its label again.
            val observed = alarm.copy(execute = { args ->
                alarm.execute(args).also { results += it.single() as UIMessagePart.Text }
            }).withLocalExecutionPolicy().withOutputTruncation(context).withChatExecutionPolicy(false)
            val shell = Tool("shizuku_shell", "shell", needsApproval = { true }) { listOf(UIMessagePart.Text("ok")) }
            val tools = TurnToolSet(
                selection = ToolSelectionResult(listOf(alarm.name, shell.name), ToolInjectionMode.ROUTER),
                allTools = listOf(observed, shell), availableSpecs = emptyList(),
                onInjected = { _, _, _ -> }, onRequested = { _, _, _ -> },
            )
            tools.restoreTurnState(history)
            val request = AgentRequest(
                provider = provider, providerSetting = ProviderSetting.OpenAI(),
                messages = history, tools = { tools.tools.withToolLatency(trace) }, stream = retryId == null,
            )
            return runAgent(request, object : AgentHooks {
                override suspend fun prepareStep(messages: List<UIMessage>) =
                    StepRequest(messages, TextGenerationParams(model = Model(modelId = "m")))
            }).toList().last() as AgentEvent.Finished
        }

        if (retryId == null) {
            provider.call(ALARM_TOOL_NAME to input)
            provider.call("shizuku_shell" to "{}", ALARM_TOOL_NAME to input)
            provider.reply("完成")
        } else {
            val alarms = inputs.map { UIMessagePart.Tool("", ALARM_TOOL_NAME, it) }
            val shell = UIMessagePart.Tool("approval", "shizuku_shell", "{}")
            val retries = alarms.mapIndexed { index, alarm ->
                alarm.copy(toolCallId = if (index == 0 || retryId.isEmpty()) retryId else "$retryId-$index")
            }
            provider.generated += UIMessage(role = MessageRole.ASSISTANT, parts = alarms)
            provider.generated += UIMessage(role = MessageRole.ASSISTANT, parts = listOf(shell) + retries)
            provider.generated += UIMessage.assistant("完成")
        }
        val paused = run(listOf(user))
        assertTrue(paused.reason is AgentFinishReason.AwaitingApproval)
        assertEquals(labels.size, launches.size)
        launches.forEachIndexed { index, intent ->
            assertEquals(AlarmClock.ACTION_SET_ALARM, intent.action)
            assertEquals(0, intent.numbers[AlarmClock.EXTRA_HOUR])
            assertEquals(14, intent.numbers[AlarmClock.EXTRA_MINUTES])
            assertTrue(intent.label == labels[index])
        }
        val history = Json.decodeFromString<List<UIMessage>>(Json.encodeToString(listOf(user, paused.message)))
        // Age the results past the four recent messages, then resume the original branch.
        val projected = ContextOffloadPolicy.apply(history + List(4) { UIMessage.user("later") }).take(history.size)
        fun preview(message: UIMessage, index: Int) = (message.parts[index] as UIMessagePart.Tool).output.single() as UIMessagePart.Text
        for (index in inputs.indices) {
            val truncated = preview(history.last(), index)
            assertTrue(truncated.text.startsWith("[Tool output truncated:"))
            val metadata = requireNotNull(truncated.metadata)
            assertTrue(metadata.toString().encodeToByteArray().size < 1024)
            val offloaded = preview(projected.last(), index)
            assertTrue(offloaded.text.startsWith("[Tool output offloaded:"))
            val rebound = requireNotNull(offloaded.metadata)
            assertEquals(metadata - TOOL_PREVIEW_SHA256, rebound - TOOL_PREVIEW_SHA256)
            assertNotEquals(metadata.getValue(TOOL_PREVIEW_SHA256), rebound.getValue(TOOL_PREVIEW_SHA256))
        }
        val approved = projected.last().copy(parts = projected.last().parts.map {
            if (it is UIMessagePart.Tool && it.isPending) it.copy(approvalState = ToolApprovalState.Approved) else it
        })
        now = Clock.fixed(Instant.parse("2026-12-28T16:13:01Z"), clock.zone)
        val finished = run(listOf(projected.first(), approved))
        assertEquals(AgentFinishReason.Completed, finished.reason)
        val slots = history.last().getTools().take(labels.size)
        assertEquals(slots, paused.message.getTools().take(labels.size))
        val persistedLabels = slots.map { it.inputAsJson().jsonObject.getValue("label").jsonPrimitive.content.first() }
        assertEquals("persisted slots: $persistedLabels", List(labels.size) { 14 }, launches.map { it.numbers[AlarmClock.EXTRA_MINUTES] })
        assertEquals(2 * labels.size, results.size)
        val events = trace.snapshot().events.filter { "event=tool_end" in it && "tool=$ALARM_TOOL_NAME" in it }
        assertEquals(results.size, events.size)
        assertTrue(events.all { it.endsWith("ok=true") })
        for (index in inputs.indices) {
            assertTrue(slots[index].input == inputs[index])
            val receipt = requireNotNull(preview(projected.last(), index).metadata)
            assertNotNull(SystemAlarmReceipt.restore(Json.parseToJsonElement(inputs[index]).jsonObject, receipt))
            val retry = Json.parseToJsonElement(results[labels.size + index].text).jsonObject
            assertEquals(JsonPrimitive(true), retry["deduplicated"])
            assertEquals(JsonPrimitive("2026-12-29T00:14"), retry["scheduled_local_time"])
            assertTrue(retry["label"]?.jsonPrimitive?.content == labels[index])
            assertEquals(receipt, preview(finished.message, index).metadata)
            assertTrue(finished.message.getTools()[index].input == inputs[index])
            val duplicate = finished.message.getTools().takeLast(labels.size)[index]
            assertTrue(duplicate.input == inputs[index])
            val metadata = requireNotNull((duplicate.output.single() as UIMessagePart.Text).metadata)
            assertEquals(JsonPrimitive(false), metadata[TOOL_OUTPUT_FAILED])
            assertEquals(JsonPrimitive(true), metadata.getValue(SYSTEM_ALARM_RECEIPT).jsonObject["deduplicated"])
        }
        if (retryId != null) return

        provider.call(ALARM_TOOL_NAME to relative(label.dropLast(1) + "b"))
        provider.reply("另设一个")
        run(listOf(projected.first(), approved))
        assertEquals(2, launches.size)
        assertTrue(launches.last().label == label.dropLast(1) + "b")
        provider.call(ALARM_TOOL_NAME to input)
        provider.reply("新的闹钟")
        run(listOf(user, finished.message, UIMessage.user("再来一个")))
        assertEquals(3, launches.size)
        assertTrue(launches.last().label == label)
    }

    @Test
    fun systemAlarmDeduplicationSurvivesApprovalContextRebuildAndResetsOnNewUserTurn() = runTest {
        var now = Clock.fixed(Instant.parse("2026-12-28T16:08:30Z"), clock.zone)
        val launches = mutableListOf<SystemClockIntent>()
        val shellRuns = mutableListOf<String>()
        val selectionState = ToolSelectionSessionState()
        val specs = listOf(
            BuiltInToolRouting.specByName.getValue(ALARM_TOOL_NAME).copy(core = true),
            ToolRoutingSpec(name = "shizuku_shell", domain = "shell", core = true),
        )
        val provider = scriptedProvider()

        suspend fun executeTurn(
            conversation: Conversation,
            regenerateNodeId: Uuid? = null,
        ): Pair<Conversation, AgentEvent.Finished> {
            val target = replyTargetOf(conversation, regenerateNodeId)
            val snapshot = checkNotNull(ConversationToolSelectionExtractor.extract(conversation, emptySet()))
            val freshTools = listOf(
                buildAlarmTool(ContextWrapper(null), conversation.id, clockProvider = { now }) {
                    launches += it
                    true
                }.withLocalExecutionPolicy().withChatExecutionPolicy(false),
                Tool(
                    name = "shizuku_shell",
                    description = "shell",
                    needsApproval = { true },
                    execute = {
                        shellRuns += "ran"
                        listOf(UIMessagePart.Text("ok"))
                    },
                ).withLocalExecutionPolicy().withChatExecutionPolicy(false),
            )
            val selection = selectionState.select(
                conversation.id.toString(),
                ToolSelectionInput(
                    userMessageId = snapshot.userMessageId,
                    userText = snapshot.userText,
                    availableSpecs = specs,
                    stickyToolNames = snapshot.stickyToolNames,
                    usedToolNames = snapshot.usedToolNames,
                    forcedToolNames = snapshot.forcedToolNames,
                ),
            )
            val toolSet = TurnToolSet(
                selection = selection,
                allTools = freshTools,
                availableSpecs = specs,
                onInjected = { names, declared, selfHealed ->
                    selectionState.recordInjected(conversation.id.toString(), snapshot.userMessageId, names, declared, selfHealed)
                },
                onRequested = { _, _, _ -> },
            )
            toolSet.restoreTurnState(target.history)
            val trace = AssistantStageLatencyLogger(clockMs = { 42L }, log = { _, _ -> }).start(voice = false)
            val hooks = object : AgentHooks {
                override suspend fun prepareStep(messages: List<UIMessage>): StepRequest {
                    val prepared = prepareChatMessages(messages, 0, now, { append("system") }, toolSet = toolSet) { it }
                    return StepRequest(prepared, TextGenerationParams(model = Model(modelId = "m")))
                }
            }
            val finished = runAgent(
                AgentRequest(
                    provider = provider,
                    providerSetting = ProviderSetting.OpenAI(),
                    messages = target.history,
                    tools = { toolSet.tools.map(trace::instrument) },
                ),
                hooks,
            ).toList().last() as AgentEvent.Finished
            return conversation.upsertMessage(target.nodeId, finished.message) to finished
        }

        val firstUser = UIMessage.user("5分钟后叫我，并检查后台")
        var conversation = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(firstUser.toMessageNode()))

        // Step 1 sends rounded relative alarm (00:08:30 + 5m -> 00:14); Step 2 pauses with shizuku_shell + queued retry.
        provider.call(ALARM_TOOL_NAME to """{"action":"set","after_minutes":5}""")
        provider.call(
            "shizuku_shell" to "{}",
            ALARM_TOOL_NAME to """{"action":"set","delay_seconds":300}""",
        )
        val (pausedConv, waiting) = executeTurn(conversation)
        assertTrue(waiting.reason is AgentFinishReason.AwaitingApproval)
        assertEquals(1, launches.size)
        assertTrue(shellRuns.isEmpty())

        // User approves pending tool; turn resumes with a freshly rebuilt TurnToolSet and AlarmTool across minute boundary.
        val approvedMessage = waiting.message.copy(
            parts = waiting.message.parts.map { part ->
                if (part is UIMessagePart.Tool && part.isPending) {
                    part.copy(approvalState = ToolApprovalState.Approved)
                } else {
                    part
                }
            },
        )
        conversation = pausedConv.upsertMessage(pausedConv.messageNodes.last().id, approvedMessage)
        // Resume after raw target minute 00:13 has already arrived while rounded 00:14 is still pending.
        now = Clock.fixed(Instant.parse("2026-12-28T16:13:01Z"), clock.zone)
        provider.call(
            ALARM_TOOL_NAME to """{"action":"set","after_minutes":5}""",
            ALARM_TOOL_NAME to """{"action":"set","hour":0,"minute":13}""",
        )
        provider.reply("已设好闹钟")
        val (completedConv, finished) = executeTurn(conversation)
        conversation = completedConv
        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("ran"), shellRuns)
        assertEquals(1, launches.size)

        val alarmOutputs = finished.message.getTools()
            .filter { it.toolName == ALARM_TOOL_NAME }
            .map { Json.parseToJsonElement((it.output.single() as UIMessagePart.Text).text).jsonObject }
        assertEquals(4, alarmOutputs.size)
        assertFalse("deduplicated" in alarmOutputs[0])
        for (retryOutput in alarmOutputs.drop(1)) {
            assertEquals(JsonPrimitive(true), retryOutput["deduplicated"])
            assertEquals(alarmOutputs[0]["trigger_at"], retryOutput["trigger_at"])
            assertEquals("2026-12-29T00:14", retryOutput.getValue("scheduled_local_time").jsonPrimitive.content)
        }

        // Regenerating that assistant reply is a fresh attempt and must NOT inherit the old branch's alarm.
        val firstReplyNodeId = conversation.messageNodes.last().id
        provider.call(ALARM_TOOL_NAME to """{"action":"set","after_minutes":5}""")
        provider.reply("重新生成完成")
        val (_, regenerated) = executeTurn(conversation, regenerateNodeId = firstReplyNodeId)
        assertEquals(AgentFinishReason.Completed, regenerated.reason)
        assertEquals(2, launches.size)

        // A new user turn must allow scheduling the same relative alarm again.
        val secondUser = UIMessage.user("再定一个5分钟后的闹钟")
        conversation = conversation.copy(messageNodes = conversation.messageNodes + secondUser.toMessageNode())
        provider.call(ALARM_TOOL_NAME to """{"action":"set","after_minutes":5}""")
        provider.reply("新的闹钟也设好了")
        val (_, secondFinished) = executeTurn(conversation)
        assertEquals(AgentFinishReason.Completed, secondFinished.reason)
        assertEquals(3, launches.size)
        val secondTurnAlarm = secondFinished.message.getTools().single()
        val secondJson = Json.parseToJsonElement((secondTurnAlarm.output.single() as UIMessagePart.Text).text).jsonObject
        assertFalse("deduplicated" in secondJson)
    }
}