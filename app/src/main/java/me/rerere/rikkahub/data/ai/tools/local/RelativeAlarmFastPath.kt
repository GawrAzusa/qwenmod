package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.model.Assistant
import java.time.Clock

/** Only call for a fresh, standalone text turn. Null means no side effect: continue with AgentLoop. */
object RelativeAlarmFastPath {
    data class Result(
        val toolName: String,
        val target: String,
        val kind: String,
        val triggerAtMillis: Long?,
        val formattedTime: String?,
        val confirmationText: String,
        val payload: JsonObject,
        val error: String? = null,
    )

    internal data class Command(val seconds: Int, val kind: String) {
        val input = buildJsonObject {
            put("action", "set")
            put("target", SYSTEM_CLOCK)
            put("kind", kind)
            put("delay_seconds", seconds)
        }
    }

    // Match the entire sentence. Questions, negation, recurrence, AI requests and extra clauses cannot match.
    private const val DIGITS = "一二三四五六七八九"
    private const val NUMBER = "[1-9][0-9]{0,4}|两|[$DIGITS]|[$DIGITS]?十[$DIGITS]?"
    private val command = Regex(
        """(?:请[ \t]*)?(?:帮我[ \t]*)?(?:(?:设置|设|定|订)[ \t]*(?:一个(?![ \t]*半)|个)?[ \t]*)?""" +
            """(半个?小时|半分钟|一刻钟?|($NUMBER)[ \t]*(秒钟?|分钟|个?小时))[ \t]*""" +
            """(后叫我(?:起床)?|后(?:的)?闹钟|的?倒计时|的?计时器)[。！!]?""",
    )

    // Only called on a NUMBER match: an omitted tens digit means one, an omitted unit means zero.
    private fun amount(number: String): Int {
        number.toIntOrNull()?.let { return it }
        if (number == "两") return 2
        if ('十' !in number) return DIGITS.indexOf(number.single()) + 1
        val tens = if (number.first() == '十') 1 else DIGITS.indexOf(number.first()) + 1
        val ones = if (number.last() == '十') 0 else DIGITS.indexOf(number.last()) + 1
        return tens * 10 + ones
    }

    internal fun parse(text: String): Command? {
        val match = command.matchEntire(text.trim()) ?: return null
        val (duration, number, unit, suffix) = match.destructured
        val seconds = when (duration) {
            "半小时", "半个小时" -> 1800
            "半分钟" -> 30
            "一刻", "一刻钟" -> 900
            else -> amount(number) * when (unit) {
                "小时", "个小时" -> 3600
                "分钟" -> 60
                else -> 1
            }
        }
        if (seconds !in 1..MAX_TIMER_SECONDS) return null
        return Command(seconds, if (suffix.startsWith("后")) "alarm" else "timer")
    }

    internal fun tryExecute(
        assistant: Assistant,
        text: String,
        clock: Clock,
        launcher: SystemClockLauncher,
    ): Result? = match(assistant, text)?.let { tryExecute(it, clock, launcher) }

    // Separate admission from dispatch so misses never start telemetry or close the steer gate.
    internal fun match(assistant: Assistant, text: String): Command? =
        if (LocalToolOption.Alarms in assistant.localTools) parse(text) else null

    internal fun tryExecute(
        command: Command,
        clock: Clock,
        launcher: SystemClockLauncher,
        onBeforeLaunch: () -> Unit = {},
    ): Result {
        val time = TimeSpecResolver(clock)
        val trigger = time.resolve(command.input)
        val label = if (command.kind == "timer") DEFAULT_TIMER_LABEL else DEFAULT_ALARM_LABEL
        val payload = setSystemClock(time, trigger, command.kind, label, daily = false) { request ->
            onBeforeLaunch()
            launcher.launch(request)
        }
        val error = payload["error"]?.jsonPrimitive?.content
        val formatted = payload["formatted_time"]?.jsonPrimitive?.content
        val confirmation = when (error) {
            null -> "已向系统时钟发送${label}请求，预计在 $formatted 响铃。"
            "NO_CLOCK_APP" -> "没有可处理${label}请求的系统时钟应用，未设置。"
            "CLOCK_PERMISSION_DENIED" -> "系统拒绝了时钟权限，未设置$label。"
            else -> "系统时钟无法设置这个时间，请改用应用内提醒。"
        }
        return Result(
            toolName = ALARM_TOOL_NAME,
            target = SYSTEM_CLOCK,
            kind = command.kind,
            triggerAtMillis = payload["trigger_at_millis"]?.jsonPrimitive?.long,
            formattedTime = formatted,
            confirmationText = confirmation,
            payload = payload,
            error = error,
        )
    }
}