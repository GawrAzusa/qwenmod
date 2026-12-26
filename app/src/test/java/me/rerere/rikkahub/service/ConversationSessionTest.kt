package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.insertContextCheckpoint
import me.rerere.rikkahub.data.model.pendingToolCalls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationSessionTest {
    @Test
    fun `background wake keeps global selection while opening chat follows its owner`() = runTest {
        val owner = Uuid.random()
        val conversation = Conversation.ofId(Uuid.random(), assistantId = owner)
        val session = ConversationSession(conversation.id, conversation, backgroundScope, FakeConversationStore(), {})
        session.initialize(load = { conversation })
        val selections = mutableListOf<Uuid>()
        session.syncAssistantSelection(syncGlobalAssistantSelection = false) { selections.add(it) }
        assertTrue(selections.isEmpty())
        session.syncAssistantSelection(syncGlobalAssistantSelection = true) { selections.add(it) }
        assertEquals(listOf(owner), selections)
    }

    @Test
    fun `handoff unblocks only the matching queued voice item and preserves queue order`() = runTest {
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, FakeConversationStore(), {})
        val parts = listOf(UIMessagePart.Text("voice"))
        val chatPage = session.enqueueVoiceTurn(
            parts, assistantOwned = false, queueHint = QueueHint.VOICE_TURN_REQUIRED,
        )
        val next = session.enqueueVoiceTurn(parts, queueHint = QueueHint.VOICE_TURN_REQUIRED)
        val compressing = session.enqueueVoiceTurn(parts, queueHint = QueueHint.COMPRESSING)
        session.releaseAssistantOwnership()
        // A late callback from the old wake cannot withdraw the transferred message.
        assertFalse(session.cancelFromAssistant { error("removed") })
        val (untouched, transferred, last) = session.inbox.state.value.messages
        assertSame(chatPage.completion, untouched.reply)
        assertFalse(untouched.handedOffFromVoice)
        assertEquals(QueueHint.VOICE_TURN_REQUIRED, untouched.queueHint)
        assertEquals(compressing.turnId, last.id)
        assertFalse(last.assistantOwned)
        assertEquals(QueueHint.COMPRESSING, last.queueHint)
        assertEquals(next.turnId, transferred.id)
        assertEquals(parts, transferred.parts)
        assertNull(transferred.reply)
        assertFalse(transferred.assistantOwned)
        assertEquals(QueueHint.NONE, transferred.queueHint)
        assertTrue(queuedMessageAction(transferred, InputPhase.Streaming).enabled)
        assertNull(next.completion.await())
        assertTrue(chatPage.completion.isActive)
    }

    @Test
    fun `voice handed off in the queue checks foreground when dispatched`() = runTest {
        for (foreground in listOf(false, true)) {
            val id = Uuid.random()
            val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, FakeConversationStore(), {})
            session.enqueueVoiceTurn(listOf(UIMessagePart.Text("voice")))
            session.releaseAssistantOwnership()
            val queued = (session.inbox.takeNext() as InboxTurn.Message).message
            val job = CompletableDeferred<Unit>()
            session.setJob(job, message = queued)
            val done = MutableSharedFlow<Uuid>(replay = 1)
            session.deliverTurnResult(queued, TurnResult.Finished(AgentFinishReason.Completed), done) { foreground }
            job.complete(Unit)
            assertEquals(if (foreground) listOf(id) else emptyList(), done.replayCache)
        }
    }

    @Test
    fun `queued handoff survives partial approvals until the final delivery`() = runTest {
        val initial = Conversation.ofId(Uuid.random())
        val session = ConversationSession(initial.id, initial, backgroundScope, FakeConversationStore(), {})
        session.initialize(load = { initial })
        session.enqueueVoiceTurn(listOf(UIMessagePart.Text("voice")))
        session.releaseAssistantOwnership()
        val queued = (session.inbox.takeNext() as InboxTurn.Message).message
        val job = CompletableDeferred<Unit>()
        session.setJob(job, message = queued)
        val toolIds = setOf("first", "second", "last")
        val tools = toolIds.map {
            UIMessagePart.Tool(it, "lookup", "{}", approvalState = ToolApprovalState.Pending)
        }
        session.publishReply(job, Uuid.random(), UIMessage.assistant("").copy(parts = tools))
        val done = MutableSharedFlow<Uuid>(replay = 3)
        val pending = TurnResult.Finished(AgentFinishReason.AwaitingApproval(toolIds))
        session.deliverTurnResult(queued, pending, done) { false }
        job.complete(Unit)
        assertTrue(done.replayCache.isEmpty())
        val completed = TurnResult.Finished(AgentFinishReason.Completed)
        for (toolId in toolIds) {
            session.launchToolApproval(
                toolId, ToolApprovalState.Approved, done,
                appInForeground = { toolId == "first" },
                createJob = { _, block -> backgroundScope.launch(start = CoroutineStart.LAZY) { block() } },
                initialize = {},
                continueTurn = {
                    assertEquals("last", toolId)
                    completed
                },
                onFailure = { throw it },
            )
            runCurrent()
            // Only the foreground partial approval notifies chat, not the next decision or completion.
            assertEquals(listOf(session.id), done.replayCache)
        }
        assertTrue(session.state.value.pendingToolCalls.isEmpty())
        session.deliverTurnResult(null, completed, done) { false }
        assertEquals(listOf(session.id, session.id), done.replayCache)
    }

    @Test
    fun `handoff during submission preserves later stream publications and job identity`() = runTest {
        val initial = Conversation.ofId(Uuid.random())
        val session = ConversationSession(initial.id, initial, backgroundScope, FakeConversationStore(), {})
        session.initialize(load = { initial })
        session.enqueueVoiceTurn(listOf(UIMessagePart.Text("voice")))
        val queued = (session.inbox.takeNext() as InboxTurn.Message).message
        session.submittingMessage = queued
        val job = CompletableDeferred<Unit>()
        session.setJob(job, message = queued)
        session.releaseAssistantOwnership()
        assertFalse(session.cancelFromAssistant { error("already handed off") })
        assertNull(checkNotNull(session.submittingMessage).reply)
        assertFalse(checkNotNull(session.submittingMessage).assistantOwned)
        assertNull(session.assistantTurn)
        assertSame(job, session.backgroundTrackableJob.value)
        assertTrue(job.isActive)
        val reply = UIMessage.assistant("still streaming")
        session.publishReply(job, Uuid.random(), reply)
        assertEquals(reply, session.state.value.currentMessages.last())
        job.complete(Unit)
        assertNull(session.backgroundTrackableJob.value)
    }

    @Test
    fun `only handed off voice playback requires a foreground app at completion`() = runTest {
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, FakeConversationStore(), {})
        val parts = listOf(UIMessagePart.Text("voice"))
        val handle = session.enqueueVoiceTurn(parts)
        val queued = (session.inbox.takeNext() as InboxTurn.Message).message
        val job = CompletableDeferred<Unit>()
        session.setJob(job, message = queued)
        session.releaseAssistantOwnership()
        val done = MutableSharedFlow<Uuid>(replay = 3)
        val result = TurnResult.Finished(AgentFinishReason.Completed)
        session.deliverTurnResult(queued, result, done) { false }
        assertTrue(done.replayCache.isEmpty())
        session.deliverTurnResult(queued, result, done) { true }
        assertEquals(listOf(id), done.replayCache)
        session.deliverTurnResult(QueuedMessage(parts = parts), result, done) { false }
        session.deliverTurnResult(null, result, done) { false }
        assertEquals(listOf(id, id, id), done.replayCache)
        assertNull(handle.completion.await())
        job.complete(Unit)
    }

    @Test
    fun `ending the assistant withdraws only its own input and never cancels an unrelated job`() = runTest {
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, FakeConversationStore(), {})
        val discarded = mutableListOf<QueuedMessage>()
        fun end() = session.cancelFromAssistant { discarded.add(it) }
        val parts = listOf(UIMessagePart.Image("file:///screen.jpg"), UIMessagePart.Text("voice"))
        val own = session.enqueueVoiceTurn(parts)
        val dispatched = (session.inbox.takeNext() as InboxTurn.Message).message
        assertEquals(own.turnId, dispatched.id)
        assertEquals(parts, dispatched.parts)
        val job = backgroundScope.launch { awaitCancellation() }
        session.setJob(job, message = dispatched)
        val queued = List(2) { session.enqueueVoiceTurn(parts) }
        val chatPage = session.enqueueVoiceTurn(parts, assistantOwned = false)
        assertTrue(end())
        assertTrue(job.isCancelled)
        assertTrue(own.completion.isCancelled)
        assertEquals(queued.map { it.turnId }, discarded.map { it.id })
        queued.forEach { assertNull(it.completion.await()) }
        assertEquals(chatPage.turnId, session.inbox.state.value.messages.single().id)
        assertTrue(chatPage.completion.isActive)
        runCurrent()

        val other = backgroundScope.launch { awaitCancellation() }
        session.setJob(other)
        assertFalse(end())
        session.enqueueVoiceTurn(parts)
        assertTrue(end())
        assertTrue(other.isActive)
        assertFalse(session.inbox.state.value.paused)
    }

    @Test
    fun `metadata edits survive reopening and final generation save`() = runBlocking {
        val id = Uuid.random()
        val oldAssistant = Uuid.random()
        val targetAssistant = Uuid.random()
        val store =
            FakeConversationStore(Conversation.ofId(id, assistantId = oldAssistant).copy(folderId = Uuid.random()))
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })
        val streaming = session.update { it.updateCurrentMessages(listOf(partialReply())) }

        session.updateMetadata(
            transform = { it.copy(isPinned = !it.isPinned) },
            persist = { store.persisted = store.persisted!!.copy(isPinned = it.isPinned) },
        )
        session.updateMetadata(
            transform = { it.copy(assistantId = targetAssistant, folderId = null) },
            persist = { store.persisted = store.persisted!!.copy(assistantId = it.assistantId, folderId = null) },
        )

        session.initialize(load = { error("Returning to an active conversation must not reload its messages") })
        assertTrue(session.state.value.isPinned)
        assertEquals(targetAssistant, session.state.value.assistantId)
        assertNull(session.state.value.folderId)
        assertEquals(streaming.messageNodes, session.state.value.messageNodes)
        assertTrue(store.persisted!!.messageNodes.isEmpty())

        session.finishGeneration()
        val persisted = store.persisted!!
        assertTrue(persisted.isPinned)
        assertEquals(targetAssistant, persisted.assistantId)
        assertNull(persisted.folderId)
        assertEquals(streaming.currentMessages.single().id, persisted.currentMessages.single().id)
    }

    @Test
    fun `draft folder follows selection until the first save then stays fixed`() = runBlocking {
        val id = Uuid.random()
        val firstFolder = Uuid.random()
        val secondFolder = Uuid.random()
        val store = FakeConversationStore()
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { null }, create = { Conversation.ofId(id) })

        assertTrue(session.updateDraft { it.copy(folderId = firstFolder) })
        session.flush()
        assertTrue("An empty draft must not be saved just because its folder changed", store.writes.isEmpty())
        assertTrue(session.updateDraft { it.copy(folderId = secondFolder) })

        session.update { it.updateCurrentMessages(listOf(UIMessage.user("hello"))) }
        session.flush()
        assertEquals(secondFolder, store.persisted!!.folderId)

        assertFalse(session.updateDraft { it.copy(folderId = firstFolder) })
        assertEquals(secondFolder, session.state.value.folderId)
    }

    @Test
    fun `metadata edit loads history when the conversation has no initialized session`() = runBlocking {
        val id = Uuid.random()
        var persisted = Conversation.ofId(id, assistantId = Uuid.random())
            .updateCurrentMessages(listOf(UIMessage.user("existing history")))
        val session = ConversationSession(id, Conversation.ofId(id), this, FakeConversationStore(), {})
        session.initialize(load = { persisted })
        session.updateMetadata(
            transform = { it.copy(isPinned = !it.isPinned) },
            persist = { persisted = persisted.copy(isPinned = it.isPinned) },
        )
        session.initialize(load = { error("Must keep the initialized session") })
        assertEquals(persisted, session.state.value)
        assertEquals("existing history", session.state.value.currentMessages.single().toText())
    }

    @Test
    fun `concurrent pin toggles persist in order without replacing streamed messages`() = runBlocking {
        val id = Uuid.random()
        var persisted = Conversation.ofId(id)
        val session = ConversationSession(id, persisted, this, FakeConversationStore(), {})
        session.initialize(load = { persisted })
        val allowFirstSave = CompletableDeferred<Unit>()
        val writtenPins = mutableListOf<Boolean>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            session.updateMetadata(
                transform = { it.copy(isPinned = !it.isPinned) },
                persist = {
                    allowFirstSave.await()
                    persisted = persisted.copy(isPinned = it.isPinned)
                    writtenPins.add(it.isPinned)
                },
            )
        }
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            session.updateMetadata(
                transform = { it.copy(isPinned = !it.isPinned) },
                persist = {
                    persisted = persisted.copy(isPinned = it.isPinned)
                    writtenPins.add(it.isPinned)
                },
            )
        }
        // 第二次修改要等第一次落库完成，内存和数据库的先后始终一致
        assertTrue(session.state.value.isPinned)
        assertFalse(second.isCompleted)
        val streaming = session.update { it.updateCurrentMessages(listOf(partialReply())) }
        allowFirstSave.complete(Unit)
        first.join()
        second.join()
        assertEquals(listOf(true, false), writtenPins)
        assertFalse(persisted.isPinned)
        assertFalse(session.state.value.isPinned)
        assertEquals(streaming.messageNodes, session.state.value.messageNodes)
    }

    @Test
    fun `returning to a generating conversation retains reasoning and partial reply`() = runBlocking {
        val id = Uuid.random()
        val persisted = Conversation.ofId(id)
        val session = ConversationSession(id, persisted, this, FakeConversationStore(), {})
        session.initialize(load = { persisted })
        val streaming = session.update { it.updateCurrentMessages(listOf(partialReply())) }

        val otherId = Uuid.random()
        val other = ConversationSession(otherId, Conversation.ofId(otherId), this, FakeConversationStore(), {})
        other.initialize(load = { Conversation.ofId(otherId, assistantId = Uuid.random()) })

        // Android 重新创建 ViewModel、Web 重连及再次发送都会调用初始化。
        repeat(3) { session.initialize(load = { error("Must not reload an active session") }) }
        assertEquals(streaming, session.state.value)
        assertTrue(other.state.value.currentMessages.isEmpty())
    }

    @Test
    fun `concurrent initialization loads once without blocking another conversation`() = runBlocking {
        val id = Uuid.random()
        val initial = Conversation.ofId(id)
        val session = ConversationSession(id, initial, this, FakeConversationStore(), {})
        val loaded = CompletableDeferred<Conversation>()
        var loads = 0
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            session.initialize(load = {
                loads++
                loaded.await()
            })
        }
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            session.initialize(load = {
                loads++
                initial
            })
        }
        val otherId = Uuid.random()
        val other = ConversationSession(otherId, Conversation.ofId(otherId), this, FakeConversationStore(), {})
        other.initialize(load = { Conversation.ofId(otherId) })
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)

        val persisted = initial.updateCurrentMessages(listOf(UIMessage.user("history")))
        loaded.complete(persisted)
        first.join()
        second.join()
        assertEquals(1, loads)
        assertEquals(persisted, session.state.value)
    }

    @Test
    fun `updates are rejected until the conversation is loaded`() = runBlocking {
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), this, FakeConversationStore(), {})
        val loaded = CompletableDeferred<Conversation>()
        val loading = launch(start = CoroutineStart.UNDISPATCHED) {
            session.initialize(load = { loaded.await() })
        }
        // 在占位的空会话上修改再落库会覆盖掉数据库里的历史
        assertTrue(runCatching { session.update { it.updateCurrentMessages(listOf(partialReply())) } }
            .exceptionOrNull() is IllegalStateException)

        val persisted = Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("history")))
        loaded.complete(persisted)
        loading.join()
        assertEquals(persisted, session.state.value)
        session.update { it.copy(title = "edited") }
        assertEquals("edited", session.state.value.title)
    }

    @Test
    fun `cancelled initial load can be retried`() = runBlocking {
        val id = Uuid.random()
        val initial = Conversation.ofId(id)
        val session = ConversationSession(id, initial, this, FakeConversationStore(), {})
        val loading = launch(start = CoroutineStart.UNDISPATCHED) {
            session.initialize(load = { awaitCancellation() })
        }
        loading.cancel()
        loading.join()
        val persisted = initial.updateCurrentMessages(listOf(UIMessage.user("history")))
        session.initialize(load = { persisted })
        assertEquals(persisted, session.state.value)
    }

    @Test
    fun `flush writes the latest state and skips when nothing changed`() = runBlocking {
        val id = Uuid.random()
        val stored = Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("history")))
        val store = FakeConversationStore(stored)
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })

        session.flush()
        assertTrue(store.writes.isEmpty())

        session.update { it.copy(title = "first") }
        session.update { it.copy(title = "second") }
        session.flush()
        session.flush()
        assertEquals(1, store.writes.size)
        val (previous, current) = store.writes.single()
        // 文件回收按上次落库的状态和这次的差集计算
        assertSame(stored, previous)
        assertEquals("second", current.title)
    }

    @Test
    fun `a flush waiting for an earlier write still persists the newest state`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore(Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("a"))))
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })
        val allowWrite = CompletableDeferred<Unit>()
        store.beforeWrite = { allowWrite.await() }

        session.update { it.copy(title = "first") }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { session.flush() }
        session.update { it.copy(title = "second") }
        val second = launch(start = CoroutineStart.UNDISPATCHED) { session.flush() }
        allowWrite.complete(Unit)
        first.join()
        second.join()
        assertEquals(listOf("first", "second"), store.writes.map { it.second.title })
        assertEquals("second", store.persisted?.title)
    }

    @Test
    fun `column updates on a clean session do not leave a full write behind`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore(Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("a"))))
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })

        session.updateMetadata(transform = { it.copy(title = "generated") }, persist = {})
        session.flush()
        assertTrue(store.writes.isEmpty())

        // 有只改了内存的内容时，按列落库不能把它标记成已写入
        session.update { it.copy(chatSuggestions = listOf("next")) }
        session.updateMetadata(transform = { it.copy(isPinned = true) }, persist = {})
        session.flush()
        assertEquals(listOf("next"), store.writes.single().second.chatSuggestions)
    }

    @Test
    fun `new conversation is not written until it has content`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore()
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { null }, create = { Conversation.ofId(id, newConversation = true) })

        session.flush()
        assertTrue(store.writes.isEmpty())

        session.update { it.updateCurrentMessages(listOf(UIMessage.user("hello"))) }
        session.flush()
        assertNull(store.writes.single().first)
        session.update { it.copy(title = "named") }
        session.flush()
        assertEquals("hello", store.writes.last().first?.currentMessages?.single()?.toText())
    }

    @Test
    fun `replace waits for jobs and in-flight writes before swapping in a fresh conversation`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val stored = Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("a")))
        val store = FakeConversationStore(stored)
        val session = ConversationSession(id, Conversation.ofId(id), scope, store, {})
        try {
            session.initialize(load = { store.persisted })
            val generation = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    awaitCancellation()
                } finally {
                    session.update { it.updateCurrentMessages(it.currentMessages + partialReply()) }
                    session.finishGeneration()
                }
            }
            session.setJob(generation)
            val incarnation = session.incarnation
            val deletedSnapshots = mutableListOf<Conversation?>()

            session.replace(Conversation.ofId(id, newConversation = true), existsInDatabase = false) { previous ->
                deletedSnapshots.add(previous)
                store.persisted = null
            }

            assertTrue(generation.isCompleted)
            // 删库拿到的是生成收尾之后的内容，附件可以一起清理
            assertEquals(2, deletedSnapshots.single()?.currentMessages?.size)
            assertTrue(session.state.value.messageNodes.isEmpty())
            assertFalse(session.existsInDatabase)
            assertEquals(incarnation + 1, session.incarnation)

            session.update { it.updateCurrentMessages(listOf(UIMessage.user("fresh"))) }
            session.flush()
            assertNull(store.writes.last().first)
            assertEquals("fresh", store.persisted?.currentMessages?.single()?.toText())
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `metadata from before a replace is dropped even if it was waiting for the write lock`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore(Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("a"))))
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })
        val incarnation = session.incarnation
        val deleting = CompletableDeferred<Unit>()
        val allowDelete = CompletableDeferred<Unit>()

        val replacing = launch(start = CoroutineStart.UNDISPATCHED) {
            session.replace(Conversation.ofId(id), existsInDatabase = false) {
                deleting.complete(Unit)
                allowDelete.await()
                store.persisted = null
            }
        }
        deleting.await()
        // 删库还没完成时代次没变，锁外检查会放行；等锁之后必须在锁内发现会话已经换掉
        assertEquals(incarnation, session.incarnation)
        var written = true
        val titling = launch(start = CoroutineStart.UNDISPATCHED) {
            written = session.updateMetadata(
                transform = { it.copy(title = "stale title") },
                persist = { error("Must not persist into a deleted conversation") },
                expectedIncarnation = incarnation,
            )
        }
        allowDelete.complete(Unit)
        replacing.join()
        titling.join()

        assertFalse(written)
        assertEquals("", session.state.value.title)
        session.flush()
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun `replace waits for a load in progress so the old row cannot come back`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore()
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        val loaded = CompletableDeferred<Conversation>()
        val loading = launch(start = CoroutineStart.UNDISPATCHED) {
            session.initialize(load = { loaded.await() })
        }
        val replacing = launch(start = CoroutineStart.UNDISPATCHED) {
            session.replace(Conversation.ofId(id), existsInDatabase = false) {}
        }
        assertFalse(replacing.isCompleted)
        loaded.complete(Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("deleted history"))))
        loading.join()
        replacing.join()
        assertTrue(session.state.value.messageNodes.isEmpty())
        assertFalse(session.existsInDatabase)
    }

    @Test
    fun `idle eviction persists memory-only edits of a stored conversation`() = runTest {
        val id = Uuid.random()
        val store = FakeConversationStore(Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.user("a"))))
        var evicted = false
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, store, { evicted = true })
        session.initialize(load = { store.persisted })
        session.update { it.copy(title = "translated") }
        session.acquire()
        session.release()
        advanceTimeBy(6_000)
        runCurrent()
        assertTrue(evicted)
        assertEquals("translated", store.persisted?.title)
    }

    @Test
    fun `idle eviction does not create a conversation that was only opened`() = runTest {
        val id = Uuid.random()
        val store = FakeConversationStore()
        var evicted = false
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, store, { evicted = true })
        session.initialize(
            load = { null },
            create = { Conversation.ofId(id).updateCurrentMessages(listOf(UIMessage.assistant("preset greeting"))) },
        )
        session.update { it.copy(workspaceCwd = "/workspace/project") }
        session.acquire()
        session.release()
        advanceTimeBy(6_000)
        runCurrent()
        assertTrue(evicted)
        assertTrue(store.writes.isEmpty())
    }

    @Test
    fun `failed stream persists partial content for a recreated session`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore(Conversation.ofId(id))
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })
        val failure = IllegalStateException("connection lost")
        val result = runCatching {
            flow {
                emit(partialReply())
                throw failure
            }.onCompletion {
                session.finishGeneration()
            }.collect { message ->
                session.update { it.updateCurrentMessages(listOf(message)) }
            }
        }
        assertSame(failure, result.exceptionOrNull())
        val reopened = ConversationSession(id, Conversation.ofId(id), this, FakeConversationStore(), {})
        reopened.initialize(load = { store.persisted })
        val parts = reopened.state.value.currentMessages.single().parts
        assertEquals("thinking so far", (parts[0] as UIMessagePart.Reasoning).reasoning)
        assertNotNull((parts[0] as UIMessagePart.Reasoning).finishedAt)
        assertEquals(UIMessagePart.Text("partial reply"), parts[1])
        val tool = parts[2] as UIMessagePart.Tool
        assertEquals("edit_file", tool.toolName)
        assertEquals(listOf(UIMessagePart.Text("file updated")), tool.output)
    }

    @Test
    fun `cancelled generation waits for partial content to be persisted`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore(Conversation.ofId(id))
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })
        val saving = CompletableDeferred<Unit>()
        val allowSave = CompletableDeferred<Unit>()
        store.beforeWrite = {
            saving.complete(Unit)
            allowSave.await()
        }
        val generation = launch(start = CoroutineStart.UNDISPATCHED) {
            flow {
                emit(partialReply())
                awaitCancellation()
            }.onCompletion {
                session.finishGeneration()
            }.collect { message ->
                session.update { it.updateCurrentMessages(listOf(message)) }
            }
        }
        session.setJob(generation)
        generation.cancel()
        saving.await()
        assertFalse(generation.isCompleted)
        assertTrue(session.isInUse)
        allowSave.complete(Unit)
        generation.join()
        assertNull(session.getJob())
        val persisted = store.persisted!!
        assertEquals(session.state.value, persisted)
        assertEquals("partial reply", (persisted.currentMessages.single().parts[1] as UIMessagePart.Text).text)
        session.cleanup()
    }

    private fun partialReply() = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Reasoning("thinking so far", finishedAt = null),
            UIMessagePart.Text("partial reply"),
            UIMessagePart.Tool(
                toolCallId = "edit-1",
                toolName = "edit_file",
                input = "{}",
                output = listOf(UIMessagePart.Text("file updated")),
            ),
        ),
    )

    private suspend fun TestScope.pauseForApproval(
        store: FakeConversationStore = FakeConversationStore(),
        onGenerationFinished: (Uuid, Throwable?) -> Unit = { _, _ -> },
    ): Pair<ConversationSession, VoiceTurnHandle> {
        val initial = Conversation.ofId(Uuid.random())
        val session = ConversationSession(initial.id, initial, backgroundScope, store, {}, onGenerationFinished)
        session.initialize(load = { initial })
        val handle = session.enqueueVoiceTurn(listOf(UIMessagePart.Text("question")))
        val queued = (session.inbox.takeNext() as InboxTurn.Message).message
        val tool = UIMessagePart.Tool("first", "lookup", "{}", approvalState = ToolApprovalState.Pending)
        val reply = UIMessage.assistant("").copy(parts = listOf(tool))
        val user = UIMessage.user("question").copy(id = handle.turnId)
        val generation = CompletableDeferred<Unit>()
        session.setJob(generation, message = queued)
        session.update { it.updateCurrentMessages(listOf(user)) }
        session.publishReply(generation, Uuid.random(), reply)
        generation.complete(Unit)
        return session to handle
    }

    private fun TestScope.approve(
        session: ConversationSession,
        toolId: String,
        generationDone: MutableSharedFlow<Uuid> = MutableSharedFlow(),
        fromAssistant: Boolean = false,
        foreground: Boolean = true,
        resume: suspend () -> TurnResult,
    ) {
        session.launchToolApproval(
            toolId, ToolApprovalState.Approved, generationDone,
            hideFromFloatingOverlay = fromAssistant,
            appInForeground = { foreground },
            createJob = { _, block -> backgroundScope.launch(start = CoroutineStart.LAZY) { block() } },
            initialize = { check(session.isInitialized) },
            continueTurn = resume,
            onFailure = { throw it },
        )
    }

    private suspend fun TestScope.pauseDuringCheckpointSave(
        save: CompletableDeferred<Unit>,
        store: FakeConversationStore = FakeConversationStore(),
    ): Pair<ConversationSession, VoiceTurnHandle> {
        val (session, handle) = pauseForApproval(store)
        val saving = CompletableDeferred<Unit>()
        approve(session, "first") {
            val node = session.state.value.messageNodes.last()
            val first = node.currentMessage.getTools().single()
            assertEquals(ToolApprovalState.Approved, first.approvalState)
            val executed = first.copy(output = listOf(UIMessagePart.Text("result")))
            val job = currentCoroutineContext().job
            session.publishReply(job, node.id, node.currentMessage.copy(parts = listOf(executed)))
            session.update { checkNotNull(it.insertContextCheckpoint(node.id, "summary")) }
            session.replyMessageId.value = null
            val second = first.copy(toolCallId = "second", approvalState = ToolApprovalState.Pending)
            val reply = UIMessage.assistant("").copy(parts = listOf(second))
            session.publishReply(job, Uuid.random(), reply)
            store.beforeWrite = {
                saving.complete(Unit)
                save.await()
            }
            session.finishGeneration()
            TurnResult.Finished(AgentFinishReason.AwaitingApproval(setOf("second")))
        }
        runCurrent()
        assertTrue(saving.isCompleted)
        assertTrue(session.state.value.currentMessages.dropLast(1).last().isContextCheckpoint)
        assertEquals("second", session.state.value.pendingToolCalls.single().toolCallId)
        assertSame(handle.completion, session.assistantTurn?.reply)
        return session to handle
    }

    @Test
    fun `interrupt during checkpoint reply save cancels only the owned tool and admits the next voice turn`() = runTest {
        val save = CompletableDeferred<Unit>()
        val store = FakeConversationStore()
        val (session, handle) = pauseDuringCheckpointSave(save, store)
        val node = session.state.value.messageNodes.last()
        val alternate = node.currentMessage.copy(id = Uuid.random())
        session.update {
            it.copy(messageNodes = it.messageNodes.dropLast(1) + node.copy(messages = node.messages + alternate))
        }

        session.cancelFromAssistant { error("already dispatched") }
        save.complete(Unit)
        runCurrent()
        assertTrue(handle.completion.isCancelled)
        assertTrue(session.state.value.pendingToolCalls.isEmpty())
        val saved = checkNotNull(store.persisted).messageNodes.last()
        assertEquals(session.state.value.messageNodes.last(), saved)
        val output = saved.currentMessage.getTools().single().output.single() as UIMessagePart.Text
        assertTrue(output.text.contains("cancelled"))
        assertEquals(alternate, saved.messages.last())
        session.checkVoiceAdmission { "next turn blocked: $it" }
        val next = session.enqueueVoiceTurn(listOf(UIMessagePart.Text("next")))
        assertEquals(next.turnId, (session.inbox.takeNext() as InboxTurn.Message).message.id)
    }

    @Test
    fun `late approval after stop cannot revive a checkpoint reply while its save is suspended`() = runTest {
        val save = CompletableDeferred<Unit>()
        val store = FakeConversationStore()
        val (session, handle) = pauseDuringCheckpointSave(save, store)
        val publisher = checkNotNull(session.getJob())
        var resumed = false

        session.cancelFromAssistant { error("already dispatched") }
        approve(session, "second") {
            resumed = true
            TurnResult.Finished(AgentFinishReason.Completed)
        }
        val jobAfterApproval = session.getJob()
        val cancelledBeforeSave = handle.completion.isCancelled
        val pendingBeforeSave = session.state.value.pendingToolCalls
        save.complete(Unit)
        runCurrent()

        assertFalse(resumed)
        assertSame(publisher, jobAfterApproval)
        assertTrue(cancelledBeforeSave)
        assertTrue(pendingBeforeSave.isEmpty())
        assertTrue(handle.completion.isCancelled)
        assertNull(session.assistantTurn)
        assertTrue(session.canStartNextTurn)
        val saved = checkNotNull(store.persisted).currentMessages.last().getTools().single()
        assertEquals("second", saved.toolCallId)
        assertFalse(saved.isPending)
        assertTrue((saved.output.single() as UIMessagePart.Text).text.contains("cancelled"))
        session.checkVoiceAdmission { "next turn blocked: $it" }
        val next = session.enqueueVoiceTurn(listOf(UIMessagePart.Text("next")))
        assertEquals(next.turnId, (session.inbox.takeNext() as InboxTurn.Message).message.id)
    }

    @Test
    fun `cancelled checkpoint publisher rejects an approval even before job completion`() = runTest {
        val save = CompletableDeferred<Unit>()
        val (session, handle) = pauseDuringCheckpointSave(save)
        val publisher = checkNotNull(session.getJob())
        publisher.cancel()
        approve(session, "second") { error("cancelled publisher must not resume") }
        assertSame(publisher, session.getJob())
        save.complete(Unit)
        runCurrent()
        assertTrue(handle.completion.isCancelled)
        assertTrue(session.canStartNextTurn)
    }

    @Test
    fun `withdrawing an unstarted approval keeps the cancelled publisher in its slot until saved`() = runTest {
        val save = CompletableDeferred<Unit>()
        val (session, handle) = pauseDuringCheckpointSave(save)
        val publisher = checkNotNull(session.getJob())
        approve(session, "second") { error("withdrawn approval must not run") }
        session.cancelFromAssistant { error("already dispatched") }
        runCurrent()
        assertTrue(handle.completion.isCancelled)
        assertTrue(publisher.isCancelled)
        assertSame(publisher, session.getJob())
        assertFalse(session.canStartNextTurn)
        save.complete(Unit)
        runCurrent()
        assertNull(session.assistantTurn)
        assertTrue(session.canStartNextTurn)
    }

    @Test
    fun `early approval of checkpoint reply waits for its save and continues the same voice turn`() = runTest {
        val save = CompletableDeferred<Unit>()
        val (session, handle) = pauseDuringCheckpointSave(save)
        val previous = checkNotNull(session.getJob())
        approve(session, "second") {
            assertSame(handle.completion, session.assistantTurn?.reply)
            val node = session.state.value.messageNodes.last()
            assertEquals(ToolApprovalState.Approved, node.currentMessage.getTools().single().approvalState)
            session.update { it.upsertMessage(node.id, UIMessage.assistant("done").copy(id = node.currentMessage.id)) }
            TurnResult.Finished(AgentFinishReason.Completed)
        }
        runCurrent()
        assertTrue(checkNotNull(session.getJob()) !== previous)
        assertEquals("second", session.state.value.pendingToolCalls.single().toolCallId)
        save.complete(Unit)
        runCurrent()
        assertTrue(handle.completion.isCompleted)
        assertEquals("done", handle.completion.await())
        assertNull(session.assistantTurn)
    }

    @Test
    fun `switching replies withdraws queued approval without cancelling compression or the replacement`() = runTest {
        val (session, handle) = pauseForApproval()
        val compression = CompletableDeferred<Unit>()
        session.setJob(compression, activity = SessionActivity.Compressing)
        approve(session, "first") { error("withdrawn approval must not run") }
        val approval = checkNotNull(session.getJob())
        assertTrue(approval !== compression && approval.isActive)
        assertNull(session.backgroundTrackableJob.value)
        // Switch before the waiter even enters its body. The same tool ID is not the same reply.
        val alternate = session.state.value.currentMessages.last().copy(id = Uuid.random())
        session.update { it.upsertMessage(it.messageNodes.last().id, alternate) }
        assertTrue(handle.completion.isCancelled)
        assertNull(session.assistantTurn)
        session.cancelFromAssistant { error("already dispatched") }
        runCurrent()
        assertTrue(approval.isCancelled)
        assertTrue(compression.isActive)
        assertSame(compression, session.getJob())
        assertSame(compression, session.backgroundTrackableJob.value)
        assertTrue(compression.complete(Unit))
        runCurrent()
        assertNull(session.getJob())
        assertEquals(alternate, session.state.value.currentMessages.last())
        assertEquals("first", session.state.value.pendingToolCalls.single().toolCallId)
        val withdrawn = session.state.value.messageNodes.last().messages.first()
        assertFalse(withdrawn.getTools().single().isPending)
    }

    @Test
    fun `switching to another pending reply during compression only cancels the old waiter`() = runTest {
        val (session, handle) = pauseForApproval()
        val tool = session.state.value.pendingToolCalls.single()

        val compression = CompletableDeferred<Unit>()
        session.setJob(compression, activity = SessionActivity.Compressing)
        assertTrue(handle.completion.isActive)
        val alternate = UIMessage.assistant("").copy(parts = listOf(tool.copy(toolCallId = "second")))
        session.update { it.upsertMessage(it.messageNodes.last().id, alternate) }
        assertTrue(handle.completion.isCancelled)
        assertNull(session.assistantTurn)
        assertEquals("second", session.state.value.pendingToolCalls.single().toolCallId)
        assertTrue(compression.isActive)
        compression.complete(Unit)
    }

    @Test
    fun `stop does not resume queued approval when predecessor cancels immediately`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), scope, FakeConversationStore(), {})
        try {
            var saved = false
            val first = scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
            session.setJob(first)
            val second = scope.launch(start = CoroutineStart.LAZY) {
                afterPreviousGeneration(first) { saved = true }
            }
            session.setJob(second, cancelPrevious = false)
            session.cancelJobs().forEach { it.join() }
            assertFalse(saved)
            assertTrue(first.isCancelled)
            assertTrue(second.isCancelled)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `queued approvals preserve a decision while its save is suspended`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val completions = mutableListOf<Throwable?>()
        val session = ConversationSession(
            id,
            Conversation.ofId(id),
            scope,
            FakeConversationStore(),
            {},
            { _, cause -> completions.add(cause) }
        )
        try {
            val save = CompletableDeferred<Unit>()
            val decisions = mutableListOf<String>()
            val first = scope.launch(start = CoroutineStart.LAZY) {
                afterPreviousGeneration(null) {
                    save.await()
                    decisions.add("A")
                }
            }
            session.setJob(first, cancelPrevious = false)
            val second = scope.launch(start = CoroutineStart.LAZY) {
                afterPreviousGeneration(first) { decisions.add("B") }
            }
            session.setJob(second, cancelPrevious = false)
            assertTrue(first.isActive)
            assertTrue(decisions.isEmpty())
            save.complete(Unit)
            second.join()
            assertEquals(listOf("A", "B"), decisions)
            assertEquals(listOf<Throwable?>(null), completions)
            assertNull(session.getJob())
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `stopping queued approvals waits for all predecessors to stop`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), scope, FakeConversationStore(), {})
        try {
            val cleanup = CompletableDeferred<Unit>()
            val first = scope.launch(start = CoroutineStart.LAZY) {
                afterPreviousGeneration(null) {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { cleanup.await() }
                    }
                }
            }
            session.setJob(first, cancelPrevious = false)
            val second = scope.launch(start = CoroutineStart.LAZY) {
                afterPreviousGeneration(first) { error("Must not execute") }
            }
            session.setJob(second, cancelPrevious = false)
            val third = scope.launch(start = CoroutineStart.LAZY) {
                afterPreviousGeneration(second) { error("Must not execute") }
            }
            session.setJob(third, cancelPrevious = false)
            val stopped = session.cancelJobs()
            assertTrue(first.isCancelled)
            assertTrue(second.isCancelled)
            assertFalse(third.isCompleted)
            cleanup.complete(Unit)
            stopped.forEach { it.join() }
            assertTrue(third.isCompleted)
            assertTrue(first.isCompleted)
            assertTrue(second.isCompleted)
            assertNull(session.getJob())
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `replaced job finishing late cannot clear successor or advance queue`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val completions = mutableListOf<Throwable?>()
        val id = Uuid.random()
        val session = ConversationSession(
            id,
            Conversation.ofId(id),
            scope,
            FakeConversationStore(),
            {},
            { _, cause -> completions.add(cause) }
        )
        try {
            val releaseOld = CompletableDeferred<Unit>()
            val releaseNew = CompletableDeferred<Unit>()
            val old = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { releaseOld.await() }
                }
            }
            session.setJob(old)
            val successor = scope.launch(start = CoroutineStart.LAZY) { releaseNew.await() }
            session.setJob(successor)

            releaseOld.complete(Unit)
            old.join()
            assertSame(successor, session.getJob())
            assertTrue(completions.isEmpty())

            releaseNew.complete(Unit)
            successor.join()
            assertNull(session.getJob())
            assertEquals(listOf<Throwable?>(null), completions)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `instant completion does not leave a stale generation job`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), scope, FakeConversationStore(), {})
        try {
            session.setJob(scope.launch(start = CoroutineStart.LAZY) {})
            assertNull(session.getJob())
            assertFalse(session.isGenerating)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `generation start time is recorded before the job runs`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), scope, FakeConversationStore(), {})
        try {
            var seenByJob: Long? = null
            // 立刻失败的任务报错时，开始时间必须已经记下，否则这次的错误会被当成上一轮的
            session.setJob(scope.launch(start = CoroutineStart.LAZY) { seenByJob = session.generationStartedAt.value })
            assertNotNull(seenByJob)
            assertTrue(seenByJob!! <= System.currentTimeMillis())
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `pending messages retain session even when queue is paused and page has no references`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), scope, FakeConversationStore(), {})
        try {
            assertFalse(session.isInUse)
            session.inbox.enqueue(listOf(UIMessagePart.Text("next")))
            session.inbox.pause()
            assertTrue(session.isInUse)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `steer gate follows generating activity and closes on compression cancel and cleanup`() = runTest {
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, FakeConversationStore(), {})
        val job = backgroundScope.launch { awaitCancellation() }
        try {
            session.setJob(job, activity = SessionActivity.Generating)
            assertTrue(session.steerGateOpen.value)
            session.setActivity(SessionActivity.Compressing)
            assertFalse(session.steerGateOpen.value)
            session.setActivity(SessionActivity.Generating)
            assertTrue(session.steerGateOpen.value)
            session.cancelJobs()
            assertFalse(session.steerGateOpen.value)
            assertTrue(job.isCancelled)
        } finally {
            session.cleanup()
        }
        job.cancel()
        runCurrent()
        assertFalse(session.steerGateOpen.value)

        val otherJob = backgroundScope.launch { awaitCancellation() }
        val thirdJob = backgroundScope.launch { awaitCancellation() }
        try {
            session.setJob(otherJob, activity = SessionActivity.Compressing)
            assertFalse(session.steerGateOpen.value)
            session.setJob(thirdJob, activity = SessionActivity.Generating)
            assertTrue(session.steerGateOpen.value)
            session.cleanup()
            assertFalse(session.steerGateOpen.value)
        } finally {
            otherJob.cancel()
            thirdJob.cancel()
            runCurrent()
        }
    }

    @Test
    fun `voice turn keeps explicit queue hint for panel display`() = runTest {
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, FakeConversationStore(), {})
        val parts = listOf(UIMessagePart.Text("voice turn"))
        val handle = session.enqueueVoiceTurn(parts, queueHint = QueueHint.VOICE_TURN_REQUIRED)
        try {
            val queued = session.inbox.state.value.messages.single()
            assertEquals(handle.turnId, queued.id)
            assertEquals(QueueHint.VOICE_TURN_REQUIRED, queued.queueHint)
        } finally {
            session.cancelFromAssistant {}
            session.cleanup()
        }
    }

    private suspend fun TestScope.ordinaryApproval(): ConversationSession {
        val tool = UIMessagePart.Tool("old", "lookup", "{}", approvalState = ToolApprovalState.Pending)
        val initial = Conversation.ofId(Uuid.random()).updateCurrentMessages(
            listOf(UIMessage.user("earlier"), UIMessage.assistant("").copy(parts = listOf(tool))),
        )
        val session = ConversationSession(initial.id, initial, backgroundScope, FakeConversationStore(), {})
        session.initialize(load = { initial })
        return session
    }

    @Test
    fun `leaving hands a running reply over to the conversation`() = runTest {
        val initial = Conversation.ofId(Uuid.random())
        val session = ConversationSession(initial.id, initial, backgroundScope, FakeConversationStore(), {})
        session.initialize(load = { initial })
        val handle = session.enqueueVoiceTurn(listOf(UIMessagePart.Text("question")))
        val queued = (session.inbox.takeNext() as InboxTurn.Message).message
        val job = CompletableDeferred<Unit>()
        session.setJob(job, message = queued)
        val reply = UIMessage.assistant("part")
        val nodeId = Uuid.random()
        session.update { it.updateCurrentMessages(listOf(UIMessage.user("question").copy(id = queued.id))) }
        session.publishReply(job, nodeId, reply)
        assertNull(session.backgroundTrackableJob.value)

        session.releaseAssistantOwnership()

        assertSame(job, session.getJob())
        assertTrue(job.isActive)
        assertSame(job, session.backgroundTrackableJob.value)
        assertNull(session.assistantTurn)
        assertTrue(handle.completion.isCompleted)
        assertNull(handle.completion.await())
        // 普通回合切换分支时不取消生成，切走后的回复也继续写回原来的节点
        val alternate = UIMessage.assistant("other branch")
        session.update { it.upsertMessage(nodeId, alternate) }
        session.publishReply(job, nodeId, reply.copy(parts = listOf(UIMessagePart.Text("part two"))))
        assertTrue(job.isActive)
        val node = session.state.value.messageNodes.last()
        assertEquals(listOf("part two", "other branch"), node.messages.map { it.toText() })
        job.complete(Unit)
        runCurrent()
        assertNull(session.getJob())
        assertNull(session.backgroundTrackableJob.value)
    }

    @Test
    fun `leaving keeps a pending approval and the approved reply runs as an ordinary turn`() = runTest {
        val (session, _) = pauseForApproval()
        session.releaseAssistantOwnership()
        assertNull(session.assistantTurn)
        assertEquals("first", session.state.value.pendingToolCalls.single().toolCallId)

        val generationDone = MutableSharedFlow<Uuid>(replay = 1)
        val result = CompletableDeferred<TurnResult>()
        approve(session, "first", generationDone) { result.await() }
        runCurrent()
        assertNotNull(session.getJob())
        assertSame(session.getJob(), session.backgroundTrackableJob.value)
        assertTrue(session.state.value.pendingToolCalls.isEmpty())
        result.complete(TurnResult.Finished(AgentFinishReason.Completed))
        runCurrent()
        assertNull(session.getJob())
        assertEquals(listOf(session.id), generationDone.replayCache)
    }

    @Test
    fun `leaving right after an approval does not lose the decision`() = runTest {
        val save = CompletableDeferred<Unit>()
        val (session, _) = pauseDuringCheckpointSave(save)
        val generationDone = MutableSharedFlow<Uuid>(replay = 1)
        val result = CompletableDeferred<TurnResult>()
        // 上一段还在落库，批准只排在后面，还没有写进会话
        approve(session, "second", generationDone) { result.await() }
        assertEquals("second", session.state.value.pendingToolCalls.single().toolCallId)

        session.releaseAssistantOwnership()
        save.complete(Unit)
        runCurrent()

        assertTrue(session.state.value.pendingToolCalls.isEmpty())
        assertNotNull(session.getJob())
        assertSame(session.getJob(), session.backgroundTrackableJob.value)
        result.complete(TurnResult.Finished(AgentFinishReason.Completed))
        runCurrent()
        assertNull(session.getJob())
        assertEquals(listOf(session.id), generationDone.replayCache)
    }

    @Test
    fun `leaving while an approval is being saved still continues the reply`() = runTest {
        val store = FakeConversationStore()
        val (session, _) = pauseForApproval(store)
        val saving = CompletableDeferred<Unit>()
        val save = CompletableDeferred<Unit>()
        store.beforeWrite = {
            saving.complete(Unit)
            save.await()
        }
        var resumed = false
        approve(session, "first") {
            resumed = true
            TurnResult.Finished(AgentFinishReason.Completed)
        }
        runCurrent()
        assertTrue(saving.isCompleted)
        assertFalse(resumed)

        session.releaseAssistantOwnership()
        save.complete(Unit)
        runCurrent()
        assertTrue(resumed)
        assertNull(session.getJob())
    }

    @Test
    fun `leaving after a cancel neither revives nor shows the turn that is still saving`() = runTest {
        val save = CompletableDeferred<Unit>()
        val (session, handle) = pauseDuringCheckpointSave(save)
        val publisher = checkNotNull(session.getJob())
        val beforeCancel = session.state.value
        session.cancelFromAssistant { error("already dispatched") }

        session.releaseAssistantOwnership()

        // 收尾的任务手里还可能是取消前的内容，写回来也不能让提问复活
        session.update { beforeCancel }
        assertTrue(session.state.value.pendingToolCalls.isEmpty())
        assertSame(publisher, session.getJob())
        assertNull(session.backgroundTrackableJob.value)
        assertTrue(handle.completion.isCancelled)
        approve(session, "second") { error("cancelled reply must not resume") }
        save.complete(Unit)
        runCurrent()
        assertNull(session.assistantTurn)
        assertNull(session.getJob())
        val tool = session.state.value.currentMessages.last().getTools().single()
        assertTrue((tool.output.single() as UIMessagePart.Text).text.contains("cancelled"))
    }

    @Test
    fun `leaving does not take a withdrawn reply away from the turn that is still saving it`() = runTest {
        val save = CompletableDeferred<Unit>()
        val (session, handle) = pauseDuringCheckpointSave(save)
        val publisher = checkNotNull(session.getJob())
        approve(session, "second") { error("withdrawn approval must not run") }
        // 切换分支先取消排在后面的批准，它退出时才轮到还在落库的任务
        val alternate = UIMessage.assistant("other branch")
        session.update { it.upsertMessage(it.messageNodes.last().id, alternate) }
        assertTrue(handle.completion.isCancelled)
        assertTrue(publisher.isActive)

        session.releaseAssistantOwnership()
        val current = session.state.value
        session.publishReply(publisher, Uuid.random(), UIMessage.assistant("late"))
        assertEquals(current, session.state.value)
        runCurrent()
        assertTrue(publisher.isCancelled)
        assertSame(publisher, session.getJob())
        assertNull(session.backgroundTrackableJob.value)
        save.complete(Unit)
        runCurrent()
        assertNull(session.getJob())
    }

    @Test
    fun `a cancelled voice reply is not announced as an ordinary one`() = runTest {
        for (deleteReply in listOf(false, true)) {
            val initial = Conversation.ofId(Uuid.random())
            val session = ConversationSession(initial.id, initial, backgroundScope, FakeConversationStore(), {})
            session.initialize(load = { initial })
            session.enqueueVoiceTurn(listOf(UIMessagePart.Text("question")))
            val queued = (session.inbox.takeNext() as InboxTurn.Message).message
            val generationDone = MutableSharedFlow<Uuid>(replay = 1)
            val job = backgroundScope.launch {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        val result = TurnResult.Finished(AgentFinishReason.Completed)
                        session.deliverTurnResult(queued, result, generationDone) { true }
                    }
                }
            }
            session.setJob(job, message = queued)
            runCurrent()
            session.update { it.updateCurrentMessages(listOf(UIMessage.user("question").copy(id = queued.id))) }
            session.publishReply(job, Uuid.random(), UIMessage.assistant("partial"))
            if (deleteReply) {
                session.update { it.copy(messageNodes = it.messageNodes.take(1)) }
            } else {
                session.cancelFromAssistant { error("already dispatched") }
            }
            session.releaseAssistantOwnership()
            runCurrent()
            assertTrue(job.isCompleted)
            assertTrue(generationDone.replayCache.isEmpty())
        }
    }

    @Test
    fun `a chat page voice reply goes to its waiter only`() = runTest {
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, FakeConversationStore(), {})
        val handle = session.enqueueVoiceTurn(listOf(UIMessagePart.Text("question")), assistantOwned = false)
        val queued = (session.inbox.takeNext() as InboxTurn.Message).message
        session.setJob(backgroundScope.launch { awaitCancellation() }, message = queued)
        val generationDone = MutableSharedFlow<Uuid>(replay = 1)
        session.deliverTurnResult(queued, TurnResult.Finished(AgentFinishReason.Completed), generationDone) { true }
        assertEquals("", handle.completion.await())
        assertTrue(generationDone.replayCache.isEmpty())
    }

    @Test
    fun `an approval continues the own turn even though its waiter already failed`() = runTest {
        val (session, _) = pauseForApproval()
        checkNotNull(session.assistantTurn?.reply).completeExceptionally(IllegalStateException("earlier task failed"))
        val generationDone = MutableSharedFlow<Uuid>(replay = 1)
        var resumed = false
        approve(session, "first", generationDone) {
            resumed = true
            TurnResult.Finished(AgentFinishReason.Completed)
        }
        runCurrent()
        assertTrue(resumed)
        assertTrue(generationDone.replayCache.isEmpty())
        assertNull(session.assistantTurn)
    }

    @Test
    fun `ending the assistant while its question is open lets the queue move on`() = runTest {
        val finished = mutableListOf<Throwable?>()
        val (session, handle) = pauseForApproval(onGenerationFinished = { _, cause -> finished.add(cause) })
        finished.clear()
        assertTrue(session.cancelFromAssistant { error("nothing is queued") })
        assertTrue(finished.single() is CancellationException)
        assertTrue(handle.completion.isCancelled)
        assertTrue(session.state.value.pendingToolCalls.isEmpty())
        assertFalse(session.cancelFromAssistant { error("nothing is queued") })
    }

    @Test
    fun `a turn that ends without a result releases its waiter`() = runTest {
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), backgroundScope, FakeConversationStore(), {})
        val handle = session.enqueueVoiceTurn(listOf(UIMessagePart.Text("question")))
        val job = CompletableDeferred<Unit>()
        session.setJob(job, message = (session.inbox.takeNext() as InboxTurn.Message).message)
        job.complete(Unit)
        runCurrent()
        assertTrue(handle.completion.isCancelled)
        assertNull(session.assistantTurn)
    }

    @Test
    fun `an earlier task approved in the assistant stays with it until the assistant leaves`() = runTest {
        val session = ordinaryApproval()
        val generationDone = MutableSharedFlow<Uuid>(replay = 1)
        val result = CompletableDeferred<TurnResult>()
        approve(session, "old", generationDone, fromAssistant = true, foreground = false) { result.await() }
        runCurrent()
        val task = checkNotNull(session.getJob())
        assertNull(session.assistantTurn)
        assertNull(session.backgroundTrackableJob.value)

        session.releaseAssistantOwnership()
        assertSame(task, session.getJob())
        assertTrue(task.isActive)
        assertSame(task, session.backgroundTrackableJob.value)
        // 它不是语音回合，应用在后台时照样通知聊天页
        result.complete(TurnResult.Finished(AgentFinishReason.Completed))
        runCurrent()
        assertEquals(listOf(session.id), generationDone.replayCache)
    }

    @Test
    fun `a reply regenerated after stopping a handed off turn is not voice`() = runTest {
        val (session, _) = pauseForApproval()
        approve(session, "first") { awaitCancellation() }
        runCurrent()
        session.releaseAssistantOwnership()
        session.cancelJobs()
        runCurrent()
        assertNull(session.getJob())
        val result = TurnResult.Finished(AgentFinishReason.AwaitingApproval(setOf("lookup")))
        assertFalse(session.consumeHandedOffVoiceDelivery(null, result))
    }

    @Test
    fun `leaving does not show an approved task that was already stopped`() = runTest {
        val session = ordinaryApproval()
        val drained = CompletableDeferred<Unit>()
        approve(session, "old", fromAssistant = true) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { drained.await() }
            }
        }
        runCurrent()
        val task = checkNotNull(session.getJob())
        session.cancelJobs()

        session.releaseAssistantOwnership()
        assertSame(task, session.getJob())
        assertNull(session.backgroundTrackableJob.value)
        drained.complete(Unit)
        runCurrent()
        assertNull(session.getJob())
    }

    @Test
    fun `only a live task outside the assistant turn counts as ordinary`() = runTest {
        val (session, _) = pauseForApproval()
        val owner = checkNotNull(session.assistantTurn)
        assertNull(session.ordinaryTask)
        val compression = CompletableDeferred<Unit>()
        session.setJob(compression, activity = SessionActivity.Compressing)
        assertEquals(SessionActivity.Compressing, session.ordinaryTask)
        approve(session, "first") { awaitCancellation() }
        assertNull(session.ordinaryTask)
        // 压缩也占着没有归属的任务槽，不能当成这一轮已经移交
        assertFalse(session.isHandedOff(owner))
        compression.complete(Unit)
        runCurrent()
        assertNotNull(session.getJob())
        assertNull(session.ordinaryTask)

        session.releaseAssistantOwnership()
        assertTrue(session.isHandedOff(owner))
        assertEquals(SessionActivity.Generating, session.ordinaryTask)
        val task = checkNotNull(session.getJob())
        task.cancel()
        assertNull(session.ordinaryTask)
        runCurrent()
        assertNull(session.getJob())
        assertNull(session.ordinaryTask)
    }

    @Test
    fun `leaving after one of two approvals announces the pause like an ordinary turn`() = runTest {
        for ((assistantOwned, leave) in listOf(true to true, true to false, false to false)) {
            val initial = Conversation.ofId(Uuid.random())
            val session = ConversationSession(initial.id, initial, backgroundScope, FakeConversationStore(), {})
            session.initialize(load = { initial })
            session.enqueueVoiceTurn(listOf(UIMessagePart.Text("question")), assistantOwned)
            val queued = (session.inbox.takeNext() as InboxTurn.Message).message
            val job = CompletableDeferred<Unit>()
            session.setJob(job, message = queued)
            session.update { it.updateCurrentMessages(listOf(UIMessage.user("question").copy(id = queued.id))) }
            val tools = listOf("first", "second").map {
                UIMessagePart.Tool(it, "lookup", "{}", approvalState = ToolApprovalState.Pending)
            }
            session.publishReply(job, Uuid.random(), UIMessage.assistant("").copy(parts = tools))
            val generationDone = MutableSharedFlow<Uuid>(replay = 1)
            approve(session, "first", generationDone) { error("second is still pending") }

            if (leave) session.releaseAssistantOwnership()
            job.complete(Unit)
            runCurrent()
            assertEquals("second", session.state.value.pendingToolCalls.single().toolCallId)
            assertEquals(!assistantOwned || leave, generationDone.replayCache == listOf(session.id))
        }
    }
}
