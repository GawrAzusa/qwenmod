package me.rerere.rikkahub.data.ai.tools.local

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

internal fun buildCalendarQueryTool(context: Context): Tool = Tool(
    name = "calendar_query",
    description = """
        Query calendar events on the user's device within a time range.
        Specify a custom interval with 'begin'/'end', or use the 'range' preset (today/week/month).
        Returns a list of events with title, description, location, start/end times, and calendar info.
        The device timezone is '${ZoneId.systemDefault()}' (UTC offset ${OffsetDateTime.now().offset});
        times without an explicit offset are interpreted in this timezone.
        Requires the 'Calendar' permission; if it is not granted, an error is returned and the
        permission request is triggered automatically.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("begin", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Start time (inclusive). Accepts an ISO-8601 date 'yyyy-MM-dd', a local " +
                            "date-time 'yyyy-MM-ddTHH:mm:ss', an offset date-time, or epoch milliseconds. " +
                            "When provided, 'range' is ignored."
                    )
                })
                put("end", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "End time (exclusive), same formats as 'begin'. Defaults to now."
                    )
                })
                put("range", buildJsonObject {
                    put("type", "string")
                    put(
                        "enum",
                        buildJsonArray {
                            add("today")
                            add("week")
                            add("month")
                        }
                    )
                    put(
                        "description",
                        "Convenience preset, used only when 'begin' is omitted: today, week, or month. Default today."
                    )
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional keyword to filter events by title (case-insensitive substring match).")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Maximum number of events to return. Default 20.")
                })
            }
        )
    },
    execute = { args ->
        if (!hasCalendarReadPermission(context)) {
            val payload = buildJsonObject {
                put("error", "NO_PERMISSION")
                put(
                    "message",
                    "Calendar read permission is not granted. Please ask the user to enable " +
                        "the calendar permission in the assistant's local tools settings."
                )
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        val params = args.jsonObject
        val limit = params["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.coerceIn(1, 100) ?: 20
        val query = params["query"]?.jsonPrimitive?.contentOrNull

        val now = ZonedDateTime.now()
        val zone = now.zone
        val beginRaw = params["begin"]?.jsonPrimitive?.contentOrNull
        val endRaw = params["end"]?.jsonPrimitive?.contentOrNull
        val rangePreset = params["range"]?.jsonPrimitive?.contentOrNull ?: "today"

        val startTime: ZonedDateTime
        val endTime: ZonedDateTime
        try {
            startTime = if (beginRaw != null) {
                parseCalendarTime(beginRaw, zone)
            } else when (rangePreset) {
                "week" -> now.toLocalDate().atStartOfDay(zone).minusDays(now.dayOfWeek.value.toLong() - 1)
                "month" -> now.toLocalDate().withDayOfMonth(1).atStartOfDay(zone)
                else -> now.toLocalDate().atStartOfDay(zone)
            }
            endTime = if (endRaw != null) {
                parseCalendarTime(endRaw, zone)
            } else when (rangePreset) {
                "week" -> startTime.plusDays(7)
                "month" -> startTime.plusMonths(1)
                else -> now.toLocalDate().plusDays(1).atStartOfDay(zone)
            }
        } catch (e: Exception) {
            val payload = buildJsonObject {
                put("error", "INVALID_TIME")
                put("message", e.message ?: "Invalid time format for begin/end.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        if (!startTime.isBefore(endTime)) {
            val payload = buildJsonObject {
                put("error", "INVALID_RANGE")
                put("message", "begin must be earlier than end.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        val startMs = startTime.toInstant().toEpochMilli()
        val endMs = endTime.toInstant().toEpochMilli()

        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
        )

        val selection = if (query != null) {
            "${CalendarContract.Instances.TITLE} LIKE ?"
        } else null
        val selectionArgs = if (query != null) {
            arrayOf("%$query%")
        } else null

        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(startMs.toString())
            .appendPath(endMs.toString())
            .build()

        val events = buildJsonArray {
            context.contentResolver.query(
                uri,
                projection,
                selection,
                selectionArgs,
                "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < limit) {
                    add(buildJsonObject {
                        put("id", cursor.getLong(0))
                        put("title", cursor.getString(1) ?: "")
                        put("description", cursor.getString(2) ?: "")
                        put("location", cursor.getString(3) ?: "")
                        val dtStart = cursor.getLong(4)
                        val dtEnd = cursor.getLong(5)
                        val allDay = cursor.getInt(6) == 1
                        if (allDay) {
                            put("start", Instant.ofEpochMilli(dtStart).atZone(ZoneOffset.UTC).toLocalDate().toString())
                            put(
                                "end",
                                if (dtEnd > 0) {
                                    Instant.ofEpochMilli(dtEnd).atZone(ZoneOffset.UTC).toLocalDate().toString()
                                } else {
                                    ""
                                }
                            )
                        } else {
                            put("start", Instant.ofEpochMilli(dtStart).atZone(zone).withNano(0).toString())
                            put(
                                "end",
                                if (dtEnd > 0) {
                                    Instant.ofEpochMilli(dtEnd).atZone(zone).withNano(0).toString()
                                } else {
                                    ""
                                }
                            )
                        }
                        put("all_day", allDay)
                        put("calendar", cursor.getString(7) ?: "")
                    })
                    count++
                }
            }
        }

        val payload = buildJsonObject {
            put("range_start", startTime.withNano(0).toString())
            put("range_end", endTime.withNano(0).toString())
            put("count", events.size)
            put("events", events)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

internal fun buildCalendarCreateTool(context: Context, conversationId: kotlin.uuid.Uuid? = null): Tool = Tool(
    name = "calendar_create",
    description = """
        Create a new calendar event on the user's device.
        Requires title and start time at minimum. End time defaults to 1 hour after start.
        The device timezone is '${ZoneId.systemDefault()}' (UTC offset ${OffsetDateTime.now().offset});
        times without an explicit offset are interpreted in this timezone.
        Requirements for description: always write it as a note to your future self — when the event's start time arrives,
        the assistant will be woken up in this conversation, reads this description back and reminds the user in persona.
        So put what to remind the user about, the context/background and any deadline or details worth mentioning in description.
        The event start time also schedules an in-app reminder that makes the assistant speak in this conversation at that moment;
        that in-app reminder requires the "Alarms & reminders" special access (Android 12+). If it is missing,
        the event is still created but ai_reminder_scheduled=false and ai_reminder_error=EXACT_ALARM_PERMISSION are returned,
        and the grant page has been opened — tell the user the event is saved but you could not schedule the reminder yet.
        Requires the 'Calendar' permission; if it is not granted, an error is returned and the
        permission request is triggered automatically.
    """.trimIndent().replace("\n", " "),
    needsApproval = { true },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("title", buildJsonObject {
                    put("type", "string")
                    put("description", "Event title.")
                })
                put("description", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Event notes. Write it as a note to your future self: at start time the assistant is woken up, " +
                            "reads this description back and reminds the user — include what to remind, context and deadline."
                    )
                })
                put("location", buildJsonObject {
                    put("type", "string")
                    put("description", "Event location.")
                })
                put("start", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Start time. Accepts an ISO-8601 date 'yyyy-MM-dd', a local " +
                            "date-time 'yyyy-MM-ddTHH:mm:ss', an offset date-time, or epoch milliseconds."
                    )
                })
                put("end", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "End time, same formats as 'start'. Defaults to 1 hour after start."
                    )
                })
                put("all_day", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether this is an all-day event. Default false.")
                })
            },
            required = listOf("title", "start")
        )
    },
    execute = { args ->
        if (!hasCalendarWritePermission(context)) {
            val payload = buildJsonObject {
                put("error", "NO_PERMISSION")
                put(
                    "message",
                    "Calendar write permission is not granted. Please ask the user to enable " +
                        "the calendar permission in the assistant's local tools settings."
                )
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        val params = args.jsonObject
        val title = params["title"]?.jsonPrimitive?.contentOrNull
        val startRaw = params["start"]?.jsonPrimitive?.contentOrNull
        val endRaw = params["end"]?.jsonPrimitive?.contentOrNull
        val allDay = params["all_day"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false

        if (title.isNullOrBlank() || startRaw.isNullOrBlank()) {
            val payload = buildJsonObject {
                put("error", "MISSING_REQUIRED")
                put("message", "Both 'title' and 'start' are required.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        val zone = ZoneId.systemDefault()
        val startTime: ZonedDateTime
        val endTime: ZonedDateTime
        try {
            startTime = parseCalendarTime(startRaw, zone)
            endTime = if (endRaw != null) {
                parseCalendarTime(endRaw, zone)
            } else if (allDay) {
                startTime.toLocalDate().plusDays(1).atStartOfDay(zone)
            } else {
                startTime.plusHours(1)
            }
        } catch (e: Exception) {
            val payload = buildJsonObject {
                put("error", "INVALID_TIME")
                put("message", e.message ?: "Invalid time format.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        if (!startTime.isBefore(endTime)) {
            val payload = buildJsonObject {
                put("error", "INVALID_RANGE")
                put("message", "end must be later than start.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        val description = params["description"]?.jsonPrimitive?.contentOrNull ?: ""
        val location = params["location"]?.jsonPrimitive?.contentOrNull ?: ""

        val eventStartMillis: Long
        val eventEndMillis: Long
        val eventTimeZone: String
        if (allDay) {
            val startDate = startTime.toLocalDate()
            val endDate = endTime.toLocalDate()
            if (!startDate.isBefore(endDate)) {
                val payload = buildJsonObject {
                    put("error", "INVALID_RANGE")
                    put("message", "all-day event end date must be later than start date.")
                }
                return@Tool listOf(UIMessagePart.Text(payload.toString()))
            }
            eventStartMillis = startDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            eventEndMillis = endDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            eventTimeZone = "UTC"
        } else {
            eventStartMillis = startTime.toInstant().toEpochMilli()
            eventEndMillis = endTime.toInstant().toEpochMilli()
            eventTimeZone = zone.id
        }

        val calendarId = getDefaultCalendarId(context)
        if (calendarId == null) {
            val payload = buildJsonObject {
                put("error", "NO_CALENDAR")
                put("message", "No calendar account found on this device. Please add a calendar account first.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DESCRIPTION, description)
            put(CalendarContract.Events.EVENT_LOCATION, location)
            put(CalendarContract.Events.DTSTART, eventStartMillis)
            put(CalendarContract.Events.DTEND, eventEndMillis)
            put(CalendarContract.Events.EVENT_TIMEZONE, eventTimeZone)
            if (allDay) {
                put(CalendarContract.Events.ALL_DAY, 1)
            }
        }

        val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
        if (uri == null) {
            val payload = buildJsonObject {
                put("error", "INSERT_FAILED")
                put("message", "Failed to insert calendar event.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        val eventId = ContentUris.parseId(uri)

        // MOD r11: 给系统日历事件插一条到点提醒（系统日历 App 会自己弹），失败不影响创建结果
        runCatching {
            val reminder = ContentValues().apply {
                put(CalendarContract.Reminders.EVENT_ID, eventId)
                put(CalendarContract.Reminders.MINUTES, 0)
                put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
            }
            context.contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, reminder)
        }

        // MOD r11: 双写一条 App 内伴生闹钟，到点让 AI 在原会话里发言（记 eventId，到点回查事件最新内容）
        val companionTriggerAt = if (allDay) {
            // 全天事件：开始当天早上 8 点提醒
            startTime.toLocalDate().atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
        } else {
            eventStartMillis
        }
        var companionAlarmScheduled = false
        var companionAlarmId: Int? = null
        var companionAlarmError: String? = null
        if (companionTriggerAt > System.currentTimeMillis()) {
            // r12: 伴生提醒必须精确到点；没有精确闹钟权限时不退化（不精确闹钟广播里无法可靠拉起后台生成，
            // AI 消息会丢），改为跳过伴生闹钟并引导授权，系统日历自己的提醒仍然会响。
            if (!hasExactAlarmPermission(context)) {
                companionAlarmError = "EXACT_ALARM_PERMISSION"
                openExactAlarmSettings(context)
            } else {
                val snapshot = buildString {
                    append("《").append(title).append("》")
                    if (description.isNotBlank()) append("\n备注：").append(description)
                    if (location.isNotBlank()) append("\n地点：").append(location)
                }
                val companion = AlarmEntry(
                    id = AlarmRegistry.nextId(context),
                    triggerAt = companionTriggerAt,
                    label = title,
                    kind = "reminder",
                    conversationId = conversationId?.toString(),
                    note = description.ifBlank { null },
                    aiMessage = true,
                    eventId = eventId,
                    eventSnapshot = snapshot,
                )
                if (scheduleAlarmEntry(context, companion)) {
                    AlarmRegistry.add(context, companion)
                    companionAlarmScheduled = true
                    companionAlarmId = companion.id
                }
            }
        }

        val payload = buildJsonObject {
            put("success", true)
            put("event_id", eventId)
            put("title", title)
            put("start", startTime.withNano(0).toString())
            put("end", endTime.withNano(0).toString())
            put("all_day", allDay)
            put("location", location)
            put("ai_reminder_scheduled", companionAlarmScheduled)
            if (companionAlarmId != null) put("reminder_alarm_id", companionAlarmId)
            if (companionAlarmError != null) {
                put("ai_reminder_error", companionAlarmError)
                put(
                    "ai_reminder_message",
                    "The calendar event was created and saved, but the in-app assistant reminder was NOT scheduled " +
                        "because the \"Alarms & reminders\" special access is missing. The grant page has been opened. " +
                        "Tell the user the event is saved, ask them to allow \"Alarms & reminders\", then they can ask " +
                        "you to set a reminder for this event (e.g. alarm_reminder with note). Do NOT say the reminder is scheduled.",
                )
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

// MOD r20: 日历事件读取（修改/删除前取原值），只在本地工具内部使用
private data class ExistingCalendarEvent(
    val id: Long,
    val title: String,
    val description: String,
    val location: String,
    val dtStart: Long,
    val dtEnd: Long,
    val allDay: Boolean,
    val rrule: String?,
)

private fun loadCalendarEvent(context: Context, eventId: Long): ExistingCalendarEvent? {
    val projection = arrayOf(
        CalendarContract.Events._ID,
        CalendarContract.Events.TITLE,
        CalendarContract.Events.DESCRIPTION,
        CalendarContract.Events.EVENT_LOCATION,
        CalendarContract.Events.DTSTART,
        CalendarContract.Events.DTEND,
        CalendarContract.Events.ALL_DAY,
        CalendarContract.Events.RRULE,
    )
    context.contentResolver.query(
        CalendarContract.Events.CONTENT_URI,
        projection,
        "${CalendarContract.Events._ID} = ?",
        arrayOf(eventId.toString()),
        null,
    )?.use { cursor ->
        if (cursor.moveToFirst()) {
            return ExistingCalendarEvent(
                id = cursor.getLong(0),
                title = cursor.getString(1) ?: "",
                description = cursor.getString(2) ?: "",
                location = cursor.getString(3) ?: "",
                dtStart = cursor.getLong(4),
                dtEnd = if (cursor.isNull(5)) 0L else cursor.getLong(5),
                allDay = cursor.getInt(6) == 1,
                rrule = if (cursor.isNull(7)) null else cursor.getString(7),
            )
        }
    }
    return null
}

private fun calendarSnapshot(title: String, description: String, location: String): String = buildString {
    append("《").append(title).append("》")
    if (description.isNotBlank()) append("\n备注：").append(description)
    if (location.isNotBlank()) append("\n地点：").append(location)
}

private fun cancelCompanionAlarmsForEvent(context: Context, eventId: Long): Int {
    val linked = AlarmRegistry.load(context).filter { it.eventId == eventId }
    linked.forEach { entry ->
        cancelAlarmEntry(context, entry)
        AlarmRegistry.remove(context, entry.id)
    }
    return linked.size
}

private fun rescheduleCompanionAlarmsForEvent(
    context: Context,
    eventId: Long,
    title: String,
    description: String,
    location: String,
    triggerAt: Long,
): kotlinx.serialization.json.JsonObject {
    val linked = AlarmRegistry.load(context).filter { it.eventId == eventId }
    linked.forEach { entry ->
        cancelAlarmEntry(context, entry)
        AlarmRegistry.remove(context, entry.id)
    }
    var rescheduled = 0
    var error: String? = null
    if (linked.isNotEmpty() && triggerAt > System.currentTimeMillis()) {
        if (!hasExactAlarmPermission(context)) {
            error = "EXACT_ALARM_PERMISSION"
            openExactAlarmSettings(context)
        } else {
            val snapshot = calendarSnapshot(title, description, location)
            linked.forEach { old ->
                val updated = old.copy(
                    id = AlarmRegistry.nextId(context),
                    triggerAt = triggerAt,
                    label = title,
                    eventSnapshot = snapshot,
                )
                if (scheduleAlarmEntry(context, updated)) {
                    AlarmRegistry.add(context, updated)
                    rescheduled++
                }
            }
        }
    }
    return buildJsonObject {
        put("found", linked.size)
        put("rescheduled", rescheduled)
        if (error != null) {
            put("error", error)
            put(
                "message",
                "The event was updated, but the in-app assistant reminder could NOT be rescheduled because " +
                    "\"Alarms & reminders\" special access is missing. The grant page has been opened. Tell the user."
            )
        }
    }
}

internal fun buildCalendarUpdateTool(context: Context): Tool = Tool(
    name = "calendar_update",
    description = """
        Update an existing calendar event on the user's device. Get event_id from calendar_query first.
        Only fields provided are changed; omitted fields keep their current values. If start changes and end is omitted,
        the original duration is preserved (all-day events stay all-day unless all_day=false is given).
        Recurring events: only title/description/location can be updated; changing time or all_day is rejected to avoid corrupting the series.
        The device timezone is '${ZoneId.systemDefault()}' (UTC offset ${OffsetDateTime.now().offset});
        times without an explicit offset are interpreted in this timezone.
        If the event has a companion in-app AI reminder, it is rescheduled to the new start time automatically.
        Requires the 'Calendar' permission.
    """.trimIndent().replace("\n", " "),
    needsApproval = { true },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("event_id", buildJsonObject {
                    put("type", "integer")
                    put("description", "ID of the calendar event to update (from calendar_query).")
                })
                put("title", buildJsonObject { put("type", "string") })
                put("description", buildJsonObject { put("type", "string") })
                put("location", buildJsonObject { put("type", "string") })
                put("start", buildJsonObject {
                    put("type", "string")
                    put("description", "New start time: 'yyyy-MM-dd', 'yyyy-MM-ddTHH:mm:ss', ISO-8601 with offset, or epoch milliseconds.")
                })
                put("end", buildJsonObject {
                    put("type", "string")
                    put("description", "New end time, same formats as start.")
                })
                put("all_day", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("event_id")
        )
    },
    execute = { args ->
        if (!hasCalendarWritePermission(context)) {
            val payload = buildJsonObject {
                put("error", "NO_PERMISSION")
                put("message", "Calendar write permission is not granted. Ask the user to enable calendar permission.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }
        val params = args.jsonObject
        val eventId = params["event_id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?: return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "MISSING_REQUIRED")
                put("message", "event_id is required.")
            }.toString()))
        val existing = loadCalendarEvent(context, eventId)
            ?: return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "EVENT_NOT_FOUND")
                put("message", "No calendar event with id $eventId. Use calendar_query to find the event id.")
            }.toString()))

        val title = params["title"]?.jsonPrimitive?.contentOrNull ?: existing.title
        val description = params["description"]?.jsonPrimitive?.contentOrNull ?: existing.description
        val location = params["location"]?.jsonPrimitive?.contentOrNull ?: existing.location
        val startRaw = params["start"]?.jsonPrimitive?.contentOrNull
        val endRaw = params["end"]?.jsonPrimitive?.contentOrNull
        val allDayParam = params["all_day"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
        val newAllDay = allDayParam ?: existing.allDay
        val zone = ZoneId.systemDefault()
        val timeChangeRequested = startRaw != null || endRaw != null ||
            (allDayParam != null && allDayParam != existing.allDay)

        // r21: 重复事件的时间修改涉及 DURATION/RRULE 兼容问题，直接拒绝，避免破坏系列或写入失败
        if (!existing.rrule.isNullOrBlank() && timeChangeRequested) {
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "RECURRING_EVENT_TIME_UNSUPPORTED")
                put(
                    "message",
                    "This is a recurring event. Changing its time or all_day is not supported by calendar_update; " +
                        "only title, description and location can be updated. Tell the user to change the time in the calendar app, " +
                        "or update only text fields."
                )
            }.toString()))
        }

        val values = ContentValues().apply {
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DESCRIPTION, description)
            put(CalendarContract.Events.EVENT_LOCATION, location)
        }
        val eventStartMillis: Long
        val eventEndMillis: Long
        val finalAllDay = newAllDay

        if (timeChangeRequested) {
            val startTime: ZonedDateTime
            val endTime: ZonedDateTime
            try {
                startTime = if (startRaw != null) parseCalendarTime(startRaw, zone) else if (existing.allDay) {
                    Instant.ofEpochMilli(existing.dtStart).atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(zone)
                } else {
                    Instant.ofEpochMilli(existing.dtStart).atZone(zone)
                }
                val existingEnd = if (existing.dtEnd > 0) existing.dtEnd else existing.dtStart + 3_600_000L
                endTime = when {
                    endRaw != null -> parseCalendarTime(endRaw, zone)
                    startRaw != null && newAllDay -> startTime.toLocalDate().plusDays(1).atStartOfDay(zone)
                    startRaw != null -> startTime.plusNanos((existingEnd - existing.dtStart).coerceAtLeast(60_000L) * 1_000_000L)
                    existing.allDay -> Instant.ofEpochMilli(existingEnd).atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(zone)
                    else -> Instant.ofEpochMilli(existingEnd).atZone(zone)
                }
            } catch (e: Exception) {
                return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                    put("error", "INVALID_TIME")
                    put("message", e.message ?: "Invalid time format.")
                }.toString()))
            }

            if (newAllDay) {
                val startDate = startTime.toLocalDate()
                var endDate = endTime.toLocalDate()
                if (!endDate.isAfter(startDate)) endDate = startDate.plusDays(1)
                eventStartMillis = startDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                eventEndMillis = endDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                values.put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
            } else {
                if (!startTime.isBefore(endTime)) {
                    return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                        put("error", "INVALID_RANGE")
                        put("message", "end must be later than start.")
                    }.toString()))
                }
                eventStartMillis = startTime.toInstant().toEpochMilli()
                eventEndMillis = endTime.toInstant().toEpochMilli()
                values.put(CalendarContract.Events.EVENT_TIMEZONE, zone.id)
            }
            values.put(CalendarContract.Events.DTSTART, eventStartMillis)
            values.put(CalendarContract.Events.DTEND, eventEndMillis)
            values.putNull(CalendarContract.Events.DURATION)
            values.put(CalendarContract.Events.ALL_DAY, if (newAllDay) 1 else 0)
        } else {
            // 只改标题/备注/地点时不重写时间字段，避免同步日历或特殊事件的时间被改坏
            eventStartMillis = existing.dtStart
            eventEndMillis = if (existing.dtEnd > 0) existing.dtEnd else existing.dtStart + 3_600_000L
        }

        val rows = runCatching {
            context.contentResolver.update(
                CalendarContract.Events.CONTENT_URI,
                values,
                "${CalendarContract.Events._ID} = ?",
                arrayOf(eventId.toString()),
            )
        }.getOrElse { error ->
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "UPDATE_FAILED")
                put("message", error.message ?: "Failed to update calendar event.")
            }.toString()))
        }
        if (rows == 0) {
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "UPDATE_FAILED")
                put("message", "No rows updated; the event may be read-only or no longer exists.")
            }.toString()))
        }

        val triggerAt = if (finalAllDay) {
            Instant.ofEpochMilli(eventStartMillis).atZone(ZoneOffset.UTC).toLocalDate()
                .atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
        } else {
            eventStartMillis
        }
        val companion = rescheduleCompanionAlarmsForEvent(context, eventId, title, description, location, triggerAt)
        val payload = buildJsonObject {
            put("success", true)
            put("event_id", eventId)
            put("title", title)
            put("description", description)
            put("location", location)
            if (finalAllDay) {
                put("start", Instant.ofEpochMilli(eventStartMillis).atZone(ZoneOffset.UTC).toLocalDate().toString())
                put("end", Instant.ofEpochMilli(eventEndMillis).atZone(ZoneOffset.UTC).toLocalDate().toString())
            } else {
                put("start", Instant.ofEpochMilli(eventStartMillis).atZone(zone).withNano(0).toString())
                put("end", Instant.ofEpochMilli(eventEndMillis).atZone(zone).withNano(0).toString())
            }
            put("all_day", finalAllDay)
            put("companion_alarms", companion)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

internal fun buildCalendarDeleteTool(context: Context): Tool = Tool(
    name = "calendar_delete",
    description = """
        Delete a calendar event (or the whole series for a recurring event) by event_id.
        Get event_id from calendar_query first. Also cancels any companion in-app AI reminder linked to this event.
        Requires the 'Calendar' permission.
    """.trimIndent().replace("\n", " "),
    needsApproval = { true },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("event_id", buildJsonObject {
                    put("type", "integer")
                    put("description", "ID of the calendar event to delete (from calendar_query).")
                })
            },
            required = listOf("event_id")
        )
    },
    execute = { args ->
        if (!hasCalendarWritePermission(context)) {
            val payload = buildJsonObject {
                put("error", "NO_PERMISSION")
                put("message", "Calendar write permission is not granted. Ask the user to enable calendar permission.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }
        val eventId = args.jsonObject["event_id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?: return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "MISSING_REQUIRED")
                put("message", "event_id is required.")
            }.toString()))
        val existing = loadCalendarEvent(context, eventId)
            ?: return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "EVENT_NOT_FOUND")
                put("message", "No calendar event with id $eventId. Use calendar_query to find the event id.")
            }.toString()))
        val rows = runCatching {
            context.contentResolver.delete(
                CalendarContract.Events.CONTENT_URI,
                "${CalendarContract.Events._ID} = ?",
                arrayOf(eventId.toString()),
            )
        }.getOrElse { error ->
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "DELETE_FAILED")
                put("message", error.message ?: "Failed to delete calendar event.")
            }.toString()))
        }
        if (rows == 0) {
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "DELETE_FAILED")
                put("message", "No rows deleted; the event may be read-only or no longer exists.")
            }.toString()))
        }
        val cancelledCompanions = cancelCompanionAlarmsForEvent(context, eventId)
        val payload = buildJsonObject {
            put("success", true)
            put("event_id", eventId)
            put("deleted_title", existing.title)
            put("cancelled_companion_alarms", cancelledCompanions)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
private fun hasCalendarReadPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

private fun hasCalendarWritePermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

private fun getDefaultCalendarId(context: Context): Long? {
    val projection = arrayOf(CalendarContract.Calendars._ID)
    val writableSelection =
        "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ? AND ${CalendarContract.Calendars.SYNC_EVENTS} = 1"
    val writableArgs = arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString())
    context.contentResolver.query(
        CalendarContract.Calendars.CONTENT_URI,
        projection,
        "$writableSelection AND ${CalendarContract.Calendars.IS_PRIMARY} = 1",
        writableArgs,
        null
    )?.use { cursor ->
        if (cursor.moveToFirst()) return cursor.getLong(0)
    }
    context.contentResolver.query(
        CalendarContract.Calendars.CONTENT_URI,
        projection,
        writableSelection,
        writableArgs,
        "${CalendarContract.Calendars.VISIBLE} DESC"
    )?.use { cursor ->
        if (cursor.moveToFirst()) return cursor.getLong(0)
    }
    return null
}

private fun parseCalendarTime(raw: String, zone: ZoneId): ZonedDateTime {
    val text = raw.trim()
    text.toLongOrNull()?.let { return Instant.ofEpochMilli(it).atZone(zone) }
    runCatching { return OffsetDateTime.parse(text).atZoneSameInstant(zone) }
    runCatching { return Instant.parse(text).atZone(zone) }
    runCatching { return LocalDateTime.parse(text).atZone(zone) }
    runCatching { return LocalDate.parse(text).atStartOfDay(zone) }
    error("Invalid time format: '$raw'. Use ISO-8601 date/date-time or epoch milliseconds.")
}
