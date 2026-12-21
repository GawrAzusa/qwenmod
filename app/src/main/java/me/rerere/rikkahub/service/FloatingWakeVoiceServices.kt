package me.rerere.rikkahub.service

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Log
import org.koin.java.KoinJavaComponent

private const val VOICE_TAG = "FloatingWakeVoice"

/**
 * MOD r18.6: 注册为系统「默认数字助理」。
 * 用户把本应用设为默认数字助理、且系统「按住电源按钮」选择「数字助理」后，长按电源键会拉起
 * FloatingWakeVoiceSessionService；会话不显示自己的界面，直接触发现有悬浮小窗并立刻结束。
 */
class FloatingWakeVoiceInteractionService : VoiceInteractionService()

class FloatingWakeVoiceSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return FloatingWakeVoiceSession(this)
    }
}

private class FloatingWakeVoiceSession(context: Context) : VoiceInteractionSession(context) {
    override fun onCreate() {
        // 会话只为触发悬浮小窗，不画全屏界面，尽量透明避免闪屏
        setTheme(android.R.style.Theme_Translucent_NoTitleBar)
        super.onCreate()
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        runCatching {
            KoinJavaComponent.getKoin().get<FloatingWakeController>().triggerFromAssistant()
        }.onFailure {
            Log.w(VOICE_TAG, "trigger floating wake from assistant failed", it)
        }
        finish()
    }
}

/** voice-interaction-service XML 要求声明 recognitionService；小窗唤醒不做语音识别，提供空实现占位。 */
class FloatingWakeRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent, callback: Callback) = Unit

    override fun onStopListening(callback: Callback) = Unit

    override fun onCancel(callback: Callback) = Unit
}