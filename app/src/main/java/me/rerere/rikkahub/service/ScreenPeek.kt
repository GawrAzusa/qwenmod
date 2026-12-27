package me.rerere.rikkahub.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.phoneuse.PhoneKey
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import org.koin.java.KoinJavaComponent
import kotlin.uuid.Uuid

private const val TAG = "ScreenPeek"
private const val CHANNEL_ID = "screen_peek"
private const val NOTIFICATION_ID = 0x5045454B
private const val ACTION_SCREEN_PEEK = "me.rerere.rikkahub.action.SCREEN_PEEK"
private const val EXTRA_MODE = "mode"
private const val PREFS = "screen_peek_prefs"
private const val KEY_CONVERSATION_ID = "conversation_id"
private const val KEY_PENDING_CONVERSATION_ID = "pending_conversation_id"
private const val KEY_QUICK_HIDDEN = "quick_hidden"

private const val MODE_ROAST = "roast"
private const val MODE_ANALYZE = "analyze"
private const val MODE_CLOSE = "close"

/** MOD r14: 不用悬浮球——通知栏常驻一个“读屏”快捷入口，拉下通知栏点一下即可；AI 也能主动拉下通知栏让人点 */
object ScreenPeekNotifier {
    /**
     * 常驻快捷入口：用户在用别的 App 时下拉通知栏，点“吐槽一下/认真分析”即可读当前屏幕。
     * 用户主动点了“隐藏”时不再自动出现；AI 再次调用读屏时重新显示。
     */
    fun showQuickEntry(context: Context, force: Boolean = false): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!force && prefs.getBoolean(KEY_QUICK_HIDDEN, false)) return false
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        if (force) prefs.edit().putBoolean(KEY_QUICK_HIDDEN, false).apply()
        ensureChannel(context)
        val controller = runCatching {
            KoinJavaComponent.getKoin().get<PhoneUseManager>().controller.value
        }.getOrNull()
        val notification = buildNotification(
            context = context,
            title = "千千 · 点一下看当前屏幕",
            text = if (controller != null) {
                "下拉通知栏点这里：吐槽、分析，或开启 AI 陪看弹幕"
            } else {
                "点一下试试；需要先在系统无障碍里开启「Phone Use」服务"
            },
            ongoing = true,
        )
        return runCatching { manager.notify(NOTIFICATION_ID, notification) }
            .onFailure { Log.w(TAG, "post peek notification failed", it) }
            .isSuccess
    }

    /** MOD r16: 读屏常驻入口也可以从通知设置里隐藏/恢复，把通知栏 3 个动作让给「AI 陪看」。 */
    fun hideQuickEntry(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_QUICK_HIDDEN, true)
            .apply()
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    fun isQuickEntryHidden(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_QUICK_HIDDEN, false)

    fun trigger(context: Context, conversationId: Uuid? = null): Boolean {
        if (conversationId != null) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_PENDING_CONVERSATION_ID, conversationId.toString())
                .apply()
        }
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        showQuickEntry(context, force = true)
        val controller = runCatching {
            KoinJavaComponent.getKoin().get<PhoneUseManager>().controller.value
        }.getOrNull()
        if (controller != null) {
            CoroutineScope(Dispatchers.Main).launch {
                // 等通知先出现在栏里，再把通知栏拉下来让用户点
                delay(350)
                runCatching { controller.pressKey(PhoneKey.NOTIFICATIONS) }
                    .onFailure { Log.w(TAG, "expand notifications failed", it) }
            }
        }
        return true
    }

    private fun buildNotification(
        context: Context,
        title: String,
        text: String,
        ongoing: Boolean,
        includeHide: Boolean = ongoing,
    ): android.app.Notification {
        fun actionIntent(requestCode: Int, mode: String): PendingIntent {
            val intent = Intent(context, ScreenPeekReceiver::class.java).apply {
                action = ACTION_SCREEN_PEEK
                putExtra(EXTRA_MODE, mode)
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        val roast = actionIntent(1, MODE_ROAST)
        val analyze = actionIntent(2, MODE_ANALYZE)
        // MOD r16: 通知栏第 3 个动作改为「AI 陪看」，隐藏读屏入口挪到 设置→通知 里的开关
        val companion = PendingIntent.getActivity(
            context,
            4,
            Intent(context, me.rerere.rikkahub.companion.CompanionDanmakuPermissionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkahub)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(if (ongoing) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setSilent(ongoing)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setContentIntent(roast)
            .addAction(R.drawable.ic_stat_rikkahub, "吐槽一下", roast)
            .addAction(R.drawable.ic_stat_rikkahub, "认真分析", analyze)
        if (includeHide) {
            builder.addAction(R.drawable.ic_stat_rikkahub, "AI 陪看", companion)
        }
        return builder.build()
    }

    fun notifyFailure(context: Context, message: String) {
        ensureChannel(context)
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { intent ->
            PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rikkahub)
            .setContentTitle("千千没能看到屏幕")
            .setContentText(message)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .apply { if (launch != null) setContentIntent(launch) }
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID + 1, notification) }
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "读屏问答", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "通知栏点一下，让千千读屏后吐槽或分析"
                setSound(null, null)
                enableVibration(false)
            }
        )
    }
}

private object ScreenPeekPrefs {
    fun conversationId(context: Context): Uuid {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pending = prefs.getString(KEY_PENDING_CONVERSATION_ID, null)
        if (pending != null) {
            prefs.edit().remove(KEY_PENDING_CONVERSATION_ID).apply()
            runCatching { Uuid.parse(pending) }.getOrNull()?.let { return it }
        }
        val raw = prefs.getString(KEY_CONVERSATION_ID, null)
        val parsed = raw?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        if (parsed != null) return parsed
        val created = Uuid.random()
        prefs.edit().putString(KEY_CONVERSATION_ID, created.toString()).apply()
        return created
    }
}

/** 用户点通知上的“吐槽 / 分析”后：收起通知栏 → 截图 + 无障碍文字 → 自动发进专属会话 */
class ScreenPeekReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_ROAST
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            var keepQuickEntry = true
            try {
                val koin = KoinJavaComponent.getKoin()
                NotificationManagerCompat.from(appContext).cancel(NOTIFICATION_ID)
                if (mode == MODE_CLOSE) {
                    // 用户不想看到常驻入口：藏起来，AI 下次主动请求读屏时会重新出现
                    appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putBoolean(KEY_QUICK_HIDDEN, true)
                        .apply()
                    keepQuickEntry = false
                    return@launch
                }
                val controller = koin.get<PhoneUseManager>().controller.value
                if (controller == null) {
                    ScreenPeekNotifier.notifyFailure(
                        appContext,
                        "需要先在系统无障碍里开启「Phone Use」服务，才能读取当前屏幕。",
                    )
                    return@launch
                }

                // 先把通知栏收起来，再读下面的应用。多数系统点通知按钮后通知栏已经收起，
                // 这时再按 BACK 会把用户下面那个 App 退回上一页，所以只在通知栏还开着时才按
                delay(250)
                val shadeStillOpen = runCatching {
                    controller.visiblePackages().any { it == "com.android.systemui" }
                }.getOrDefault(false)
                if (shadeStillOpen) {
                    withContext(Dispatchers.Main) {
                        runCatching { controller.pressKey(PhoneKey.BACK) }
                    }
                    delay(450)
                }
                runCatching { controller.awaitUiIdle(250, 800) }

                val screenshot = runCatching { controller.screenshot(1600) }
                    .onFailure { Log.w(TAG, "screenshot failed", it) }
                    .getOrNull()

                val filesManager = koin.get<FilesManager>()
                val imageUrl = screenshot?.let { bytes ->
                    runCatching {
                        filesManager.createChatFilesByByteArrays(
                            byteArrays = listOf(bytes),
                            displayName = "screen_peek.jpg",
                            mimeType = "image/jpeg",
                        ).firstOrNull()?.toString()
                    }.onFailure { Log.w(TAG, "save screen peek image failed", it) }.getOrNull()
                }

                // 有截图就直接让模型识图；只有截图失败时才退回无障碍文字兜底
                val screenText = if (imageUrl == null) {
                    val screen = runCatching { controller.captureScreen() }
                        .onFailure { Log.w(TAG, "captureScreen failed", it) }
                        .getOrNull()
                    buildScreenText(screen)
                } else {
                    ""
                }
                if (imageUrl == null && screenText.isBlank()) {
                    ScreenPeekNotifier.notifyFailure(appContext, "没有读到屏幕内容（可能是不允许截图的页面）。")
                    return@launch
                }

                // 用户消息只保留一句“吐槽一下/认真分析”，不再把整段指令和读屏文字塞进对话
                val brief = if (mode == MODE_ANALYZE) "认真分析" else "吐槽一下"
                val prompt = if (imageUrl == null) {
                    buildString {
                        append(brief)
                        append("\n（这次截图失败，只能看下面的无障碍文字）\n")
                        append(screenText)
                    }
                } else {
                    brief
                }
                val parts = buildList {
                    if (imageUrl != null) add(UIMessagePart.Image(url = imageUrl))
                    add(UIMessagePart.Text(prompt))
                }

                val chatService = koin.get<ChatService>()
                val conversationId = ScreenPeekPrefs.conversationId(appContext)
                chatService.ensureConversationLoaded(conversationId)
                chatService.sendMessage(conversationId, parts, answer = true)
                Log.i(TAG, "screen peek sent ($mode) to $conversationId (image=${imageUrl != null})")
            } catch (e: Exception) {
                RedactedLog.w(TAG, "screen peek failed", e)
                ScreenPeekNotifier.notifyFailure(appContext, "读屏失败：${e.message ?: "未知错误"}")
            } finally {
                if (keepQuickEntry) {
                    runCatching { ScreenPeekNotifier.showQuickEntry(appContext) }
                }
                pending.finish()
            }
        }
    }

    private fun buildScreenText(screen: me.rerere.rikkahub.phoneuse.PhoneScreen?): String {
        if (screen == null) return ""
        return buildString {
            if (!screen.appLabel.isNullOrBlank()) append("当前应用：${screen.appLabel}（${screen.packageName.orEmpty()}）\n")
            // 条数有上限，弹层背后的文字排到后面，免得挤掉弹层自己的文字
            screen.elements.sortedBy { it.covered }.take(90).forEach { element ->
                val label = if (element.password) "[密码框]" else element.label
                if (label.isBlank() && element.resourceId.isNullOrBlank()) return@forEach
                append("· [${element.className}] ")
                if (label.isNotBlank()) append(label)
                if (!element.resourceId.isNullOrBlank()) append(" (#${element.resourceId})")
                if (element.editable && !element.password) append(" [输入框]")
                append('\n')
            }
        }.trim()
    }
}
