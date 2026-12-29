package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.ServiceTierPreference
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantServiceTier
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.bindConfig
import me.rerere.rikkahub.data.model.fillModelSnapshots
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.FakeConversationStore
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.service.isVoiceTurnInput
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
    fun queuedVoiceTurnsUseOneProviderAndModelForToolsReasoningAndSnapshots() = runTest {
        val configured = assistant.copy(chatModelId = primary.id, shortVoiceLowReasoning = true)
        val user = UIMessage.user("读一下").copy(parts = listOf(UIMessagePart.Text("读一下"), UIMessagePart.Image("file:///page.jpg")))
        val queued = QueuedMessage(id = user.id, parts = user.parts)
        for (crossProvider in listOf(false, true)) {
            val first = ProviderSetting.OpenAI(models = if (crossProvider) listOf(primary) else listOf(primary, secondary))
            val second = ProviderSetting.Google(models = listOf(secondary))
            val settings = Settings(
                providers = if (crossProvider) listOf(first, second) else listOf(first),
                assistantId = configured.id, assistants = listOf(configured),
            )
            val chat = Conversation(assistantId = configured.id, messageNodes = listOf(user.toMessageNode())).bindConfig(settings)
            val session = ConversationSession(chat.id, chat, backgroundScope, FakeConversationStore(), {})
            session.initialize(load = { chat })
            for (input in listOf(
                queued.copy(assistantOwned = true, reply = CompletableDeferred()),
                queued.copy(reply = CompletableDeferred()),
                queued.copy(handedOffFromVoice = true),
                queued,
            )) {
                val voice = input !== queued
                val job = Job()
                session.setJob(job, message = input)
                val route = ChatRequestFactory.TurnRoute(settings, chat, isVoiceTurn = input.isVoiceTurnInput)
                assertEquals(voice, route.isVoiceTurn)
                assertEquals(voice, session.continuesVoiceTurn())
                assertEquals(if (voice) secondary.id else primary.id, route.model.id)
                assertSame(if (voice && crossProvider) second else first, route.provider)
                assertEquals(
                    if (voice) ReasoningLevel.LOW else ReasoningLevel.AUTO,
                    route.assistant.resolveReasoningLevel(route.isVoiceTurn, checkNotNull(route.snapshot).userText),
                )
                val reply = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = route.model.id)
                val stored = chat.copy(messageNodes = chat.messageNodes + reply.toMessageNode()).fillModelSnapshots(settings)
                assertEquals(route.model.modelId, stored.currentMessages.last().modelSnapshot?.modelId)
                assertEquals(primary.id, stored.config?.chatModelId)
                job.complete()
            }
        }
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
