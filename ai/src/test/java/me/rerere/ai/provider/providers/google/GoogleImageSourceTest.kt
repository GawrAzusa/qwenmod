package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GoogleImageSourceTest {
    private lateinit var provider: GoogleProvider

    @Before
    fun setUp() {
        provider = GoogleProvider(OkHttpClient())
    }

    private fun invokeBuildContents(messages: List<UIMessage>): JsonArray {
        val method = GoogleProvider::class.java.getDeclaredMethod(
            "buildContents",
            List::class.java
        )
        method.isAccessible = true
        return method.invoke(provider, messages) as JsonArray
    }

    private fun firstPart(url: String) = invokeBuildContents(
        listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Image(url)),
            )
        )
    )[0].jsonObject["parts"]!!.jsonArray[0].jsonObject

    @Test
    fun `data url image sends raw base64 and real mime`() {
        val part = firstPart("data:image/jpeg;base64,QUJD")

        val inline = part["inlineData"]!!.jsonObject
        assertEquals("image/jpeg", inline["mimeType"]!!.jsonPrimitive.content)
        assertEquals("QUJD", inline["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun `remote image url uses fileData with guessed mime`() {
        val part = firstPart("https://example.com/pic.webp?token=1")

        val fileData = part["fileData"]!!.jsonObject
        assertEquals("image/webp", fileData["mimeType"]!!.jsonPrimitive.content)
        assertEquals("https://example.com/pic.webp?token=1", fileData["fileUri"]!!.jsonPrimitive.content)
    }

    @Test
    fun `image that cannot be encoded is sent as placeholder text instead of being dropped`() {
        val part = firstPart("data:text/plain;base64,QUJD")

        assertEquals("Error: Failed to encode image to base64", part["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun `video and audio that cannot be encoded are sent as placeholder text`() {
        val parts = invokeBuildContents(
            listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(
                        UIMessagePart.Video("content://media/video/1"),
                        UIMessagePart.Audio("content://media/audio/1"),
                    ),
                )
            )
        )[0].jsonObject["parts"]!!.jsonArray

        assertEquals("Error: Failed to encode video to base64", parts[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("Error: Failed to encode audio to base64", parts[1].jsonObject["text"]!!.jsonPrimitive.content)
    }

    private fun functionResponse(output: List<UIMessagePart>) = invokeBuildContents(
        listOf(
            UIMessage.user("run the tool"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call_1",
                        toolName = "screenshot",
                        input = "{}",
                        output = output,
                    )
                ),
            ),
        )
    ).flatMap { it.jsonObject["parts"]!!.jsonArray }
        .single { it.jsonObject.containsKey("functionResponse") }
        .jsonObject["functionResponse"]!!.jsonObject

    @Test
    fun `tool result image that cannot be encoded reaches the model as placeholder text`() {
        val onlyImage = functionResponse(listOf(UIMessagePart.Image("data:text/plain;base64,QUJD")))
        assertEquals(
            "Error: Failed to encode image to base64",
            onlyImage["response"]!!.jsonObject["result"]!!.jsonPrimitive.content,
        )
        assertFalse(onlyImage.containsKey("parts"))

        val withText = functionResponse(
            listOf(UIMessagePart.Text("saved"), UIMessagePart.Image("data:text/plain;base64,QUJD"))
        )
        assertEquals(
            "saved\nError: Failed to encode image to base64",
            withText["response"]!!.jsonObject["result"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `tool result images keep inline data and remote file data as referenced parts`() {
        val response = functionResponse(
            listOf(
                UIMessagePart.Image("data:image/png;base64,QUJD"),
                UIMessagePart.Image("https://example.com/pic.jpg"),
            )
        )

        val parts = response["parts"]!!.jsonArray
        assertEquals(
            "media_ref_0",
            parts[0].jsonObject["inlineData"]!!.jsonObject["displayName"]!!.jsonPrimitive.content
        )
        val fileData = parts[1].jsonObject["fileData"]!!.jsonObject
        assertEquals("https://example.com/pic.jpg", fileData["fileUri"]!!.jsonPrimitive.content)
        assertEquals("media_ref_1", fileData["displayName"]!!.jsonPrimitive.content)
        assertTrue(response["response"]!!.jsonObject.containsKey("media_ref_1"))
    }
}
