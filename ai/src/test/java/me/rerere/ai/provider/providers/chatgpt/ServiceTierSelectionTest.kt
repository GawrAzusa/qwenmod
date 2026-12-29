package me.rerere.ai.provider.providers.chatgpt

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ServiceTierPreference
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.grok.GROK_CAPABILITIES
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.provider.providers.openai.ResponseProviderCapabilities
import me.rerere.ai.provider.providers.openai.resolveResponseProviderCapabilities
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ServiceTierSelectionTest {
    private val api = ResponseAPI(OkHttpClient())
    private val catalog = """
        {"models":[
          {"slug":"gpt-6-luna","service_tiers":[{"id":"priority","name":"Fast"}],"additional_speed_tiers":["fast"]},
          {"slug":"gpt-6.2-sol","additional_speed_tiers":["fast","ultrafast"]},
          {"slug":"gpt-6.3-astra","service_tiers":[{"id":"priority"},{"id":"other"}]}
        ]}
    """.trimIndent()
    private val models = parseCodexModels(catalog)

    private fun body(
        model: Model,
        custom: List<CustomBody> = emptyList(),
        capabilities: ResponseProviderCapabilities = CODEX_CAPABILITIES,
        stream: Boolean = true,
    ) = api.buildRequestBody(
        capabilities, listOf(UIMessage.user("Hello")), TextGenerationParams(model, customBody = custom), stream,
    )

    @Test
    fun `catalog normalizes and deduplicates wire IDs without opting in`() {
        assertEquals(listOf("priority"), models[0].supportedServiceTiers)
        assertEquals(listOf("priority", "ultrafast"), models[1].supportedServiceTiers)
        assertEquals(listOf("priority"), models[2].supportedServiceTiers)
        val legacy = json.decodeFromString<Model>("""{"modelId":"legacy"}""")
        for (model in models + legacy) {
            assertEquals(ServiceTierPreference.DEFAULT, model.serviceTier)
            assertFalse(body(model).containsKey("service_tier"))
        }
    }

    @Test
    fun `fast uses priority and ultrafast falls back according to the catalog`() {
        val fast = models[1].copy(serviceTier = ServiceTierPreference.PRIORITY)
        assertEquals(JsonPrimitive("priority"), body(fast)["service_tier"])
        val sol = models[1].copy(serviceTier = ServiceTierPreference.ULTRAFAST)
        val luna = models[0].copy(serviceTier = ServiceTierPreference.ULTRAFAST)
        assertEquals(JsonPrimitive("ultrafast"), body(sol)["service_tier"])
        assertEquals(JsonPrimitive("priority"), body(luna)["service_tier"])
        assertFalse(body(fast.copy(supportedServiceTiers = listOf("ultrafast"))).containsKey("service_tier"))
        assertFalse(body(sol.copy(supportedServiceTiers = listOf("other"))).containsKey("service_tier"))
    }

    @Test
    fun `unrefreshed Codex models infer only known ultrafast families`() {
        for (id in listOf("GPT-6-Luna", "gpt-6-luna-preview", "gpt-6.3-astra", "unknown")) {
            val legacy = json.decodeFromString<Model>("""{"modelId":"$id"}""")
            assertFalse(body(legacy).containsKey("service_tier"))
            val ultra = legacy.copy(serviceTier = ServiceTierPreference.ULTRAFAST)
            assertEquals(JsonPrimitive("priority"), body(ultra)["service_tier"])
            assertEquals(JsonPrimitive("ultrafast"), body(ultra.copy(supportedServiceTiers = listOf("ultrafast")))["service_tier"])
        }
        for (id in listOf("gpt-6.2-sol", "GPT-6.2-ASTRA-preview")) {
            val ultra = Model(modelId = id, serviceTier = ServiceTierPreference.ULTRAFAST)
            assertEquals(JsonPrimitive("ultrafast"), body(ultra)["service_tier"])
            assertEquals(JsonPrimitive("priority"), body(ultra.copy(supportedServiceTiers = listOf("priority")))["service_tier"])
        }
    }

    @Test
    fun `openai responses supports an unknown catalog but grok does not opt in`() {
        val openai = resolveResponseProviderCapabilities("api.openai.com")
        val model = Model(modelId = "openai", serviceTier = ServiceTierPreference.ULTRAFAST)
        assertEquals(JsonPrimitive("ultrafast"), body(model, capabilities = openai, stream = false)["service_tier"])
        val fast = model.copy(serviceTier = ServiceTierPreference.PRIORITY)
        assertEquals(JsonPrimitive("priority"), body(fast, capabilities = openai)["service_tier"])
        assertFalse(body(model, capabilities = GROK_CAPABILITIES).containsKey("service_tier"))
    }

    @Test
    fun `explicit manual values win over automatic tiers`() {
        val custom = CustomBody("service_tier", JsonPrimitive("flex"))
        val fast = models[0].copy(serviceTier = ServiceTierPreference.PRIORITY)
        assertEquals(custom.value, body(fast, listOf(custom))["service_tier"])
        assertEquals(custom.value, body(fast.copy(customBodies = listOf(custom)))["service_tier"])
        assertEquals(custom.value, body(models[1], listOf(custom))["service_tier"])
    }

    @Test
    fun `refresh updates capabilities without changing user edits`() {
        val local = Model(
            modelId = "gpt-6-luna",
            displayName = "My model",
            serviceTier = ServiceTierPreference.ULTRAFAST,
            supportedServiceTiers = listOf("ultrafast"),
            customHeaders = listOf(CustomHeader("X-Test", "local")),
            customBodies = listOf(CustomBody("flag", JsonPrimitive(true))),
        )
        val refreshed = parseCodexModels(catalog, listOf(local)).first()
        assertEquals(local.copy(supportedServiceTiers = listOf("priority")), refreshed)
        assertEquals(JsonPrimitive("priority"), body(refreshed)["service_tier"])
        assertEquals(refreshed, json.decodeFromString<Model>(json.encodeToString(refreshed)))
    }
}
