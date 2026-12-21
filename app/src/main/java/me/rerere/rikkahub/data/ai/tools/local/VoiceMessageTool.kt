package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

internal const val SEND_VOICE_MESSAGE_TOOL_NAME = "send_voice_message"

/**
 * MOD r18: 记录本轮对话里模型是否调用了语音气泡工具。
 * 工具只打标记；本轮回复完成后由 ChatService 把最终文字合成 TTS 并附成语音气泡。
 */
internal object VoiceMessageRequests {
    private val pending = ConcurrentHashMap<String, Boolean>()

    fun request(conversationId: Uuid) {
        pending[conversationId.toString()] = true
    }

    fun consume(conversationId: Uuid): Boolean =
        pending.remove(conversationId.toString()) == true

    fun clear(conversationId: Uuid) {
        pending.remove(conversationId.toString())
    }
}

/**
 * MOD r18: 让 AI 随时给用户发一条可播放的语音气泡。
 * 文字仍由模型正常输出在回复正文里（先生成文字），本轮完成后系统再 TTS 合成并附 Audio part。
 */
internal fun buildVoiceMessageTool(
    conversationId: Uuid?,
    settingsStore: SettingsStore,
): Tool = Tool(
    name = SEND_VOICE_MESSAGE_TOOL_NAME,
    description = """
        Send the user a short playable voice message bubble using the configured TTS voice.
        Use this whenever the user asks you to say something aloud, send a voice message, or reply by voice.
        IMPORTANT: your final reply message must contain ONLY the short spoken text (not only inside this tool call); do not add any preface, confirmation, or commentary about calling the tool, because the system converts your entire reply text after you finish.
        Keep the spoken reply short, like a morning voice greeting but slightly shorter: target 60-90 Chinese characters, hard limit 100 characters, 2-3 short sentences, one paragraph, no markdown, no lists, no URLs, no stage directions.
        Do not call this tool for every normal reply unless the user wants a voice message.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject { }
        )
    },
    execute = {
        val hasProvider = settingsStore.settingsFlow.value.getSelectedTTSProvider() != null
        if (conversationId == null) {
            val payload = buildJsonObject {
                put("success", false)
                put("error", "Cannot determine the current conversation id.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }
        if (!hasProvider) {
            val payload = buildJsonObject {
                put("success", false)
                put("error", "No TTS provider is configured. Ask the user to configure TTS first.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }
        VoiceMessageRequests.request(conversationId)
        val payload = buildJsonObject {
            put("success", true)
            put("note", "A voice bubble will be attached to your reply after you finish. Make your final reply text the short spoken text.")
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)