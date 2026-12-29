package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.math.BigDecimal
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal const val TIME_SPEC_DESCRIPTION = "Specify exactly one: delay_seconds (positive integer), " +
    "after_minutes (positive, e.g. 0.5), hour (local 0..23, optional minute 0..59, next occurrence), " +
    "local_datetime (YYYY-MM-DDTHH:mm[:ss], optional ISO offset), or trigger_at (future epoch ms). " +
    "Use relative arguments directly for delays; no time lookup or timestamp calculation needed."

internal fun JsonObjectBuilder.timeSpecProperties() {
    fun field(name: String, type: String, description: String) = put(name, buildJsonObject {
        put("type", type)
        put("description", description)
    })
    field("delay_seconds", "integer", "Positive seconds from now")
    field("after_minutes", "number", "Positive minutes from now, including fractions")
    field("hour", "integer", "Next local hour (0..23); rolls to tomorrow if already passed")
    field("minute", "integer", "Local minute (0..59, default 0); requires hour")
    field("local_datetime", "string", "Future YYYY-MM-DDTHH:mm[:ss] with optional ISO offset")
    field("trigger_at", "integer", "Future epoch milliseconds (legacy)")
}

private val timeSpecKeys = listOf("delay_seconds", "after_minutes", "hour", "local_datetime", "trigger_at")

internal fun JsonObject.hasTimeSpec() = "minute" in this || timeSpecKeys.any { it in this }

internal fun JsonObject.hasRelativeTimeSpec() = "after_minutes" in this || "delay_seconds" in this

/** Read the clock once per request so lead-time checks and timer lengths share the same origin. */
internal class TimeSpecResolver(
    clock: Clock = Clock.systemDefaultZone(),
    val zone: ZoneId = clock.zone,
) {
    val now = clock.millis()

    // Preserve the original clock sample for confirmation after offload or a device zone change.
    fun scheduledResult(fields: Map<String, JsonElement>) = JsonObject(fields + buildJsonObject {
        put("status", "scheduled")
        put("timezone", zone.id)
        put("requested_at_millis", now)
    })

    fun resolve(args: JsonObject, daily: Boolean = false): Long {
        val key = timeSpecKeys.singleOrNull { it in args }
            ?: throw IllegalArgumentException(TIME_SPEC_DESCRIPTION)
        require("minute" !in args || key == "hour") { "minute requires hour" }
        fun value(name: String) = (args[name] as? JsonPrimitive)?.contentOrNull
            ?: throw IllegalArgumentException("Invalid $name")
        val raw = value(key)
        val millis = try {
            when (key) {
                "delay_seconds" -> {
                    val seconds = raw.toLong()
                    require(seconds > 0) { "delay_seconds must be positive" }
                    Math.addExact(now, Math.multiplyExact(seconds, 1000L))
                }
                "after_minutes" -> {
                    val duration = raw.toBigDecimal() * BigDecimal.valueOf(60_000L)
                    require(duration >= BigDecimal.ONE && duration <= BigDecimal.valueOf(Long.MAX_VALUE)) {
                        "after_minutes must give a positive duration of at least one millisecond in range"
                    }
                    Math.addExact(now, duration.longValueExact())
                }
                "hour" -> nextOccurrence(raw.toInt(), if ("minute" in args) value("minute").toInt() else 0)
                "local_datetime" -> {
                    val parsed = DateTimeFormatter.ISO_DATE_TIME.parse(raw)
                    val local = LocalDateTime.from(parsed)
                    val offset = parsed.query(java.time.temporal.TemporalQueries.offset())
                    local.toInstant(offset ?: localOffset(local)).toEpochMilli()
                }
                else -> {
                    val triggerAt = raw.toLong()
                    if (daily) nextDailyTrigger(triggerAt, now, zone) else triggerAt
                }
            }
        } catch (e: DateTimeException) {
            throw IllegalArgumentException("Invalid $key: ${e.message}", e)
        } catch (e: ArithmeticException) {
            throw IllegalArgumentException("$key outside millisecond range or precision", e)
        } catch (e: NumberFormatException) {
            throw IllegalArgumentException("Invalid number for $key", e)
        }
        require(millis > now) { "$key must be in the future" }
        return millis
    }

    fun nextOccurrence(hour: Int, minute: Int): Long {
        val localNow = Instant.ofEpochMilli(now).atZone(zone).toLocalDateTime()
        val today = localNow.toLocalDate().atTime(hour, minute)
        val next = if (today > localNow) today else today.plusDays(1)
        return next.toInstant(localOffset(next)).toEpochMilli()
    }

    // Do not silently move a nonexistent DST wall time or choose one of two offsets for the user.
    private fun localOffset(local: LocalDateTime): ZoneOffset = zone.rules.getValidOffsets(local).singleOrNull()
        ?: throw IllegalArgumentException("Ambiguous or nonexistent local time in $zone; provide an ISO offset")
}
