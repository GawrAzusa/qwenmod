package me.rerere.rikkahub.assistant

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.ALARM_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.SELF_WAKE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.SYSTEM_ALARM_RECEIPT
import me.rerere.rikkahub.data.ai.tools.local.SystemAlarmReceipt
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val CLOCK_CONFIRMATION = "rikkahub.clockConfirmation"
internal fun isClockTool(name: String) = name == ALARM_TOOL_NAME || name == SELF_WAKE_TOOL_NAME

private fun JsonObject?.field(key: String) = (this?.get(key) as? JsonPrimitive)?.contentOrNull
private val clockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

// Keep the instant, not the device's current time zone or a localized display string.
internal class ClockFields(data: JsonObject?, fallbackKind: String?) {
    val kind = data.field("kind") ?: fallbackKind
    val seconds = (data.field("duration_seconds") ?: data.field("delay_seconds"))?.toIntOrNull()?.takeIf { it > 0 }
    val minutes = data.field("after_minutes")?.toIntOrNull()?.takeIf { it > 0 }
        ?: seconds?.takeIf { it % 60 == 0 }?.div(60)
    val hour = data.field("hour")?.toIntOrNull()?.takeIf { it in 0..23 }
    val minute = data.field("minute")?.toIntOrNull()?.takeIf { it in 0..59 }
    val trigger = data.field("trigger_at")?.let { value ->
        try {
            value.toLongOrNull() ?: Instant.parse(value).toEpochMilli()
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

internal fun JsonObject?.clockAction(wake: Boolean): String = when (val action = field("action")) {
    null -> "set"
    "schedule" -> if (wake) "set" else action
    else -> action
}

internal fun JsonObject?.clockFields(action: String) = ClockFields(this, if (action == "set_timer") "timer" else null)

/** Only a matching, validated result can confirm the requested action. */
internal fun clockOutcome(name: String, args: JsonObject?, output: List<UIMessagePart>): ToolOutcome {
    val part = output.singleOrNull() as? UIMessagePart.Text ?: return ToolOutcome.Unconfirmed
    val metadata = part.metadata
    if (metadata?.get(TOOL_OUTPUT_FAILED) == JsonPrimitive(true)) return ToolOutcome.Failure
    val saved = metadata?.get(CLOCK_CONFIRMATION) as? JsonObject
    if (metadata != null && CLOCK_CONFIRMATION in metadata && saved == null) return ToolOutcome.Unconfirmed
    if (metadata != null && SYSTEM_ALARM_RECEIPT in metadata) {
        if (name != ALARM_TOOL_NAME || args == null || saved == null ||
            SystemAlarmReceipt.restore(args, metadata) == null
        ) return ToolOutcome.Unconfirmed
        return ToolOutcome.Confirmed(saved)
    }
    // If the original result is still present, its summary must agree with any attached confirmation.
    val preview = saved?.takeUnless { part.text.trimStart().startsWith("{") }
    val result = preview ?: try {
        Json.parseToJsonElement(part.text) as? JsonObject ?: return ToolOutcome.Unconfirmed
    } catch (_: IllegalArgumentException) {
        return ToolOutcome.Unconfirmed
    }
    if (result.indicatesToolFailure(name)) return ToolOutcome.Failure
    val summary = clockConfirmation(name, args, result, preview != null) ?: return ToolOutcome.Unconfirmed
    if (saved != null && saved != summary) return ToolOutcome.Unconfirmed
    return ToolOutcome.Confirmed(summary)
}

internal fun clockConfirmation(
    name: String,
    args: JsonObject?,
    result: JsonObject,
    preview: Boolean = false,
): JsonObject? {
    val wake = name == SELF_WAKE_TOOL_NAME
    val action = args.clockAction(wake)
    return buildJsonObject {
        put("action", action)
        when (action) {
            "list" -> {
                val count = if (preview) result.field("count")?.toIntOrNull() else (result["entries"] as? JsonArray)?.size
                put("count", count?.takeIf { it >= 0 } ?: return null)
            }
            "cancel" -> put("cancelled", result.field("cancelled")?.toIntOrNull() ?: return null)
            "open_system_alarms" -> {
                if (wake || result.field("status") != "intent_sent") return null
                put("status", "intent_sent")
            }
            "set", "set_timer" -> {
                if (wake && action == "set_timer") return null
                val kind = if (action == "set_timer") "timer" else args.field("kind")
                val schedule = result.scheduleSummary(kind, wake, preview) ?: return null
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
    "self_wake", "reason_saved", "pending_for_conversation", "labeled",
)

private fun JsonObject.validTimer(fields: ClockFields, saved: Boolean): Boolean {
    // Whole-minute previews store minutes alone. Raw results must supply the actual seconds.
    val seconds = fields.seconds?.toLong() ?: fields.minutes?.takeIf { saved }?.times(60L) ?: return false
    if ("duration_seconds" in this && this["duration_seconds"] != JsonPrimitive(seconds)) return false
    if ("delay_seconds" in this && this["delay_seconds"] != JsonPrimitive(seconds)) return false
    if ("after_minutes" !in this) return true
    val minutes = fields.minutes ?: return false
    return this["after_minutes"] == JsonPrimitive(minutes) && minutes * 60L == seconds
}

private fun JsonObject.scheduleSummary(fallbackKind: String?, wake: Boolean, saved: Boolean): JsonObject? {
    if ("status" in this && field("status") == null || "kind" in this && field("kind") == null) return null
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
    if ("trigger_at" in this && fields.trigger == null) return null
    val hasClock = "hour" in this || "minute" in this
    if (timer) {
        if (wake || field("target") == "app" || !validTimer(fields, saved)) return null
    } else if (hasClock) {
        if (fields.hour == null || this["hour"] != JsonPrimitive(fields.hour)) return null
        if (fields.minute == null || this["minute"] != JsonPrimitive(fields.minute)) return null
    }
    val hasTime = !timer && (hasClock || fields.trigger != null)
    val status = field("status")
    when (status) {
        "intent_sent" -> {
            if (wake || kind == "reminder") return null
            if (!timer && !hasTime) return null
        }
        null, "scheduled" -> {
            if (field("target") == "system_clock") return null
            if (!hasTime && !timer) {
                // Legacy unscheduled envelopes may carry just a label, never a partial time.
                if (status != null) return null
                val label = this["label"] as? JsonPrimitive
                val labeled = if (saved) this["labeled"] == JsonPrimitive(true)
                    else label != null && label.isString && label.content.isNotBlank()
                if (!labeled) return null
            }
        }
        else -> return null
    }
    return buildJsonObject {
        if (status != null) put("status", status)
        if (kind != null) put("kind", kind)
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
