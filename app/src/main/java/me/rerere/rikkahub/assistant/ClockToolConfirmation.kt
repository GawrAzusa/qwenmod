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
    if (part.metadata?.get(TOOL_OUTPUT_FAILED) == JsonPrimitive(true)) return ToolOutcome.Failure
    val wake = name == SELF_WAKE_TOOL_NAME
    val action = args.clockAction(wake)
    val saved = part.metadata?.get(CLOCK_CONFIRMATION) as? JsonObject
    if (saved != null && saved.field("action") != action) return ToolOutcome.Unconfirmed
    val result = saved ?: try {
        Json.parseToJsonElement(part.text) as? JsonObject ?: return ToolOutcome.Unconfirmed
    } catch (_: IllegalArgumentException) {
        return ToolOutcome.Unconfirmed
    }
    if (result.indicatesToolFailure(name)) return ToolOutcome.Failure
    val summary = buildJsonObject {
        put("action", action)
        when (action) {
            "list" -> {
                val count = if (saved == null) (result["entries"] as? JsonArray)?.size else saved.field("count")?.toIntOrNull()
                put("count", count?.takeIf { it >= 0 } ?: return ToolOutcome.Unconfirmed)
            }
            "cancel" -> put("cancelled", result.field("cancelled")?.toIntOrNull() ?: return ToolOutcome.Unconfirmed)
            "open_system_alarms" -> {
                if (wake || result.field("status") != "intent_sent") return ToolOutcome.Unconfirmed
                put("status", "intent_sent")
            }
            "set", "set_timer" -> {
                if (wake && action == "set_timer") return ToolOutcome.Unconfirmed
                val kind = if (action == "set_timer") "timer" else args.field("kind")
                val schedule = result.scheduleSummary(kind, wake, saved != null) ?: return ToolOutcome.Unconfirmed
                schedule.forEach { (key, value) -> put(key, value) }
            }
            else -> return ToolOutcome.Unconfirmed
        }
    }
    return ToolOutcome.Confirmed(summary)
}

// Persist only validated scalars. A legacy label-only confirmation needs presence, never the text.
private fun JsonObject.scheduleSummary(fallbackKind: String?, wake: Boolean, saved: Boolean): JsonObject? {
    if ("entries" in this || "cancelled" in this) return null
    if ("status" in this && field("status") == null || "kind" in this && field("kind") == null) return null
    val fields = ClockFields(this, fallbackKind)
    val kind = fields.kind
    if (kind != null && kind != "timer" && kind != "alarm" && kind != "reminder") return null
    val hasClock = fields.hour != null && fields.minute != null
    val hasTime = kind != "timer" && (hasClock || fields.trigger != null)
    val duration = fields.minutes != null || fields.seconds != null
    val status = field("status")
    when (status) {
        "intent_sent" -> {
            if (wake || kind == "reminder") return null
            if (kind == "timer" && !duration || kind != "timer" && !hasTime) return null
        }
        null, "scheduled" -> {
            if (field("target") == "system_clock") return null
            if (!hasTime && !duration) {
                val label = this["label"] as? JsonPrimitive
                val labeled = if (saved) this["labeled"] == JsonPrimitive(true)
                    else label != null && label.isString && label.content.isNotBlank()
                if (!labeled || kind == "timer") return null
            }
        }
        else -> return null
    }
    return buildJsonObject {
        if (status != null) put("status", status)
        if (kind != null) put("kind", kind)
        when {
            hasTime && hasClock -> {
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
