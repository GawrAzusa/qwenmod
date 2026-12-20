package me.rerere.rikkahub.data.ai.tools.local

import android.app.PendingIntent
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
import me.rerere.rikkahub.service.PhoneNotificationListener
import java.time.Instant

/**
 * 通知读取/点击/划掉工具，依赖 [PhoneNotificationListener] 的通知使用权。
 * 缓存只含服务连上之后收到的通知；未授权时返回引导而不擅自跳设置页。
 */
internal fun buildNotificationTool(context: Context): Tool = Tool(
    name = "notifications",
    description = """
        Read, click or dismiss notifications posted by any app, without opening the app.
        action=status reports whether notification access is granted and the listener is connected;
        action=list returns cached notifications newest first (optional package filter, limit default 20);
        action=click opens a notification's content intent, or its action button when action_index is given;
        action=dismiss removes a notification by key.
        Requires the special access "Notification access" (notification listener); when not granted,
        ask the user to enable it for this app in system settings. Only notifications posted while the
        listener was connected are cached.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("status", "list", "click", "dismiss").map { JsonPrimitive(it) }))
                })
                put("package", buildJsonObject { put("type", "string") })
                put("limit", buildJsonObject { put("type", "integer") })
                put("key", buildJsonObject { put("type", "string") })
                put("action_index", buildJsonObject { put("type", "integer") })
            },
            required = listOf("action")
        )
    },
    execute = { args ->
        val action = args.jsonObject["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
        val enabled = PhoneNotificationListener.isEnabled(context)
        val payload = when (action) {
            "status" -> buildJsonObject {
                put("enabled", enabled)
                put("connected", PhoneNotificationListener.isConnected())
                put("cached", PhoneNotificationListener.snapshot().size)
            }

            "list" -> {
                if (!enabled) return@Tool errorResult(NOT_GRANTED_MESSAGE)
                val packageFilter = args.jsonObject["package"]?.jsonPrimitive?.contentOrNull
                val limit = (args.jsonObject["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 20)
                    .coerceIn(1, 50)
                val entries = PhoneNotificationListener.snapshot()
                    .filter { packageFilter == null || it.packageName == packageFilter }
                    .take(limit)
                buildJsonObject {
                    put("notifications", JsonArray(entries.map { sbn ->
                        val extras = sbn.notification.extras
                        buildJsonObject {
                            put("key", sbn.key)
                            put("package", sbn.packageName)
                            put("app", runCatching {
                                context.packageManager.getApplicationLabel(
                                    context.packageManager.getApplicationInfo(sbn.packageName, 0)
                                ).toString()
                            }.getOrNull() ?: sbn.packageName)
                            put("title", extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() ?: "")
                            put("text", extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString() ?: "")
                            put("sub_text", extras.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString() ?: "")
                            put("post_time", Instant.ofEpochMilli(sbn.postTime).toString())
                            put("ongoing", sbn.isOngoing)
                            put("category", sbn.notification.category ?: "")
                            put("actions", JsonArray(
                                (sbn.notification.actions ?: emptyArray()).map {
                                    JsonPrimitive(it.title?.toString() ?: "")
                                }
                            ))
                        }
                    }))
                }
            }

            "click" -> {
                if (!enabled) return@Tool errorResult(NOT_GRANTED_MESSAGE)
                val key = args.jsonObject["key"]?.jsonPrimitive?.contentOrNull
                    ?: return@Tool errorResult("key is required for click")
                val sbn = PhoneNotificationListener.find(key)
                    ?: return@Tool errorResult("notification not in cache: $key")
                val index = args.jsonObject["action_index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                val pendingIntent: PendingIntent? = if (index != null) {
                    sbn.notification.actions?.getOrNull(index)?.actionIntent
                } else {
                    sbn.notification.contentIntent
                }
                if (pendingIntent == null) {
                    return@Tool errorResult("notification has no clickable intent" + if (index != null) " at action_index $index" else "")
                }
                runCatching { pendingIntent.send() }.fold(
                    onSuccess = { buildJsonObject { put("clicked", key) } },
                    onFailure = { errorJson("click failed: ${it.message}") },
                )
            }

            "dismiss" -> {
                if (!enabled) return@Tool errorResult(NOT_GRANTED_MESSAGE)
                val key = args.jsonObject["key"]?.jsonPrimitive?.contentOrNull
                    ?: return@Tool errorResult("key is required for dismiss")
                if (PhoneNotificationListener.cancel(key)) {
                    buildJsonObject { put("dismissed", key) }
                } else {
                    errorJson("listener not connected; cannot dismiss")
                }
            }

            else -> errorJson("unknown action: $action")
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

private const val NOT_GRANTED_MESSAGE =
    "Permission denied: reading notifications needs the special access \"Notification access\". " +
        "Ask the user to enable it for this app in system settings (Apps > Special app access > Notification access / " +
        "Device & app notifications), then retry."

private fun errorJson(message: String): JsonObject = buildJsonObject { put("error", message) }

private fun errorResult(message: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(errorJson(message).toString()))