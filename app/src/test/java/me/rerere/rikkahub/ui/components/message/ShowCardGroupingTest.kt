package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShowCardGroupingTest {
    private val validInput = """
        {"schema":"rikka.card/v1","template":"hero-metric","theme":"rain","header":{"title":"郑州天气"},
         "hero":{"value":"18","unit":"°C"}}
    """.trimIndent()

    private fun tool(input: String, output: String) = UIMessagePart.Tool(
        toolCallId = "call-1",
        toolName = "show_card",
        input = input,
        output = listOf(UIMessagePart.Text(output)),
    )

    @Test
    fun `successful show_card becomes top level card block and breaks thinking group`() {
        val blocks = listOf(
            UIMessagePart.Text("看这张卡片："),
            tool(validInput, """{"success":true}"""),
            UIMessagePart.Text("晚安。"),
        ).groupMessageParts()

        assertEquals(3, blocks.size)
        assertTrue(blocks[0] is MessagePartBlock.ContentBlock)
        assertTrue(blocks[1] is MessagePartBlock.CardBlock)
        assertTrue(blocks[2] is MessagePartBlock.ContentBlock)
    }

    @Test
    fun `failed show_card stays in thinking steps`() {
        val blocks = listOf(
            tool(validInput, """{"error":"INVALID_CARD","message":"body exceeds"}""")
        ).groupMessageParts()

        assertEquals(1, blocks.size)
        val thinking = blocks.single() as MessagePartBlock.ThinkingBlock
        assertTrue(thinking.steps.single() is ThinkingStep.ToolStep)
    }

    @Test
    fun `success output with corrupted input degrades to tool step`() {
        val blocks = listOf(
            tool("""{"schema":"rikka.card/v2","template":"digest"}""", """{"success":true}""")
        ).groupMessageParts()

        assertEquals(1, blocks.size)
        val thinking = blocks.single() as MessagePartBlock.ThinkingBlock
        assertTrue(thinking.steps.single() is ThinkingStep.ToolStep)
        assertFalse(blocks.any { it is MessagePartBlock.CardBlock })
    }
}