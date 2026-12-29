package me.rerere.rikkahub.data.ai.tools.local

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.CLOCK_CONFIRMATION
import me.rerere.rikkahub.assistant.TOOL_OUTPUT_FAILED
import me.rerere.rikkahub.assistant.TOOL_PREVIEW_SHA256
import me.rerere.rikkahub.assistant.ToolOutcome
import me.rerere.rikkahub.assistant.canonical
import me.rerere.rikkahub.assistant.clockConfirmation
import me.rerere.rikkahub.assistant.clockOutcome
import me.rerere.rikkahub.assistant.longField
import me.rerere.rikkahub.assistant.parseJsonObjectOrNull
import me.rerere.rikkahub.assistant.sha256
import me.rerere.rikkahub.assistant.stringField
import me.rerere.rikkahub.assistant.zoneField
import me.rerere.rikkahub.data.WakePrefs
import me.rerere.rikkahub.data.ai.isTurnInput
import me.rerere.rikkahub.service.AlarmReceiver
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Calendar
import java.util.Locale
import kotlin.uuid.Uuid

/** r11: 到点 AI 发言的预设类型 */
object ReminderPreset {
    const val MORNING_BRIEF = "morning_brief"
}

/** r11: 重复方式 */
object ReminderRepeat {
    const val DAILY = "daily"
}

@Serializable
data class AlarmEntry(
    val id: Int,
    val triggerAt: Long,
    val label: String,
    val kind: String,
    // ---- MOD r11: 到点 AI 发言 ----
    /** 设这条提醒的会话；到点把 AI 的提醒消息发回这个会话 */
    val conversationId: String? = null,
    /** 用户当时的原话/事由，到点喂给 AI 做提醒内容 */
    val note: String? = null,
    /** 到点是否让 AI 在会话里说话 */
    val aiMessage: Boolean = false,
    /** null=一次性；"daily"=每天同一时刻 */
    val repeat: String? = null,
    /** null 或 ReminderPreset.MORNING_BRIEF */
    val preset: String? = null,
    /** 日历伴生提醒：对应的系统日历事件 id；到点回查事件最新内容 */
    val eventId: Long? = null,
    /** 日历伴生提醒：建闹钟时的事件内容快照，回查失败时兜底 */
    val eventSnapshot: String? = null,
    // ---- MOD #23: AI 自主唤醒未来自己 ----
    /** 是否为 AI 自己排期的 self-wake（旧数据反序列化默认 false） */
    val selfWake: Boolean = false,
    /** 排期该 self-wake 的助手 id，关闭助手开关时按它取消 */
    val assistantId: String? = null,
)

/** 已排期的闹钟/提醒，存 SharedPreferences；到点由 AlarmReceiver 移除（重复提醒会重新写入下一条） */
object AlarmRegistry {
    private const val PREFS = "scheduled_alarms"
    private const val KEY = "entries"
    private val json = Json { ignoreUnknownKeys = true }

    fun load(context: Context): List<AlarmEntry> = runCatching {
        json.decodeFromString<List<AlarmEntry>>(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]") ?: "[]"
        )
    }.getOrDefault(emptyList())

    fun save(context: Context, entries: List<AlarmEntry>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, json.encodeToString(entries))
            .apply()
    }

    fun add(context: Context, entry: AlarmEntry) {
        save(context, load(context) + entry)
    }

    fun remove(context: Context, id: Int) {
        save(context, load(context).filterNot { it.id == id })
    }

    fun nextId(context: Context): Int = (load(context).maxOfOrNull { it.id } ?: 0) + 1

    fun find(context: Context, id: Int): AlarmEntry? = load(context).firstOrNull { it.id == id }
}

internal const val ALARM_TOOL_NAME = "alarm_reminder"
internal const val SYSTEM_CLOCK = "system_clock"
internal const val MAX_TIMER_SECONDS = 86_400
internal const val DEFAULT_ALARM_LABEL = "闹钟"
internal const val DEFAULT_TIMER_LABEL = "倒计时"

/** Plain values keep Android's minute/second Intent contract testable on the JVM. */
internal data class SystemClockIntent(
    val action: String,
    val numbers: Map<String, Int> = emptyMap(),
    val label: String? = null,
    val daily: Boolean = false,
) {
    val flags = Intent.FLAG_ACTIVITY_NEW_TASK
    val skipUi = label != null

    fun toIntent() = Intent(action).addFlags(flags).apply {
        numbers.forEach { (key, value) -> putExtra(key, value) }
        if (label != null) {
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
        }
        if (daily) {
            putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList((Calendar.SUNDAY..Calendar.SATURDAY).toList()))
        }
    }
}

internal fun interface SystemClockLauncher {
    /** Returns false when no visible activity handles the request. */
    fun launch(request: SystemClockIntent): Boolean
}

internal fun systemClockLauncher(context: Context) = SystemClockLauncher { request ->
    val intent = request.toIntent()
    if (intent.resolveActivity(context.packageManager) == null) false else {
        context.startActivity(intent)
        true
    }
}

private fun alarmError(message: String) = buildJsonObject { put("error", message) }

private fun launchClock(launcher: SystemClockLauncher, request: SystemClockIntent): JsonObject {
    val error = try {
        if (launcher.launch(request)) null else "NO_CLOCK_APP"
    } catch (_: ActivityNotFoundException) {
        "NO_CLOCK_APP"
    } catch (_: SecurityException) {
        "CLOCK_PERMISSION_DENIED"
    }
    return clockResult(request.action, error)
}

private fun clockResult(action: String, error: String?) = buildJsonObject {
    put("target", SYSTEM_CLOCK)
    put("intent_action", action)
    if (error != null) put("error", error) else put("status", "intent_sent")
}

internal fun buildAlarmTool(
    context: Context,
    conversationId: Uuid? = null,
    clock: Clock,
    launcher: SystemClockLauncher = systemClockLauncher(context),
): Tool = buildAlarmTool(context, conversationId, { clock }, launcher)

internal fun buildAlarmTool(
    context: Context,
    conversationId: Uuid? = null,
    clockProvider: () -> Clock = { Clock.systemDefaultZone() },
    launcher: SystemClockLauncher = systemClockLauncher(context),
): Tool = Tool(
    name = ALARM_TOOL_NAME,
    description = """
        Set alarms, countdowns and reminders. action=set: $TIME_SPEC_DESCRIPTION
        For ordinary alarms use kind=alarm, target=system_clock (default); users can see and dismiss them in Clock.
        Clock accepts the next HH:mm only (rounded UP to the next minute if necessary); for a precise countdown
        use action=set_timer or kind=timer (system_clock, 1..$MAX_TIMER_SECONDS seconds, no repeat). A sent intent is not proof of ringing.
        For an exact date, in-app list/cancel, AI speech or morning brief, use target=app. kind=alarm rings and
        requests AI speech in the bound conversation; kind=reminder notifies, with ai_message=true for AI speech.
        Save the user's own words in note. preset=morning_brief forces daily AI weather and calendar briefing;
        use kind=reminder, label=早安简报 and hour=8. repeat=daily repeats at the same time of day.
        action=list and cancel (id required) only manage app entries; open_system_alarms opens the system Clock.
        App schedules need exact alarm permission on Android 12+. Never claim success on an error.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    val actions = listOf("set", "set_timer", "list", "cancel", "open_system_alarms")
                    put("enum", JsonArray(actions.map { JsonPrimitive(it) }))
                })
                timeSpecProperties()
                put("target", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf(JsonPrimitive(SYSTEM_CLOCK), JsonPrimitive("app"))))
                    put("description", "system_clock for normal alarms/timers; app for AI speech or list/cancel")
                })
                put("label", buildJsonObject { put("type", "string") })
                put("kind", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf(JsonPrimitive("alarm"), JsonPrimitive("timer"), JsonPrimitive("reminder"))))
                })
                put("note", buildJsonObject {
                    put("type", "string")
                    put("description", "What to be reminded of and context, in the user's own words; read back to the assistant at trigger time.")
                })
                put("ai_message", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Request AI speech for app reminders; implied by app alarms and morning brief.")
                })
                put("repeat", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf(JsonPrimitive("none"), JsonPrimitive("daily"))))
                })
                put("preset", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf(JsonPrimitive(ReminderPreset.MORNING_BRIEF))))
                })
                put("id", buildJsonObject { put("type", "integer") })
            },
            required = listOf("action")
        )
    },
    execute = alarmExecutor(context, conversationId, clockProvider, launcher),
)

internal class TurnAlarmExecutor(
    val sentAlarms: SentSystemAlarms,
    private val execute: suspend (JsonElement) -> List<UIMessagePart>,
) : suspend (JsonElement) -> List<UIMessagePart> {
    override suspend fun invoke(args: JsonElement) = withContext(sentAlarms) { execute(args) }
}

internal fun Tool.withSentSystemAlarms(sentAlarms: SentSystemAlarms): Tool =
    if (name != ALARM_TOOL_NAME) this else copy(execute = TurnAlarmExecutor(sentAlarms, execute))

private fun alarmExecutor(
    context: Context,
    conversationId: Uuid?,
    clockProvider: () -> Clock,
    launcher: SystemClockLauncher,
): suspend (JsonElement) -> List<UIMessagePart> {
    val defaultSentAlarms = SentSystemAlarms()
    return { args ->
        val clock = clockProvider()
        val activeSentAlarms = currentCoroutineContext()[SentSystemAlarms] ?: defaultSentAlarms
        val action = args.jsonObject["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
        val target = args.jsonObject["target"]?.jsonPrimitive?.contentOrNull
        val payload = if (action in listOf("list", "cancel") && target != null && target != "app") {
            alarmError("Use open_system_alarms to manage system alarms")
        } else when (action) {
            "set", "set_timer" -> setAlarm(args.jsonObject, TimeSpecResolver(clock), launcher, conversationId, activeSentAlarms) {
                registerAppAlarm(context, it)
            }
            "open_system_alarms" -> launchClock(launcher, SystemClockIntent(AlarmClock.ACTION_SHOW_ALARMS))
            "list" -> buildJsonObject {
                put("entries", JsonArray(AlarmRegistry.load(context).sortedBy { it.triggerAt }.map { entry ->
                    buildJsonObject {
                        put("id", entry.id)
                        put("trigger_at", Instant.ofEpochMilli(entry.triggerAt).toString())
                        put("label", entry.label)
                        put("kind", entry.kind)
                        put("ai_message", entry.aiMessage)
                        put("repeat", entry.repeat ?: "none")
                        entry.preset?.let { put("preset", it) }
                        entry.note?.let { put("note", it) }
                        put("ai_speaks", entry.aiMessage && !entry.conversationId.isNullOrBlank())
                        if (entry.conversationId != null) put("conversation_id", entry.conversationId)
                        if (entry.eventId != null) put("calendar_event", true)
                    }
                }))
            }

            "cancel" -> cancelAlarm(context, args.jsonObject)
            else -> buildJsonObject { put("error", "unknown action: $action") }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
}

internal data class AlarmCallSpec(
    val kind: String,
    val userLabel: String?,
    val repeat: String?,
    val preset: String?,
    val wantsAi: Boolean,
    val useSystemClock: Boolean,
) {
    val label = userLabel ?: when (kind) {
        "timer" -> DEFAULT_TIMER_LABEL
        "alarm" -> DEFAULT_ALARM_LABEL
        else -> "提醒"
    }
}

private data class ResolvedAlarm(
    val triggerAt: Long,
    val spec: AlarmCallSpec,
) {
    val kind get() = spec.kind
    val userLabel get() = spec.userLabel
    val repeat get() = spec.repeat
    val preset get() = spec.preset
    val wantsAi get() = spec.wantsAi
    val useSystemClock get() = spec.useSystemClock
    val label get() = spec.label
}

private fun JsonObject.optionalStringField(key: String): String? {
    val element = this[key] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive
        ?: throw IllegalArgumentException("$key must be a string")
    require(primitive.isString) { "$key must be a string" }
    return primitive.content
}

internal fun resolveAlarmSpec(args: JsonObject): AlarmCallSpec {
    val action = args.optionalStringField("action")
    require(action == null || action == "set" || action == "set_timer") { "unknown set action: $action" }
    val requestedTarget = args.optionalStringField("target")
    require(requestedTarget == null || requestedTarget == SYSTEM_CLOCK || requestedTarget == "app") {
        "target must be system_clock or app"
    }
    val preset = args.optionalStringField("preset")?.ifBlank { null }
    require(preset == null || preset == ReminderPreset.MORNING_BRIEF) { "unknown preset: $preset" }
    require("days" !in args) { "days is not supported; use repeat=none or daily" }
    val repeat = if (preset != null) ReminderRepeat.DAILY else when (args.optionalStringField("repeat")) {
        null, "none", "" -> null
        ReminderRepeat.DAILY -> ReminderRepeat.DAILY
        else -> throw IllegalArgumentException("repeat must be none or daily")
    }
    val aiMessage = args["ai_message"]?.takeUnless { it is JsonNull }?.let {
        val primitive = it as? JsonPrimitive ?: throw IllegalArgumentException("ai_message must be a boolean")
        require(!primitive.isString) { "ai_message must be a boolean" }
        requireNotNull(primitive.booleanOrNull) { "ai_message must be a boolean" }
    }
    val wantsAi = aiMessage == true || preset != null
    val userLabel = args.optionalStringField("label")?.trim()?.ifBlank { null }
    val requestedKind = args.optionalStringField("kind")
    val setTimer = action == "set_timer"
    require(!setTimer || requestedKind == null || requestedKind == "timer") { "set_timer requires kind=timer" }
    val alarmLabel = userLabel != null && ("闹钟" in userLabel || "起床" in userLabel || userLabel.contains("alarm", true))
    val kind = when {
        setTimer || requestedKind == "timer" -> "timer"
        requestedKind == "alarm" || requestedKind == "reminder" -> requestedKind
        requestedKind != null -> throw IllegalArgumentException("unknown kind: $requestedKind")
        requestedTarget == SYSTEM_CLOCK || alarmLabel -> "alarm"
        wantsAi -> "reminder"
        else -> "alarm"
    }
    require(kind != "timer" || (requestedTarget != "app" && repeat == null && !wantsAi)) {
        "Timers require system_clock without repeat or AI speech"
    }
    require(requestedTarget != SYSTEM_CLOCK || (kind != "reminder" && !wantsAi)) {
        "Reminders and AI speech require target=app"
    }
    // Keep legacy epoch timestamps exact unless the caller explicitly selects Clock.
    val useSystemClock = kind == "timer" || (kind == "alarm" && !wantsAi &&
        (requestedTarget == SYSTEM_CLOCK || (requestedTarget == null && "trigger_at" !in args)))
    return AlarmCallSpec(kind, userLabel, repeat, preset, wantsAi, useSystemClock)
}

internal fun resolveAlarmSpecOrNull(args: JsonObject): AlarmCallSpec? =
    try {
        resolveAlarmSpec(args)
    } catch (_: IllegalArgumentException) {
        null
    }

private fun resolveAlarm(args: JsonObject, time: TimeSpecResolver): ResolvedAlarm {
    val spec = resolveAlarmSpec(args)
    val triggerAt = time.resolve(args, daily = spec.repeat == ReminderRepeat.DAILY)
    return ResolvedAlarm(triggerAt, spec)
}

internal fun setAlarm(
    args: JsonObject,
    time: TimeSpecResolver,
    launcher: SystemClockLauncher,
    conversationId: Uuid?,
    sentAlarms: SentSystemAlarms = SentSystemAlarms(),
    registerApp: (AlarmEntry) -> JsonObject,
): JsonObject {
    val alarm = try {
        resolveAlarm(args, time)
    } catch (e: IllegalArgumentException) {
        return alarmError(e.message ?: "Invalid alarm time")
    }
    if (alarm.useSystemClock) {
        return setSystemClock(
            time, alarm.triggerAt, alarm.kind, alarm.label, alarm.repeat != null, sentAlarms,
            args = args,
            rawLabel = alarm.userLabel.orEmpty(),
            launcher = launcher,
        )
    }
    val entry = AlarmEntry(
        id = 0, // assigned at registration
        triggerAt = alarm.triggerAt,
        label = alarm.label,
        kind = alarm.kind,
        conversationId = conversationId?.toString(),
        note = args["note"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null },
        aiMessage = alarm.wantsAi || alarm.kind == "alarm",
        repeat = alarm.repeat,
        preset = alarm.preset,
    )
    val registration = registerApp(entry)
    if ("error" in registration) return registration
    val details = alarmDetails(time.zone, entry.triggerAt, "app", entry.kind, entry.label, entry.repeat != null)
    return time.scheduledResult(registration + details)
}

private val alarmFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss xxx", Locale.ROOT)

private fun alarmDetails(
    zone: ZoneId,
    triggerAt: Long,
    target: String,
    kind: String,
    label: String,
    daily: Boolean,
    durationSeconds: Long? = null,
) = buildJsonObject {
    val instant = Instant.ofEpochMilli(triggerAt)
    put("target", target)
    if (target == SYSTEM_CLOCK) put("scheduled_zone_id", zone.id)
    put("kind", kind)
    if (durationSeconds != null) put("duration_seconds", durationSeconds)
    put("label", label)
    put("repeat", if (daily) ReminderRepeat.DAILY else "none")
    put("trigger_at", instant.toString())
    put("trigger_at_millis", triggerAt)
    put("formatted_time", alarmFormat.format(instant.atZone(zone)))
}

private val localSeconds = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss", Locale.ROOT)

internal const val SYSTEM_ALARM_RECEIPT = "rikkahub.systemAlarm"

// The unified Tool owns its input and output. Keep neither the label nor free-form output in a preview.
// Rebuild the original envelope (including the note) from the same formatter used on dispatch.
internal object SystemAlarmReceipt {
    fun capture(args: JsonObject, result: JsonObject): JsonObject? =
        restoreRaw(args, result)?.let { receipt(args, it) }

    private fun receipt(args: JsonObject, result: JsonObject) = buildJsonObject {
        put("status", "intent_sent")
        put("kind", result.getValue("kind"))
        put("trigger_at", result.getValue("trigger_at_millis"))
        put("requested_at_millis", result.getValue("requested_at_millis"))
        put("scheduled_zone_id", result.getValue("scheduled_zone_id"))
        if (result.stringField("kind") == "timer") {
            put("duration_seconds", result.getValue("duration_seconds"))
        } else {
            put("requested_at_local", result.getValue("requested_at_local"))
            put("exact_target_millis", result.getValue("exact_target_millis"))
            put("exact_target_local", result.getValue("exact_target_local"))
            put("rounded_up_to_whole_minute", result.getValue("rounded_up_to_whole_minute"))
            put("daily", result.stringField("repeat") == ReminderRepeat.DAILY)
        }
        put("label_sha256", result.getValue("label").jsonPrimitive.content.sha256())
        // Bind the time spec and all reconstructed fields, not just the label.
        put("call_sha256", "$args\n$result".sha256())
    }

    fun duplicateReceipt(args: JsonObject, original: JsonObject, duplicate: JsonObject) = buildJsonObject {
        put("status", "intent_sent")
        put("deduplicated", true)
        put("kind", original.getValue("kind"))
        if (original.stringField("kind") == "timer") put("scheduled_zone_id", original.getValue("scheduled_zone_id"))
        put("original_call_sha256", original.toString().sha256())
        put("call_sha256", "$args\n$duplicate".sha256())
    }

    fun restoreRaw(args: JsonObject, result: JsonObject): JsonObject? {
        val canonical = replay(args, result) ?: return null
        if (canonical == result) return canonical
        if (canonical.stringField("kind") != "alarm") return null
        val omitted = setOf("scheduled_local_time", "note") - result.keys
        return canonical.takeIf { it - omitted == result }
    }

    // Rebuild from the dispatch sample alone. Duration and rounded times are outputs, not clock sources.
    private fun replay(args: JsonObject, fields: JsonObject): JsonObject? {
        if (args.stringField("action") !in listOf("set", "set_timer")) return null
        val zone = fields.zoneField("scheduled_zone_id") ?: return null
        val requested = fields.longField("requested_at_millis") ?: return null
        if (requested !in 1L..Clock.systemUTC().millis()) return null
        return try {
            val time = TimeSpecResolver(Clock.fixed(Instant.ofEpochMilli(requested), zone))
            val alarm = resolveAlarm(args, time)
            if (!alarm.useSystemClock) return null
            if (alarm.kind == "timer") {
                val seconds = time.timerSeconds(alarm.triggerAt) ?: return null
                val result = clockResult(AlarmClock.ACTION_SET_TIMER, null)
                systemTimerResult(result, time, alarm.triggerAt, alarm.label, seconds)
            } else {
                val target = Instant.ofEpochMilli(alarm.triggerAt).atZone(time.zone)
                val minute = target.clockMinute()
                if (!time.isNextOccurrence(minute)) return null
                val result = clockResult(AlarmClock.ACTION_SET_ALARM, null)
                systemAlarmResult(result, requested, target, minute, alarm.label, alarm.repeat != null)
            }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: DateTimeException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }

    fun restore(args: JsonObject, metadata: JsonObject, sentAlarms: SentSystemAlarms? = null): JsonObject? {
        if (metadata[TOOL_OUTPUT_FAILED] != JsonPrimitive(false)) return null
        val confirmation = metadata[CLOCK_CONFIRMATION] as? JsonObject ?: return null
        val saved = metadata[SYSTEM_ALARM_RECEIPT] as? JsonObject ?: return null
        // Inline receipts retain their original argument order; preview receipts use sorted keys.
        val receiptArgs = if (TOOL_PREVIEW_SHA256 in metadata) args.canonical() else args
        if ("deduplicated" in saved) return sentAlarms?.restoreDuplicate(receiptArgs, confirmation, saved)
        val result = replay(args, saved) ?: return null
        if (confirmation != clockConfirmation(ALARM_TOOL_NAME, args, result)) return null
        // Exact equality also rejects missing, extra or mistyped fields and mismatched label/call digests.
        return result.takeIf { receipt(receiptArgs, it) == saved }
    }
}

internal class SentSystemAlarms : AbstractCoroutineContextElement(SentSystemAlarms) {
    companion object Key : CoroutineContext.Key<SentSystemAlarms>

    private data class SentRecord(
        val delayMillis: Long?,
        val zone: ZoneId,
        val triggerInstant: Instant,
        val roundedFrom: LocalDateTime?,
        val daily: Boolean,
        val effectiveLabel: String,
        val result: JsonObject,
    ) {
        val isRelative get() = delayMillis != null

        fun matchesExplicit(minute: ZonedDateTime, from: LocalDateTime?) =
            !isRelative && zone == minute.zone && triggerInstant == minute.toInstant() && roundedFrom == from

        fun matchesCorrection(minute: ZonedDateTime, dateLessHourSpec: Boolean, now: Instant) =
            isRelative && roundedFrom != null && zone == minute.zone &&
                (triggerInstant == minute.toInstant() ||
                    matchesRawTruncated(roundedFrom, minute.toLocalDateTime(), dateLessHourSpec, now))

        private fun matchesRawTruncated(
            from: LocalDateTime,
            incomingLocal: LocalDateTime,
            dateLessHourSpec: Boolean,
            nowInstant: Instant,
        ): Boolean {
            val raw = from.truncatedTo(ChronoUnit.MINUTES)
            if (!nowInstant.isBefore(triggerInstant)) return false
            if (raw == incomingLocal) return true
            if (!dateLessHourSpec) return false
            val localNow = nowInstant.atZone(zone).toLocalDateTime()
            return !localNow.isBefore(raw) && incomingLocal == raw.plusDays(1)
        }
    }

    private data class SentTimerRecord(val isRelative: Boolean, val result: JsonObject) {
        val durationSeconds = result.getValue("duration_seconds").jsonPrimitive.long
        val triggerAtMillis = result.getValue("trigger_at_millis").jsonPrimitive.long
        val requestedAtMillis = result.getValue("requested_at_millis").jsonPrimitive.long
        val zone = ZoneId.of(result.getValue("scheduled_zone_id").jsonPrimitive.content)
        val effectiveLabel = result.getValue("label").jsonPrimitive.content
    }

    private val records = mutableListOf<SentRecord>()
    private val timers = mutableSetOf<SentTimerRecord>()

    // Resolve a retry against the original dispatch sample, never the time of preview or resume.
    private inline fun matchesAt(
        args: JsonObject,
        requested: Long,
        zone: ZoneId,
        daily: Boolean,
        test: (TimeSpecResolver, Long) -> Boolean,
    ): Boolean {
        val time = TimeSpecResolver(Clock.fixed(Instant.ofEpochMilli(requested), zone))
        val trigger = try {
            time.resolve(args, daily)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return test(time, trigger)
    }

    private fun matchingTimers(
        args: JsonObject,
        label: String,
        zone: ZoneId,
        liveTrigger: Long? = null,
    ): Sequence<JsonObject> {
        val relative = args.hasRelativeTimeSpec()
        return timers.asSequence().filter { prior ->
            if (prior.zone != zone || label != prior.effectiveLabel) return@filter false
            if (relative && !prior.isRelative) return@filter false
            if (!relative && liveTrigger != null && liveTrigger != prior.triggerAtMillis) return@filter false
            matchesAt(args, prior.requestedAtMillis, prior.zone, daily = false) { time, trigger ->
                if (relative) time.timerSeconds(trigger) == prior.durationSeconds else trigger == prior.triggerAtMillis
            }
        }.map { it.result }
    }

    @Synchronized
    fun sendOnce(
        args: JsonObject,
        triggerAt: Long,
        effectiveLabel: String,
        zone: ZoneId,
        send: () -> JsonObject,
    ): JsonObject {
        matchingTimers(args, effectiveLabel, zone, triggerAt).firstOrNull()?.let { return duplicateOf(it) }
        val result = send()
        if (result.stringOrNull("status") == "intent_sent") timers += SentTimerRecord(args.hasRelativeTimeSpec(), result)
        return result
    }

    private fun JsonObject.stringOrNull(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun duplicateOf(original: JsonObject) = JsonObject(original + buildJsonObject {
        put("deduplicated", true)
        val originalNote = original.stringOrNull("note")
        put("note", if (originalNote.isNullOrBlank()) "Duplicate skipped." else "Duplicate skipped. $originalNote")
    })

    private fun findMatchingOriginals(args: JsonObject, duplicate: JsonObject): List<JsonObject> {
        val spec = resolveAlarmSpecOrNull(args) ?: return emptyList()
        if (!spec.useSystemClock || args.stringOrNull("action") == null) return emptyList()
        if (spec.kind == "timer") {
            val zone = duplicate.zoneField("scheduled_zone_id") ?: return emptyList()
            return matchingTimers(args, spec.label, zone).toList()
        }
        val daily = spec.repeat == ReminderRepeat.DAILY
        return records.mapNotNull { prior ->
            if (prior.daily != daily) return@mapNotNull null
            val sameLabel = prior.effectiveLabel == spec.label
            val requested = prior.result.getValue("requested_at_millis").jsonPrimitive.long
            val matched = matchesAt(args, requested, prior.zone, daily) { time, trigger ->
                if (args.hasRelativeTimeSpec()) {
                    sameLabel && prior.delayMillis == trigger - time.now
                } else {
                    val target = Instant.ofEpochMilli(trigger).atZone(prior.zone)
                    val minute = target.clockMinute()
                    if (prior.isRelative) {
                        target == minute && (sameLabel || spec.userLabel == null) &&
                            prior.matchesCorrection(minute, "hour" in args, Instant.ofEpochMilli(time.now))
                    } else {
                        sameLabel && prior.matchesExplicit(minute, target.toLocalDateTime().takeIf { target != minute })
                    }
                }
            }
            prior.result.takeIf { matched }
        }
    }

    private fun originalForDuplicate(args: JsonObject, raw: JsonObject): JsonObject? {
        if (raw["deduplicated"] != JsonPrimitive(true)) return null
        return findMatchingOriginals(args, raw).firstOrNull { duplicateOf(it) == raw }
    }

    @Synchronized
    fun restoreRawDuplicate(args: JsonObject, raw: JsonObject): JsonObject? =
        raw.takeIf { originalForDuplicate(args, raw) != null }

    @Synchronized
    fun captureDuplicate(args: JsonObject, raw: JsonObject): JsonObject? =
        originalForDuplicate(args, raw)?.let { SystemAlarmReceipt.duplicateReceipt(args, it, raw) }

    @Synchronized
    fun restoreDuplicate(args: JsonObject, confirmation: JsonObject, saved: JsonObject): JsonObject? {
        for (original in findMatchingOriginals(args, saved)) {
            val duplicate = duplicateOf(original)
            if (confirmation == clockConfirmation(ALARM_TOOL_NAME, args, duplicate) &&
                saved == SystemAlarmReceipt.duplicateReceipt(args, original, duplicate)
            ) return duplicate
        }
        return null
    }

    @Synchronized
    fun restoreFromTurnMessages(messages: List<UIMessage>) {
        if (messages.lastOrNull()?.role != MessageRole.ASSISTANT) return
        val lastUserIndex = messages.indexOfLast { it.isTurnInput() }
        for (message in messages.subList(lastUserIndex + 1, messages.size)) {
            if (message.role == MessageRole.ASSISTANT) message.getTools().forEach(::recordFromToolPart)
        }
    }

    @Synchronized
    fun recordFromToolPart(part: UIMessagePart.Tool) {
        if (part.toolName != ALARM_TOOL_NAME || !part.isExecuted) return
        if (part.approvalState != ToolApprovalState.Auto && part.approvalState != ToolApprovalState.Approved) return
        val args = parseJsonObjectOrNull(part.input) ?: return
        // No turn state here: only original dispatches can seed a turn.
        val outcome = clockOutcome(ALARM_TOOL_NAME, args, part.output) as? ToolOutcome.Confirmed ?: return
        val result = outcome.systemDispatch ?: return
        if (result.stringOrNull("kind") == "timer") {
            timers += SentTimerRecord(args.hasRelativeTimeSpec(), result)
            return
        }
        val label = result.getValue("label").jsonPrimitive.content
        val zone = ZoneId.of(result.getValue("scheduled_zone_id").jsonPrimitive.content)
        val requested = result.getValue("requested_at_millis").jsonPrimitive.long
        val exact = result.getValue("exact_target_millis").jsonPrimitive.long
        val target = Instant.ofEpochMilli(exact).atZone(zone)
        val minute = target.clockMinute()
        val relative = args.hasRelativeTimeSpec()
        records += SentRecord(
            delayMillis = if (relative) exact - requested else null,
            zone = zone,
            triggerInstant = minute.toInstant(),
            roundedFrom = target.toLocalDateTime().takeIf { target != minute },
            daily = result.stringOrNull("repeat") == ReminderRepeat.DAILY,
            effectiveLabel = label,
            result = result,
        )
    }

    @Synchronized
    fun sendOnce(
        minute: ZonedDateTime,
        daily: Boolean,
        rawLabel: String,
        effectiveLabel: String,
        delayMillis: Long?,
        roundedFrom: LocalDateTime?,
        dateLessHourSpec: Boolean = false,
        nowInstant: Instant = minute.toInstant(),
        send: () -> JsonObject,
    ): JsonObject {
        val original = if (delayMillis != null) {
            records.firstOrNull { prior ->
                prior.delayMillis == delayMillis &&
                    prior.daily == daily &&
                    prior.effectiveLabel == effectiveLabel &&
                    prior.zone == minute.zone
            }?.result
        } else {
            val explicitMatch = records.firstOrNull { prior ->
                prior.daily == daily && prior.effectiveLabel == effectiveLabel && prior.matchesExplicit(minute, roundedFrom)
            }?.result
            // Only whole-minute corrections can alias a rounded relative alarm, even without a label.
            if (explicitMatch != null || roundedFrom != null) {
                explicitMatch
            } else {
                val matchingRelatives = records.filter { prior ->
                    prior.daily == daily && prior.matchesCorrection(minute, dateLessHourSpec, nowInstant)
                }
                (matchingRelatives.firstOrNull { it.effectiveLabel == effectiveLabel }
                    ?: if (rawLabel.isEmpty()) matchingRelatives.firstOrNull() else null)?.result
            }
        }
        if (original != null) return duplicateOf(original)
        val result = send()
        if ("error" in result) return result
        records += SentRecord(
            delayMillis = delayMillis,
            zone = minute.zone,
            triggerInstant = minute.toInstant(),
            roundedFrom = roundedFrom,
            daily = daily,
            effectiveLabel = result.stringOrNull("label") ?: effectiveLabel,
            result = result,
        )
        return result
    }
}

private fun ZonedDateTime.clockMinute(): ZonedDateTime {
    val truncated = truncatedTo(ChronoUnit.MINUTES)
    return if (this == truncated) truncated else truncated.plusMinutes(1)
}

private fun TimeSpecResolver.isNextOccurrence(minute: ZonedDateTime) =
    Instant.ofEpochMilli(nextOccurrence(minute.hour, minute.minute)) == minute.toInstant()

private fun TimeSpecResolver.timerSeconds(triggerAt: Long): Long? {
    val duration = triggerAt - now
    if (duration !in 1_000L..MAX_TIMER_SECONDS * 1_000L || duration % 1000 != 0L) return null
    return duration / 1000L
}

/** Clock has no date or seconds fields for alarms. Never send a different day or an earlier minute. */
internal fun setSystemClock(
    time: TimeSpecResolver,
    triggerAt: Long,
    kind: String,
    label: String,
    daily: Boolean,
    sentAlarms: SentSystemAlarms = SentSystemAlarms(),
    args: JsonObject? = null,
    rawLabel: String = label,
    launcher: SystemClockLauncher,
): JsonObject {
    if (kind == "timer") {
        fun sendTimer(): JsonObject {
            val seconds = time.timerSeconds(triggerAt)
                ?: return alarmError("Clock timer requires 1..$MAX_TIMER_SECONDS whole seconds")
            val request = SystemClockIntent(
                AlarmClock.ACTION_SET_TIMER,
                mapOf(AlarmClock.EXTRA_LENGTH to seconds.toInt()),
                label,
            )
            val result = launchClock(launcher, request)
            if ("error" in result) return result
            return systemTimerResult(result, time, triggerAt, label, seconds)
        }
        return if (args == null) sendTimer() else sentAlarms.sendOnce(args, triggerAt, label, time.zone, ::sendTimer)
    }
    val local = Instant.ofEpochMilli(triggerAt).atZone(time.zone)
    val minute = local.clockMinute()
    val rounded = local != minute
    return sentAlarms.sendOnce(
        minute = minute,
        daily = daily,
        rawLabel = rawLabel,
        effectiveLabel = label,
        delayMillis = if (args?.hasRelativeTimeSpec() == true) triggerAt - time.now else null,
        roundedFrom = local.toLocalDateTime().takeIf { rounded },
        dateLessHourSpec = args?.containsKey("hour") == true,
        nowInstant = Instant.ofEpochMilli(time.now),
    ) {
        val next = try {
            time.isNextOccurrence(minute)
        } catch (e: IllegalArgumentException) {
            return@sendOnce alarmError(e.message ?: "Invalid local alarm time")
        }
        if (!next) {
            return@sendOnce alarmError("Clock only supports the next occurrence of HH:mm; use target=app")
        }
        val request = SystemClockIntent(
            AlarmClock.ACTION_SET_ALARM,
            mapOf(AlarmClock.EXTRA_HOUR to minute.hour, AlarmClock.EXTRA_MINUTES to minute.minute),
            label,
            daily,
        )
        val result = launchClock(launcher, request)
        if ("error" in result) return@sendOnce result
        systemAlarmResult(result, time.now, local, minute, label, daily)
    }
}

private fun systemTimerResult(
    result: JsonObject,
    time: TimeSpecResolver,
    trigger: Long,
    label: String,
    seconds: Long,
): JsonObject {
    val details = alarmDetails(time.zone, trigger, SYSTEM_CLOCK, "timer", label, false, seconds)
    return JsonObject(result + details + ("requested_at_millis" to JsonPrimitive(time.now)))
}

private fun systemAlarmResult(
    result: JsonObject,
    requestedAtMillis: Long,
    target: ZonedDateTime,
    minute: ZonedDateTime,
    label: String,
    daily: Boolean,
): JsonObject {
    val rounded = target != minute
    val sent = "Android Clock alarm request for ${minute.toLocalTime()} already sent."
    val details = buildJsonObject {
        put("delivery", SYSTEM_CLOCK)
        put("hour", minute.hour)
        put("minute", minute.minute)
        put("scheduled_local_time", minute.toLocalDateTime().toString())
        put("requested_at_millis", requestedAtMillis)
        put("requested_at_local", localSeconds.format(Instant.ofEpochMilli(requestedAtMillis).atZone(minute.zone)))
        put("exact_target_millis", target.toInstant().toEpochMilli())
        put("exact_target_local", localSeconds.format(target))
        put("rounded_up_to_whole_minute", rounded)
        put("note", if (rounded) {
            "$sent ACTION_SET_ALARM only supports whole minutes (HH:mm), so exact_target_local was rounded up " +
                "to avoid ringing early. Task complete — do NOT call alarm_reminder again to adjust by 1 minute."
        } else {
            "$sent Task complete."
        })
    }
    val alarm = alarmDetails(minute.zone, minute.toInstant().toEpochMilli(), SYSTEM_CLOCK, "alarm", label, daily)
    return JsonObject(result + alarm + details)
}

private fun registerAppAlarm(context: Context, draft: AlarmEntry): JsonObject {
    if (!hasExactAlarmPermission(context)) {
        val opened = openExactAlarmSettings(context)
        return buildJsonObject {
            put("error", "Permission denied: grant Alarms & reminders access for this app, then retry")
            put("settings_opened", opened)
        }
    }
    val entry = draft.copy(id = AlarmRegistry.nextId(context))
    if (!scheduleAlarmEntry(context, entry)) return alarmError("failed to schedule exact alarm")
    AlarmRegistry.add(context, entry)
    if (entry.preset == ReminderPreset.MORNING_BRIEF) {
        runCatching { me.rerere.rikkahub.service.CompanionAlarmScheduler.sync(context) }
    }
    return buildJsonObject {
        put("id", entry.id)
        put("ai_message", entry.aiMessage && entry.conversationId != null && WakePrefs.aiMessageEnabled(context))
        entry.preset?.let { put("preset", it) }
        if (entry.note != null) put("note_saved", true)
        put("notifications_enabled", NotificationManagerCompat.from(context).areNotificationsEnabled())
    }
}

private fun cancelAlarm(context: Context, args: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonObject {
    val id = args["id"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        ?: return buildJsonObject { put("error", "id is required for cancel") }
    val entry = AlarmRegistry.find(context, id)
        ?: return buildJsonObject { put("error", "no pending alarm with id $id") }
    cancelAlarmEntry(context, entry)
    AlarmRegistry.remove(context, id)
    if (entry.preset == ReminderPreset.MORNING_BRIEF) {
        runCatching { me.rerere.rikkahub.service.CompanionAlarmScheduler.sync(context) }
    }
    return buildJsonObject {
        put("cancelled", id)
    }
}

/** 取消某条已排期的闹钟（不修改 AlarmRegistry，由调用方处理） */
internal fun cancelAlarmEntry(context: Context, entry: AlarmEntry) {
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
    val pendingIntent = alarmPendingIntent(context, entry.id, entry.label, entry.kind)
    runCatching { alarmManager?.cancel(pendingIntent) }
    runCatching { pendingIntent.cancel() }
}

/**
 * 把一条 AlarmEntry 排进 AlarmManager。alarm 类型走 setAlarmClock，reminder 走 setExactAndAllowWhileIdle；
 * 精确闹钟权限没给且 [allowInexactFallback] 为 true 时退化为 setAndAllowWhileIdle（不精确但 Doze 下也会响）。
 */
internal fun scheduleAlarmEntry(
    context: Context,
    entry: AlarmEntry,
    allowInexactFallback: Boolean = false,
): Boolean {
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
    val pendingIntent = alarmPendingIntent(context, entry.id, entry.label, entry.kind)
    return runCatching {
        val canExact = Build.VERSION.SDK_INT < 31 || alarmManager.canScheduleExactAlarms()
        if (entry.kind == "alarm") {
            val showIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                PendingIntent.getActivity(
                    context,
                    entry.id,
                    it,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
            if (canExact) {
                alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(entry.triggerAt, showIntent), pendingIntent)
            } else if (allowInexactFallback) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, entry.triggerAt, pendingIntent)
            } else {
                return false
            }
        } else {
            if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, entry.triggerAt, pendingIntent)
            } else if (allowInexactFallback) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, entry.triggerAt, pendingIntent)
            } else {
                return false
            }
        }
        true
    }.getOrDefault(false)
}

/** 旧的重排调用沿用固定 24 小时间隔；新建每日提醒时传入本地时区，按日历日顺延。 */
internal fun nextDailyTrigger(triggerAt: Long, now: Long, zone: ZoneId = ZoneOffset.UTC): Long {
    if (triggerAt > now) return triggerAt
    val original = Instant.ofEpochMilli(triggerAt).atZone(zone)
    val current = Instant.ofEpochMilli(now).atZone(zone)
    val today = current.toLocalDate()
    val candidate = original.with(today)
    val next = if (candidate.isAfter(current)) candidate else original.with(today.plusDays(1))
    return next.toInstant().toEpochMilli()
}

/** 简单判断当前是否允许排精确闹钟（Android 12+ 需要 "闹钟和提醒" 特殊权限） */
internal fun hasExactAlarmPermission(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < 31) return true
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
    return alarmManager.canScheduleExactAlarms()
}

/** 打开系统的 "闹钟和提醒" 授权页；失败返回 false */
internal fun openExactAlarmSettings(context: Context): Boolean = runCatching {
    context.startActivity(
        Intent(
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}.isSuccess

internal fun alarmPendingIntent(context: Context, id: Int, label: String, kind: String): PendingIntent =
    PendingIntent.getBroadcast(
        context,
        id,
        Intent(context, AlarmReceiver::class.java).apply {
            putExtra("id", id)
            putExtra("label", label)
            putExtra("kind", kind)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
