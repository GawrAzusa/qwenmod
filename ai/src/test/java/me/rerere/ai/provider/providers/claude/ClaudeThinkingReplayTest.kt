package me.rerere.ai.provider.providers.claude

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 思考块要原样回传：解析、合并、落盘再构造请求之后，每一块的文本、签名和顺序都不能变。
 */
class ClaudeThinkingReplayTest {
    private val provider = ClaudeProvider(OkHttpClient())
    private val model = Model(modelId = "claude-test")

    private fun blocks(value: String): JsonArray = json.parseToJsonElement(value).jsonArray

    private fun requestMessages(messages: List<UIMessage>, modelId: String = model.modelId): JsonArray {
        val method = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessageRequest",
            ProviderSetting.Claude::class.java,
            List::class.java,
            TextGenerationParams::class.java,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true
        val params = TextGenerationParams(model = Model(modelId = modelId))
        val request = method.invoke(provider, ProviderSetting.Claude(), messages, params, false) as JsonObject
        return request.getValue("messages").jsonArray
    }

    private fun assistantBlocks(messages: List<UIMessage>): List<JsonObject> {
        return requestMessages(messages)
            .filter { it.jsonObject["role"]?.jsonPrimitive?.content == "assistant" }
            .flatMap { it.jsonObject.getValue("content").jsonArray.map { block -> block.jsonObject } }
    }

    private fun stream(vararg events: Pair<String, String>): UIMessage {
        val decoder = ClaudeStreamDecoder()
        val handler = StreamChunkHandler(model)
        var messages = listOf(UIMessage.user("first"))
        events.forEach { (name, data) ->
            decoder.accept(SseEvent(event = name, data = data)).chunks.forEach {
                messages = handler.handle(messages, it)
            }
        }
        // 模拟落盘后再读出来
        return json.decodeFromString<UIMessage>(json.encodeToString(UIMessage.serializer(), messages.last()))
    }

    @Test
    fun `non streaming adjacent thinking blocks should keep their own signatures`() = runTest {
        val content = blocks(
            """[
            {"type":"thinking","thinking":"Thought A","signature":"sig-A"},
            {"type":"thinking","thinking":"Thought B","signature":"sig-B"},
            {"type":"text","text":"answer"}
        ]"""
        )
        val history = listOf(UIMessage.user("first"))

        val result = generateClaudeWithPauseTurn(history, model) {
            TextGenerationResult("resp-1", model.modelId, provider.parseMessage(content), "end_turn")
        }

        assertEquals(content.toList(), assistantBlocks(history + result.message + UIMessage.user("second")))
    }

    @Test
    fun `pause turn continuation should not merge thinking blocks of different responses`() = runTest {
        val first = blocks("""[{"type":"thinking","thinking":"Thought A","signature":"sig-A"}]""")
        val second = blocks(
            """[
            {"type":"thinking","thinking":"Thought B","signature":"sig-B"},
            {"type":"text","text":"answer"}
        ]"""
        )
        val history = listOf(UIMessage.user("first"))
        var calls = 0

        val result = generateClaudeWithPauseTurn(history, model) { messages ->
            if (calls++ == 0) {
                TextGenerationResult("resp-1", model.modelId, provider.parseMessage(first), "pause_turn")
            } else {
                assertEquals(first.toList(), assistantBlocks(messages))
                TextGenerationResult("resp-2", model.modelId, provider.parseMessage(second), "end_turn")
            }
        }

        assertEquals(
            first.toList() + second.toList(),
            assistantBlocks(history + result.message + UIMessage.user("second")),
        )
    }

    @Test
    fun `non streaming redacted thinking should be replayed`() {
        val content = blocks(
            """[
            {"type":"redacted_thinking","data":"opaque-data"},
            {"type":"text","text":"answer"}
        ]"""
        )

        val message = provider.parseMessage(content)

        assertEquals(
            content.toList(),
            assistantBlocks(listOf(UIMessage.user("first"), message, UIMessage.user("second"))),
        )
    }

    @Test
    fun `streamed signature deltas should accumulate within their block`() {
        val message = stream(
            "content_block_start" to """{"index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
            "content_block_delta" to """{"index":0,"delta":{"type":"thinking_delta","thinking":"Thought A"}}""",
            "content_block_delta" to """{"index":0,"delta":{"type":"signature_delta","signature":"sig-"}}""",
            "content_block_delta" to """{"index":0,"delta":{"type":"signature_delta","signature":"A"}}""",
            "content_block_stop" to """{"index":0}""",
            "content_block_start" to """{"index":1,"content_block":{"type":"thinking","thinking":""}}""",
            "content_block_delta" to """{"index":1,"delta":{"type":"thinking_delta","thinking":"Thought B"}}""",
            "content_block_delta" to """{"index":1,"delta":{"type":"signature_delta","signature":"sig-B"}}""",
            "content_block_stop" to """{"index":1}""",
            "content_block_start" to """{"index":2,"content_block":{"type":"text","text":""}}""",
            "content_block_delta" to """{"index":2,"delta":{"type":"text_delta","text":"answer"}}""",
            "content_block_stop" to """{"index":2}""",
            "message_stop" to "{}",
        )

        assertEquals(
            blocks(
                """[
                {"type":"thinking","thinking":"Thought A","signature":"sig-A"},
                {"type":"thinking","thinking":"Thought B","signature":"sig-B"},
                {"type":"text","text":"answer"}
            ]"""
            ).toList(),
            assistantBlocks(listOf(UIMessage.user("first"), message, UIMessage.user("second"))),
        )
    }

    @Test
    fun `streamed redacted thinking should be replayed`() {
        val message = stream(
            "content_block_start" to """{"index":0,"content_block":{"type":"redacted_thinking","data":"opaque-data"}}""",
            "content_block_stop" to """{"index":0}""",
            "content_block_start" to """{"index":1,"content_block":{"type":"text","text":""}}""",
            "content_block_delta" to """{"index":1,"delta":{"type":"text_delta","text":"answer"}}""",
            "content_block_stop" to """{"index":1}""",
            "message_stop" to "{}",
        )

        assertEquals(
            blocks(
                """[
                {"type":"redacted_thinking","data":"opaque-data"},
                {"type":"text","text":"answer"}
            ]"""
            ).toList(),
            assistantBlocks(listOf(UIMessage.user("first"), message, UIMessage.user("second"))),
        )
    }

    private fun signedReasoning(text: String, signature: String) = UIMessagePart.Reasoning(
        reasoning = text,
        metadata = ClaudeReasoningMetadata(signature = signature).toMetadata(),
    )

    private fun executedTool(id: String) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = "search",
        input = """{"q":"x"}""",
        output = listOf(UIMessagePart.Text("result")),
    )

    private fun assistant(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

    @Test
    fun `thinking cut off by stopping the stream should not be replayed`() {
        val message = stream(
            "content_block_start" to """{"index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
            "content_block_delta" to """{"index":0,"delta":{"type":"thinking_delta","thinking":"Half a thought"}}""",
        )

        assertEquals(
            emptyList<JsonObject>(),
            assistantBlocks(listOf(UIMessage.user("first"), message, UIMessage.user("second"))),
        )
    }

    @Test
    fun `persisted thinking with empty signature should be dropped`() {
        val message = assistant(signedReasoning("Half a thought", ""), UIMessagePart.Text("answer"))

        assertEquals(
            blocks("""[{"type":"text","text":"answer"}]""").toList(),
            assistantBlocks(listOf(UIMessage.user("first"), message, UIMessage.user("second"))),
        )
    }

    @Test
    fun `reasoning from other providers should be dropped`() {
        val plain = assistant(UIMessagePart.Reasoning(reasoning = "DeepSeek reasoning"), UIMessagePart.Text("a"))
        val openai = assistant(
            UIMessagePart.Reasoning(
                reasoning = "OpenAI summary",
                metadata = OpenAIReasoningMetadata(reasoningId = "rs_1", encryptedContent = "enc").toMetadata(),
            ),
            UIMessagePart.Text("b"),
        )

        assertEquals(
            blocks("""[{"type":"text","text":"a"},{"type":"text","text":"b"}]""").toList(),
            assistantBlocks(
                listOf(UIMessage.user("1"), plain, UIMessage.user("2"), openai, UIMessage.user("3"))
            ),
        )
    }

    @Test
    fun `signed thinking in another turn should be kept when one turn is dropped`() {
        val foreign = assistant(UIMessagePart.Reasoning(reasoning = "foreign"), UIMessagePart.Text("a"))
        val signed = assistant(signedReasoning("Thought", "sig-A"), UIMessagePart.Text("b"))

        assertEquals(
            blocks(
                """[
                {"type":"text","text":"a"},
                {"type":"thinking","thinking":"Thought","signature":"sig-A"},
                {"type":"text","text":"b"}
            ]"""
            ).toList(),
            assistantBlocks(
                listOf(UIMessage.user("1"), foreign, UIMessage.user("2"), signed, UIMessage.user("3"))
            ),
        )
    }

    @Test
    fun `tool turn with one unsigned thinking block should drop all its thinking but keep tool calls`() {
        val message = assistant(
            signedReasoning("Before the call", "sig-A"),
            executedTool("toolu_1"),
            signedReasoning("Interrupted", ""),
        )

        val request = requestMessages(listOf(UIMessage.user("first"), message, UIMessage.user("second")))

        assertEquals(
            listOf(
                blocks("""[{"type":"text","text":"first"}]"""),
                blocks("""[{"type":"tool_use","id":"toolu_1","name":"search","input":{"q":"x"}}]"""),
                blocks(
                    """[{"type":"tool_result","tool_use_id":"toolu_1","content":[{"type":"text","text":"result"}]}]"""
                ),
                blocks("""[{"type":"text","text":"second"}]"""),
            ),
            request.map { it.jsonObject.getValue("content").jsonArray },
        )
    }

    @Test
    fun `tool turn with only signed thinking should replay every block`() {
        val message = assistant(
            signedReasoning("Before the call", "sig-A"),
            executedTool("toolu_1"),
            signedReasoning("After the result", "sig-B"),
            UIMessagePart.Text("answer"),
        )

        assertEquals(
            blocks(
                """[
                {"type":"thinking","thinking":"Before the call","signature":"sig-A"},
                {"type":"tool_use","id":"toolu_1","name":"search","input":{"q":"x"}},
                {"type":"thinking","thinking":"After the result","signature":"sig-B"},
                {"type":"text","text":"answer"}
            ]"""
            ).toList(),
            assistantBlocks(listOf(UIMessage.user("first"), message, UIMessage.user("second"))),
        )
    }

    @Test
    fun `non claude models should get their reasoning back unchanged in tool turns`() {
        val message = assistant(
            UIMessagePart.Reasoning(reasoning = "Need to search"),
            executedTool("call_1"),
            UIMessagePart.Reasoning(reasoning = "Got it"),
            UIMessagePart.Text("answer"),
        )

        val request = requestMessages(
            listOf(UIMessage.user("first"), message, UIMessage.user("second")),
            modelId = "deepseek-chat",
        )

        assertEquals(
            listOf(
                blocks("""[{"type":"text","text":"first"}]"""),
                blocks(
                    """[
                    {"type":"thinking","thinking":"Need to search"},
                    {"type":"tool_use","id":"call_1","name":"search","input":{"q":"x"}}
                ]"""
                ),
                blocks(
                    """[{"type":"tool_result","tool_use_id":"call_1","content":[{"type":"text","text":"result"}]}]"""
                ),
                blocks(
                    """[
                    {"type":"thinking","thinking":"Got it"},
                    {"type":"text","text":"answer"}
                ]"""
                ),
                blocks("""[{"type":"text","text":"second"}]"""),
            ),
            request.map { it.jsonObject.getValue("content").jsonArray },
        )
    }

    @Test
    fun `non claude models should get streamed thinking back with the signature they sent`() {
        val message = stream(
            "content_block_start" to """{"index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
            "content_block_delta" to """{"index":0,"delta":{"type":"thinking_delta","thinking":"Thought"}}""",
            "content_block_stop" to """{"index":0}""",
            "content_block_start" to """{"index":1,"content_block":{"type":"text","text":""}}""",
            "content_block_delta" to """{"index":1,"delta":{"type":"text_delta","text":"answer"}}""",
            "content_block_stop" to """{"index":1}""",
            "message_stop" to "{}",
        )

        val request = requestMessages(
            listOf(UIMessage.user("first"), message, UIMessage.user("second")),
            modelId = "deepseek-chat",
        )

        assertEquals(
            blocks(
                """[
                {"type":"thinking","thinking":"Thought","signature":""},
                {"type":"text","text":"answer"}
            ]"""
            ),
            request[1].jsonObject.getValue("content").jsonArray,
        )
    }
}
