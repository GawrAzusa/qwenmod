package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.ScreenPeekNotifier
import kotlin.uuid.Uuid

/**
 * MOD r14: 不用悬浮球——AI 想读用户当前屏幕时调用这个工具：
 * 发一条可点通知并（无障碍可用时）把通知栏拉下来，用户点一下后才会读屏并发回会话。
 */
internal fun buildScreenPeekTool(context: Context, conversationId: Uuid? = null): Tool = Tool(
    name = "screen_peek",
    description = """
        Ask to look at what is currently on the user's phone screen WITHOUT a floating ball.
        Only call this when the user explicitly asks you to look at their screen, roast/comment on it, or analyze what they are looking at.
        It posts an actionable notification (and expands the notification shade if accessibility is enabled); the user must tap it before anything is captured.
        After calling, tell the user to tap the notification ("吐槽一下" or "认真分析") and wait for their tap.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("confirm", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Set true to actually show the peek notification.")
                })
            },
            required = listOf("confirm"),
        )
    },
    execute = {
        val posted = ScreenPeekNotifier.trigger(context, conversationId)
        val payload = buildJsonObject {
            if (posted) {
                put("status", "notification_posted")
                put("hint", "已发出读屏通知并尝试拉下通知栏；请提示用户点通知里的“吐槽一下”或“认真分析”，等用户点完后再继续。")
            } else {
                put("error", "notifications_disabled")
                put("hint", "通知权限没开，无法发出读屏通知；请告诉用户到系统设置里允许本应用发送通知。")
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)