package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.fork
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import kotlin.uuid.Uuid

class ForkPersistenceTest {
    private val first = "file:///upload/a.png"
    private val second = "file:///upload/b.png"
    private val message = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Image(first), UIMessagePart.Image(second), UIMessagePart.Image(first)),
    )
    private val source = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(message.toMessageNode()))

    @Test
    fun `a failed copy leaves no fork and removes the copies already made`() = runTest {
        val inserted = mutableListOf<Conversation>()
        val discarded = mutableListOf<String>()

        val error = runCatching {
            persistFork(
                buildFork = { copy -> source.fork(message.id, emptySet(), copy) },
                copyFile = { url -> if (url == second) throw IOException("disk full") else "$url.copy" },
                insert = { inserted += it },
                deleteCopies = { discarded += it },
            )
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertTrue(inserted.isEmpty())
        assertEquals(listOf("$first.copy"), discarded)
    }

    @Test
    fun `a failed insert removes every copy`() = runTest {
        val discarded = mutableListOf<String>()

        try {
            persistFork(
                buildFork = { copy -> source.fork(message.id, emptySet(), copy) },
                copyFile = { "$it.copy" },
                insert = { throw IllegalStateException("database closed") },
                deleteCopies = { discarded += it },
            )
            fail("The insert failure must reach the caller")
        } catch (_: IllegalStateException) {
        }

        assertEquals(listOf("$first.copy", "$second.copy"), discarded)
    }

    @Test
    fun `cleanup after a failed insert never touches a missing source file kept by reference`() = runTest {
        val discarded = mutableListOf<String>()

        runCatching {
            persistFork(
                buildFork = { copy -> source.fork(message.id, emptySet(), copy) },
                // 源文件已经不在时原样保留引用，它仍属于源会话
                copyFile = { url -> if (url == first) url else "$url.copy" },
                insert = { throw IllegalStateException("database closed") },
                deleteCopies = { discarded += it },
            )
        }

        assertEquals(listOf("$second.copy"), discarded)
    }

    @Test
    fun `cancelling during the copy stops before the next file and removes what was copied`() = runTest {
        val copied = mutableListOf<String>()
        val discarded = mutableListOf<String>()
        lateinit var forking: Job
        forking = launch {
            persistFork(
                buildFork = { copy -> source.fork(message.id, emptySet(), copy) },
                copyFile = { url ->
                    copied += url
                    forking.cancel()
                    "$url.copy"
                },
                insert = { fail("Must not insert after cancellation") },
                deleteCopies = { discarded += it },
            )
        }
        forking.join()

        assertEquals(listOf(first), copied)
        assertEquals(listOf("$first.copy"), discarded)
    }

    @Test
    fun `cancelling while the insert commits keeps the copies the fork refers to`() = runTest {
        val insertStarted = CompletableDeferred<Unit>()
        val allowCommit = CompletableDeferred<Unit>()
        val committed = mutableListOf<Conversation>()
        val discarded = mutableListOf<String>()
        val forking = launch {
            persistFork(
                buildFork = { copy -> source.fork(message.id, emptySet(), copy) },
                copyFile = { "$it.copy" },
                insert = { fork ->
                    // 和 Room 一样：等待提交的调用方被取消时立刻抛出，事务在别处照样提交
                    val transaction = backgroundScope.async {
                        allowCommit.await()
                        committed += fork
                    }
                    insertStarted.complete(Unit)
                    transaction.await()
                },
                deleteCopies = { discarded += it },
            )
        }
        insertStarted.await()
        forking.cancel()
        allowCommit.complete(Unit)
        forking.join()

        assertEquals(1, committed.size)
        assertTrue("Files of a committed fork must not be deleted", discarded.isEmpty())
    }

    @Test
    fun `a failure after the fork is saved is reported once and the fork is still returned`() = runTest {
        val inserted = mutableListOf<Conversation>()
        val failures = mutableListOf<Throwable>()

        val fork = persistFork(
            buildFork = { copy -> source.fork(message.id, emptySet(), copy) },
            copyFile = { "$it.copy" },
            insert = { inserted += it },
            deleteCopies = { fail("The saved fork refers to these files") },
            afterInsert = { throw IllegalStateException("disk full") },
            onAfterInsertFailure = { failures += it },
        )

        assertEquals(listOf(fork), inserted)
        assertEquals(1, failures.size)
    }

    @Test
    fun `cancellation thrown after the fork is saved still propagates`() = runTest {
        val error = runCatching {
            persistFork(
                buildFork = { copy -> source.fork(message.id, emptySet(), copy) },
                copyFile = { "$it.copy" },
                insert = {},
                deleteCopies = { fail("The saved fork refers to these files") },
                afterInsert = { throw CancellationException("stopped") },
                onAfterInsertFailure = { fail("Cancellation is not a failure") },
            )
        }.exceptionOrNull()

        assertTrue(error is CancellationException)
    }

    @Test
    fun `each file is copied once and the fork is persisted`() = runTest {
        val copied = mutableListOf<String>()
        val inserted = mutableListOf<Conversation>()

        val fork = persistFork(
            buildFork = { copy -> source.fork(message.id, emptySet(), copy) },
            copyFile = { url ->
                copied += url
                "$url.copy"
            },
            insert = { inserted += it },
            deleteCopies = { fail("Nothing to clean up") },
        )

        assertEquals(listOf(first, second), copied)
        assertEquals(listOf(fork), inserted)
        assertEquals(
            listOf("$first.copy", "$second.copy", "$first.copy"),
            fork!!.currentMessages.single().parts.map { (it as UIMessagePart.Image).url },
        )
    }

    @Test
    fun `missing message neither copies nor inserts`() = runTest {
        val fork = persistFork(
            buildFork = { copy -> source.fork(Uuid.random(), emptySet(), copy) },
            copyFile = {
                fail("Must not copy")
                it
            },
            insert = { fail("Must not insert") },
            deleteCopies = { fail("Nothing to clean up") },
        )

        assertNull(fork)
    }
}
