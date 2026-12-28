package me.rerere.rikkahub.data.ai.tools.selector

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.TurnToolSet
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
        val request = input("你好", listOf("alarm_reminder", "weather", "chart_display", "media_control"))
        val state = ToolSelectionSessionState()
        fun turn() = TurnToolSet(
            selection = state.select("c", request),
            allTools = request.availableSpecs.map { Tool(name = it.name, description = it.name, execute = { emptyList() }) },
            availableSpecs = request.availableSpecs,
            onInjected = { names, declared -> state.recordInjected("c", "turn", names, declared) },
            onRequested = { _, _, _ -> },
        )
        val first = turn()
        val snapshot = first.manifest.text
        assertTrue(snapshot.contains("weather"))
        val result = first.tools.last().execute(Json.parseToJsonElement("""{"tools":["weather","chart_display"]}"""))
        val text = (result.single() as UIMessagePart.Text).text
        assertTrue("weather" in text && "现在可以直接调用" in text)
        assertEquals(listOf("alarm_reminder", "chart_display", "weather", "request_tools"), first.tools.map { it.name })
        assertEquals(snapshot, first.manifest.text)
        val resumed = turn()
        assertEquals(snapshot, resumed.manifest.text)
        val last = resumed.tools.last().execute(Json.parseToJsonElement("""{"tools":["media_control"]}"""))
        assertTrue("media_control" in (last.single() as UIMessagePart.Text).text)
        assertEquals(snapshot, resumed.manifest.text)
        assertTrue(resumed.manifest.injected)
        assertFalse(resumed.tools.any { it.name == "request_tools" })
        assertEquals(snapshot, turn().manifest.text)
    }
}
