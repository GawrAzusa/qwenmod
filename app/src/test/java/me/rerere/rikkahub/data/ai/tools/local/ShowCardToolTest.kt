package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShowCardToolTest {
    private val json = Json
    private val tool = buildShowCardTool()

    @Test
    fun `tool name and schema describe show_card`() {
        assertEquals("show_card", tool.name)
        val schema = tool.parameters() as InputSchema.Obj
        assertEquals(listOf("schema", "template", "header"), schema.required)
        assertTrue(schema.properties.containsKey("hero"))
        assertTrue(schema.properties.containsKey("actions"))
        assertTrue(tool.description.contains("rikka.card/v1"))
        assertTrue(tool.description.contains("hero-metric"))
        assertTrue(tool.description.contains("assistant-tools"))
    }

    @Test
    fun `valid card returns success and summary`() = runBlocking {
        val args = parseObject(
            """{"schema":"rikka.card/v1","template":"digest","theme":"neutral",
               "header":{"title":"今日日程"},"list":[{"label":"09:30 项目例会","value":"会议室 A"}]}"""
        )
        val output = tool.execute(args).single() as me.rerere.ai.ui.UIMessagePart.Text
        val payload = json.parseToJsonElement(output.text).jsonObject
        assertTrue(payload["success"]?.jsonPrimitive?.booleanOrNull == true)
        assertNotNull(payload["summary"])
    }

    @Test
    fun `invalid card returns field errors for model retry`() = runBlocking {
        val args = parseObject(
            """{"schema":"rikka.card/v1","template":"hero-metric","header":{"title":"天气"},
               "metrics":[{"label":"温度","value":"18"},{"label":"温度","value":"19"},
                          {"label":"温度","value":"20"},{"label":"温度","value":"21"},
                          {"label":"温度","value":"22"}]}"""
        )
        val output = tool.execute(args).single() as me.rerere.ai.ui.UIMessagePart.Text
        val payload = json.parseToJsonElement(output.text).jsonObject
        assertEquals("INVALID_CARD", payload["error"]?.jsonPrimitive?.content)
        assertTrue(payload["message"]!!.jsonPrimitive.content.contains("metrics can contain at most 4 items"))
        assertTrue(payload["message"]!!.jsonPrimitive.content.contains("hero is required"))
    }

    private fun parseObject(text: String): JsonObject = json.parseToJsonElement(text).jsonObject
}