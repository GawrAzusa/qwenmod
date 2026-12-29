package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ServiceTierPreference
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantServiceTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SpeedTierAndDualModelTest {
    private val primary = Model(modelId = "primary", serviceTier = ServiceTierPreference.PRIORITY)
    private val secondary = Model(modelId = "daily")
    private val assistant = Assistant(voiceFastModelId = secondary.id)

    @Test
    fun `legacy settings follow the model and never opt into routing or low reasoning`() {
        val old = Json.decodeFromString<Assistant>("{}")
        assertEquals(AssistantServiceTier.FOLLOW_MODEL, old.serviceTierOverride)
        assertSame(primary, old.applyServiceTier(primary))
        assertNull(old.voiceFastModelId)
        assertFalse(old.shortVoiceLowReasoning)
        assertEquals(ReasoningLevel.AUTO, old.resolveReasoningLevel(true, "hello"))
        assertSame(primary, resolveEffectiveChatModel(old, primary, true, false, "hello") { error("disabled") })
    }

    @Test
    fun `overrides include explicit default and do not change saved model`() {
        val configured = assistant.copy(shortVoiceLowReasoning = true)
        for (override in AssistantServiceTier.entries) {
            val stored = configured.copy(serviceTierOverride = override)
            val decoded = Json.decodeFromString<Assistant>(Json.encodeToString(stored))
            assertEquals(stored, decoded)
            val expected = when (override) {
                AssistantServiceTier.FOLLOW_MODEL, AssistantServiceTier.PRIORITY -> ServiceTierPreference.PRIORITY
                AssistantServiceTier.DEFAULT -> ServiceTierPreference.DEFAULT
                AssistantServiceTier.ULTRAFAST -> ServiceTierPreference.ULTRAFAST
            }
            assertEquals(expected, decoded.applyServiceTier(primary).serviceTier)
            if (override == AssistantServiceTier.PRIORITY) {
                assertEquals(expected, decoded.applyServiceTier(secondary).serviceTier)
            }
        }
        assertEquals(ServiceTierPreference.PRIORITY, primary.serviceTier)
    }

    @Test
    fun `short text without attachments routes through the configured ID`() {
        val result = resolveEffectiveChatModel(assistant, primary, null, false, "字".repeat(80)) { id ->
            assertEquals(secondary.id, id)
            secondary
        }
        assertSame(secondary, result)
        for ((media, text) in listOf(true to "short", false to "x".repeat(81), false to "")) {
            assertSame(primary, resolveEffectiveChatModel(assistant, primary, null, media, text) { error("not light") })
        }
    }

    @Test
    fun `voice routes even for longer speech but unavailable or invalid models keep the primary`() {
        val long = "x".repeat(81)
        assertSame(secondary, resolveEffectiveChatModel(assistant, primary, true, false, long) { secondary })
        assertSame(primary, resolveEffectiveChatModel(assistant, primary, true, false, long) { null })
        val invalid = secondary.copy(type = ModelType.EMBEDDING)
        assertSame(primary, resolveEffectiveChatModel(assistant, primary, null, false, "short") { invalid })
        val same = assistant.copy(voiceFastModelId = primary.id)
        assertSame(primary, resolveEffectiveChatModel(same, primary, true, false, long) { error("keep snapshot") })
    }

    @Test
    fun `low reasoning needs opt in short voice and automatic effort`() {
        val enabled = assistant.copy(shortVoiceLowReasoning = true)
        assertEquals(ReasoningLevel.LOW, enabled.resolveReasoningLevel(true, "字".repeat(80)))
        assertEquals(ReasoningLevel.AUTO, enabled.resolveReasoningLevel(true, "字".repeat(81)))
        assertEquals(ReasoningLevel.AUTO, enabled.resolveReasoningLevel(false, "hello"))
        assertEquals(ReasoningLevel.AUTO, enabled.resolveReasoningLevel(true, ""))
        for (manual in ReasoningLevel.entries.filterNot { it == ReasoningLevel.AUTO }) {
            assertEquals(manual, enabled.copy(reasoningLevel = manual).resolveReasoningLevel(true, "hello"))
        }
    }
}
