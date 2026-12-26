package me.rerere.rikkahub.ui.floating

import kotlin.uuid.Uuid
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assistant.AccessibleScreen
import me.rerere.rikkahub.assistant.AssistantScreenContextManager
import me.rerere.rikkahub.assistant.ScreenCaptureStatus
import me.rerere.rikkahub.assistant.ScreenStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.GenerationPhase
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.overlayTestStrings
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.FakeConversationStore
import me.rerere.rikkahub.service.InboxTurn
import me.rerere.rikkahub.service.SessionActivity
import me.rerere.rikkahub.service.SteerTiming
import me.rerere.rikkahub.service.enqueueFloatingMessage
import me.rerere.rikkahub.service.InboxState
import me.rerere.rikkahub.service.QueuedMessage
import me.rerere.rikkahub.ui.assistant.overlayFailureText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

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
    fun `images follow the actual regenerated reply alongside Markdown and disappear on the next turn`() {
        val reply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Image("file:///one.png"), UIMessagePart.Text("**answer**"),
                UIMessagePart.Image("file:///two.png"),
            ),
        )
        val conversation = regenerated(reply, selectIndex = 0)
        val preview = state(conversation, reply.id, generating = true)
        assertEquals("**answer**", preview.preview)
        assertFalse(preview.previewIsReasoning)
        assertEquals(listOf("file:///one.png", "file:///two.png"), preview.images)
        assertTrue(preview.toOverlayActivity().generating)
        assertTrue(state(conversation, null, generating = true).images.isEmpty())
    }

    @Test
    fun `image only and reasoning replies are not discarded`() {
        val image = UIMessagePart.Image("file:///only.jpg")
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(image))
        val preview = state(regenerated(reply), reply.id)
        assertEquals(listOf(image.url), preview.images)
        assertTrue(preview.toOverlayActivity().hasReply)
        val thinking = reply.copy(parts = listOf(UIMessagePart.Reasoning("working"), image))
        val active = state(regenerated(thinking), thinking.id, generating = true)
        assertTrue(active.previewIsReasoning)
        assertEquals("working", active.preview)
        assertEquals(preview.images, active.images)
    }

    @Test
    fun `pre-reply errors show the localized title or localized failure without the request detail`() {
        val raw = IllegalStateException("Out of memory while building the request.")
        for ((directory, expectedTitle, expectedFallback) in listOf(
            Triple("values", "Message generation failed", "Generation failed"),
            Triple("values-zh", "消息生成失败", "生成失败"),
        )) {
            val strings = overlayTestStrings(directory)
            val fallback = strings(R.string.floating_chat_status_failed)
            for (title in listOf(strings(R.string.error_title_generation), null, "  ")) {
                val state = buildFloatingChatUiState(
                    Conversation.ofId(Uuid.random()), null, false, null, InboxState(), ChatError(title = title, error = raw),
                )
                assertFalse(state.hasReply)
                assertTrue(state.failed)
                val expected = if (title.isNullOrBlank()) expectedFallback else expectedTitle
                assertEquals(expected, state.error?.overlayFailureText(fallback))
                assertEquals(raw, state.error?.error)
            }
        }
    }

    @Test
    fun `failure and paused queue without a reply still carry the pending approval`() {
        val error = ChatError(error = IllegalStateException("failed"))
        val preview = buildFloatingChatUiState(
            conversation = regenerated(pendingToolReply()), replyMessageId = null, generating = false,
            processingStatus = null, error = error,
            queue = InboxState(items = listOf(QueuedMessage(parts = listOf(UIMessagePart.Text("next")))), paused = true),
        )
        assertEquals(error, preview.error)
        assertTrue(preview.toOverlayActivity().error)
        assertTrue(preview.toOverlayActivity().pendingTools)
        assertFalse(preview.toOverlayActivity().hasReply)
        assertTrue(preview.queuePaused)
        assertEquals(1, preview.queuedCount)
    }

    @Test
    fun `screen preview is committed only on successful enqueue and never attached twice`() = runTest {
        val deleted = mutableListOf<String>()
        val image = UIMessagePart.Image("file:///preview.jpg")
        var hidden = false
        val manager = AssistantScreenContextManager(ScreenStore({ image.url }, { deleted.add(it) })) {
            AccessibleScreen(pixels = { check(hidden); byteArrayOf(1) }, text = { error("no fallback expected") })
        }
        val result = manager.retake { capture ->
            hidden = true
            try { capture() } finally { hidden = false }
        }
        assertEquals(ScreenCaptureStatus.ATTACHED, result)
        assertFalse(hidden)
        assertThrows(IllegalStateException::class.java) { manager.sendFloatingReply("test") { error("rejected") } }
        assertEquals(image.url, manager.attachedScreen.value?.thumbnailUri)
        manager.sendFloatingReply("test") { assertEquals(listOf(image, UIMessagePart.Text("test")), it) }
        assertNull(manager.attachedScreen.value)
        manager.sendFloatingReply("next") { assertEquals(listOf(UIMessagePart.Text("next")), it) }
        manager.clear()
        assertTrue(deleted.isEmpty())
    }

    @Test
    fun `attachment only sends and failed retakes cannot leak an older frame`() = runTest {
        val deleted = mutableListOf<String>()
        val manager = AssistantScreenContextManager(ScreenStore({ "file:///preview.jpg" }, { deleted.add(it) })) { null }
        manager.setSystemSource { byteArrayOf(1) }
        manager.captureSingleScreen({ it() })
        var sent: List<UIMessagePart> = emptyList()
        manager.sendFloatingReply("") { sent = it }
        assertEquals(listOf(UIMessagePart.Image("file:///preview.jpg")), sent)
        manager.setSystemSource { byteArrayOf(2) }
        manager.captureSingleScreen({ it() })
        assertEquals(ScreenCaptureStatus.NO_PERMISSION, manager.retake { it() })
        assertThrows(IllegalStateException::class.java) { manager.sendFloatingReply("new") { throw AssertionError("stale frame") } }
        manager.clear()
        assertEquals(listOf("file:///preview.jpg"), deleted)
    }

    @Test
    fun `tool output follows the regenerated reply in display order`() {
        val image = UIMessagePart.Image("file:///generated.png")
        val tool = UIMessagePart.Tool(toolCallId = "draw", toolName = "generate_image", input = "{}", output = listOf(image))
        val direct = UIMessagePart.Image("file:///inline.png")
        for (parts in listOf(listOf(tool), listOf(tool, direct))) {
            val reply = UIMessage(role = MessageRole.ASSISTANT, parts = parts)
            val conversation = regenerated(reply, selectIndex = 0)
            val expected = if (parts.size == 1) listOf(image.url) else listOf(image.url, direct.url)
            assertEquals(expected, state(conversation, reply.id).images)
            assertTrue(state(conversation, null, generating = true).images.isEmpty())
        }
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

    @Test
    fun `text recovery drops a stale capture and cannot attach it to the draft`() = runTest {
        val failures = mapOf<ScreenCaptureStatus, AccessibleScreen?>(
            ScreenCaptureStatus.NO_PERMISSION to null,
            ScreenCaptureStatus.PROTECTED_SCREEN to AccessibleScreen({ error("Screenshot failed (code 6).") }, { "" }),
            ScreenCaptureStatus.CAPTURE_FAILED to AccessibleScreen({ byteArrayOf() }, { "" }),
        )
        for ((status, screen) in failures) for (retake in listOf(false, true)) {
            val deleted = mutableListOf<String>()
            val manager = AssistantScreenContextManager(ScreenStore({ "old" }, { deleted.add(it) })) { screen }
            if (retake) {
                manager.setSystemSource { byteArrayOf(1) }
                manager.captureSingleScreen({ it() })
            }
            assertEquals(status, manager.retake { it() })
            assertTrue(manager.status.value.failed)
            assertEquals(retake, manager.attachedScreen.value != null)
            val sent = mutableListOf<List<UIMessagePart>>()
            if (retake) manager.sendFloatingTextOnly("draft", sent::add)
            else manager.sendFloatingReply("draft", sent::add)
            assertEquals(listOf(listOf(UIMessagePart.Text("draft"))), sent)
            assertEquals(if (retake) listOf("old") else emptyList(), deleted)
            assertNull(manager.attachedScreen.value)
            assertEquals(ScreenCaptureStatus.IDLE, manager.status.value)
        }
    }
}
