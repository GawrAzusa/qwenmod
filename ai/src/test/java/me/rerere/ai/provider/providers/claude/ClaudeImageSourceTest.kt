package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class ClaudeImageSourceTest {
    private lateinit var provider: ClaudeProvider

    @Before
    fun setUp() {
        provider = ClaudeProvider(OkHttpClient())
    }

    private fun invokeBuildMessages(messages: List<UIMessage>): JsonArray {
        val method = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessages",
            List::class.java,
            Boolean::class.javaPrimitiveType,
            ClaudePromptCacheTtl::class.java,
            Boolean::class.javaPrimitiveType
        )
        method.isAccessible = true
        return method.invoke(provider, messages, false, ClaudePromptCacheTtl.FIVE_MINUTES, true) as JsonArray
    }

    private fun firstUserBlock(url: String) = invokeBuildMessages(
        listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Image(url)),
            )
        )
    )[0].jsonObject["content"]!!.jsonArray[0].jsonObject

    @Test
    fun `data url image sends raw base64 and real media type`() {
        val block = firstUserBlock("data:image/jpeg;base64,QUJD")

        assertEquals("image", block["type"]!!.jsonPrimitive.content)
        val source = block["source"]!!.jsonObject
        assertEquals("base64", source["type"]!!.jsonPrimitive.content)
        assertEquals("image/jpeg", source["media_type"]!!.jsonPrimitive.content)
        assertEquals("QUJD", source["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun `remote image url uses url source instead of base64`() {
        val block = firstUserBlock("https://example.com/pic.jpg")

        assertEquals("image", block["type"]!!.jsonPrimitive.content)
        val source = block["source"]!!.jsonObject
        assertEquals("url", source["type"]!!.jsonPrimitive.content)
        assertEquals("https://example.com/pic.jpg", source["url"]!!.jsonPrimitive.content)
    }

    @Test
    fun `image that cannot be encoded becomes a non-empty placeholder text block`() {
        val block = firstUserBlock("data:text/plain;base64,QUJD")

        assertEquals("text", block["type"]!!.jsonPrimitive.content)
        assertEquals("Error: Failed to encode image to base64", block["text"]!!.jsonPrimitive.content)
    }
}
