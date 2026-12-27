package me.rerere.rikkahub.data.ai.tools.selector

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationToolSelectionExtractorTest {
    private val question = UIMessage.user("你好呀")

    private fun reply(vararg toolNames: String) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = toolNames.map { name ->
            UIMessagePart.Tool(toolCallId = "call-$name", toolName = name, input = "{}", output = emptyList())
        },
    )

    private fun executedReply(vararg toolNames: String) = reply(*toolNames).let { message ->
        val output = listOf(UIMessagePart.Text("ok"))
        message.copy(parts = message.parts.map { (it as UIMessagePart.Tool).copy(output = output) })
    }

    private fun snapshotOf(vararg messages: UIMessage) = ConversationToolSelectionExtractor.extract(
        conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = messages.map { it.toMessageNode() },
        ),
        enabledSkillNames = emptySet(),
    )

    @Test
    fun `a checkpoint inserted mid turn does not start another turn`() {
        val before = snapshotOf(question, reply("weather"))
        val checkpoint = UIMessage.user("summary").copy(isContextCheckpoint = true)

        val after = snapshotOf(question, reply("weather"), checkpoint, reply("shizuku_shell"))

        assertEquals(before?.userMessageId, after?.userMessageId)
        assertEquals("你好呀", after?.userText)
        assertEquals(setOf("weather", "shizuku_shell"), after?.forcedToolNames)
    }

    @Test
    fun `every tool used before this message is collected but only the last reply is sticky`() {
        val snapshot = snapshotOf(
            question, executedReply("memory_write"),
            question, executedReply("weather"),
            question, UIMessage.assistant("好的"),
            // 没有执行的调用和这条消息之后的调用都不算
            question, reply("shizuku_shell"),
            UIMessage.user("对了，它五岁了"), executedReply("clipboard_tool"),
        )

        assertEquals(listOf("weather"), snapshot?.stickyToolNames)
        assertEquals(setOf("memory_write", "weather"), snapshot?.usedToolNames)
    }

    @Test
    fun `the checkpoint stands in when the user message was deleted`() {
        val checkpoint = UIMessage.user("summary").copy(isContextCheckpoint = true)

        val snapshot = snapshotOf(checkpoint, reply("shizuku_shell"))

        assertEquals(checkpoint.id.toString(), snapshot?.userMessageId)
        assertEquals(setOf("shizuku_shell"), snapshot?.forcedToolNames)
    }
}
