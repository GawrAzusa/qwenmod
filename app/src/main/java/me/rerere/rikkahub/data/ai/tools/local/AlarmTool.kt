package me.rerere.rikkahub.data.ai.tools.local

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.AlarmReceiver
import java.time.Instant
import kotlin.uuid.Uuid

/** r11: 到点 AI 发言的预设类型 */
object ReminderPreset {
    const val MORNING_BRIEF = "morning_brief"
}

/** r11: 重复方式 */
object ReminderRepeat {
    const val DAILY = "daily"
}

private const val DAY_MS = 24L * 60L * 60L * 1000L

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

/**
 * 精确闹钟与提醒工具。Android 12+ 需要 "闹钟和提醒" 特殊权限；
 * alarm 走 setAlarmClock（状态栏显示闹钟图标、最不容易被系统推迟），
 * reminder 走 setExactAndAllowWhileIdle（Doze 下也触发）。
 */
internal fun buildAlarmTool(context: Context, conversationId: Uuid? = null): Tool = Tool(
    name = "alarm_reminder",
    description = """
        Set, list or cancel exact alarms and reminders that fire even in Doze.
        action=set: trigger_at (epoch milliseconds; must be in the future unless repeat=daily), label (shown on the notification),
        kind=alarm (exact alarm scheduled via AlarmManager; plays the alarm ringtone/vibrates as a high-priority notification AND wakes the assistant to speak a reminder in the bound conversation; it is NOT added to the system Clock app's alarm list) or reminder (high priority notification, default).
        Optional for reminders:
        - note: what the user asked to be reminded of and any useful context (the user's own words); at trigger time the assistant reads it back.
        - ai_message=true: at trigger time, in addition to the notification, the assistant itself sends a message in this conversation (natural persona phrasing based on note). Alarms always do this (ai_message=true) when bound to a conversation; for reminders use true whenever the user expects the assistant to "tell me / remind me / message me" at that time, false for a plain silent notification.
        - repeat=daily: fires every day at the same time of day.
        - preset=morning_brief: daily morning briefing at the trigger time that makes the assistant fetch today's weather and calendar by itself, then greet the user in persona and ask if they are up. preset=morning_brief always forces repeat=daily and ai_message=true; use kind=reminder, label "早安简报", trigger_at the next 08:00 local time.
        action=list returns pending entries (including conversation/note/ai_message/repeat/preset flags); action=cancel takes id.
        On Android 12+ the special access "Alarms & reminders" is required; when missing the tool opens
        the grant page and returns an error explaining what to ask the user.
        Alarms are rescheduled automatically after the device reboots.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf(JsonPrimitive("set"), JsonPrimitive("list"), JsonPrimitive("cancel"))))
                })
                put("trigger_at", buildJsonObject { put("type", "integer") })
                put("label", buildJsonObject { put("type", "string") })
                put("kind", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf(JsonPrimitive("alarm"), JsonPrimitive("reminder"))))
                })
                put("note", buildJsonObject {
                    put("type", "string")
                    put("description", "What to be reminded of and context, in the user's own words; read back to the assistant at trigger time.")
                })
                put("ai_message", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Let the assistant speak in this conversation at trigger time (default false unless preset is set).")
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
    execute = { args ->
        val action = args.jsonObject["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
        val payload = when (action) {
            "set" -> setAlarm(context, args.jsonObject, conversationId)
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
    },
)

private fun setAlarm(
    context: Context,
    args: kotlinx.serialization.json.JsonObject,
    conversationId: Uuid?,
): kotlinx.serialization.json.JsonObject {
    val now = System.currentTimeMillis()
    var triggerAt = args["trigger_at"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        ?: return buildJsonObject { put("error", "trigger_at (epoch milliseconds) is required") }
    val kind = args["kind"]?.jsonPrimitive?.contentOrNull ?: "reminder"
    if (kind != "alarm" && kind != "reminder") {
        return buildJsonObject { put("error", "kind must be alarm or reminder") }
    }
    val label = args["label"]?.jsonPrimitive?.contentOrNull?.ifBlank { null } ?: "提醒"

    val repeatRaw = args["repeat"]?.jsonPrimitive?.contentOrNull?.lowercase()
    val presetRaw = args["preset"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
    if (presetRaw != null && presetRaw != ReminderPreset.MORNING_BRIEF) {
        return buildJsonObject { put("error", "unknown preset: $presetRaw") }
    }
    // r12: morning_brief 本身就是每日简报，模型漏传 repeat/传错时也强制 daily
    val repeat = if (presetRaw == ReminderPreset.MORNING_BRIEF) {
        ReminderRepeat.DAILY
    } else {
        when (repeatRaw) {
            null, "none", "" -> null
            ReminderRepeat.DAILY -> ReminderRepeat.DAILY
            else -> return buildJsonObject { put("error", "repeat must be none or daily") }
        }
    }
    if (repeat == ReminderRepeat.DAILY && triggerAt <= now) {
        // 每天同一时刻：给的是今天已过的时间，顺延到下一个未来的同一时刻
        while (triggerAt <= now) triggerAt += DAY_MS
    }
    if (triggerAt <= now) {
        return buildJsonObject { put("error", "trigger_at must be in the future") }
    }
    val note = args["note"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
    // r18.6: 闹钟响的同时必须唤醒 AI 发言（绑定会话时忽略 ai_message=false）；普通提醒仍看 ai_message（默认 false）
    val aiMessage = when {
        presetRaw != null -> true
        kind == "alarm" -> true
        else -> args["ai_message"]?.jsonPrimitive?.booleanOrNull ?: false
    }

    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        ?: return buildJsonObject { put("error", "alarm service unavailable") }
    if (!hasExactAlarmPermission(context)) {
        openExactAlarmSettings(context)
        return buildJsonObject {
            put(
                "error",
                "Permission denied: exact alarms need the special access \"Alarms & reminders\". " +
                    "The grant page has been opened; ask the user to allow it for this app, then retry."
            )
        }
    }

    val id = AlarmRegistry.nextId(context)
    val entry = AlarmEntry(
        id = id,
        triggerAt = triggerAt,
        label = label,
        kind = kind,
        conversationId = conversationId?.toString(),
        note = note,
        aiMessage = aiMessage,
        repeat = repeat,
        preset = presetRaw,
    )
    if (!scheduleAlarmEntry(context, entry)) {
        return buildJsonObject { put("error", "failed to schedule alarm") }
    }
    AlarmRegistry.add(context, entry)
    // MOD r14: 设置了早安简报就同步排期 23:30 的催睡检查
    if (presetRaw == ReminderPreset.MORNING_BRIEF) {
        runCatching { me.rerere.rikkahub.service.CompanionAlarmScheduler.sync(context) }
    }

    return buildJsonObject {
        put("id", id)
        put("trigger_at", Instant.ofEpochMilli(triggerAt).toString())
        put("label", label)
        put("kind", kind)
        put("ai_message", aiMessage && conversationId != null)
        put("repeat", repeat ?: "none")
        presetRaw?.let { put("preset", it) }
        if (note != null) put("note_saved", true)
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

/** 下一次每日提醒的时刻：在当前时刻之后、与原时刻同一天内的时间点 */
internal fun nextDailyTrigger(triggerAt: Long, now: Long): Long {
    var next = triggerAt
    while (next <= now) next += DAY_MS
    return next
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