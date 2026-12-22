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
}