package me.rerere.rikkahub.companion

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Modality
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AssistantShareConsent
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import org.koin.android.ext.android.inject

/**
 * MOD r16: 透明中转页。
 * 先检查悬浮窗权限与当前会话模型是否支持图片输入，再向系统申请一次屏幕录制授权；
 * 授权成功后把 resultCode/data 交给 [CompanionDanmakuService] 启动，然后自己关闭，回到用户刚才的 App。
 */
class CompanionDanmakuPermissionActivity : ComponentActivity() {
    private val settingsStore: SettingsStore by inject()

    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = intent.getStringExtra(AssistantShareConsent.REQUEST_ID)
        if (request != null) {
            AssistantShareConsent.result(this, request, result.resultCode, result.data)
        } else if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            CompanionDanmakuService.start(this, result.resultCode, result.data!!)
        } else {
            Toast.makeText(this, "已取消屏幕录制授权", Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    // singleTask: never route the old consent result to a second requester.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(AssistantShareConsent.REQUEST_ID)?.let {
            AssistantShareConsent.reject(it, R.string.assistant_wake_share_pending)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = intent.getStringExtra(AssistantShareConsent.REQUEST_ID)
        if (request != null) {
            if (!AssistantShareConsent.matches(request)) {
                finish()
            } else if (savedInstanceState == null) {
                try {
                    captureLauncher.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
                } catch (_: Exception) {
                    AssistantShareConsent.reject(request, R.string.assistant_wake_share_prompt_failed)
                    finish()
                }
            }
            return
        }
        if (CompanionDanmakuService.assistantSharing) {
            Toast.makeText(this, "请先停止助手屏幕共享", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (CompanionDanmakuService.isRunning) {
            Toast.makeText(this, "AI 陪看已经在运行，可在通知栏暂停或停止", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, getString(R.string.companion_danmaku_need_overlay), Toast.LENGTH_LONG).show()
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        "package:$packageName".toUri(),
                    )
                )
            }
            finish()
            return
        }

        lifecycleScope.launch {
            val settings = settingsStore.awaitLoaded()
            val model = settings.getCurrentChatModel()
            if (model == null) {
                Toast.makeText(
                    this@CompanionDanmakuPermissionActivity,
                    getString(R.string.companion_danmaku_need_model),
                    Toast.LENGTH_LONG,
                ).show()
                finish()
                return@launch
            }
            if (!model.inputModalities.contains(Modality.IMAGE)) {
                Toast.makeText(
                    this@CompanionDanmakuPermissionActivity,
                    getString(R.string.companion_danmaku_need_vision_model),
                    Toast.LENGTH_LONG,
                ).show()
                finish()
                return@launch
            }
            val projectionManager = getSystemService(MediaProjectionManager::class.java)
            // MOD r18.1: 实测部分真机/OEM 不提供“单个应用”选项（仍整屏采集且不出选择框），
            // 统一用标准整屏授权；自身弹幕改由抽帧后局部遮罩解决，不再依赖单应用共享。
            captureLauncher.launch(projectionManager.createScreenCaptureIntent())
        }
    }
}
