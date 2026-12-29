package me.rerere.rikkahub.ui.assistant

import java.time.Clock
import java.time.ZoneId
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantStageLatencyLogger
import me.rerere.rikkahub.assistant.OrbStage
import me.rerere.rikkahub.data.ai.tools.local.TimeSpecResolver
import me.rerere.rikkahub.data.ai.tools.local.setAlarm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantOrbToolProgressTest {
    private val tool = UIMessagePart.Tool(
        "call", "alarm_reminder", """{"action":"set","after_minutes":5,"target":"app"}""",
        startedAt = Instant.fromEpochMilliseconds(1),
    )
    private val done = tool.copy(output = listOf(UIMessagePart.Text(
        """{"id":1,"trigger_at":"2026-01-01T11:55:00Z","label":"wake","kind":"alarm"}""",
    )))
    private val running = GeminiAssistantUiState(
        phase = AssistantPhase.STREAMING, userMessageId = Uuid.random(), reply = listOf(tool),
    )
    private val completed = running.copy(reply = listOf(done))
    private val final = completed.copy(phase = AssistantPhase.IDLE, reply = listOf(done, UIMessagePart.Text("**Done**")))
    private fun digest(state: GeminiAssistantUiState) = orbReplyDigest(state, ZoneId.of("Asia/Shanghai")) { _, _ -> "approval" }
    private fun OrbReplyState.step(state: GeminiAssistantUiState, pill: Boolean = true) = advance(pill, state, digest(state))

    @Test
    fun realClockResultsDistinguishRequestsFromConfirmedSchedules() {
        val clock = Clock.fixed(java.time.Instant.parse("2026-12-28T00:00:00Z"), ZoneId.of("Asia/Shanghai"))
        fun verify(input: String, progress: Int, completion: Int, argument: String) {
            val args = Json.parseToJsonElement(input).jsonObject
            val payload = setAlarm(args, TimeSpecResolver(clock), { true }, null) { buildJsonObject { put("id", 1) } }
            val call = tool.copy(input = input)
            val executed = call.copy(output = listOf(UIMessagePart.Text(payload.toString())))
            val result = requireNotNull(digest(running.copy(reply = listOf(executed))))
            assertEquals(OrbReplyDigest.Kind.DONE, result.kind)
            assertEquals(completion, result.stringRes)
            assertEquals(argument, result.text)
            assertEquals(progress, digest(running.copy(reply = listOf(call)))?.stringRes)
        }
        verify("""{"action":"set_timer","delay_seconds":30}""", R.string.assistant_orb_timer,
            R.string.assistant_orb_timer_sent_seconds, "30")
        verify("""{"action":"set","kind":"timer","after_minutes":5}""", R.string.assistant_orb_timer,
            R.string.assistant_orb_timer_sent_minutes, "5")
        verify("""{"action":"set","target":"system_clock","hour":9,"minute":15}""", R.string.assistant_orb_alarm_at,
            R.string.assistant_orb_alarm_sent_at, "09:15")
        verify("""{"action":"set","target":"app","hour":9,"minute":15}""", R.string.assistant_orb_alarm_at,
            R.string.assistant_orb_alarm_done_at, "09:15")
        verify("""{"action":"set","kind":"reminder","hour":9,"minute":15}""", R.string.assistant_orb_reminder,
            R.string.assistant_orb_reminder_done_at, "09:15")
    }

    @Test
    fun runningToConfirmedToFinalUsesDistinctStableKeys() {
        val start = requireNotNull(digest(running))
        val confirm = requireNotNull(digest(completed))
        assertEquals(R.string.assistant_orb_alarm_minutes, start.stringRes)
        assertEquals("5", start.text)
        assertEquals(R.string.assistant_orb_alarm_done_at, confirm.stringRes)
        assertEquals("19:55", confirm.text)
        assertNotEquals(start.key, confirm.key)
        assertEquals(confirm, digest(completed.copy(reply = listOf(done, UIMessagePart.Text("partial")))))
        assertEquals(confirm, digest(completed.copy(phase = AssistantPhase.IDLE)))
        assertEquals("Done", digest(final)?.text)
        assertNotEquals(confirm.key, digest(final)?.key)
    }

    @Test
    fun swipeAndExpandedBaselineSuppressOnlySeenFeedback() {
        val start = requireNotNull(digest(running))
        val confirm = requireNotNull(digest(completed))
        val dismissed = OrbReplyState().step(running).dismiss(start)
        assertNull(dismissed.step(running).active(start))
        assertEquals(confirm, dismissed.step(completed).active(confirm))
        assertEquals(digest(final), dismissed.step(final).active(digest(final)))
        val hidden = dismissed.step(completed).dismiss(confirm)
        assertNull(hidden.step(completed).active(confirm))
        assertNull(hidden.step(completed.copy(phase = AssistantPhase.IDLE)).active(confirm))
        assertNull(hidden.step(completed, false).step(completed).active(confirm))
        val next = completed.copy(userMessageId = Uuid.random())
        assertEquals(digest(next), hidden.step(next).active(digest(next)))
        val expanded = OrbReplyState().step(running, false)
        assertNull(expanded.step(running).active(start))
        assertEquals(confirm, expanded.step(completed).active(confirm))
    }

    @Test
    fun approvalWinsAndUnstartedDeniedOrFailedToolsNeverConfirm() {
        val pending = tool.copy(approvalState = ToolApprovalState.Pending)
        assertEquals("approval", digest(completed.copy(pendingTools = listOf(pending)))?.text)
        assertNull(digest(running.copy(reply = listOf(tool.copy(startedAt = null)))))
        assertNull(digest(running.copy(reply = listOf(done.copy(approvalState = ToolApprovalState.Denied())))))
        for (bad in listOf("{}", "invalid", "[]", """{"error":"no","label":"bad"}""",
            """{"success":false,"label":"bad"}""", """{"entries":[]}""", """{"cancelled":1}""")) {
            assertNull(bad, digest(running.copy(reply = listOf(tool.copy(output = listOf(UIMessagePart.Text(bad)))))))
        }
        assertNull(digest(running.copy(reply = listOf(done.copy(input = """{"action":"list"}""")))))
    }

    @Test
    fun ordinaryAndManagementCallsShowLocalizedCompletionBeforeFinalReply() {
        fun verify(name: String, action: String, payload: String) {
            val call = tool.copy(toolName = name, input = """{"action":"$action"}""")
            val start = requireNotNull(digest(running.copy(reply = listOf(call))))
            val executed = call.copy(output = listOf(UIMessagePart.Text(payload)))
            val finish = digest(running.copy(reply = listOf(executed)))
            assertEquals(name, OrbReplyDigest.Kind.RUNNING, start.kind)
            assertEquals(name, OrbReplyDigest.Kind.DONE, finish?.kind)
            assertNotEquals(start.key, finish?.key)
            assertNotEquals(null, finish?.stringRes)
            assertNotEquals(start.stringRes, finish?.stringRes)
        }
        verify("get_time_info", "now", """{"time":"12:00"}""")
        verify("search_web", "search", """{"results":[]}""")
        verify("use_skill", "read", "instructions")
        for (name in listOf("alarm_reminder", "schedule_self_wake")) {
            verify(name, "list", """{"entries":[]}""")
            verify(name, "cancel", """{"cancelled":7}""")
        }
        verify("alarm_reminder", "open_system_alarms", """{"status":"intent_sent"}""")
    }

    @Test
    fun failedCancelledOrDeniedCallsNeverShowSuccessEvenAfterAnotherResult() {
        val call = tool.copy(toolCallId = "new", toolName = "search_web", input = "{}")
        for (payload in listOf("""{"status":"error"}""", """{"status":"cancelled"}""", """{"status":"denied"}""",
            """{"ok":false}""", """{"success":false}""", """{"error":"failed"}""", """{"cancelled":true}""")) {
            val failed = call.copy(output = listOf(UIMessagePart.Text("partial"), UIMessagePart.Text(payload)))
            assertEquals(payload, OrbReplyDigest.Kind.ERROR, digest(running.copy(reply = listOf(failed)))?.kind)
            val list = tool.copy(input = """{"action":"list"}""", output = listOf(UIMessagePart.Text(payload)))
            assertEquals(payload, OrbReplyDigest.Kind.ERROR, digest(running.copy(reply = listOf(list)))?.kind)
        }
        val denied = call.copy(approvalState = ToolApprovalState.Denied(), output = listOf(UIMessagePart.Text("denied")))
        assertNotEquals(OrbReplyDigest.Kind.DONE, digest(running.copy(reply = listOf(done, denied)))?.kind)
    }

    private suspend fun verifyOutcome(name: String, payload: String, success: Boolean) {
        val trace = AssistantStageLatencyLogger({ 1L }) { _, _ -> }.start(voice = false)
        val instrumented = trace.instrument(Tool(name, "") { listOf(UIMessagePart.Text(payload)) })
        val call = tool.copy(toolName = name, input = "{}", output = instrumented.execute(buildJsonObject {}))
        val bubble = requireNotNull(digest(running.copy(reply = listOf(call))))
        bubble.stage?.let { trace.bubbleVisible(it) }
        trace.finish()
        val events = trace.snapshot().events
        assertEquals(payload, listOf(success, success, success, success), listOf(
            bubble.kind == OrbReplyDigest.Kind.DONE,
            bubble.stage == OrbStage.TOOL_DONE,
            events.any { "stage=tool_done" in it },
            events.single { "event=tool_end" in it }.endsWith("ok=true"),
        ))
        if (!success) {
            assertEquals(OrbReplyDigest.Kind.ERROR, bubble.kind)
            assertEquals(R.string.assistant_orb_call_failed, bubble.stringRes)
            assertTrue(events.last().endsWith("confirm_visible_ms=-1"))
            assertTrue(events.single { "event=tool_end" in it }.endsWith("ok=false"))
        }
    }

    @Test
    fun phoneRejectionsNeverConfirmOrLogSuccess() = runTest {
        for (failure in listOf(
            "tap failed: the system rejected it. Observe the screen and try another way.",
            "press back failed: the system rejected it. Observe the screen and try another way.",
            "click (touch fallback) failed: the system rejected it. Observe the screen and try another way.",
            "scroll_forward failed: element 2 (ListView) did not accept the accessibility action. Try 'scroll'.",
            "Phone Use is not enabled. Ask the user to turn on accessibility.",
            "The background floating window is turned off, so the user cannot watch or stop you.",
            "Permission denied: missing access",
        )) verifyOutcome("phone_use", failure, false)
        verifyOutcome("phone_use", "tap done.\nScreen text: tap failed: the system rejected it.", true)
    }

    @Test
    fun workspaceTimeoutsAndShellFailuresNeverConfirmOrLogSuccess() = runTest {
        verifyOutcome("workspace_shell", """{"exitCode":0,"stdout":"","stderr":"","timedOut":true}""", false)
        verifyOutcome("workspace_shell", """{"exitCode":1,"stdout":"","stderr":"","timedOut":false}""", false)
        verifyOutcome("workspace_shell_output", """{"status":"exited","exitCode":2,"output":""}""", false)
        verifyOutcome("shizuku_shell", """{"batch":true,"results":[{"exit_code":0},{"timed_out":true}]}""", false)
        verifyOutcome("workspace_shell", """{"exitCode":0,"stderr":"warning","timedOut":false}""", true)
        verifyOutcome("workspace_shell_kill", """{"status":"killed","exitCode":137}""", true)
        verifyOutcome("workspace_read_file", """{"path":"a","text":"Error: exitCode 1"}""", true)
    }

    @Test
    fun structuredAndPlainFailuresAgreeAcrossOrbAndTrace() = runTest {
        for (field in listOf("isError", "is_error", "timedOut", "timed_out", "cancelled", "denied")) {
            verifyOutcome("other", """{"$field":true}""", false)
        }
        for (status in listOf("error", "failed", "denied", "cancelled", "timeout", "timed_out")) {
            verifyOutcome("other", """{"status":"$status"}""", false)
        }
        for (failure in listOf(
            "Error: inaccessible", "Tool execution timed out", "Tool call failed: unavailable",
            "Failed to execute MCP tool: missing", """{"error":"工具执行超时 (tool timed out)。"}""",
            """{"ok":false}""", """{"success":false}""", """{"error":{"code":1}}""",
        )) verifyOutcome("other", failure, false)
        verifyOutcome("virtual_screen", "REFUSED: user has not enabled virtual screen", false)
        verifyOutcome("request_tools", "未补入任何工具：请求的工具可能已在本轮注入、名称不匹配或属于不可用工具。", false)
        verifyOutcome("generate_image", "请先在设置「媒体生成 / 助手默认绘图模型」中配置绘图供应商、密钥和图片模型。", false)
        verifyOutcome("other", """{"error":null,"isError":false,"info":{"error":"old"}}""", true)
        verifyOutcome("other", """{"error":"  ","results":[{"error":"example"}]}""", true)
    }

    @Test
    fun pendingOrDeniedCallsNeverResurfaceAnEarlierConfirmation() {
        for (approval in listOf(ToolApprovalState.Pending, ToolApprovalState.Denied(), ToolApprovalState.Answered("no"))) {
            val call = tool.copy(toolCallId = "new", startedAt = null, approvalState = approval)
            assertNull(digest(running.copy(reply = listOf(done, call)))?.stage)
            assertNull(digest(running.copy(reply = listOf(call.copy(output = done.output))))?.stage)
        }
    }

    @Test
    fun sameStageDoesNotReplayAcrossGapsButNewCallDoes() {
        val first = requireNotNull(digest(running))
        val gap = running.copy(reply = emptyList())
        val hidden = OrbReplyState().step(running).dismiss(first).step(gap)
        assertNull(hidden.step(running).active(first))
        val next = running.copy(reply = listOf(done, tool.copy(toolCallId = "second")))
        assertNotEquals(first.key, digest(next)?.key)
        assertEquals(digest(next), hidden.step(next).active(digest(next)))
        val confirmed = requireNotNull(digest(completed))
        val dismissed = hidden.step(completed).dismiss(confirmed).step(gap)
        assertNull(dismissed.step(completed).active(confirmed))
        assertEquals(digest(final), dismissed.step(final).active(digest(final)))
    }

    @Test
    fun confirmsOnlyTheReturnedTimeAndDropsPreToolCommentary() {
        fun result(json: String, input: String = tool.input) = digest(completed.copy(
            reply = listOf(tool.copy(input = input, output = listOf(UIMessagePart.Text(json)))),
        ))
        fun timer(seconds: Int): OrbReplyDigest? {
            val input = """{"action":"set","kind":"timer","delay_seconds":$seconds}"""
            val time = TimeSpecResolver(Clock.fixed(java.time.Instant.parse("2026-12-28T00:00:00Z"), ZoneId.of("UTC")))
            val raw = setAlarm(Json.parseToJsonElement(input).jsonObject, time, { true }, null) { error("app timer") }
            return result(raw.toString(), input)
        }
        assertEquals("3", timer(180)?.text)
        assertEquals(R.string.assistant_orb_timer_sent_seconds, timer(25)?.stringRes)
        assertEquals(R.string.assistant_orb_reminder_done, result(
            """{"label":"x","kind":"reminder"}""", """{"action":"set","kind":"reminder"}""",
        )?.stringRes)
        assertNull(result("""{"ok":false,"trigger_at":12345}"""))
        val long = "x".repeat(9000)
        assertNull(result("""{"label":"$long","ok":false}"""))
        assertNull(result("""{"label":"$long","error":"denied"}"""))
        assertEquals(R.string.assistant_orb_alarm_done, result("""{"label":"$long","info":{"error":"old"}}""")?.stringRes)
        assertNull(result("""{"trigger_at":"not a timestamp"}"""))
        val preamble = UIMessagePart.Text("I will do it")
        assertEquals(digest(completed), digest(final.copy(reply = listOf(preamble, done))))
        assertEquals(digest(final), digest(final.copy(reply = listOf(preamble) + final.reply)))
    }

    @Test
    fun formatsDelayClockAndOtherToolsWithoutShowingRawArguments() {
        fun progress(name: String, args: String = "{}") = digest(running.copy(reply = listOf(tool.copy(toolName = name, input = args))))
        assertEquals("5", progress("alarm_reminder", """{"delay_seconds":300}""")?.text)
        assertEquals("07:30", progress("alarm_reminder", """{"hour":7,"minute":30}""")?.text)
        assertEquals(R.string.assistant_orb_alarm, progress("alarm_reminder", "invalid")?.stringRes)
        assertEquals(R.string.assistant_orb_time, progress("get_time_info")?.stringRes)
        assertEquals(R.string.assistant_orb_search, progress("search_web")?.stringRes)
        assertEquals("read file", progress("read_file", "secret")?.text)
        val wake = done.copy(toolName = "schedule_self_wake")
        assertEquals(R.string.assistant_orb_wake_done_at, digest(running.copy(reply = listOf(wake)))?.stringRes)
    }
}
