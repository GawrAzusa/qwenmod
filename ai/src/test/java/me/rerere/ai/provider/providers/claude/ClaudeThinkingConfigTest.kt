package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * thinking 字段要按模型能发的类型来：4.5 及更早不能 adaptive，5.5 起的 Opus/Sonnet 与 Fable/Mythos 不能 disabled
 */
class ClaudeThinkingConfigTest {
    private val provider = ClaudeProvider(OkHttpClient())

    private fun request(
        modelId: String,
        level: ReasoningLevel,
        maxTokens: Int? = null,
        topP: Float? = null,
    ): JsonObject {
        val method = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessageRequest",
            ProviderSetting.Claude::class.java,
            List::class.java,
            TextGenerationParams::class.java,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true
        val params = TextGenerationParams(
            model = Model(modelId = modelId, abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING)),
            reasoningLevel = level,
            maxTokens = maxTokens,
            topP = topP,
        )
        return method.invoke(provider, ProviderSetting.Claude(), listOf(UIMessage.user("hi")), params, false)
            as JsonObject
    }

    private fun obj(value: String) = json.parseToJsonElement(value)

    private val adaptive = obj("""{"type":"adaptive","display":"summarized"}""")
    private val disabled = obj("""{"type":"disabled"}""")

    @Test
    fun `budget only models should not get adaptive thinking`() {
        listOf(
            "claude-opus-4-5-20251101",
            "claude-haiku-4-5-20251001",
            "anthropic/claude-haiku-4.5",
            "us.anthropic.claude-opus-4-5-20251101-v1:0",
            "claude-sonnet-4-20250514",
            "claude-3-7-sonnet-20250219",
        ).forEach { id ->
            val auto = request(id, ReasoningLevel.AUTO)
            assertEquals(id, obj("""{"type":"enabled","budget_tokens":1024}"""), auto["thinking"])
            assertNull(id, auto["output_config"])

            assertEquals(id, disabled, request(id, ReasoningLevel.OFF)["thinking"])

            val high = request(id, ReasoningLevel.HIGH)
            assertEquals(id, obj("""{"type":"enabled","budget_tokens":8000}"""), high["thinking"])
            assertNull(id, high["output_config"])

            assertEquals(
                id,
                obj("""{"type":"enabled","budget_tokens":1024}"""),
                request(id, ReasoningLevel.LOW)["thinking"],
            )
        }
    }

    @Test
    fun `models that accept disabled should keep adaptive and disabled`() {
        listOf(
            "claude-opus-4-6",
            "claude-sonnet-4-6",
            "claude-opus-4-8",
            "claude-opus-5",
            "claude-sonnet-5",
            "claude-haiku-5-5",
        ).forEach { id ->
            assertEquals(id, adaptive, request(id, ReasoningLevel.AUTO)["thinking"])

            val off = request(id, ReasoningLevel.OFF)
            assertEquals(id, disabled, off["thinking"])
            assertNull(id, off["output_config"])

            val high = request(id, ReasoningLevel.HIGH)
            assertEquals(id, adaptive, high["thinking"])
            assertEquals(id, obj("""{"effort":"high"}"""), high["output_config"])
        }
    }

    @Test
    fun `always thinking models should turn off with lowest effort instead of disabled`() {
        listOf(
            "claude-opus-5-5",
            "claude-sonnet-5-5",
            "claude-opus-5-6",
            "claude-sonnet-5-6",
            "claude-fable-5-2",
            "claude-mythos-5",
            "claude-mythos-preview",
        ).forEach { id ->
            val off = request(id, ReasoningLevel.OFF)
            assertNull(id, off["thinking"])
            assertEquals(id, obj("""{"effort":"low"}"""), off["output_config"])

            assertEquals(id, adaptive, request(id, ReasoningLevel.AUTO)["thinking"])
            assertEquals(id, obj("""{"effort":"max"}"""), request(id, ReasoningLevel.MAX)["output_config"])
        }
    }

    @Test
    fun `claude ids without a recognizable family or version should never send disabled`() {
        listOf("claude-latest", "claude-opus-preview").forEach { id ->
            val off = request(id, ReasoningLevel.OFF)
            assertNull(id, off["thinking"])
            assertEquals(id, obj("""{"effort":"low"}"""), off["output_config"])
            assertEquals(id, adaptive, request(id, ReasoningLevel.AUTO)["thinking"])
        }
    }

    @Test
    fun `non claude models behind anthropic compatible endpoints should still be turned off with disabled`() {
        listOf("deepseek-chat", "glm-4.6", "kimi-k2", "MiniMax-M2").forEach { id ->
            val off = request(id, ReasoningLevel.OFF)
            assertEquals(id, disabled, off["thinking"])
            assertNull(id, off["output_config"])

            assertEquals(id, adaptive, request(id, ReasoningLevel.AUTO)["thinking"])

            val high = request(id, ReasoningLevel.HIGH)
            assertEquals(id, adaptive, high["thinking"])
            assertEquals(id, obj("""{"effort":"high"}"""), high["output_config"])
        }
    }

    @Test
    fun `xhigh effort should fall back to high on models without xhigh`() {
        listOf("claude-opus-4-6", "claude-sonnet-4-6", "claude-mythos-preview", "claude-latest").forEach { id ->
            val xhigh = request(id, ReasoningLevel.XHIGH)
            assertEquals(id, adaptive, xhigh["thinking"])
            assertEquals(id, obj("""{"effort":"high"}"""), xhigh["output_config"])
            assertEquals(id, obj("""{"effort":"max"}"""), request(id, ReasoningLevel.MAX)["output_config"])
        }
    }

    @Test
    fun `xhigh effort should be sent as is on models that support it`() {
        listOf(
            "claude-opus-4-7",
            "claude-opus-4-8",
            "claude-sonnet-5",
            "claude-haiku-5-5",
            "claude-opus-5-5",
            "claude-sonnet-5-6",
            "claude-fable-5-2",
            "claude-mythos-5-1",
            "deepseek-chat",
        ).forEach { id ->
            assertEquals(id, obj("""{"effort":"xhigh"}"""), request(id, ReasoningLevel.XHIGH)["output_config"])
        }
    }

    @Test
    fun `thinking budget should stay below max tokens`() {
        val id = "claude-opus-4-5-20251101"
        assertEquals(
            obj("""{"type":"enabled","budget_tokens":4095}"""),
            request(id, ReasoningLevel.HIGH, maxTokens = 4096)["thinking"],
        )
        assertEquals(
            obj("""{"type":"enabled","budget_tokens":32000}"""),
            request(id, ReasoningLevel.MAX)["thinking"],
        )
    }

    @Test
    fun `thinking should be left out when max tokens leaves no room for the minimum budget`() {
        val request = request("claude-haiku-4-5-20251001", ReasoningLevel.MEDIUM, maxTokens = 1024)
        assertEquals(json.parseToJsonElement("1024"), request["max_tokens"])
        assertNull(request["thinking"])
    }

    @Test
    fun `auto thinking uses the minimum budget and needs room below max tokens`() {
        val id = "claude-opus-4-5-20251101"
        assertEquals(
            obj("""{"type":"enabled","budget_tokens":1024}"""),
            request(id, ReasoningLevel.AUTO, maxTokens = 4096)["thinking"],
        )
        assertNull(request(id, ReasoningLevel.AUTO, maxTokens = 1024)["thinking"])
    }

    @Test
    fun `top p should be clamped into the range allowed with thinking`() {
        listOf(
            Triple("claude-opus-4-5-20251101", ReasoningLevel.AUTO, "0.95"),
            Triple("claude-haiku-4-5-20251001", ReasoningLevel.HIGH, "0.95"),
            Triple("claude-opus-4-6", ReasoningLevel.AUTO, "0.95"),
            Triple("claude-opus-4-7", ReasoningLevel.AUTO, "0.99"),
            Triple("claude-opus-5-5", ReasoningLevel.MEDIUM, "0.99"),
            Triple("claude-latest", ReasoningLevel.AUTO, "0.99"),
        ).forEach { (id, level, expected) ->
            assertEquals(id, obj(expected), request(id, level, topP = 0.5f)["top_p"])
        }
        assertEquals(obj("0.97"), request("claude-opus-4-5-20251101", ReasoningLevel.HIGH, topP = 0.97f)["top_p"])
        // 4.7 及之后只接受 0.99，界面默认的 1.0 也要压下来
        assertEquals(obj("0.99"), request("claude-opus-4-7", ReasoningLevel.AUTO, topP = 1.0f)["top_p"])
        assertEquals(obj("1.0"), request("claude-opus-4-6", ReasoningLevel.AUTO, topP = 1.0f)["top_p"])
    }

    @Test
    fun `top p should be sent as is without thinking or for non claude models`() {
        assertEquals(obj("0.5"), request("claude-opus-4-5-20251101", ReasoningLevel.OFF, topP = 0.5f)["top_p"])
        assertEquals(
            obj("0.5"),
            request("claude-opus-4-5-20251101", ReasoningLevel.AUTO, maxTokens = 1024, topP = 0.5f)["top_p"],
        )
        assertEquals(obj("0.5"), request("deepseek-chat", ReasoningLevel.AUTO, topP = 0.5f)["top_p"])
    }
}
