package me.rerere.rikkahub.data.ai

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
import me.rerere.rikkahub.service.replyTargetOf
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
    fun `only short plain speech can use an available secondary chat model`() {
        val long = "x".repeat(81)
        assertSame(primary, resolveEffectiveChatModel(assistant, primary, true, false, long) { secondary })
        assertSame(primary, resolveEffectiveChatModel(assistant, primary, true, false, "short") { null })
        val invalid = secondary.copy(type = ModelType.EMBEDDING)
        assertSame(primary, resolveEffectiveChatModel(assistant, primary, null, false, "short") { invalid })
        val same = assistant.copy(voiceFastModelId = primary.id)
        assertSame(primary, resolveEffectiveChatModel(same, primary, true, false, "short") { error("keep snapshot") })
    }

    private val configured = assistant.copy(chatModelId = primary.id, shortVoiceLowReasoning = true)
    private val first = ProviderSetting.OpenAI(models = listOf(primary))
    private val second = ProviderSetting.Google(models = listOf(secondary))
    private val settings = Settings(
        providers = listOf(first, second), assistantId = configured.id, assistants = listOf(configured),
    )

    private fun chatOf(vararg messages: UIMessage) = Conversation(
        assistantId = configured.id, messageNodes = messages.map { it.toMessageNode() },
    ).bindConfig(settings)

    @Test
    fun regeneratingEarlierImageUsesItsOwnHistoryAndProvider() {
        val image = UIMessage.user("A").copy(parts = listOf(UIMessagePart.Image("file:///a.jpg"), UIMessagePart.Text("A")))
        val latest = UIMessage.user("B")
        val chat = chatOf(image, UIMessage.assistant("answer"), latest)
        val target = replyTargetOf(chat, chat.messageNodes[1].id)
        val route = ChatRequestFactory.TurnRoute(settings, chat, false, history = target.history)
        assertEquals(image.id.toString(), route.snapshot?.userMessageId)
        assertEquals(primary.id, route.model.id)
        assertSame(first, route.provider)
        assertEquals(latest, chat.currentMessages.last())
        assertEquals(secondary.id, ChatRequestFactory.TurnRoute(settings, chat, false).model.id)
        assertEquals(primary.id, chat.config?.chatModelId)
    }

    @Test
    fun regeneratingEarlierVideoWithShortTextKeepsPrimaryModel() {
        val video = UIMessage.user("看看").copy(
            parts = listOf(UIMessagePart.Video("file:///clip.mp4"), UIMessagePart.Text("看看")),
        )
        val chat = chatOf(video, UIMessage.assistant("answer"), UIMessage.user("你好"))
        val target = replyTargetOf(chat, chat.messageNodes[1].id)
        val route = ChatRequestFactory.TurnRoute(settings, chat, isVoiceTurn = false, history = target.history)
        assertEquals(video.id.toString(), route.snapshot?.userMessageId)
        assertEquals(primary.id, route.model.id)
        assertSame(first, route.provider)
        assertEquals(secondary.id, ChatRequestFactory.TurnRoute(settings, chat, isVoiceTurn = false).model.id)
    }

    @Test
    fun shortVoiceCanUseSecondaryOnTheSameProvider() {
        val provider = first.copy(models = listOf(primary, secondary))
        val route = ChatRequestFactory.TurnRoute(
            settings.copy(providers = listOf(provider)), chatOf(UIMessage.user("你好")),
            isVoiceTurn = true, allowShortText = false,
        )
        assertEquals(secondary.id, route.model.id)
        assertSame(provider, route.provider)
    }

    @Test
    fun typedOverlayAndPageSummaryDoNotUseShortTextRouting() {
        for (text in listOf("你好", "总结当前页面")) {
            val chat = chatOf(UIMessage.user(text))
            val route = ChatRequestFactory.TurnRoute(settings, chat, isVoiceTurn = false, allowShortText = false)
            assertEquals(primary.id, route.model.id)
            assertSame(first, route.provider)
            assertEquals(ReasoningLevel.AUTO, route.assistant.resolveReasoningLevel(route.isVoiceTurn, text))
        }
    }

    @Test
    fun screenshotsAndHtmlNeverUseVoiceShortcuts() {
        for (part in listOf(
            UIMessagePart.Image("file:///page.jpg"),
            UIMessagePart.Image("file:///long.jpg"),
            UIMessagePart.Document("file:///page.html", "page.html", "text/html"),
        )) {
            val user = UIMessage.user("读一下").copy(parts = listOf(part, UIMessagePart.Text("读一下")))
            for (spoken in listOf(true, false)) {
                val route = ChatRequestFactory.TurnRoute(settings, chatOf(user), isVoiceTurn = spoken)
                val snapshot = checkNotNull(route.snapshot)
                assertEquals(primary.id, route.model.id)
                assertSame(first, route.provider)
                assertEquals(ReasoningLevel.AUTO, route.assistant.resolveReasoningLevel(
                    spoken, snapshot.userText, snapshot.attachments.isNotEmpty(),
                ))
            }
        }
    }

    @Test
    fun queuedTurnsKeepInputSourceAcrossHandoffAndApproval() = runTest {
        for (spoken in listOf(false, true)) {
            val chat = chatOf()
            val session = ConversationSession(chat.id, chat, backgroundScope, FakeConversationStore(), {})
            session.initialize(load = { chat })
            val parts = listOf(UIMessagePart.Text("你好"))
            session.enqueueVoiceTurn(parts, spokenVoice = spoken)
            session.releaseAssistantOwnership()
            val input = session.inbox.state.value.messages.single()
            assertFalse(input.assistantOwned)
            assertEquals(true, input.handedOffFromVoice)
            val user = UIMessage(role = MessageRole.USER, id = input.id, parts = parts)
            session.update { it.copy(messageNodes = listOf(user.toMessageNode())) }
            val job = Job()
            session.setJob(job, message = input)
            val source = checkNotNull(session.assistantInputFor(session.state.value.currentMessages))
            assertEquals(spoken, source.spokenVoice)
            val route = ChatRequestFactory.TurnRoute(
                settings, session.state.value, isVoiceTurn = source.spokenVoice, allowShortText = false,
            )
            assertEquals(if (spoken) secondary.id else primary.id, route.model.id)
            assertSame(if (spoken) second else first, route.provider)
            val reply = UIMessage.assistant("answer").copy(modelId = route.model.id)
            val stored = chatOf(user, reply).fillModelSnapshots(settings)
            assertEquals(route.model.modelId, stored.currentMessages.last().modelSnapshot?.modelId)
            assertEquals(primary.id, stored.config?.chatModelId)
            val approval = Job()
            session.setJob(approval, cancelPrevious = false)
            assertEquals(source, session.assistantInputFor(stored.currentMessages))
            assertNull(session.assistantInputFor(listOf(UIMessage.user("next"))))
            approval.complete()
            job.complete()
        }
    }

    @Test
    fun `low reasoning needs opt in short voice and automatic effort`() {
        val enabled = assistant.copy(shortVoiceLowReasoning = true)
        assertEquals(ReasoningLevel.LOW, enabled.resolveReasoningLevel(true, "字".repeat(80)))
        assertEquals(ReasoningLevel.AUTO, enabled.resolveReasoningLevel(true, "字".repeat(81)))
        assertEquals(ReasoningLevel.AUTO, enabled.resolveReasoningLevel(false, "hello"))
        assertEquals(ReasoningLevel.AUTO, enabled.resolveReasoningLevel(true, ""))
        assertEquals(ReasoningLevel.AUTO, enabled.resolveReasoningLevel(true, "hello", hasMediaAttachments = true))
        for (manual in ReasoningLevel.entries.filterNot { it == ReasoningLevel.AUTO }) {
            assertEquals(manual, enabled.copy(reasoningLevel = manual).resolveReasoningLevel(true, "hello"))
        }
    }
}
