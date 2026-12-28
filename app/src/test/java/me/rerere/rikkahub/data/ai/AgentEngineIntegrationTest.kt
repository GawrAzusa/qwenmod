package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.AssistantStageLatencyLogger
import me.rerere.rikkahub.data.ai.tools.local.RelativeAlarmFastPath
import me.rerere.rikkahub.data.ai.tools.local.withLocalExecutionPolicy
import me.rerere.rikkahub.data.ai.transformers.applyTimeReminder
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.FakeConversationStore
import me.rerere.rikkahub.service.QueueHint
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.service.TurnResult
import me.rerere.rikkahub.service.deliverTurnResult
import me.rerere.rikkahub.service.tryRelativeAlarmTurn
import me.rerere.rikkahub.ui.assistant.AssistantPhase
import me.rerere.rikkahub.ui.assistant.GeminiAssistantUiState
import me.rerere.rikkahub.ui.assistant.OrbReplyDigest
import me.rerere.rikkahub.ui.assistant.orbReplyDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.uuid.Uuid

class AgentEngineIntegrationTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-28T02:07:00Z"), ZoneId.of("Asia/Shanghai"))
    private val latency = AssistantStageLatencyLogger(clockMs = { 42L }, log = { _, _ -> })

    @Test
    fun executionPoliciesSurviveInstrumentationAndDoNotTrustRemoteNames() {
        val trace = latency.start(voice = false)
        fun policy(name: String, mcp: Boolean = false): Tool {
            val tool = Tool(name, "") { emptyList() }.withLocalExecutionPolicy().withChatExecutionPolicy(mcp)
            return trace.instrument(tool)
        }
        for (name in listOf("get_time_info", "get_device_info", "calendar_query", "search_web", "memory_search")) {
            assertTrue(name, policy(name).readOnly)
        }
        for (name in listOf("alarm_reminder", "phone_use", "calendar", "calendar_create", "calendar_update",
            "calendar_delete", "weather", "workspace_read_file", "unknown")) {
            assertFalse(name, policy(name).readOnly)
        }
        for (name in listOf("workspace_write_file", "workspace_edit_file", "memory_write", "memory_str_replace")) {
            assertTrue(name, policy(name).rejectOnTruncatedOutput)
            assertFalse(name, policy(name).readOnly)
        }
        for (tool in listOf(policy("workspace_shell"), policy("workspace_shell_output"),
            policy("external__slow", true), policy("get_time_info", true))) {
            assertEquals(tool.name, 0L, tool.timeoutMillis)
            assertFalse(tool.name, tool.readOnly)
        }
        assertNull(policy("get_time_info").timeoutMillis)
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
        var launches = 0
        val job = launch(start = CoroutineStart.LAZY) {
            session.update { it.copy(messageNodes = it.messageNodes + user.toMessageNode()) }
            session.flush()
            checkNotNull(session.tryRelativeAlarmTurn(queued, Assistant(), latency) { command ->
                RelativeAlarmFastPath.tryExecute(command, clock) { launches++; true }
            })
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
        val streaming = GeminiAssistantUiState(phase = AssistantPhase.STREAMING, userMessageId = user.id, reply = message.parts)
        fun digest(state: GeminiAssistantUiState) = orbReplyDigest(state, clock.zone) { _, _ -> "approval" }
        assertEquals(OrbReplyDigest.Kind.DONE, digest(streaming)?.kind)
        assertEquals(OrbReplyDigest.Kind.REPLY, digest(streaming.copy(phase = AssistantPhase.IDLE))?.kind)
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
                plain.copy(parts = listOf(UIMessagePart.Text("5分钟后叫我可以吗？"))),
                plain.copy(parts = listOf(UIMessagePart.Text("5分钟后叫我，然后查天气"))))) {
                val user = UIMessage(id = queued.id, role = MessageRole.USER, parts = queued.parts)
                session.update { it.copy(messageNodes = listOf(user.toMessageNode())) }
                assertNull(session.tryRelativeAlarmTurn(queued, Assistant(), latency) { error("unexpected dispatch") })
                assertTrue(session.steerGateOpen.value)
            }
        }
        session.setJob(job, message = plain)
        job.join()
        assertTrue(latency.snapshots().isEmpty())
    }
}
