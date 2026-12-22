package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ClaudeThinkingConfigTest {
    private val provider = ClaudeProvider(OkHttpClient())

    private fun request(
        modelId: String,
        level: ReasoningLevel,
        maxTokens: Int = 64_000,
        reasoningAbility: Boolean = true,
    ): JsonObject {
        val method = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessageRequest",
            ProviderSetting.Claude::class.java,
            List::class.java,
            TextGenerationParams::class.java,
            Boolean::class.javaPrimitiveType,
        )
        method.isAccessible = true
        val abilities = if (reasoningAbility) listOf(ModelAbility.REASONING) else emptyList()
        val params = TextGenerationParams(
            model = Model(modelId = modelId, abilities = abilities),
            maxTokens = maxTokens,
            reasoningLevel = level,
        )
        return method.invoke(
            provider,
            ProviderSetting.Claude(promptCaching = false),
            listOf(UIMessage.user("hi")),
            params,
            false,
        ) as JsonObject
    }

    private fun thinking(modelId: String, level: ReasoningLevel, maxTokens: Int = 64_000) =
        request(modelId, level, maxTokens)["thinking"]?.jsonObject

    private fun effort(modelId: String, level: ReasoningLevel): String? =
        request(modelId, level)["output_config"]?.jsonObject?.get("effort")?.jsonPrimitive?.content

    @Test
    fun `claude 4_5 and earlier use enabled with budget tokens`() {
        val opus45 = "claude-opus-4-5-20251101"
        val auto = thinking(opus45, ReasoningLevel.AUTO)!!
        assertEquals("enabled", auto["type"]?.jsonPrimitive?.content)
        assertEquals(8_000, auto["budget_tokens"]?.jsonPrimitive?.content?.toInt())
        assertNull(request(opus45, ReasoningLevel.AUTO)["output_config"])

        val low = thinking(opus45, ReasoningLevel.LOW)!!
        assertEquals("enabled", low["type"]?.jsonPrimitive?.content)
        // API 要求 budget_tokens >= 1024
        assertEquals(1_024, low["budget_tokens"]?.jsonPrimitive?.content?.toInt())

        val sonnet45 = thinking("claude-sonnet-4-5-20250929", ReasoningLevel.HIGH)!!
        assertEquals("enabled", sonnet45["type"]?.jsonPrimitive?.content)
        assertEquals(8_000, sonnet45["budget_tokens"]?.jsonPrimitive?.content?.toInt())

        val haiku45 = thinking("claude-haiku-4-5", ReasoningLevel.HIGH)!!
        assertEquals("enabled", haiku45["type"]?.jsonPrimitive?.content)
        assertEquals("disabled", thinking("claude-haiku-4-5", ReasoningLevel.OFF)?.get("type")?.jsonPrimitive?.content)
    }

    @Test
    fun `manual extended budget stays below max tokens and falls back to disabled when impossible`() {
        val modelId = "claude-opus-4-5"
        val clamped = thinking(modelId, ReasoningLevel.MAX, maxTokens = 2_000)!!
        assertEquals("enabled", clamped["type"]?.jsonPrimitive?.content)
        assertEquals(1_999, clamped["budget_tokens"]?.jsonPrimitive?.content?.toInt())

        val impossible = thinking(modelId, ReasoningLevel.HIGH, maxTokens = 1_024)!!
        assertEquals("disabled", impossible["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun `claude 4_6 uses adaptive and downgrades xhigh to high`() {
        val modelId = "claude-sonnet-4-6"
        assertEquals("adaptive", thinking(modelId, ReasoningLevel.AUTO)?.get("type")?.jsonPrimitive?.content)
        assertNull(effort(modelId, ReasoningLevel.AUTO))
        assertEquals("high", effort(modelId, ReasoningLevel.HIGH))
        // Claude 4.6 不支持 xhigh
        assertEquals("high", effort(modelId, ReasoningLevel.XHIGH))
        assertEquals("max", effort(modelId, ReasoningLevel.MAX))
        val off = thinking(modelId, ReasoningLevel.OFF)!!
        assertEquals("disabled", off["type"]?.jsonPrimitive?.content)
        assertFalse(off.containsKey("display"))
    }

    @Test
    fun `claude 4_7 and 4_8 support xhigh and disabled`() {
        for (modelId in listOf("claude-opus-4-7", "claude-opus-4-8")) {
            assertEquals("xhigh", effort(modelId, ReasoningLevel.XHIGH))
            assertEquals("max", effort(modelId, ReasoningLevel.MAX))
            assertEquals("disabled", thinking(modelId, ReasoningLevel.OFF)?.get("type")?.jsonPrimitive?.content)
        }
    }

    @Test
    fun `claude opus 5 and sonnet 5 support disabled and xhigh`() {
        for (modelId in listOf("claude-opus-5", "claude-sonnet-5")) {
            assertEquals("disabled", thinking(modelId, ReasoningLevel.OFF)?.get("type")?.jsonPrimitive?.content)
            assertEquals("xhigh", effort(modelId, ReasoningLevel.XHIGH))
        }
    }

    @Test
    fun `claude haiku 5_5 supports disabled at default effort and xhigh`() {
        val modelId = "claude-haiku-5-5"
        assertEquals("disabled", thinking(modelId, ReasoningLevel.OFF)?.get("type")?.jsonPrimitive?.content)
        assertEquals("xhigh", effort(modelId, ReasoningLevel.XHIGH))
    }

    @Test
    fun `claude models that cannot disable thinking fall back to adaptive low`() {
        val alwaysOnModels = listOf(
            "claude-opus-5-5",
            "claude-sonnet-5-5",
            "claude-opus-5-6",
            "claude-sonnet-5-6",
            "claude-fable-5-2",
            "claude-mythos-5-1",
        )
        for (modelId in alwaysOnModels) {
            val off = thinking(modelId, ReasoningLevel.OFF)!!
            assertEquals("adaptive", off["type"]?.jsonPrimitive?.content)
            assertEquals("summarized", off["display"]?.jsonPrimitive?.content)
            assertEquals("low", effort(modelId, ReasoningLevel.OFF))
        }
    }

    @Test
    fun `model id variants are classified by family and version`() {
        val manualIds = listOf(
            "anthropic/claude-opus-4.5",
            "us.anthropic.claude-sonnet-4-5-20250929-v1:0",
            "claude-3-7-sonnet-20250219",
            "claude-sonnet-4-20250514",
        )
        for (modelId in manualIds) {
            val body = thinking(modelId, ReasoningLevel.MEDIUM)!!
            assertEquals(modelId, "enabled", body["type"]?.jsonPrimitive?.content)
            assertEquals(modelId, 2_000, body["budget_tokens"]?.jsonPrimitive?.content?.toInt())
        }

        assertEquals(
            "disabled",
            thinking("claude-3-7-sonnet-20250219", ReasoningLevel.OFF)?.get("type")?.jsonPrimitive?.content,
        )
        assertEquals(
            "adaptive",
            thinking("claude-opus-5.5", ReasoningLevel.OFF)?.get("type")?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `model without reasoning ability sends no thinking or output config`() {
        val body = request("claude-opus-4-5", ReasoningLevel.HIGH, reasoningAbility = false)
        assertFalse(body.containsKey("thinking"))
        assertFalse(body.containsKey("output_config"))
    }
}