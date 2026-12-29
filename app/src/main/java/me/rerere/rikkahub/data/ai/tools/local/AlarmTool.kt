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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.assistant.CLOCK_CONFIRMATION
import me.rerere.rikkahub.assistant.TOOL_OUTPUT_FAILED
import me.rerere.rikkahub.data.WakePrefs
import me.rerere.rikkahub.service.AlarmReceiver
import java.security.MessageDigest
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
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

internal fun Tool.withSentSystemAlarms(sentAlarms: SentSystemAlarms): Tool =
    if (name != ALARM_TOOL_NAME) this else copy(execute = { args -> withContext(sentAlarms) { execute(args) } })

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

private data class ResolvedAlarm(
    val triggerAt: Long,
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

private fun resolveAlarm(args: JsonObject, time: TimeSpecResolver): ResolvedAlarm {
    val requestedTarget = args["target"]?.jsonPrimitive?.contentOrNull
    require(requestedTarget == null || requestedTarget == SYSTEM_CLOCK || requestedTarget == "app") {
        "target must be system_clock or app"
    }
    val preset = args["preset"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
    require(preset == null || preset == ReminderPreset.MORNING_BRIEF) { "unknown preset: $preset" }
    require("days" !in args) { "days is not supported; use repeat=none or daily" }
    val repeat = if (preset != null) ReminderRepeat.DAILY else when (args["repeat"]?.jsonPrimitive?.contentOrNull) {
        null, "none", "" -> null
        ReminderRepeat.DAILY -> ReminderRepeat.DAILY
        else -> throw IllegalArgumentException("repeat must be none or daily")
    }
    val triggerAt = time.resolve(args, daily = repeat == ReminderRepeat.DAILY)
    val aiMessage = args["ai_message"]?.let {
        requireNotNull(it.jsonPrimitive.booleanOrNull) { "ai_message must be a boolean" }
    }
    val wantsAi = aiMessage == true || preset != null
    val userLabel = args["label"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
    val requestedKind = args["kind"]?.jsonPrimitive?.contentOrNull
    val setTimer = args["action"]?.jsonPrimitive?.contentOrNull == "set_timer"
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
    return ResolvedAlarm(triggerAt, kind, userLabel, repeat, preset, wantsAi, useSystemClock)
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
            relative = args.hasRelativeTimeSpec(),
            dateLessHourSpec = "hour" in args,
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
    return JsonObject(registration + details)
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
    if (target == "app") put("status", "scheduled")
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

private fun JsonObject.hasRelativeTimeSpec(): Boolean = "after_minutes" in this || "delay_seconds" in this

internal const val SYSTEM_ALARM_RECEIPT = "rikkahub.systemAlarm"

// The unified Tool owns its input and output. Keep neither the label nor free-form output in a preview.
// Rebuild the original envelope (including the note) from the same formatter used on dispatch.
internal object SystemAlarmReceipt {
    private fun String.sha256() = MessageDigest.getInstance("SHA-256").digest(encodeToByteArray()).toHexString()

    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun capture(args: JsonObject, result: JsonObject): JsonObject? =
        if (matches(args, result)) receipt(args, result) else null

    private fun receipt(args: JsonObject, result: JsonObject) = buildJsonObject {
        val trigger = result.getValue("trigger_at_millis")
        put("status", "intent_sent")
        put("kind", result.getValue("kind"))
        put("trigger_at", trigger)
        put("scheduled_zone_id", result.getValue("scheduled_zone_id"))
        if (result.string("kind") == "timer") {
            val seconds = result.getValue("duration_seconds").jsonPrimitive.long
            put("duration_seconds", seconds)
            put("requested_at_millis", trigger.jsonPrimitive.long - seconds * 1000L)
        } else {
            put("requested_at_local", result.getValue("requested_at_local"))
            put("exact_target_local", result.getValue("exact_target_local"))
            put("rounded_up_to_whole_minute", result.getValue("rounded_up_to_whole_minute"))
            put("daily", result.string("repeat") == ReminderRepeat.DAILY)
        }
        put("label_sha256", result.getValue("label").jsonPrimitive.content.sha256())
        // Bind the time spec and all reconstructed fields, not just the label.
        put("call_sha256", "$args\n$result".sha256())
    }

    fun matches(args: JsonObject, result: JsonObject): Boolean {
        val trigger = (result["trigger_at_millis"] as? JsonPrimitive)?.longOrNull ?: return false
        return replay(args, result, trigger) == result
    }

    // Older alarms retained only the trigger and offset. Check every field they did
    // retain against a possible dispatch, without upgrading them to full receipts.
    fun matchesLegacyAlarm(args: JsonObject, result: JsonObject, trigger: Instant, offset: ZoneOffset): Boolean {
        if (result.string("target") != SYSTEM_CLOCK || result.string("kind") != "alarm") return false
        val expected = try {
            val fields = buildJsonObject {
                put("scheduled_zone_id", offset.id)
                if ("requested_at_local" !in result) {
                    val requested = if (args.hasRelativeTimeSpec()) {
                        trigger.minusMillis(TimeSpecResolver(Clock.fixed(Instant.EPOCH, offset)).resolve(args))
                    } else trigger.minus(1, ChronoUnit.MINUTES)
                    put("requested_at_local", localSeconds.format(requested.atOffset(offset)))
                    put("exact_target_local", localSeconds.format(trigger.atOffset(offset)))
                }
            }
            replay(args, JsonObject(fields + result), trigger.toEpochMilli()) ?: return false
        } catch (_: IllegalArgumentException) {
            return false
        } catch (_: ArithmeticException) {
            return false
        }
        if (expected.string("repeat") == ReminderRepeat.DAILY && "repeat" !in result) return false
        return result.all { (key, value) -> expected[key] == value }
    }

    // Re-resolve against the original request instant, never the approval resume clock.
    private fun replay(args: JsonObject, fields: JsonObject, trigger: Long): JsonObject? {
        if (args.string("action") !in listOf("set", "set_timer")) return null
        val zone = fields.string("scheduled_zone_id")?.takeIf { it.length <= 64 } ?: return null
        return try {
            val zoneId = ZoneId.of(zone)
            when (fields.string("kind")) {
                "timer" -> {
                    val seconds = (fields["duration_seconds"] as? JsonPrimitive)?.longOrNull ?: return null
                    if (seconds !in 1L..MAX_TIMER_SECONDS.toLong()) return null
                    val requested = Instant.ofEpochMilli(Math.subtractExact(trigger, seconds * 1000L))
                    val alarm = resolveAlarm(args, TimeSpecResolver(Clock.fixed(requested, zoneId)))
                    if (alarm.kind != "timer" || !alarm.useSystemClock || alarm.triggerAt != trigger) return null
                    systemTimerResult(clockResult(AlarmClock.ACTION_SET_TIMER, null), zoneId, trigger, alarm.label, seconds)
                }
                "alarm" -> alarmResult(args, fields, trigger, zoneId)
                else -> null
            }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: DateTimeException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun alarmResult(args: JsonObject, fields: JsonObject, trigger: Long, zone: ZoneId): JsonObject? {
        val requested = fields.string("requested_at_local")?.takeIf { it.length <= 32 } ?: return null
        val exact = fields.string("exact_target_local")?.takeIf { it.length <= 32 } ?: return null
        val rounded = fields["rounded_up_to_whole_minute"] == JsonPrimitive(true)
        val local = LocalDateTime.parse(requested)
        // Wall times on the wire omit milliseconds. A relative delay can straddle two
        // seconds; an unrounded result instead fixes the request instant exactly.
        val relative = args.hasRelativeTimeSpec()
        val candidates = if (relative && !rounded) {
            val delay = TimeSpecResolver(Clock.fixed(Instant.EPOCH, zone)).resolve(args)
            listOf(Instant.ofEpochMilli(Math.subtractExact(trigger, delay)))
        } else {
            zone.rules.getValidOffsets(local).flatMap { offset ->
                val start = local.toInstant(offset)
                if (relative) listOf(start, start.plusMillis(999)) else listOf(start)
            }
        }
        for (instant in candidates) {
            if (localSeconds.format(instant.atZone(zone)) != requested) continue
            val time = TimeSpecResolver(Clock.fixed(instant, zone))
            val alarm = resolveAlarm(args, time)
            if (!alarm.useSystemClock || alarm.kind != "alarm") return null
            val target = Instant.ofEpochMilli(alarm.triggerAt).atZone(zone)
            val minute = target.clockMinute()
            if (localSeconds.format(target) != exact || (target != minute) != rounded ||
                minute.toInstant() != Instant.ofEpochMilli(trigger) || !time.isNextOccurrence(minute)
            ) continue
            return systemAlarmResult(
                clockResult(AlarmClock.ACTION_SET_ALARM, null), minute, alarm.label, alarm.repeat != null,
                rounded, requested, exact,
            )
        }
        return null
    }

    fun restore(args: JsonObject, metadata: JsonObject): JsonObject? {
        if (metadata[TOOL_OUTPUT_FAILED] != JsonPrimitive(false)) return null
        val confirmation = metadata[CLOCK_CONFIRMATION] as? JsonObject ?: return null
        val saved = metadata[SYSTEM_ALARM_RECEIPT] as? JsonObject ?: return null
        if (confirmation.string("action") != args.string("action") || confirmation.string("status") != "intent_sent") return null
        val trigger = (saved["trigger_at"] as? JsonPrimitive)?.longOrNull ?: return null
        val result = replay(args, saved, trigger) ?: return null
        if (confirmation["kind"] != result["kind"]) return null
        if (result.string("kind") == "timer") {
            val seconds = result.getValue("duration_seconds").jsonPrimitive.long
            val durationMatches = if (seconds % 60L == 0L) {
                confirmation["after_minutes"] == JsonPrimitive(seconds / 60L)
            } else {
                confirmation["duration_seconds"] == JsonPrimitive(seconds)
            }
            if (!durationMatches) return null
        } else if (confirmation["hour"] != result["hour"] || confirmation["minute"] != result["minute"]) {
            return null
        }
        // Exact equality also rejects missing, extra or mistyped fields and mismatched label/call digests.
        return result.takeIf { receipt(args, it) == saved }
    }
}

internal class SentSystemAlarms : AbstractCoroutineContextElement(SentSystemAlarms) {
    companion object Key : CoroutineContext.Key<SentSystemAlarms>

    // Only legacy results without a zone ID use the trigger offset.
    private data class SentRecord(
        val isRelative: Boolean,
        val delayMillis: Long?,
        val zone: ZoneId?,
        val offset: ZoneOffset,
        val triggerInstant: Instant,
        val scheduledLocal: LocalDateTime,
        val roundedFrom: LocalDateTime?,
        val daily: Boolean,
        val effectiveLabel: String,
        val result: JsonObject,
    ) {
        fun matchesZone(currentZone: ZoneId): Boolean =
            if (zone != null) zone == currentZone else currentZone.rules.getOffset(triggerInstant) == offset

        fun matchesRawTruncated(
            incomingLocal: LocalDateTime,
            dateLessHourSpec: Boolean,
            nowInstant: Instant,
            currentZone: ZoneId,
        ): Boolean {
            val raw = roundedFrom?.truncatedTo(ChronoUnit.MINUTES) ?: return false
            if (!nowInstant.isBefore(triggerInstant)) return false
            if (raw == incomingLocal) return true
            if (!dateLessHourSpec) return false
            val localNow = nowInstant.atZone(currentZone).toLocalDateTime()
            return !localNow.isBefore(raw) && incomingLocal == raw.plusDays(1)
        }
    }

    private val records = mutableListOf<SentRecord>()
    private data class TimerKey(val durationSeconds: Long, val effectiveLabel: String)
    private val timers = mutableMapOf<TimerKey, JsonObject>()

    @Synchronized
    fun sendOnce(durationSeconds: Long, effectiveLabel: String, send: () -> JsonObject): JsonObject {
        val key = TimerKey(durationSeconds, effectiveLabel)
        timers[key]?.let { return duplicateOf(it) }
        val result = send()
        if (result.stringOrNull("status") == "intent_sent") timers[key] = result
        return result
    }

    private fun JsonObject.stringOrNull(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.booleanOrNull(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun duplicateOf(original: JsonObject) = JsonObject(original + buildJsonObject {
        put("deduplicated", true)
        val originalNote = original.stringOrNull("note")
        put("note", if (originalNote.isNullOrBlank()) "Duplicate skipped." else "Duplicate skipped. $originalNote")
    })

    private fun parseRestoredSchedule(result: JsonObject, triggerInstant: Instant): Pair<LocalDateTime, ZoneOffset>? {
        result.stringOrNull("scheduled_local_time")?.let { scheduledText ->
            return try {
                val scheduledLocal = LocalDateTime.parse(scheduledText)
                val offsetSeconds = Math.subtractExact(scheduledLocal.toEpochSecond(ZoneOffset.UTC), triggerInstant.epochSecond)
                if (offsetSeconds !in -64_800L..64_800L) return null
                scheduledLocal to ZoneOffset.ofTotalSeconds(offsetSeconds.toInt())
            } catch (_: DateTimeException) {
                null
            } catch (_: ArithmeticException) {
                null
            }
        }
        val formattedText = result.stringOrNull("formatted_time") ?: return null
        return try {
            val parsed = OffsetDateTime.parse(formattedText, alarmFormat)
            if (parsed.toInstant() != triggerInstant.truncatedTo(ChronoUnit.SECONDS)) return null
            parsed.toLocalDateTime().truncatedTo(ChronoUnit.MINUTES) to parsed.offset
        } catch (_: DateTimeParseException) {
            null
        }
    }

    @Synchronized
    fun restoreFromTurnMessages(messages: List<UIMessage>) {
        if (messages.lastOrNull()?.role != MessageRole.ASSISTANT) return
        val lastUserIndex = messages.indexOfLast {
            it.role == MessageRole.USER && !it.isSynthetic && !it.isNoticeOnly && !it.isContextCheckpoint
        }
        for (message in messages.subList(lastUserIndex + 1, messages.size)) {
            if (message.role != MessageRole.ASSISTANT) continue
            for (part in message.getTools()) {
                if (part.toolName != ALARM_TOOL_NAME || !part.isExecuted) continue
                val output = part.output.filterIsInstance<UIMessagePart.Text>().singleOrNull() ?: continue
                val (args, result) = try {
                    val parsedArgs = Json.parseToJsonElement(part.input) as? JsonObject ?: continue
                    val metadata = output.metadata
                    val parsedResult = if (metadata != null && SYSTEM_ALARM_RECEIPT in metadata) {
                        // Each Tool owns its input and receipt, even when the provider omits or reuses IDs.
                        SystemAlarmReceipt.restore(parsedArgs, metadata) ?: continue
                    } else {
                        val raw = Json.parseToJsonElement(output.text) as? JsonObject ?: continue
                        val legacyAlarm = "scheduled_zone_id" !in raw &&
                            raw.stringOrNull("intent_action") == AlarmClock.ACTION_SET_ALARM
                        if (!legacyAlarm && !SystemAlarmReceipt.matches(parsedArgs, raw)) continue
                        raw
                    }
                    parsedArgs to parsedResult
                } catch (_: SerializationException) {
                    continue
                }
                if (result.stringOrNull("status") != "intent_sent") continue
                if (result.booleanOrNull("deduplicated") == true) continue
                val effectiveLabel = result.stringOrNull("label") ?: continue
                if (result.stringOrNull("intent_action") == AlarmClock.ACTION_SET_TIMER) {
                    val seconds = (result["duration_seconds"] as? JsonPrimitive)?.longOrNull ?: continue
                    timers.putIfAbsent(TimerKey(seconds, effectiveLabel), result)
                    continue
                }
                if (result.stringOrNull("intent_action") != AlarmClock.ACTION_SET_ALARM) continue
                val triggerInstant = result.stringOrNull("trigger_at")?.let {
                    try {
                        Instant.parse(it)
                    } catch (_: DateTimeParseException) {
                        null
                    }
                } ?: continue
                val (scheduledLocal, offset) = parseRestoredSchedule(result, triggerInstant) ?: continue
                val zone = if ("scheduled_zone_id" in result) {
                    val id = result["scheduled_zone_id"] as? JsonPrimitive ?: continue
                    if (!id.isString) continue
                    try {
                        ZoneId.of(id.content)
                    } catch (_: DateTimeException) {
                        continue
                    }
                } else {
                    if (!SystemAlarmReceipt.matchesLegacyAlarm(args, result, triggerInstant, offset)) continue
                    null
                }
                val isRelative = args.hasRelativeTimeSpec()
                val rounded = result.booleanOrNull("rounded_up_to_whole_minute") == true
                val resolved = if (isRelative || rounded) {
                    try {
                        TimeSpecResolver(Clock.fixed(Instant.EPOCH, zone ?: offset)).resolve(args)
                    } catch (_: IllegalArgumentException) {
                        continue
                    }
                } else null
                val roundedFrom = if (rounded) {
                    result.stringOrNull("exact_target_local")?.let { raw ->
                        try {
                            val target = LocalDateTime.parse(raw)
                            // The result stores whole seconds; recover explicit fractions without changing the scheduled date.
                            if (isRelative) target else target.withNano(Instant.ofEpochMilli(checkNotNull(resolved)).nano)
                        } catch (_: DateTimeParseException) {
                            null
                        }
                    }
                } else null
                records += SentRecord(
                    isRelative = isRelative,
                    delayMillis = resolved.takeIf { isRelative },
                    zone = zone,
                    offset = offset,
                    triggerInstant = triggerInstant,
                    scheduledLocal = scheduledLocal,
                    roundedFrom = roundedFrom,
                    daily = result.stringOrNull("repeat") == ReminderRepeat.DAILY,
                    effectiveLabel = effectiveLabel,
                    result = result,
                )
            }
        }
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
        val incomingLocal = minute.toLocalDateTime()
        val original = if (delayMillis != null) {
            records.firstOrNull { prior ->
                prior.isRelative &&
                    prior.delayMillis == delayMillis &&
                    prior.daily == daily &&
                    prior.effectiveLabel == effectiveLabel &&
                    prior.matchesZone(minute.zone)
            }?.result
        } else {
            val explicitMatch = records.firstOrNull { prior ->
                !prior.isRelative &&
                    prior.daily == daily &&
                    prior.scheduledLocal == incomingLocal &&
                    prior.roundedFrom == roundedFrom &&
                    prior.offset == minute.offset &&
                    prior.effectiveLabel == effectiveLabel &&
                    prior.matchesZone(minute.zone)
            }?.result
            // Only whole-minute corrections can alias a rounded relative alarm, even without a label.
            if (explicitMatch != null || roundedFrom != null) {
                explicitMatch
            } else {
                val matchingRelatives = records.filter { prior ->
                    prior.isRelative && prior.roundedFrom != null &&
                        prior.daily == daily &&
                        ((prior.scheduledLocal == incomingLocal && prior.offset == minute.offset) ||
                            prior.matchesRawTruncated(incomingLocal, dateLessHourSpec, nowInstant, minute.zone)) &&
                        prior.matchesZone(minute.zone)
                }
                (matchingRelatives.firstOrNull { it.effectiveLabel == effectiveLabel }
                    ?: if (rawLabel.isEmpty()) matchingRelatives.firstOrNull() else null)?.result
            }
        }
        if (original != null) return duplicateOf(original)
        val result = send()
        if ("error" in result) return result
        records += SentRecord(
            isRelative = delayMillis != null,
            delayMillis = delayMillis,
            zone = minute.zone,
            offset = minute.offset,
            triggerInstant = minute.toInstant(),
            scheduledLocal = incomingLocal,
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

/** Clock has no date or seconds fields for alarms. Never send a different day or an earlier minute. */
internal fun setSystemClock(
    time: TimeSpecResolver,
    triggerAt: Long,
    kind: String,
    label: String,
    daily: Boolean,
    sentAlarms: SentSystemAlarms = SentSystemAlarms(),
    relative: Boolean = false,
    dateLessHourSpec: Boolean = false,
    rawLabel: String = label,
    launcher: SystemClockLauncher,
): JsonObject {
    if (kind == "timer") {
        val duration = triggerAt - time.now
        if (duration !in 1_000L..MAX_TIMER_SECONDS * 1_000L || duration % 1000 != 0L) {
            return alarmError("Clock timer requires 1..$MAX_TIMER_SECONDS whole seconds")
        }
        val seconds = duration / 1000L
        return sentAlarms.sendOnce(seconds, label) {
            val request = SystemClockIntent(
                AlarmClock.ACTION_SET_TIMER,
                mapOf(AlarmClock.EXTRA_LENGTH to seconds.toInt()),
                label,
            )
            val result = launchClock(launcher, request)
            if ("error" in result) return@sendOnce result
            systemTimerResult(result, time.zone, triggerAt, label, seconds)
        }
    }
    val local = Instant.ofEpochMilli(triggerAt).atZone(time.zone)
    val minute = local.clockMinute()
    val rounded = local != minute
    return sentAlarms.sendOnce(
        minute = minute,
        daily = daily,
        rawLabel = rawLabel,
        effectiveLabel = label,
        delayMillis = if (relative) triggerAt - time.now else null,
        roundedFrom = local.toLocalDateTime().takeIf { rounded },
        dateLessHourSpec = dateLessHourSpec,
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
        systemAlarmResult(
            result, minute, label, daily, rounded,
            localSeconds.format(Instant.ofEpochMilli(time.now).atZone(time.zone)), localSeconds.format(local),
        )
    }
}

private fun systemTimerResult(result: JsonObject, zone: ZoneId, trigger: Long, label: String, seconds: Long) =
    JsonObject(result + alarmDetails(zone, trigger, SYSTEM_CLOCK, "timer", label, false, seconds))

private fun systemAlarmResult(
    result: JsonObject,
    minute: ZonedDateTime,
    label: String,
    daily: Boolean,
    rounded: Boolean,
    requested: String,
    exact: String,
): JsonObject {
    val sent = "Android Clock alarm request for ${minute.toLocalTime()} already sent."
    val details = buildJsonObject {
        put("delivery", SYSTEM_CLOCK)
        put("hour", minute.hour)
        put("minute", minute.minute)
        put("scheduled_local_time", minute.toLocalDateTime().toString())
        put("requested_at_local", requested)
        put("exact_target_local", exact)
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