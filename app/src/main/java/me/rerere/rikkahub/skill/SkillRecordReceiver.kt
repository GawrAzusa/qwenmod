package me.rerere.rikkahub.skill

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast

/** 通知栏「完成保存 / 放弃」按钮。 */
class SkillRecordReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        when (intent.action) {
            SkillRecordNotifier.ACTION_FINISH -> {
                val result = SkillRecorder.finish(app)
                Toast.makeText(app, result.message ?: "技能保存失败", Toast.LENGTH_LONG).show()
            }
            SkillRecordNotifier.ACTION_DISCARD -> {
                SkillRecorder.discard(app)
                Toast.makeText(app, "已放弃本次技能录制", Toast.LENGTH_SHORT).show()
            }
        }
    }
}