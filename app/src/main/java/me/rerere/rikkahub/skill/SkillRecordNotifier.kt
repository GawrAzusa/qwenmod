package me.rerere.rikkahub.skill

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity

/** 录制技能时的常驻通知；用户点「完成保存」或「放弃」。 */
object SkillRecordNotifier {
    const val ACTION_FINISH = "me.rerere.rikkahub.action.SKILL_RECORD_FINISH"
    const val ACTION_DISCARD = "me.rerere.rikkahub.action.SKILL_RECORD_DISCARD"
    private const val CHANNEL = "skill_record"
    private const val NOTIFICATION_ID = 0x534B

    fun show(context: Context, name: String, stepCount: Int) {
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "技能录制", NotificationManager.IMPORTANCE_LOW).apply {
                    setSound(null, null)
                    enableVibration(false)
                }
            )
            val open = PendingIntent.getActivity(
                context, 0,
                Intent(context, RouteActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val finish = PendingIntent.getBroadcast(
                context, 1,
                Intent(context, SkillRecordReceiver::class.java).setAction(ACTION_FINISH),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val discard = PendingIntent.getBroadcast(
                context, 2,
                Intent(context, SkillRecordReceiver::class.java).setAction(ACTION_DISCARD),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_rikkahub)
                .setContentTitle("正在录制技能：$name")
                .setContentText("已录到 $stepCount 步 · 在手机上按步骤演示，完成后点「完成保存」")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .addAction(Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_stat_rikkahub), "完成保存", finish).build())
                .addAction(Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_stat_rikkahub), "放弃", discard).build())
            nm.notify(NOTIFICATION_ID, builder.build())
        }
    }

    fun cancel(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID) }
    }
}