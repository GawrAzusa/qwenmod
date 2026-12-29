package me.rerere.rikkahub.assistant

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.SentSystemAlarms
import me.rerere.rikkahub.data.ai.tools.local.TurnAlarmExecutor
import kotlin.coroutines.coroutineContext
import kotlin.uuid.Uuid

internal enum class OrbStage { TOOL_RUNNING, TOOL_DONE, FINAL_REPLY }

/** Only typed events enter the log. Never log provider/MCP names, arguments, output or exceptions. */
internal class AssistantStageLatencyLogger(
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val log: (String, String) -> Unit = { tag, line -> Log.i(tag, line) },
) {
    companion object {
        val shared = AssistantStageLatencyLogger()
        private val publicNames = setOf(
            "alarm_reminder", "schedule_self_wake", "get_time_info", "search_web", "request_tools",
            "phone_use", "screen_peek", "virtual_screen", "shizuku_shell", "get_device_info", "weather",
            "system_settings", "calendar_query", "calendar_create", "calendar_update", "calendar_delete",
            "notifications", "get_screen_time", "clipboard_tool", "media_control", "search_files",
            "generate_image", "chart_display", "eval_javascript", "show_card", "skill_manager",
            "text_to_speech", "send_voice_message", "ask_user",
        )
    }

    data class Snapshot(val turnTraceId: String, val finished: Boolean, val events: List<String>)

    private val recent = ArrayDeque<Turn>()

    @Synchronized
    fun start(voice: Boolean): Turn {
        if (recent.size == 20) recent.removeFirst()
        return Turn(voice).also { recent.addLast(it) }
    }

    @Synchronized
    fun find(messageId: Uuid): Turn? = recent.lastOrNull { it.messageId == messageId }

    @Synchronized
    fun snapshots() = recent.map { it.snapshot() }

    inner class Turn(voice: Boolean) {
        private val id = Uuid.random().toString().take(8)
        private val started = clockMs()
        private var enqueuedAt = started
        @Volatile var messageId: Uuid? = null
            private set
        private val events = ArrayDeque<String>()
        private val tools = mutableListOf<String>()
        private var rounds = 0
        private var lastBubble: Pair<OrbStage, Int>? = null
        private var confirmMs: Long? = null
        private var heardAudio = false
        private var awaitingBubble = false
        private var finished = false

        init {
            if (voice) record(started, "asr_done")
        }

        @Synchronized
        private fun record(now: Long, event: String) {
            if (finished) return
            val line = "turnTraceId=$id at_ms=$now event=$event"
            if (events.size == 128) events.removeFirst()
            events.addLast(line)
            log("QwenAssistantPerf", line)
        }

        @Synchronized
        fun snapshot() = Snapshot(id, finished, events.toList())

        @Synchronized
        fun enqueued(userId: Uuid) {
            enqueuedAt = clockMs()
            messageId = userId
            record(enqueuedAt, "turn_enqueued duration_ms=${enqueuedAt - started}")
        }

        @Synchronized
        fun roundStart(): Round {
            val now = clockMs()
            rounds++
            record(now, "llm_round_start round=$rounds")
            return Round(rounds, now)
        }

        inner class Round(private val number: Int, private val start: Long) {
            private var seenToken = false

            fun firstToken() {
                if (seenToken) return
                seenToken = true
                val now = clockMs()
                record(now, "llm_ttft round=$number ttft_ms=${now - start}")
            }

            fun end() {
                val now = clockMs()
                record(now, "llm_round_end round=$number duration_ms=${now - start}")
            }
        }

        fun instrument(tool: Tool): Tool = tool.copy(execute = { args ->
            val sentAlarms = (tool.execute as? TurnAlarmExecutor)?.sentAlarms ?: coroutineContext[SentSystemAlarms]
            measureTool(tool.name, { toolOutcome(tool.name, args as? JsonObject, it, sentAlarms).succeeded }) {
                tool.execute(args)
            }
        })

        suspend fun <T> measureTool(toolName: String, succeeded: (T) -> Boolean, execute: suspend () -> T): T {
            val name = if (toolName in publicNames) toolName else "other"
            val start = clockMs()
            val round = synchronized(this) {
                tools.add(name)
                record(start, "tool_start round=$rounds tool=$name")
                rounds
            }
            var ok = false
            try {
                return execute().also { ok = succeeded(it) }
            } finally {
                val now = clockMs()
                record(now, "tool_end round=$round tool=$name duration_ms=${now - start} ok=$ok")
            }
        }

        @Synchronized
        fun bubbleVisible(stage: OrbStage, instance: Int = 0) {
            if (finished) return
            val bubble = stage to instance
            if (lastBubble == bubble) return
            lastBubble = bubble
            val now = clockMs()
            val elapsed = now - enqueuedAt
            if (stage == OrbStage.TOOL_DONE && confirmMs == null) confirmMs = elapsed
            record(now, "orb_bubble_visible stage=${stage.name.lowercase()} elapsed_from_enqueue_ms=$elapsed")
            if (awaitingBubble && stage != OrbStage.TOOL_RUNNING) finish()
        }

        // Generation may finish before Compose presents a reply. Never hold up the next turn;
        // a hidden orb or a cancelled wake scope must still produce a single summary.
        @Synchronized
        fun finishAfterBubble(scope: CoroutineScope) {
            if (lastBubble?.first == OrbStage.TOOL_DONE || lastBubble?.first == OrbStage.FINAL_REPLY) return finish()
            awaitingBubble = true
            scope.launch { delay(250) }.invokeOnCompletion { finish() }
        }

        @Synchronized
        fun firstAudio() {
            if (finished || heardAudio) return
            heardAudio = true
            val now = clockMs()
            record(now, "tts_first_audio elapsed_from_enqueue_ms=${now - enqueuedAt}")
        }

        @Synchronized
        fun finish() {
            if (finished) return
            val now = clockMs()
            record(now, "turn_summary rounds=$rounds tools=[${tools.joinToString(",")}] " +
                "total_ms=${now - started} confirm_visible_ms=${confirmMs ?: -1}")
            finished = true
        }
    }
}

// Inspect only the result envelope. File contents, stdout and nested search hits are data, not status.
private val failureFlags = listOf("cancelled", "canceled", "denied", "isError", "is_error", "timedOut", "timed_out")
private val failureStatuses = setOf(
    "error", "failed", "failure", "denied", "rejected", "cancelled", "canceled", "not_found", "timeout", "timed_out",
)

internal fun JsonObject.indicatesToolFailure(toolName: String): Boolean {
    fun field(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    val error = get("error")
    if (error != null && error != JsonNull && (error !is JsonPrimitive || error.content.isNotBlank())) return true
    if (field("ok") == "false" || field("success") == "false" || failureFlags.any { field(it) == "true" }) return true
    val status = field("status")?.lowercase()
    if (status in failureStatuses) return true
    if (toolName == "skill_manager" && (status == "blocked" || status == "diverged")) return true
    // workspace_shell reports the command's exit status, not a dedicated grep/no-matches result.
    // workspace_shell_kill, in contrast, returns the terminated task as its successful result.
    if (toolName == "workspace_shell" || toolName == "workspace_shell_output") {
        return status == "killed" || field("exitCode")?.toIntOrNull()?.let { it != 0 } == true
    }
    if (toolName == "shizuku_shell") {
        if (field("exit_code")?.toIntOrNull()?.let { it != 0 } == true) return true
        if (field("batch") == "true") return (get("results") as? JsonArray)?.any {
            it is JsonObject && it.indicatesToolFailure(toolName)
        } == true
    }
    return false
}

private val phoneActionFailure = Regex("""^[a-z_]+(?: [a-z_]+| \(touch fallback\))? failed:""")
private val failurePrefixes = listOf(
    "Error:", "Failed to execute MCP tool:", "Tool execution timed out", "Tool call failed",
    "Tool execution denied by user", "Permission denied:", "Access denied:",
)

private fun String.isToolFailure(toolName: String): Boolean {
    val value = trimStart()
    if (value.startsWith('{')) {
        return parseJsonObjectOrNull(value)?.indicatesToolFailure(toolName) == true
    }
    if (value == "(no output)" || failurePrefixes.any { value.startsWith(it, ignoreCase = true) }) return true
    return when (toolName) {
        "phone_use" -> phoneActionFailure.containsMatchIn(value) || value.startsWith("Phone Use is not enabled.") ||
            value.startsWith("The background floating window is turned off,") ||
            value.startsWith("\"千问大小姐 Phone Use\" is on in the system accessibility settings, but the system has stopped")
        "request_tools" -> value.startsWith("request_tools 需要至少提供") || value.startsWith("未补入任何工具：")
        "generate_image" -> value.startsWith("请先在设置「媒体生成 / 助手默认绘图模型」")
        "virtual_screen" -> value.startsWith("REFUSED:")
        else -> false
    }
}

// The preview is not a result envelope. Keep the original outcome local to the message, not in the prompt.
internal const val TOOL_OUTPUT_FAILED = "rikkahub.toolOutputFailed"

internal sealed class ToolOutcome(val succeeded: Boolean, val clock: JsonObject? = null) {
    data object Success : ToolOutcome(true)
    data object Failure : ToolOutcome(false)
    data object Unconfirmed : ToolOutcome(false)
    class Confirmed(clock: JsonObject, val systemDispatch: JsonObject? = null) : ToolOutcome(true, clock)

    fun previewMetadata() = buildJsonObject {
        put(TOOL_OUTPUT_FAILED, !succeeded)
        if (clock != null) put(CLOCK_CONFIRMATION, clock)
    }
}

internal fun UIMessagePart.Tool.outcome(sentAlarms: SentSystemAlarms? = null) = toolOutcome(
    toolName, if (isClockTool(toolName)) parseJsonObjectOrNull(input) else null, output, sentAlarms,
)

internal fun toolOutcome(
    toolName: String,
    args: JsonObject?,
    output: List<UIMessagePart>,
    sentAlarms: SentSystemAlarms? = null,
): ToolOutcome {
    if (isClockTool(toolName)) return clockOutcome(toolName, args, output, sentAlarms)
    if (output.any { it.metadata.hasClockEvidence() }) return ToolOutcome.Unconfirmed
    return if (toolOutputSucceeded(toolName, output)) ToolOutcome.Success else ToolOutcome.Failure
}

private fun toolOutputSucceeded(toolName: String, output: List<UIMessagePart>): Boolean =
    output.isNotEmpty() && output.none { part ->
        when (part) {
            is UIMessagePart.Text -> (part.metadata?.get(TOOL_OUTPUT_FAILED) as? JsonPrimitive)?.booleanOrNull
                ?: part.text.isToolFailure(toolName)
            is UIMessagePart.ServerTool -> part.status != ServerToolStatus.COMPLETED
            is UIMessagePart.ToolResult -> when (val content = part.content) {
                is JsonObject -> content.indicatesToolFailure(toolName)
                is JsonPrimitive -> content.contentOrNull?.isToolFailure(toolName) != false
                else -> false
            }
            else -> false
        }
    }
