package me.rerere.ai.provider.providers.chatgpt

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGPTImageGenerationTest {
    private val model = Model(
        modelId = "gpt-test",
        abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
        tools = setOf(BuiltInTools.Search, BuiltInTools.ImageGeneration),
    )
    private val setting = ProviderSetting.ChatGPT(models = listOf(model))
    private val params = TextGenerationParams(
        model = model,
        sessionId = "session-1",
        tools = listOf(Tool(name = "generate_image", description = "draw") { emptyList() }),
    )
    private val requests = mutableListOf<Request>()
    private val rejection = """{"error":{"message":"Unsupported tool: image_generation"}}"""

    private fun provider(reply: (Int) -> Pair<Int, String>): ChatGPTProvider {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request()
            val (code, body) = reply(requests.size)
            Response.Builder().request(chain.request()).code(code).message("")
                .protocol(Protocol.HTTP_2).body(body.toResponseBody()).build()
        }.build()
        return ChatGPTProvider(client) { _, _ -> OAuthCredential(accessToken = "test", refreshToken = "test") }
    }

    private fun stream(provider: ChatGPTProvider, input: TextGenerationParams = params) = runBlocking {
        withTimeout(10000) { provider.streamText(setting, listOf(UIMessage.user("画")), input).toList() }
    }

    @Test
    fun `model refresh preserves enabled tools only for matching slug`() = runBlocking {
        val models = provider { 200 to """{"models":[{"slug":"gpt-test"},{"slug":"new"}]}""" }.listModels(setting)
        assertEquals(model.tools, models.first().tools)
        assertTrue(models.last().tools.isEmpty())
    }

    @Test
    fun `400 rejection retries once without changing functions headers or reasoning`() {
        val chunks = stream(provider { attempt ->
            if (attempt == 1) 400 to rejection else 200 to (
                "data: " + """{"type":"response.output_item.added","item":{"type":"function_call","id":"f","call_id":"c","name":"generate_image"}}""" + "\n\n" +
                    "data: " + """{"type":"response.completed","response":{"id":"done"}}""" + "\n\n"
                )
        })
        assertEquals(2, requests.size)
        assertEquals(requests.first().headers, requests.last().headers)
        val bodies = requests.map { request ->
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            json.parseToJsonElement(buffer.readUtf8()).jsonObject
        }
        assertEquals(bodies.first() - "tools", bodies.last() - "tools")
        val tools = bodies.map { body -> body.getValue("tools").jsonArray.map { it.jsonObject } }
        assertEquals(listOf("function", "web_search", "image_generation"), tools.first().map { it.getValue("type").jsonPrimitive.content })
        assertEquals(tools.first().dropLast(1), tools.last())
        assertTrue(chunks.first() is StreamChunk.ToolCallStart)
        assertEquals("done", (chunks.last() as StreamChunk.Finish).responseId)
    }

    @Test
    fun `early SSE unsupported tool can fall back before output`() {
        val error = """{"type":"error","message":"The 'image_generation' tool is not supported with this model"}"""
        val chunks = stream(provider { attempt ->
            if (attempt == 1) 200 to "data: $error\n\n" else 200 to "data: [DONE]\n\n"
        })
        assertEquals(2, requests.size)
        assertTrue(chunks.single() is StreamChunk.Finish)
    }

    @Test
    fun `second rejection propagates`() {
        assertThrows(HttpException::class.java) { stream(provider { 400 to rejection }) }
        assertEquals(2, requests.size)
    }

    @Test
    fun `unrelated validation server failure disabled tool and late rejection never retry`() {
        val late = "data: " + """{"type":"response.output_text.delta","item_id":"m","delta":"hello"}""" + "\n\n" +
            "data: " + """{"type":"error","message":"Unsupported tool: image_generation"}""" + "\n\n"
        listOf(
            400 to "invalid prompt",
            400 to "Unsupported tool: other. Supported tools: image_generation",
            400 to "Invalid value for image_generation.quality",
            403 to rejection,
            500 to rejection,
            200 to late,
        ).forEach { reply ->
            requests.clear()
            assertThrows(HttpException::class.java) { stream(provider { reply }) }
            assertEquals(1, requests.size)
        }
        requests.clear()
        assertThrows(HttpException::class.java) {
            stream(provider { 400 to rejection }, params.copy(model = model.copy(tools = emptySet())))
        }
        assertEquals(1, requests.size)
    }
}
