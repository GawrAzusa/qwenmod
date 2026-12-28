package me.rerere.rikkahub.data.ai.tools.selector

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.appendChatSystemPrompt
import me.rerere.rikkahub.data.ai.prepareChatMessages
import me.rerere.rikkahub.data.ai.tools.TurnToolSet
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRoutingCacheStabilityTest {
    private fun input(text: String, names: List<String>) = ToolSelectionInput(
        userMessageId = "turn",
        userText = text,
        usedToolNames = emptySet(),
        availableSpecs = names.map { BuiltInToolRouting.specByName.getValue(it) },
    )

    @Test
    fun `enabled clock dependencies survive an exhausted quota but never enable disabled tools`() {
        for (name in listOf("alarm_reminder", "schedule_self_wake", "calendar_create", "calendar_query")) {
            val request = input("你好", listOf(name, "get_time_info")).copy(forcedToolNames = setOf(name))
            val result = ToolSelectionEngine.select(request, k = 0)
            assertTrue(name, result.selectedNames.containsAll(listOf(name, "get_time_info")))
            val disabled = request.copy(availableSpecs = request.availableSpecs.take(1))
            assertFalse("get_time_info" in ToolSelectionEngine.select(disabled).selectedNames)
        }
    }

    @Test
    fun `dependency closure also handles non-core specs from callers`() {
        val names = listOf("calendar_update", "get_time_info")
        val request = input("改时间", names)
        val custom = request.copy(availableSpecs = request.availableSpecs.map { it.copy(core = false) })
        assertEquals(names.toSet(), ToolSelectionEngine.select(custom, k = 1).selectedNames.toSet())
    }

    @Test
    fun `daily clock bundle is independent of wording and registration order`() {
        val names = listOf("alarm_reminder", "schedule_self_wake", "get_time_info", "get_device_info")
        val initial = ToolSelectionEngine.select(input("你好", names)).selectedNames
        assertEquals(names.toSet(), initial.toSet())
        for (text in listOf("定时提醒", "分钟后", "小时后", "秒后", "半小时", "一刻钟", "倒计时", "计时器", "叫我")) {
            val routed = ToolSelectionEngine.select(input(text, names.reversed()))
            assertEquals(initial, routed.selectedNames)
            assertTrue(text, text in routed.matchedKeywords["alarm_reminder"].orEmpty())
        }
    }

    @Test
    fun `requests append sorted schemas without rewriting the first prompt even on resume`() = runTest {
        val turn = routingTurn()
        val first = turn()
        val clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC)
        suspend fun prompt(set: TurnToolSet, history: List<UIMessage>) = prepareChatMessages(history, 0, clock, {
            appendChatSystemPrompt(Assistant(systemPrompt = "base", enableMemory = false), null, emptyList(), set)
        }, toolSet = set) { it }.first().toText()
        val history = listOf(UIMessage.user("你好"))
        val before = prompt(first, history)
        val snapshot = first.manifest.text
        assertTrue(snapshot.contains("weather"))
        val result = first.tools.last().execute(Json.parseToJsonElement("""{"tools":["weather","chart_display"]}"""))
        val text = (result.single() as UIMessagePart.Text).text
        val next = history + UIMessage.assistant("more")
        assertArrayEquals(before.toByteArray(), prompt(first, next).toByteArray())
        assertTrue(before.startsWith("base\n$snapshot\nToday is "))
        assertTrue("weather instructions" in text)
        assertTrue("weather" in text && "现在可以直接调用" in text)
        assertEquals(listOf("alarm_reminder", "chart_display", "weather", "request_tools"), first.tools.map { it.name })
        assertEquals(snapshot, first.manifest.text)
        val resumed = turn()
        assertEquals(before, prompt(resumed, next))
        val last = resumed.tools.last().execute(Json.parseToJsonElement("""{"tools":["media_control"]}"""))
        assertTrue("media_control" in (last.single() as UIMessagePart.Text).text)
        assertEquals(before, prompt(resumed, next))
        assertFalse(resumed.tools.any { it.name == "request_tools" })
        assertEquals(ToolManifest.EMPTY, turn().manifest)
    }

    @Test
    fun `self healing restores instructions on retry without reviving the manifest`() = runTest {
        val turn = routingTurn()
        val first = turn()
        suspend fun prompt() = prepareChatMessages(
            listOf(UIMessage.user("你好")), 0, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), {
                appendChatSystemPrompt(Assistant(systemPrompt = "base", enableMemory = false), null, emptyList(), first)
            }, toolSet = first,
        ) { it }.first().toText()
        assertTrue(first.manifest.injected)
        assertFalse("weather instructions" in prompt())
        first.injectAll()
        assertTrue("weather instructions" in prompt())
        assertEquals(ToolManifest.EMPTY, first.manifest)
        val restored = turn()
        assertFalse(restored.tools.any { it.name == "request_tools" })
        assertEquals(ToolManifest.EMPTY, restored.manifest)
    }

    private fun routingTurn(): () -> TurnToolSet {
        val request = input("你好", listOf("alarm_reminder", "weather", "chart_display", "media_control"))
        val state = ToolSelectionSessionState()
        fun turn() = TurnToolSet(
            selection = state.select("c", request),
            allTools = request.availableSpecs.map { spec ->
                Tool(spec.name, spec.name, systemPrompt = { _, _ ->
                    if (spec.name == "weather") "weather instructions" else "  "
                }) { emptyList() }
            },
            availableSpecs = request.availableSpecs,
            toolPrompt = { it.systemPrompt(Model(modelId = "test"), emptyList()) },
            onInjected = { names, declared -> state.recordInjected("c", "turn", names, declared) },
            onRequested = { _, _, _ -> },
        )
        return ::turn
    }
}
