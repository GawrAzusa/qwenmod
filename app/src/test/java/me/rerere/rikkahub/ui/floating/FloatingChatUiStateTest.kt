package me.rerere.rikkahub.ui.floating

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.GenerationPhase
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.FakeConversationStore
import me.rerere.rikkahub.service.InboxState
import me.rerere.rikkahub.service.InboxTurn
import me.rerere.rikkahub.service.SessionActivity
import me.rerere.rikkahub.service.SteerTiming
import me.rerere.rikkahub.service.enqueueFloatingMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class FloatingChatUiStateTest {
    private fun state(conversation: Conversation, replyMessageId: Uuid?, generating: Boolean = false) =
        buildFloatingChatUiState(
            conversation = conversation,
            replyMessageId = replyMessageId,
            generating = generating,
            processingStatus = null,
            queue = InboxState(),
            error = null,
        )

    private fun pendingToolReply() = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Tool(
                toolCallId = "1",
                toolName = "shell",
                input = "{}",
                approvalState = ToolApprovalState.Pending
            )
        ),
    )

    // 重新生成较早的助手消息：回复写回那个节点的新分支，后面的节点保留
    private fun regenerated(newBranch: UIMessage, selectIndex: Int = 1): Conversation {
        val node =
            MessageNode(messages = listOf(UIMessage.assistant("old answer"), newBranch), selectIndex = selectIndex)
        return Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(
                UIMessage.user("first").toMessageNode(),
                node,
                UIMessage.user("second").toMessageNode(),
                UIMessage.assistant("tail answer").toMessageNode(),
            )
        )
    }

    @Test
    fun `regenerating an earlier reply previews that reply instead of the tail`() {
        val reply = UIMessage.assistant("new answer")
        val state = state(regenerated(reply), reply.id, generating = true)
        assertEquals("new answer", state.preview)
        assertEquals(GenerationPhase.Writing("new answer"), state.phase)
    }

    @Test
    fun `switching the node back to the old branch keeps previewing the generating reply`() {
        val reply = UIMessage.assistant("new answer")
        val state = state(regenerated(reply, selectIndex = 0), reply.id, generating = true)
        assertEquals("new answer", state.preview)
    }

    @Test
    fun `pending approval in an earlier node is reported`() {
        val reply = pendingToolReply()
        val conversation = regenerated(reply)
        assertEquals(listOf("1"), state(conversation, reply.id).pendingTools.map { it.toolCallId })
        // 即使不知道本轮写的是哪条消息，审批也不能漏
        assertEquals(1, state(conversation, replyMessageId = null).pendingTools.size)
    }

    @Test
    fun `new turn without output yet does not show the previous reply`() {
        val state = state(regenerated(UIMessage.assistant("new answer")), replyMessageId = null, generating = true)
        assertFalse(state.hasReply)
        assertEquals("", state.preview)
    }

    @Test
    fun `floating reply to an idle paused empty inbox queues without resuming`() = runTest {
        val conversation = Conversation.ofId(Uuid.random())
        val session = ConversationSession(conversation.id, conversation, backgroundScope, FakeConversationStore(), {})
        session.inbox.pause()
        assertTrue(session.inbox.state.value.messages.isEmpty())

        session.enqueueFloatingMessage(listOf(UIMessagePart.Text("follow up")))

        val queue = session.inbox.state.value
        assertTrue(queue.paused)
        assertEquals(1, buildFloatingChatUiState(conversation, null, false, null, queue, null).queuedCount)
        assertNull(session.inbox.takeNext())
    }

    @Test
    fun `text sent during generation steers unless the inbox is paused`() = runTest {
        for (paused in listOf(false, true)) {
            val conversation = Conversation.ofId(Uuid.random())
            val session = ConversationSession(conversation.id, conversation, backgroundScope, FakeConversationStore(), {})
            val job = backgroundScope.launch { awaitCancellation() }
            session.setJob(job, activity = SessionActivity.Generating)
            if (paused) session.inbox.pause()
            val parts = listOf(UIMessagePart.Text("resume"))
            session.enqueueFloatingMessage(parts)
            val preview = buildFloatingChatUiState(conversation, null, true, null, session.inbox.state.value, null)
            if (paused) {
                assertEquals(1, preview.queuedCount)
                assertEquals(true, preview.queuePaused)
                assertFalse(session.inbox.hasSteers())
                assertTrue(job.isActive)
                assertFalse(session.canStartNextTurn)
            } else {
                assertEquals(0, preview.queuedCount)
                assertTrue(session.inbox.hasSteers())
                assertEquals(
                    listOf(SteerTiming.NEXT_STEP),
                    session.inbox.state.value.steers.map { it.timing },
                )
                // 插话不进普通队列，等待当前 run 在安全边界消费。
                assertNull(session.inbox.takeNext())
            }
            job.cancel()
            runCurrent()
            if (paused) {
                assertNull(session.inbox.takeNext())
                session.inbox.resume()
            } else {
                session.inbox.promoteSteersToQueue()
            }
            val turn = (session.inbox.takeNext() as InboxTurn.Message).message
            assertEquals(parts, turn.parts)
            assertTrue(turn.answer)
            assertNull(session.inbox.takeNext())
        }
    }
}
