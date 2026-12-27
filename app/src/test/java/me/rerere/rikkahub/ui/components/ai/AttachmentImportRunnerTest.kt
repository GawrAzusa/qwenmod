package me.rerere.rikkahub.ui.components.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.hooks.ChatInputState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class AttachmentImportRunnerTest {
    // 不用 backgroundScope：advanceUntilIdle 不推进它里面的任务
    private fun TestScope.runnerFor(state: ChatInputState) = AttachmentImportRunner(
        CoroutineScope(StandardTestDispatcher(testScheduler) + Job()),
        state,
        StandardTestDispatcher(testScheduler),
    )

    @Test
    fun `input is blocked as soon as an import starts and until it is committed`() = runTest {
        val state = ChatInputState()
        val runner = runnerFor(state)

        runner.launch(
            copy = { ImportedParts(listOf(UIMessagePart.Image("file:///copied.png"))) },
            discard = {},
            commit = runner::appendParts,
        )
        // 启动调用返回时就已计数，不等调度
        assertTrue(state.isImporting())

        advanceUntilIdle()
        assertFalse(state.isImporting())
        assertEquals(listOf(UIMessagePart.Image("file:///copied.png")), state.messageContent)
    }

    @Test
    fun `commit appends to what the user added during the copy`() = runTest {
        val state = ChatInputState()
        val runner = runnerFor(state)
        val userAdded = UIMessagePart.Image("file:///user.png")

        runner.launch(
            copy = {
                // 复制期间用户又加了一张
                state.messageContent = state.messageContent + userAdded
                ImportedParts(listOf(UIMessagePart.Video("file:///shared.mp4")), unsupportedNames = listOf("a.exe"))
            },
            discard = {},
            commit = runner::appendParts,
        )
        advanceUntilIdle()

        assertEquals(listOf(userAdded, UIMessagePart.Video("file:///shared.mp4")), state.messageContent)
        assertEquals(AttachmentImportEvent.Unsupported("a.exe"), runner.events.first())
    }

    @Test
    fun `destroying the owner during the copy discards copied files and releases the source`() = runTest {
        val state = ChatInputState()
        val ownerJob = Job()
        val owner = CoroutineScope(StandardTestDispatcher(testScheduler) + ownerJob)
        val runner = AttachmentImportRunner(owner, state, StandardTestDispatcher(testScheduler))
        val discarded = mutableListOf<List<String>>()
        var released = false
        var committed = false

        runner.launch(
            copy = {
                // 复制中会话被销毁：阻塞复制仍会跑完
                ownerJob.cancel()
                listOf("file:///copied.png")
            },
            discard = { discarded += it },
            commit = { committed = true },
            release = { released = true },
        )
        advanceUntilIdle()

        assertFalse(committed)
        assertEquals(listOf(listOf("file:///copied.png")), discarded)
        assertTrue(released)
        assertFalse(state.isImporting())
    }

    @Test
    fun `copy failure including errors is reported and the input unblocked`() = runTest {
        val state = ChatInputState()
        val runner = runnerFor(state)
        var released = false

        runner.launch<Unit>(
            copy = { throw OutOfMemoryError("too large") },
            discard = {},
            commit = {},
            release = { released = true },
        )
        advanceUntilIdle()

        val event = runner.events.first()
        assertTrue(event is AttachmentImportEvent.Failed && event.error is OutOfMemoryError)
        assertTrue(released)
        assertFalse(state.isImporting())
    }

    @Test
    fun `input stays blocked while waiting to be ready and nothing is copied when not ready`() = runTest {
        val state = ChatInputState()
        val runner = runnerFor(state)
        val ready = CompletableDeferred<Boolean>()
        var copied = false

        runner.launch(
            copy = { copied = true },
            discard = {},
            commit = {},
            awaitReady = { ready.await() },
        )
        advanceUntilIdle()
        assertTrue(state.isImporting())

        ready.complete(false)
        advanceUntilIdle()
        assertFalse(copied)
        assertFalse(state.isImporting())
    }

    @Test
    fun `switching to edit another message during the copy drops the attachments`() = runTest {
        val state = ChatInputState()
        val runner = runnerFor(state)
        val original = UIMessagePart.Image("file:///original.png")
        val discarded = mutableListOf<ImportedParts>()

        runner.launch(
            copy = {
                // 复制期间用户点了某条旧消息的编辑
                state.editingMessage = Uuid.random()
                state.setContents(listOf(UIMessagePart.Text("old"), original))
                ImportedParts(listOf(UIMessagePart.Image("file:///copied.png")))
            },
            discard = { discarded += it },
            commit = runner::appendParts,
        )
        advanceUntilIdle()

        assertEquals(listOf(original), state.messageContent)
        assertEquals(listOf(ImportedParts(listOf(UIMessagePart.Image("file:///copied.png")))), discarded)
        assertEquals(AttachmentImportEvent.TargetChanged, runner.events.first())
        assertFalse(state.isImporting())
    }

    @Test
    fun `cancelling the edit during the copy does not move the attachments into the new message`() = runTest {
        val state = ChatInputState().apply {
            editingMessage = Uuid.random()
            setContents(listOf(UIMessagePart.Text("old")))
        }
        val runner = runnerFor(state)
        val discarded = mutableListOf<ImportedParts>()

        runner.launch(
            copy = {
                state.clearInput()
                ImportedParts(listOf(UIMessagePart.Image("file:///copied.png")))
            },
            discard = { discarded += it },
            commit = runner::appendParts,
        )
        advanceUntilIdle()

        assertTrue(state.messageContent.isEmpty())
        assertEquals(1, discarded.size)
    }

    @Test
    fun `editing the same message throughout keeps the attachments`() = runTest {
        val state = ChatInputState().apply {
            editingMessage = Uuid.random()
            setContents(listOf(UIMessagePart.Text("old")))
        }
        val runner = runnerFor(state)

        runner.launch(
            copy = { ImportedParts(listOf(UIMessagePart.Image("file:///copied.png"))) },
            discard = { error("should not discard") },
            commit = runner::appendParts,
        )
        advanceUntilIdle()

        assertEquals(listOf(UIMessagePart.Image("file:///copied.png")), state.messageContent)
    }
}
