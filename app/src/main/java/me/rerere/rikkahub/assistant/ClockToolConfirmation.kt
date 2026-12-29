package me.rerere.rikkahub.assistant

import android.provider.AlarmClock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.ALARM_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.SELF_WAKE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.SYSTEM_ALARM_RECEIPT
import me.rerere.rikkahub.data.ai.tools.local.SYSTEM_CLOCK
import me.rerere.rikkahub.data.ai.tools.local.SystemAlarmReceipt
import me.rerere.rikkahub.data.ai.tools.local.resolveAlarmSpecOrNull
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val CLOCK_CONFIRMATION = "rikkahub.clockConfirmation"
internal fun isClockTool(name: String) = name == ALARM_TOOL_NAME || name == SELF_WAKE_TOOL_NAME

private fun JsonObject?.stringField(key: String): String? =
    (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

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

internal fun JsonObject?.clockAction(wake: Boolean): String = when {
    this.hasInvalidOptionalString("action") -> ""
    else -> when (val action = stringField("action")) {
        null -> "set"
        "schedule" -> if (wake) "set" else action
        else -> action
    }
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
    val isJsonText = part.text.trimStart().startsWith("{")
    val preview = saved?.takeUnless { isJsonText }
    if (!isJsonText && preview == null) return ToolOutcome.Unconfirmed
    val result = preview ?: try {
        Json.parseToJsonElement(part.text) as? JsonObject ?: return ToolOutcome.Unconfirmed
    } catch (_: IllegalArgumentException) {
        return ToolOutcome.Unconfirmed
    }
    if (result.indicatesToolFailure(name)) return ToolOutcome.Failure
    val wake = name == SELF_WAKE_TOOL_NAME
    val action = args.clockAction(wake)
    if (preview != null) {
        if (args == null) return ToolOutcome.Unconfirmed
        if (action in listOf("set", "set_timer")) {
            val status = preview.stringField("status")
            if (status == "intent_sent") return ToolOutcome.Unconfirmed
            if (name == ALARM_TOOL_NAME) {
                val spec = resolveAlarmSpecOrNull(args) ?: return ToolOutcome.Unconfirmed
                if (spec.useSystemClock) return ToolOutcome.Unconfirmed
                if (status != "scheduled") return ToolOutcome.Unconfirmed
                if ((preview.stringField("kind") ?: "alarm") != spec.kind) return ToolOutcome.Unconfirmed
            } else if (wake) {
                val rawAction = args.stringField("action")
                if (rawAction != null && rawAction != "set" && rawAction != "schedule") return ToolOutcome.Unconfirmed
                if (status != "scheduled") return ToolOutcome.Unconfirmed
            } else {
                return ToolOutcome.Unconfirmed
            }
        }
    } else if (action in listOf("set", "set_timer") && result.stringField("status") == "intent_sent") {
        if (name != ALARM_TOOL_NAME || args == null || SystemAlarmReceipt.restoreRaw(args, result) == null) {
            return ToolOutcome.Unconfirmed
        }
    }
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
    if (!isClockTool(name)) return null
    if (listOf("action", "target", "kind").any { args.hasInvalidOptionalString(it) }) return null
    if (listOf("action", "status", "kind", "target", "delivery", "intent_action").any {
            it in result && result.stringField(it) == null
        }
    ) return null
    val wake = name == SELF_WAKE_TOOL_NAME
    val rawRequestedAction = args.stringField("action")
    val action = args.clockAction(wake)
    if ("action" in result) {
        val returnedAction = result.stringField("action") ?: return null
        val matches = returnedAction == action ||
            (wake && rawRequestedAction == "schedule" && returnedAction == "schedule")
        if (!matches) return null
    }
    val requestedTarget = args.stringField("target")
    val resultTarget = result.stringField("target")
    val delivery = result.stringField("delivery")
    return buildJsonObject {
        put("action", action)
        when (action) {
            "list" -> {
                if (requestedTarget != null && requestedTarget != "app") return null
                if (resultTarget != null && resultTarget != "app") return null
                if (delivery != null && delivery != "app") return null
                if ("intent_action" in result) return null
                val count = if (preview) result.intField("count") else (result["entries"] as? JsonArray)?.size
                put("count", count?.takeIf { it >= 0 } ?: return null)
            }
            "cancel" -> {
                if (requestedTarget != null && requestedTarget != "app") return null
                if (resultTarget != null && resultTarget != "app") return null
                if (delivery != null && delivery != "app") return null
                if ("intent_action" in result) return null
                put("cancelled", result.intField("cancelled") ?: return null)
            }
            "open_system_alarms" -> {
                if (wake || result.stringField("status") != "intent_sent") return null
                if (resultTarget != null && resultTarget != SYSTEM_CLOCK) return null
                if (delivery != null && delivery != SYSTEM_CLOCK) return null
                val intentAction = result.stringField("intent_action")
                if (intentAction != null && intentAction != AlarmClock.ACTION_SHOW_ALARMS) return null
                put("status", "intent_sent")
            }
            "set", "set_timer" -> {
                if (wake && action == "set_timer") return null
                val fallbackKind = if (action == "set_timer") "timer" else args.stringField("kind")
                val schedule = result.scheduleSummary(action, args, fallbackKind, wake, preview) ?: return null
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

private fun JsonObject.scheduleSummary(
    action: String,
    args: JsonObject?,
    fallbackKind: String?,
    wake: Boolean,
    saved: Boolean,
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
    if (action == "set_timer" && !timer) return null
    val allowed = if (timer) timerFields else alarmFields
    if (!allowed.containsAll(keys)) return null
    if ("trigger_at" in this && fields.trigger == null) return null
    val hasClock = "hour" in this || "minute" in this
    if (timer) {
        if (wake || stringField("target") == "app" || !validTimer(fields, saved)) return null
    } else if (hasClock) {
        if (fields.hour == null || this["hour"] != JsonPrimitive(fields.hour)) return null
        if (fields.minute == null || this["minute"] != JsonPrimitive(fields.minute)) return null
    }
    val hasTime = !timer && (hasClock || fields.trigger != null)
    val requestedTarget = args.stringField("target")
    val resultTarget = stringField("target")
    val delivery = stringField("delivery")
    val intentAction = stringField("intent_action")
    val status = stringField("status")
    when (status) {
        "intent_sent" -> {
            if (wake || kind == "reminder" || kind == "self_wake") return null
            if (requestedTarget == "app") return null
            if (resultTarget != null && resultTarget != SYSTEM_CLOCK) return null
            if (delivery != null && delivery != SYSTEM_CLOCK) return null
            val expectedIntent = if (timer) AlarmClock.ACTION_SET_TIMER else AlarmClock.ACTION_SET_ALARM
            if (intentAction != null && intentAction != expectedIntent) return null
            if (!timer && !hasClock) return null
            if (args != null) {
                val spec = resolveAlarmSpecOrNull(args) ?: return null
                if (!spec.useSystemClock) return null
                val effectiveKind = kind ?: if (timer) "timer" else "alarm"
                if (effectiveKind != spec.kind) return null
            }
        }
        "scheduled" -> {
            if (timer || action == "set_timer") return null
            if (requestedTarget != null && requestedTarget != "app") return null
            if (resultTarget != null && resultTarget != "app") return null
            if (delivery != null && delivery != "app") return null
            if (intentAction != null) return null
            if (!hasTime) return null
            if (!wake && args != null) {
                val spec = resolveAlarmSpecOrNull(args) ?: return null
                if (spec.useSystemClock) return null
                if ((kind ?: "alarm") != spec.kind) return null
            }
        }
        null -> {
            if (action == "set_timer") return null
            if (requestedTarget != null && requestedTarget != "app") return null
            if (resultTarget != null && resultTarget != "app") return null
            if (delivery != null && delivery != "app") return null
            if (intentAction != null) return null
            if (!hasTime && !timer) {
                // Legacy unscheduled envelopes may carry just a label, never a partial time.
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
