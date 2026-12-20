package me.rerere.rikkahub.service

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * 通知监听桥：缓存服务连上之后收到的通知，供 AI 工具读取/点击/划掉。
 * 只存内存，进程死掉缓存即清空；是否授权看系统设置里的通知使用权。
 */
class PhoneNotificationListener : NotificationListenerService() {
    companion object {
        private const val MAX_CACHED = 200
        private val cache = ConcurrentLinkedDeque<StatusBarNotification>()

        @Volatile
        private var connected: PhoneNotificationListener? = null

        fun isConnected(): Boolean = connected != null

        fun isEnabled(context: Context): Boolean {
            val component = ComponentName(context, PhoneNotificationListener::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ) ?: return false
            return enabled.split(":").any {
                it == component.flattenToString() || it == component.flattenToShortString()
            }
        }

        /**  newest first */
        fun snapshot(): List<StatusBarNotification> = cache.toList().asReversed()

        fun find(key: String): StatusBarNotification? = cache.firstOrNull { it.key == key }

        fun cancel(key: String): Boolean {
            val service = connected ?: return false
            return runCatching { service.cancelNotification(key) }.isSuccess
        }

        private fun put(sbn: StatusBarNotification) {
            cache.removeIf { it.key == sbn.key }
            cache.addLast(sbn)
            while (cache.size > MAX_CACHED) cache.pollFirst()
        }

        private fun remove(key: String) {
            cache.removeIf { it.key == key }
        }
    }

    override fun onCreate() {
        super.onCreate()
        connected = this
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = this
        // r12: 断开期间消失的通知收不到移除回调；重连时用系统当前现存的通知重建缓存
        cache.clear()
        runCatching { activeNotifications }.getOrNull()?.forEach { put(it) }
    }

    override fun onListenerDisconnected() {
        // r12: 系统临时断开时复位，避免 cancel() 往失效的 service 上发
        connected = null
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        put(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        remove(sbn.key)
    }

    override fun onDestroy() {
        connected = null
        cache.clear()
        super.onDestroy()
    }
}