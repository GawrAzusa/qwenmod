package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.WakePrefs
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.uuid.Uuid

const val SELF_WAKE_TOOL_NAME = "schedule_self_wake"
const val SELF_WAKE_MIN_LEAD_MS = 5 * 60 * 1000L
const val SELF_WAKE_MAX_PENDING_PER_CONVERSATION = 3
const val SELF_WAKE_MAX_PER_DAY = 3
const val SELF_WAKE_DUPLICATE_WINDOW_MS = 10 * 60 * 1000L
const val SELF_WAKE_MAX_STALE_MS = 24 * 60 * 60 * 1000L

private const val SELF_WAKE_PREFS = "self_wake_state"
private const val KEY_TRIGGERED = "triggered_times"

/** 校验触发时间（纯函数，便于单测）；返回 null 表示合法，否则返回错误码/说明。 */
internal fun validateSelfWakeTriggerAt(triggerAt: Long, now: Long): String? = when {
    triggerAt <= now -> "SELF_WAKE_PAST: trigger_at must be in the future"
    triggerAt - now < SELF_WAKE_MIN_LEAD_MS ->
        "SELF_WAKE_TOO_SOON: at least ${SELF_WAKE_MIN_LEAD_MS / 60_000} minutes ahead is required"
    else -> null
}

internal fun normalizeSelfWakeReason(reason: String): String =
    reason.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), "")

/** 相近时间 + 相似 reason 去重（纯函数）。 */
internal fun isDuplicateSelfWake(
    existing: List<AlarmEntry>,
    conversationId: String,
    triggerAt: Long,
    reason: String,
): Boolean {
    val normalized = normalizeSelfWakeReason(reason)
    if (normalized.isEmpty()) return false
    return existing.any { entry ->
        entry.selfWake &&
            entry.conversationId == conversationId &&
            kotlin.math.abs(entry.triggerAt - triggerAt) <= SELF_WAKE_DUPLICATE_WINDOW_MS &&
            run {
                val other = normalizeSelfWakeReason(entry.note.orEmpty())
                other.isNotEmpty() && (other == normalized || other.contains(normalized) || normalized.contains(other))
            }
    }
}

internal object SelfWakeRegistry {
    fun triggeredTimes(context: Context, now: Long): List<Long> {
        val raw = context.getSharedPreferences(SELF_WAKE_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TRIGGERED, "") ?: ""
        val cutoff = now - 7 * 24 * 60 * 60 * 1000L
        return raw.split(',').mapNotNull { it.trim().toLongOrNull() }.filter { it >= cutoff }
    }

    fun recordTriggered(context: Context, at: Long = System.currentTimeMillis()) {
        val kept = (triggeredTimes(context, at) + at).takeLast(50)
        context.getSharedPreferences(SELF_WAKE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TRIGGERED, kept.joinToString(","))
            .apply()
    }

    fun pendingForConversation(context: Context, conversationId: String): List<AlarmEntry> =
        AlarmRegistry.load(context).filter { it.selfWake && it.conversationId == conversationId }

    /** 目标日期已排 + 已触发数量（用于每日 ≤3 上限）。 */
    fun countForDay(context: Context, day: LocalDate, now: Long, zone: ZoneId): Int {
        val pendingSameDay = AlarmRegistry.load(context).count { entry ->
            entry.selfWake && Instant.ofEpochMilli(entry.triggerAt).atZone(zone).toLocalDate() == day
        }
        val today = now.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
        val triggeredSameDay = if (day == today) {
            triggeredTimes(context, now).count { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() == day }
        } else 0
        return pendingSameDay + triggeredSameDay
    }

    /** 关闭助手开关时取消该助手已排的 self-wake；返回取消条数。 */
    fun cancelForAssistant(context: Context, assistantId: String): Int {
        if (assistantId.isBlank()) return 0
        val entries = AlarmRegistry.load(context)
        val targets = entries.filter { it.selfWake && it.assistantId == assistantId }
        if (targets.isEmpty()) return 0
        targets.forEach { cancelAlarmEntry(context, it) }
        AlarmRegistry.save(context, entries.filterNot { it in targets })
        return targets.size
    }

    /** 清理过期的未触发 self-wake（避免很久以后补发）。 */
    fun pruneExpired(context: Context, now: Long = System.currentTimeMillis()): Int {
        val entries = AlarmRegistry.load(context)
        val expired = entries.filter { it.selfWake && now - it.triggerAt > SELF_WAKE_MAX_STALE_MS }
        if (expired.isEmpty()) return 0
        expired.forEach { cancelAlarmEntry(context, it) }
        AlarmRegistry.save(context, entries.filterNot { it in expired })
        return expired.size
    }

    /** 仅当目标会话仍绑定的助手开启开关时才真正发言（兜底检查）。 */
    fun isStillAllowed(context: Context, entry: AlarmEntry, assistantAllowed: (String) -> Boolean): Boolean {
        if (!WakePrefs.aiMessageEnabled(context)) return false
        val assistantId = entry.assistantId ?: return true
        return assistantAllowed(assistantId)
    }
}

internal fun buildSelfWakeTool(
    context: Context,
    conversationId: Uuid?,
    assistantId: String? = null,
    clock: Clock,
    assistantEnabled: () -> Boolean = { true },
): Tool = buildSelfWakeTool(context, conversationId, assistantId, { clock }, assistantEnabled = assistantEnabled)

internal fun buildSelfWakeTool(
    context: Context,
    conversationId: Uuid?,
    assistantId: String? = null,
    clockProvider: () -> Clock = { Clock.systemDefaultZone() },
    register: (TimeSpecResolver, AlarmEntry) -> JsonObject = { time, entry -> registerSelfWake(context, time, entry) },
    assistantEnabled: () -> Boolean = { true },
): Tool = Tool(
    name = SELF_WAKE_TOOL_NAME,
    description = """
        Schedule a future moment when the assistant itself decides to speak again in this conversation
        (only available when the user enabled "AI self-wake" for this assistant and the global AI-speak gate is on).
        Use action=set with:
        - $TIME_SPEC_DESCRIPTION At least ${SELF_WAKE_MIN_LEAD_MS / 60_000} minutes in the future; single fire, no repeat.
        - reason: required natural-language note for your future self explaining why you wanted to reach out at that time
          (what to check back on, what the user said they would do, a mood/commitment to follow up).
        - label: optional short title shown in the notification.
        Only use it when the conversation genuinely leaves something worth following up on later; if there is no real reason,
        do not schedule anything. Limits: <= $SELF_WAKE_MAX_PENDING_PER_CONVERSATION pending self-wakes per conversation,
        <= $SELF_WAKE_MAX_PER_DAY per day, duplicate near-same time + similar reason rejected. Never cancel or modify user-created
        alarms/reminders. action=list lists only self-wakes created in this conversation; action=cancel takes id and only
        cancels a self-wake created in this conversation.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf(JsonPrimitive("set"), JsonPrimitive("list"), JsonPrimitive("cancel"))))
                })
                timeSpecProperties()
                put("reason", buildJsonObject {
                    put("type", "string")
                    put("description", "Required for set: why future-you should speak at that time (natural language).")
                })
                put("label", buildJsonObject { put("type", "string") })
                put("id", buildJsonObject { put("type", "integer") })
            },
            required = listOf("action")
        )
    },
    execute = { args ->
        val clock = clockProvider()
        val action = args.jsonObject["action"]?.jsonPrimitive?.contentOrNull ?: "set"
        val payload = when (action) {
            "set" -> createSelfWake(context, args.jsonObject, conversationId, assistantId, assistantEnabled, clock, register)
            "list" -> listSelfWakes(context, conversationId, clock.millis())
            "cancel" -> cancelSelfWake(context, args.jsonObject)
            else -> errorJson("unknown action: $action")
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

internal fun resolveSelfWakeTime(args: kotlinx.serialization.json.JsonObject, time: TimeSpecResolver): Long {
    val triggerAt = time.resolve(args)
    validateSelfWakeTriggerAt(triggerAt, time.now)?.let { throw IllegalArgumentException(it) }
    return triggerAt
}

private fun createSelfWake(
    context: Context,
    args: kotlinx.serialization.json.JsonObject,
    conversationId: Uuid?,
    assistantId: String?,
    assistantEnabled: () -> Boolean,
    clock: Clock,
    register: (TimeSpecResolver, AlarmEntry) -> JsonObject,
): kotlinx.serialization.json.JsonObject {
    if (conversationId == null) return errorJson("NO_CONVERSATION: self-wake needs a bound conversation")
    if (!assistantEnabled()) return errorJson("SELF_WAKE_DISABLED: user turned off AI self-wake for this assistant")
    if (!WakePrefs.aiMessageEnabled(context)) {
        return errorJson("AI_MESSAGE_DISABLED: user turned off the global 'Let AI speak when a reminder fires' gate")
    }
    val time = TimeSpecResolver(clock)
    return setSelfWake(args, time, conversationId, assistantId) { register(time, it) }
}

internal fun setSelfWake(
    args: JsonObject,
    time: TimeSpecResolver,
    conversationId: Uuid,
    assistantId: String?,
    register: (AlarmEntry) -> JsonObject,
): JsonObject {
    val triggerAt = try {
        resolveSelfWakeTime(args, time)
    } catch (e: IllegalArgumentException) {
        return errorJson(e.message ?: "Invalid self-wake time")
    }
    val reason = args["reason"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    if (reason.isBlank()) return errorJson("reason is required and must explain why future-you should speak")
    val label = args["label"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
        ?: "AI 主动关心"

    val draft = AlarmEntry(
        id = 0,
        triggerAt = triggerAt,
        label = label,
        kind = "reminder",
        conversationId = conversationId.toString(),
        note = reason,
        aiMessage = true,
        selfWake = true,
        assistantId = assistantId,
    )
    val registration = register(draft)
    if ("error" in registration) return registration
    return JsonObject(registration + ("status" to JsonPrimitive("scheduled")))
}

private fun registerSelfWake(context: Context, time: TimeSpecResolver, draft: AlarmEntry): JsonObject {
    val now = time.now
    SelfWakeRegistry.pruneExpired(context, now)
    val existing = AlarmRegistry.load(context)
    val convId = checkNotNull(draft.conversationId)
    val pending = existing.filter { it.selfWake && it.conversationId == convId }
    if (pending.size >= SELF_WAKE_MAX_PENDING_PER_CONVERSATION) {
        return errorJson("SELF_WAKE_LIMIT: at most $SELF_WAKE_MAX_PENDING_PER_CONVERSATION pending self-wakes per conversation")
    }
    if (isDuplicateSelfWake(existing, convId, draft.triggerAt, checkNotNull(draft.note))) {
        return errorJson("SELF_WAKE_DUPLICATE: a similar self-wake already exists near that time")
    }
    val zone = time.zone
    val targetDay = Instant.ofEpochMilli(draft.triggerAt).atZone(zone).toLocalDate()
    if (SelfWakeRegistry.countForDay(context, targetDay, now, zone) >= SELF_WAKE_MAX_PER_DAY) {
        return errorJson("SELF_WAKE_DAILY_LIMIT: at most $SELF_WAKE_MAX_PER_DAY self-wakes can fire per day")
    }
    if (!hasExactAlarmPermission(context)) {
        openExactAlarmSettings(context)
        return errorJson("PERMISSION_DENIED: exact alarm access is required; grant page opened, ask user to allow it then retry")
    }
    val entry = draft.copy(id = AlarmRegistry.nextId(context))
    if (!scheduleAlarmEntry(context, entry)) return errorJson("failed to schedule self-wake")
    AlarmRegistry.add(context, entry)
    return buildJsonObject {
        put("id", entry.id)
        put("trigger_at", Instant.ofEpochMilli(entry.triggerAt).toString())
        put("label", entry.label)
        put("self_wake", true)
        put("reason_saved", true)
        put("pending_for_conversation", pending.size + 1)
    }
}

private fun listSelfWakes(context: Context, conversationId: Uuid?, now: Long): kotlinx.serialization.json.JsonObject {
    val convId = conversationId?.toString()
    SelfWakeRegistry.pruneExpired(context, now)
    val entries = AlarmRegistry.load(context)
        .filter { it.selfWake && convId != null && it.conversationId == convId }
        .sortedBy { it.triggerAt }
    return buildJsonObject {
        put("entries", JsonArray(entries.map { entry ->
            buildJsonObject {
                put("id", entry.id)
                put("trigger_at", Instant.ofEpochMilli(entry.triggerAt).toString())
                put("label", entry.label)
                put("reason", entry.note.orEmpty())
                put("self_wake", true)
            }
        }))
    }
}

private fun cancelSelfWake(
    context: Context,
    args: kotlinx.serialization.json.JsonObject,
): kotlinx.serialization.json.JsonObject {
    val id = args["id"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        ?: return errorJson("id is required for cancel")
    val entry = AlarmRegistry.find(context, id) ?: return errorJson("no pending alarm with id $id")
    if (!entry.selfWake) {
        return errorJson("NOT_SELF_WAKE: this is a user-created reminder and cannot be cancelled by self-wake")
    }
    cancelAlarmEntry(context, entry)
    AlarmRegistry.remove(context, id)
    return buildJsonObject { put("cancelled", id); put("self_wake", true) }
}

private fun errorJson(message: String): kotlinx.serialization.json.JsonObject =
    buildJsonObject { put("error", message) }
