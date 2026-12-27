package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test

class InteractionsImageContentTest {
    private val api = InteractionsAPI(OkHttpClient())

    @Test
    fun `data and remote images are serialized separately`() {
        val body = api.buildRequestBody(
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(
                        UIMessagePart.Image("data:image/jpeg;base64,QUJD"),
                        UIMessagePart.Image("https://example.com/pic.png"),
                    ),
                )
            ),
            params = TextGenerationParams(model = Model(modelId = "gemini-3.8-flash")),
            stream = true,
        )

        val content = body["input"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        val dataImage = content[0].jsonObject
        assertEquals("image", dataImage["type"]!!.jsonPrimitive.content)
        assertEquals("image/jpeg", dataImage["mime_type"]!!.jsonPrimitive.content)
        assertEquals("QUJD", dataImage["data"]!!.jsonPrimitive.content)

        val remoteImage = content[1].jsonObject
        assertEquals("image", remoteImage["type"]!!.jsonPrimitive.content)
        assertEquals("https://example.com/pic.png", remoteImage["uri"]!!.jsonPrimitive.content)
    }

    @Test
    fun `image that cannot be encoded is sent as placeholder text instead of being dropped`() {
        val body = api.buildRequestBody(
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Image("data:text/plain;base64,QUJD")),
                )
            ),
            params = TextGenerationParams(model = Model(modelId = "gemini-3.8-flash")),
            stream = true,
        )

        val content = body["input"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        assertEquals(1, content.size)
        assertEquals("text", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("Error: Failed to encode image to base64", content[0].jsonObject["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun `video and audio that cannot be encoded are sent as placeholder text`() {
        val body = api.buildRequestBody(
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(
                        UIMessagePart.Video("content://media/video/1"),
                        UIMessagePart.Audio("content://media/audio/1"),
                    ),
                )
            ),
            params = TextGenerationParams(model = Model(modelId = "gemini-3.8-flash")),
            stream = true,
        )

        val content = body["input"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        assertEquals(
            listOf("Error: Failed to encode video to base64", "Error: Failed to encode audio to base64"),
            content.map { it.jsonObject["text"]!!.jsonPrimitive.content },
        )
    }
}
