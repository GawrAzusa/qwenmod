package me.rerere.rikkahub.assistant

import android.provider.AlarmClock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ContextOffloadPolicy
import me.rerere.rikkahub.data.ai.tools.local.ALARM_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.ReminderRepeat
import me.rerere.rikkahub.data.ai.tools.local.SELF_WAKE_MIN_LEAD_MS
import me.rerere.rikkahub.data.ai.tools.local.SELF_WAKE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.SYSTEM_ALARM_RECEIPT
import me.rerere.rikkahub.data.ai.tools.local.SYSTEM_CLOCK
import me.rerere.rikkahub.data.ai.tools.local.SentSystemAlarms
import me.rerere.rikkahub.data.ai.tools.local.SystemAlarmReceipt
import me.rerere.rikkahub.data.ai.tools.local.TimeSpecResolver
import me.rerere.rikkahub.data.ai.tools.local.hasRelativeTimeSpec
import me.rerere.rikkahub.data.ai.tools.local.hasTimeSpec
import me.rerere.rikkahub.data.ai.tools.local.resolveAlarmSpecOrNull
import me.rerere.rikkahub.data.ai.tools.local.resolveSelfWakeTime
import java.security.MessageDigest
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalQueries
import java.util.Locale

internal const val CLOCK_CONFIRMATION = "rikkahub.clockConfirmation"
internal const val TOOL_PREVIEW_SHA256 = "rikkahub.toolPreviewSha256"

internal fun String.sha256() = MessageDigest.getInstance("SHA-256").digest(encodeToByteArray()).toHexString()

internal fun isClockTool(name: String) = name == ALARM_TOOL_NAME || name == SELF_WAKE_TOOL_NAME

internal fun JsonObject?.hasClockEvidence() = this != null &&
    (CLOCK_CONFIRMATION in this || SYSTEM_ALARM_RECEIPT in this || TOOL_PREVIEW_SHA256 in this)

internal fun parseJsonObjectOrNull(text: String): JsonObject? = try {
    Json.parseToJsonElement(text) as? JsonObject
} catch (_: IllegalArgumentException) {
    null
}

internal fun JsonObject.canonical() = JsonObject(toSortedMap().mapValues { it.value.sortedKeys() })

private fun JsonElement.sortedKeys(): JsonElement = when (this) {
    is JsonObject -> canonical()
    is JsonArray -> JsonArray(map { it.sortedKeys() })
    is JsonPrimitive -> this
}

internal fun JsonObject?.stringField(key: String): String? =
    (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.zoneField(key: String): ZoneId? {
    val id = stringField(key)?.takeIf { it.length <= 64 } ?: return null
    return try {
        ZoneId.of(id)
    } catch (_: DateTimeException) {
        null
    }
}

internal fun JsonObject.longField(key: String): Long? =
    (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toLongOrNull()

private fun JsonObject?.intField(key: String): Int? =
    (this?.get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

private fun JsonObject?.hasInvalidOptionalString(key: String): Boolean =
    this != null && key in this && this[key] !is JsonNull && stringField(key) == null

private val clockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

// Keep the instant, not the device's current time zone or a localized display string.
internal class ClockFields(data: JsonObject?, fallbackKind: String?) {
    val kind = data.stringField("kind") ?: fallbackKind
    val seconds = (data.intField("duration_seconds") ?: data.intField("delay_seconds"))?.takeIf { it > 0 }
    val minutes = data.intField("after_minutes")?.takeIf { it > 0 }
        ?: seconds?.takeIf { it % 60 == 0 }?.div(60)
    val hour = data.intField("hour")?.takeIf { it in 0..23 }
    val minute = data.intField("minute")?.takeIf { it in 0..59 }
    val trigger = (data?.get("trigger_at") as? JsonPrimitive)?.let { value ->
        try {
            if (value.isString) {
                value.content.toLongOrNull() ?: Instant.parse(value.content).toEpochMilli()
            } else {
                value.longOrNull
            }
        } catch (_: DateTimeException) {
            null
        } catch (_: ArithmeticException) {
            null // ISO instants beyond the millisecond range.
        }
    }

    fun clockTime(zone: ZoneId): String? = when {
        kind == "timer" -> null
        hour != null && minute != null -> "%02d:%02d".format(Locale.ROOT, hour, minute)
        else -> trigger?.let { clockFormat.format(Instant.ofEpochMilli(it).atZone(zone)) }
    }
}

internal fun JsonObject?.clockAction(wake: Boolean, result: JsonObject? = null): String {
    if (hasInvalidOptionalString("action")) return ""
    val requested = stringField("action") ?: "set"
    val action = if (wake && requested == "schedule") "set" else requested
    if (result == null || "action" !in result) return action
    val returned = result.stringField("action") ?: return ""
    return if (returned == action || returned == requested) action else ""
}

internal fun JsonObject?.clockFields(action: String) = ClockFields(this, if (action == "set_timer") "timer" else null)

// Frame each field separately: preview text and JSON strings can themselves contain delimiters.
internal fun previewBinding(
    kind: String,
    name: String,
    args: JsonObject,
    text: String,
    confirmation: JsonObject,
    receipt: JsonObject?,
): String = buildString {
    fun field(value: String) {
        append(value.length).append(':').append(value)
    }
    field(kind)
    field(name)
    field(args.canonical().toString())
    field(text)
    field(confirmation.canonical().toString())
    field(receipt?.canonical()?.toString().orEmpty())
}.sha256()

/** Only a matching, validated result can confirm the requested action. */
internal fun clockOutcome(
    name: String,
    args: JsonObject?,
    output: List<UIMessagePart>,
    sentAlarms: SentSystemAlarms? = null,
): ToolOutcome {
    if (args == null) return ToolOutcome.Unconfirmed
    val part = output.singleOrNull() as? UIMessagePart.Text ?: return ToolOutcome.Unconfirmed
    val metadata = part.metadata
    val saved = metadata?.get(CLOCK_CONFIRMATION) as? JsonObject
    val hasReceipt = metadata != null && SYSTEM_ALARM_RECEIPT in metadata
    val scheduling = args.clockAction(name == SELF_WAKE_TOOL_NAME) in listOf("set", "set_timer")
    if (metadata != null && TOOL_PREVIEW_SHA256 in metadata) {
        if (saved == null) return ToolOutcome.Unconfirmed
        val kind = ContextOffloadPolicy.previewKind(name, part.text) ?: return ToolOutcome.Unconfirmed
        val binding = previewBinding(kind, name, args, part.text, saved, metadata[SYSTEM_ALARM_RECEIPT] as? JsonObject)
        if (metadata.stringField(TOOL_PREVIEW_SHA256) != binding) return ToolOutcome.Unconfirmed
        if (hasReceipt) {
            if (name != ALARM_TOOL_NAME) return ToolOutcome.Unconfirmed
            val dispatch = SystemAlarmReceipt.restore(args, metadata, sentAlarms) ?: return ToolOutcome.Unconfirmed
            return ToolOutcome.Confirmed(saved, dispatch)
        }
        if (metadata[TOOL_OUTPUT_FAILED] != JsonPrimitive(false)) return ToolOutcome.Unconfirmed
        if (scheduling && saved.stringField("status") != "scheduled") return ToolOutcome.Unconfirmed
        if (saved != clockConfirmation(name, args, saved, preview = true)) return ToolOutcome.Unconfirmed
        return ToolOutcome.Confirmed(saved)
    }

    if (metadata?.get(TOOL_OUTPUT_FAILED) == JsonPrimitive(true)) return ToolOutcome.Failure
    val raw = parseJsonObjectOrNull(part.text) ?: return ToolOutcome.Unconfirmed
    if (raw.indicatesToolFailure(name)) return ToolOutcome.Failure
    val summary = clockConfirmation(name, args, raw) ?: return ToolOutcome.Unconfirmed
    if (metadata != null && CLOCK_CONFIRMATION in metadata && saved != summary) return ToolOutcome.Unconfirmed
    if (!scheduling || raw.stringField("status") != "intent_sent") {
        if (hasReceipt || "deduplicated" in raw) return ToolOutcome.Unconfirmed
        return ToolOutcome.Confirmed(summary)
    }
    val dispatch = if ("deduplicated" in raw) {
        sentAlarms?.restoreRawDuplicate(args, raw)
    } else {
        SystemAlarmReceipt.restoreRaw(args, raw)
    } ?: return ToolOutcome.Unconfirmed
    if (hasReceipt && SystemAlarmReceipt.restore(args, metadata, sentAlarms) != dispatch) return ToolOutcome.Unconfirmed
    return ToolOutcome.Confirmed(summary, dispatch)
}

internal fun clockConfirmation(
    name: String,
    args: JsonObject,
    result: JsonObject,
    preview: Boolean = false,
): JsonObject? {
    if (!isClockTool(name)) return null
    if (listOf("target", "kind").any { args.hasInvalidOptionalString(it) }) return null
    if (listOf("status", "kind", "target", "delivery", "intent_action").any {
            it in result && result.stringField(it) == null
        }
    ) return null
    val wake = name == SELF_WAKE_TOOL_NAME
    val action = args.clockAction(wake, result)
    return buildJsonObject {
        put("action", action)
        when (action) {
            "list", "cancel" -> {
                if (!result.isAppDelivery(args)) return null
                if (action == "list") {
                    val count = if (preview) result.intField("count") else (result["entries"] as? JsonArray)?.size
                    put("count", count?.takeIf { it >= 0 } ?: return null)
                } else {
                    put("cancelled", result.intField("cancelled") ?: return null)
                }
            }
            "open_system_alarms" -> {
                if (wake || result.stringField("status") != "intent_sent") return null
                if (!result.matchesSystemIntent(AlarmClock.ACTION_SHOW_ALARMS)) return null
                put("status", "intent_sent")
            }
            "set", "set_timer" -> {
                if (wake && action == "set_timer") return null
                val fallbackKind = if (action == "set_timer") "timer" else args.stringField("kind")
                val schedule = result.scheduleSummary(args, fallbackKind, wake) ?: return null
                schedule.forEach { (key, value) -> put(key, value) }
            }
            else -> return null
        }
    }
}

// Raw dispatches include delivery details. Compact confirmations must equal the summary exactly.
private val scheduleFields = setOf(
    "action", "status", "kind", "target", "label", "trigger_at", "trigger_at_millis", "formatted_time",
    "scheduled_zone_id", "requested_at_millis", "intent_action", "repeat", "deduplicated", "note", "info", "prompt", "ok",
)
private val timerFields = scheduleFields + setOf("duration_seconds", "delay_seconds", "after_minutes")
private val alarmFields = scheduleFields + setOf(
    "hour", "minute", "scheduled_local_time", "requested_at_local", "exact_target_millis", "exact_target_local",
    "rounded_up_to_whole_minute", "delivery", "id", "ai_message", "preset", "note_saved", "notifications_enabled",
    "self_wake", "reason_saved", "pending_for_conversation", "labeled", "timezone",
)

private fun JsonObject.validTimer(fields: ClockFields): Boolean {
    val seconds = fields.seconds?.toLong() ?: return false
    if ("duration_seconds" in this && this["duration_seconds"] != JsonPrimitive(seconds)) return false
    if ("delay_seconds" in this && this["delay_seconds"] != JsonPrimitive(seconds)) return false
    if ("after_minutes" !in this) return true
    val minutes = fields.minutes ?: return false
    return this["after_minutes"] == JsonPrimitive(minutes) && minutes * 60L == seconds
}

private fun JsonObject.isAppDelivery(args: JsonObject): Boolean {
    fun appOrAbsent(value: String?) = value == null || value == "app"
    return appOrAbsent(args.stringField("target")) && appOrAbsent(stringField("target")) &&
        appOrAbsent(stringField("delivery")) && "intent_action" !in this
}

private fun JsonObject.matchesSystemIntent(action: String): Boolean {
    fun matches(key: String, expected: String) = key !in this || stringField(key) == expected
    return matches("target", SYSTEM_CLOCK) && matches("delivery", SYSTEM_CLOCK) && matches("intent_action", action)
}

// Older app results did not save a zone. A local date still fixes the offset needed to
// reach the reported instant; ZoneOffset rejects differences over 18 hours.
private fun JsonObject.legacyZone(trigger: Long): ZoneOffset {
    val raw = stringField("local_datetime") ?: return ZoneOffset.UTC
    val parsed = DateTimeFormatter.ISO_DATE_TIME.parse(raw)
    parsed.query(TemporalQueries.offset())?.let { return it }
    val localSeconds = LocalDateTime.from(parsed).toEpochSecond(ZoneOffset.UTC)
    return ZoneOffset.ofTotalSeconds(Math.toIntExact(localSeconds - Instant.ofEpochMilli(trigger).epochSecond))
}

private fun JsonObject.matchesSchedule(args: JsonObject, trigger: Long, wake: Boolean, daily: Boolean): Boolean {
    if ("trigger_at_millis" in this && longField("trigger_at_millis") != trigger) return false
    if ("repeat" in this && stringField("repeat") != (if (daily) ReminderRepeat.DAILY else "none")) return false
    if (wake && "repeat" in args && args.stringField("repeat") != "none") return false
    if ("second" in args && ("hour" !in args || args.intField("second") != 0)) return false
    val requestedZone = if ("timezone" in args) args.zoneField("timezone") ?: return false else null
    val resultZone = if ("timezone" in this) zoneField("timezone") ?: return false else null
    if (requestedZone != null && resultZone != null && requestedZone.normalized() != resultZone.normalized()) return false
    val zone = requestedZone ?: resultZone
    val requested = if ("requested_at_millis" in this) longField("requested_at_millis") ?: return false else null
    // Legacy app confirmations can contain only the delivery target, never a partial spec.
    if (!wake && requested == null && !args.hasTimeSpec()) return true
    return try {
        // Without the original sample validate durations independently, or replay an absolute
        // request at its latest possible submission time. Never compare history with wall time.
        val relative = args.hasRelativeTimeSpec()
        val origin = when {
            requested != null -> requested
            relative -> 0L
            else -> Math.subtractExact(trigger, if (wake) SELF_WAKE_MIN_LEAD_MS else 1L)
        }
        val time = TimeSpecResolver(Clock.fixed(Instant.ofEpochMilli(origin), zone ?: args.legacyZone(trigger)))
        val resolved = if (wake) resolveSelfWakeTime(args, time) else time.resolve(args, daily)
        when {
            relative && requested == null -> resolved <= trigger
            zone == null && "hour" in args -> trigger % 60_000L == 0L
            else -> resolved == trigger
        }
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: DateTimeException) {
        false
    } catch (_: ArithmeticException) {
        false
    }
}

private fun JsonObject.scheduleSummary(
    args: JsonObject,
    fallbackKind: String?,
    wake: Boolean,
): JsonObject? {
    val fields = ClockFields(this, fallbackKind)
    val kind = fields.kind
    if (fallbackKind != null && kind != fallbackKind) return null
    val timer = when (kind) {
        "timer" -> true
        "alarm", "reminder" -> false
        "self_wake" -> if (wake) false else return null
        null -> "duration_seconds" in this || "delay_seconds" in this || "after_minutes" in this
        else -> return null
    }
    val allowed = if (timer) timerFields else alarmFields
    if (!allowed.containsAll(keys)) return null
    val status = stringField("status")
    if (status != "scheduled" && "trigger_at" in this && fields.trigger == null) return null
    val hasClock = "hour" in this || "minute" in this
    if (timer) {
        if (!validTimer(fields)) return null
    } else if (hasClock) {
        if (status == "scheduled") return null
        if (fields.hour == null || this["hour"] != JsonPrimitive(fields.hour)) return null
        if (fields.minute == null || this["minute"] != JsonPrimitive(fields.minute)) return null
    }
    val hasTime = !timer && (hasClock || fields.trigger != null)
    when (status) {
        "intent_sent" -> {
            if (wake || kind == "reminder") return null
            val expectedIntent = if (timer) AlarmClock.ACTION_SET_TIMER else AlarmClock.ACTION_SET_ALARM
            if (!matchesSystemIntent(expectedIntent)) return null
            if (!timer && !hasClock) return null
            val spec = resolveAlarmSpecOrNull(args) ?: return null
            val effectiveKind = kind ?: if (timer) "timer" else "alarm"
            if (!spec.useSystemClock || effectiveKind != spec.kind) return null
        }
        "scheduled", null -> {
            if (timer || !isAppDelivery(args)) return null
            val daily = if (wake) false else {
                val spec = resolveAlarmSpecOrNull(args) ?: return null
                if (spec.useSystemClock || (kind ?: "alarm") != spec.kind) return null
                spec.repeat == ReminderRepeat.DAILY
            }
            if (status == "scheduled") {
                val trigger = fields.trigger ?: return null
                if (!matchesSchedule(args, trigger, wake, daily)) return null
            } else if (!hasTime && stringField("label").isNullOrBlank()) {
                return null
            }
        }
        else -> return null
    }
    return buildJsonObject {
        if (status != null) put("status", status)
        if (kind != null) put("kind", kind)
        if (status == "scheduled") {
            for (key in listOf("timezone", "requested_at_millis", "repeat")) {
                this@scheduleSummary[key]?.let { put(key, it) }
            }
        }
        when {
            hasClock -> {
                put("hour", fields.hour)
                put("minute", fields.minute)
            }
            hasTime -> put("trigger_at", fields.trigger)
            fields.minutes != null -> put("after_minutes", fields.minutes)
            fields.seconds != null -> put("duration_seconds", fields.seconds)
            else -> put("labeled", true)
        }
    }
}
