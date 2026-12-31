package me.rerere.rikkahub.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.ai.ui.toNotificationSummary
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.ALARM_CLOCK_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.ALARM_REMINDER_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.conversationIntent
import me.rerere.rikkahub.data.ai.tools.local.AlarmRegistry
import me.rerere.rikkahub.data.ai.tools.local.ReminderPreset
import me.rerere.rikkahub.data.ai.tools.local.ReminderRepeat
import me.rerere.rikkahub.data.ai.tools.local.SELF_WAKE_MAX_STALE_MS
import me.rerere.rikkahub.data.ai.tools.local.nextDailyTrigger
import me.rerere.rikkahub.data.ai.tools.local.scheduleAlarmEntry
import java.time.ZonedDateTime

private const val TAG = "AlarmReceiver"

// 基础提醒通知的 id 偏移：避开聊天完成通知（1）等其它通知 id
internal const val ALARM_NOTIFICATION_ID_BASE = 30000

// r12: 日历事件被改到未来时，至少提前这么多毫秒才算"改期了"（避免几秒内的抖动反复重排）
private const val CALENDAR_MOVED_SLACK_MS = 60_000L

/**
 * 闹钟/提醒到点触发：发高优先级通知（alarm 类型用闹钟铃声）。
 * MOD r11: 额外做三件事——日历伴生提醒先确认事件还在、每日提醒续排下一天、需要时让 AI 在原会话里说话。
 * MOD r12: 日历事件被改到更晚时把伴生提醒顺延到新时间；每日续排沿用原 id（通知覆盖而不是越堆越多）；
 * 通知点击直达绑定会话。
 */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra("id", -1)
        if (id < 0) return
        // r13: 查系统日历、重排闹钟、拿 ChatService 都挪到 IO 线程 + goAsync，避免日历提供者慢时广播主线程 ANR
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                handleAlarm(appContext, intent, id)
            } catch (t: Throwable) {
                RedactedLog.e(TAG, "handle alarm #$id failed", t)
            } finally {
                runCatching { pendingResult.finish() }
            }
        }
    }

    private fun handleAlarm(context: Context, intent: Intent, id: Int) {
        val entry = AlarmRegistry.find(context, id)
        val label = entry?.label ?: intent.getStringExtra("label") ?: "提醒"
        val kind = entry?.kind ?: intent.getStringExtra("kind") ?: "reminder"
        AlarmRegistry.remove(context, id)

        // #23: 过期太久的 self-wake 直接丢弃，不补发多日前内容
        if (entry?.selfWake == true &&
            System.currentTimeMillis() - entry.triggerAt > SELF_WAKE_MAX_STALE_MS
        ) {
            Log.i(TAG, "self-wake #$id stale, drop without notification")
            return
        }

        // r11: 日历伴生提醒——事件在系统日历里被删了就什么都不发；
        // r12: 事件被改到更晚就顺延伴生提醒，不提前吵用户
        if (entry?.eventId != null) {
            when (val lookup = ReminderWake.loadCalendarEvent(context, entry.eventId)) {
                CalendarEventLookup.Missing -> {
                    Log.i(TAG, "calendar event #${entry.eventId} deleted, skip alarm #$id")
                    return
                }

                is CalendarEventLookup.Found -> {
                    val desiredAt = ReminderWake.companionTriggerFor(lookup)
                    if (desiredAt != null && desiredAt > System.currentTimeMillis() + CALENDAR_MOVED_SLACK_MS) {
                        val moved = entry.copy(triggerAt = desiredAt)
                        if (scheduleAlarmEntry(context, moved, allowInexactFallback = true)) {
                            AlarmRegistry.add(context, moved)
                            Log.i(
                                TAG,
                                "calendar event #${entry.eventId} moved to $desiredAt, companion alarm #$id rescheduled",
                            )
                            return
                        }
                        Log.w(TAG, "failed to reschedule moved calendar alarm #$id, firing now")
                    }
                }

                CalendarEventLookup.Unavailable -> Unit
            }
        }

        // 基础提醒通知：不依赖网络与模型，先保证提醒本身送达
        postBaseNotification(context, id, label, kind, entry?.conversationId, entry)
        // #27: 后台保活自检测试闹钟送达记录
        runCatching { BackgroundSelfTest.onAlarmDelivered(context, id) }

        // r11: 每日重复——先排下一天（失败只记日志，不影响本次提醒）
        // r12: 复用原 id，PendingIntent 和通知 id 都稳定（第二天覆盖旧通知，不越堆越多）
        if (entry?.repeat == ReminderRepeat.DAILY) {
            val nextEntry = entry.copy(
                triggerAt = nextDailyTrigger(entry.triggerAt, System.currentTimeMillis()),
            )
            if (scheduleAlarmEntry(context, nextEntry, allowInexactFallback = true)) {
                AlarmRegistry.add(context, nextEntry)
            } else {
                Log.w(TAG, "failed to reschedule daily alarm #${entry.id}")
            }
        }

        // r11: 到点让 AI 在原会话里说话（总闸在 WakePrefs；生成由 ChatService 负责，会自动占前台服务保活）
        if (entry != null) {
            runCatching { ReminderWake.wake(context, entry) }
                .onFailure { RedactedLog.e(TAG, "ReminderWake failed for alarm #$id", it) }
        }
    }

    private fun postBaseNotification(
        context: Context,
        id: Int,
        label: String,
        kind: String,
        conversationId: String?,
        entry: me.rerere.rikkahub.data.ai.tools.local.AlarmEntry?,
    ) {
        val notificationManager = NotificationManagerCompat.from(context)
        if (!notificationManager.areNotificationsEnabled()) return

        // r12: 绑定了会话就点通知直达那个会话，否则回退到打开 App
        val targetIntent = conversationId
            ?.takeIf { it.isNotBlank() }
            ?.let { conversationIntent(context, it) }
            ?: context.packageManager.getLaunchIntentForPackage(context.packageName)
        val contentIntent = targetIntent?.let {
            PendingIntent.getActivity(
                context,
                id,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val category = if (kind == "alarm") NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_REMINDER
        // #25: 普通提醒/闹钟的基础通知也带上与卡片一致的一行摘要（含备注/日程内容）并启用大文本样式；
        // 后续 ChatService 发出带深链的卡片摘要通知后会取消这条基础通知，避免通知栏重复
        val summary = entry
            ?.takeIf { !it.selfWake && it.preset != ReminderPreset.MORNING_BRIEF }
            ?.let { ReminderWake.buildReminderCard(it, ZonedDateTime.now()).toNotificationSummary() }
        val contentText = summary ?: if (kind == "alarm") "闹钟" else "提醒"
        val builder = NotificationCompat.Builder(
            context,
            if (kind == "alarm") ALARM_CLOCK_NOTIFICATION_CHANNEL_ID else ALARM_REMINDER_NOTIFICATION_CHANNEL_ID,
        )
            .setSmallIcon(R.drawable.ic_stat_rikkahub)
            .setContentTitle(label)
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setPriority(if (kind == "alarm") NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_HIGH)
            .setCategory(category)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
        runCatching { notificationManager.notify(ALARM_NOTIFICATION_ID_BASE + id, builder.build()) }
    }
}
