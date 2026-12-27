package me.rerere.rikkahub.data.sync.importer

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.uuid.Uuid

class ImportedAttachmentsTest {
    private val deleted = mutableListOf<String>()

    private fun conversationWith(vararg urls: String) = Conversation(
        assistantId = Uuid.random(),
        messageNodes = listOf(
            UIMessage(role = MessageRole.USER, parts = urls.map { UIMessagePart.Image(it) }).toMessageNode()
        ),
    )

    private suspend fun <T> importing(block: suspend (ImportedAttachments) -> T): T =
        withImportedAttachments(deleteFiles = { deleted += it }, block = block)

    @Test
    fun `attachments of a conversation that fails to parse are deleted`() = runTest {
        val result = runCatching {
            importing { attachments ->
                attachments.saved("file:///a.png")
                attachments.saved("file:///b.png")
                throw IllegalStateException("Invalid message")
            }
        }

        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertEquals(listOf("file:///a.png", "file:///b.png"), deleted)
    }

    @Test
    fun `attachments of a conversation that fails to be stored are deleted`() = runTest {
        val result = runCatching {
            importing { attachments ->
                val conversation = conversationWith(attachments.saved("file:///a.png"))
                throw IOException("database full: ${conversation.id}")
            }
        }

        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(listOf("file:///a.png"), deleted)
    }

    @Test
    fun `attachments are deleted when the import is cancelled before the conversation is stored`() = runTest {
        lateinit var job: Job
        job = launch {
            importing { attachments ->
                attachments.saved("file:///a.png")
                // 解析下一条消息前离开备份页
                job.cancel()
                currentCoroutineContext().ensureActive()
            }
        }
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(listOf("file:///a.png"), deleted)
    }

    @Test
    fun `cancellation after a conversation was stored keeps its attachments`() = runTest {
        lateinit var job: Job
        job = launch {
            importing { attachments ->
                val stored = conversationWith(attachments.saved("file:///a.png"))
                attachments.committed(stored)
                attachments.saved("file:///b.png")
                job.cancel()
                currentCoroutineContext().ensureActive()
            }
        }
        job.join()

        assertEquals(listOf("file:///b.png"), deleted)
    }

    @Test
    fun `attachment reused by a later stored conversation is kept and unused ones are removed`() = runTest {
        importing { attachments ->
            // 被跳过的会话存下两张图，其中一张被后面的会话复用
            val shared = attachments.saved("file:///shared.png")
            attachments.saved("file:///unused.png")
            attachments.committed(conversationWith(shared))
        }

        assertEquals(listOf("file:///unused.png"), deleted)
    }
}
