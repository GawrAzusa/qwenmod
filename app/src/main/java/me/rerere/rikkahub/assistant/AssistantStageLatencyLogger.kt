package me.rerere.rikkahub.assistant

import android.os.SystemClock
import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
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
        private var finished = false

        init {
            if (voice) record(started, "asr_done")
        }

        @Synchronized
        private fun record(now: Long, event: String) {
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
            measureTool(tool.name, { output: List<UIMessagePart> ->
                output.isNotEmpty() && output.none { it is UIMessagePart.Text && it.text.isToolError() }
            }) { tool.execute(args) }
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
            val bubble = stage to instance
            if (lastBubble == bubble) return
            lastBubble = bubble
            val now = clockMs()
            val elapsed = now - enqueuedAt
            if (stage == OrbStage.TOOL_DONE && confirmMs == null) confirmMs = elapsed
            record(now, "orb_bubble_visible stage=${stage.name.lowercase()} elapsed_from_enqueue_ms=$elapsed")
        }

        @Synchronized
        fun firstAudio() {
            if (heardAudio) return
            heardAudio = true
            val now = clockMs()
            record(now, "tts_first_audio elapsed_from_enqueue_ms=${now - enqueuedAt}")
        }

        @Synchronized
        fun finish() {
            if (finished) return
            finished = true
            val now = clockMs()
            record(now, "turn_summary rounds=$rounds tools=[${tools.joinToString(",")}] " +
                "total_ms=${now - started} confirm_visible_ms=${confirmMs ?: -1}")
        }
    }
}

internal fun String.toolResultObject(): JsonObject? = try {
    Json.parseToJsonElement(this) as? JsonObject
} catch (_: IllegalArgumentException) {
    null // Not every tool returns JSON.
}

internal fun JsonObject.reportsFailure() = "error" in this ||
    (get("ok") as? JsonPrimitive)?.booleanOrNull == false ||
    (get("success") as? JsonPrimitive)?.booleanOrNull == false

private fun String.isToolError(): Boolean {
    if (firstOrNull { !it.isWhitespace() } != '{') return false
    // Avoid reparsing a whole accessibility tree or large web response just for a metric.
    if (length > 8192) return "\"error\"" in this
    return toolResultObject()?.reportsFailure() == true
}
