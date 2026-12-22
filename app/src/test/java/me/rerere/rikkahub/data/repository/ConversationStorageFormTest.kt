package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationStorageFormTest {
    private val dataImage = UIMessagePart.Image("data:image/png;base64,QUJD")

    @Test
    fun `only new or changed nodes are converted and the new files are reported`() = runTest {
        val unchanged = imageMessage().toMessageNode()
        val previous = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(unchanged))
        val added = imageMessage().toMessageNode()
        val current = previous.copy(messageNodes = listOf(unchanged, added))
        val converted = mutableListOf<Uuid>()

        val storage = current.toStorageForm(previous) { messages ->
            converted += messages.map { it.id }
            messages.map(::storeImages)
        }

        assertEquals(listOf(added.currentMessage.id), converted)
        assertSame(unchanged, storage.conversation.messageNodes[0])
        assertEquals(listOf(fileFor(added.currentMessage)), storage.createdFiles)
        assertEquals(
            UIMessagePart.Image(fileFor(added.currentMessage)),
            storage.conversation.currentMessages[1].parts[1],
        )
    }

    @Test
    fun `a saved node whose content changed is converted again`() = runTest {
        val streaming = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("here")))
        val node = streaming.toMessageNode()
        val previous = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(node))
        // 检查点落库之后，同一条回复又流出了一张图
        val grown = streaming.copy(parts = streaming.parts + dataImage)
        val current = previous.copy(messageNodes = listOf(node.copy(messages = listOf(grown))))

        val storage = current.toStorageForm(previous) { messages -> messages.map(::storeImages) }

        assertEquals(listOf(fileFor(grown)), storage.createdFiles)
        assertEquals(UIMessagePart.Image(fileFor(grown)), storage.conversation.currentMessages.single().parts[1])
    }

    @Test
    fun `a conversation without data images is returned as is`() = runTest {
        val conversation = Conversation.ofId(Uuid.random())
            .copy(messageNodes = listOf(UIMessage.user("text only").toMessageNode()))

        val storage = conversation.toStorageForm(previous = null) { error("Nothing to convert") }

        assertSame(conversation, storage.conversation)
        assertTrue(storage.createdFiles.isEmpty())
    }

    @Test
    fun `cancelling while the transaction commits keeps the converted files`() = runTest {
        val writeStarted = CompletableDeferred<Unit>()
        val allowCommit = CompletableDeferred<Unit>()
        val committed = mutableListOf<Conversation>()
        val discarded = mutableListOf<String>()
        val conversation = conversationWith(imageMessage())
        val saving = launch {
            conversation.persistStorageForm(
                previous = null,
                convertMessages = { it.map(::storeImages) },
                write = { stored ->
                    // 和 Room 一样：等待提交的调用方被取消时立刻抛出，事务在别处照样提交
                    val transaction = backgroundScope.async {
                        allowCommit.await()
                        committed += stored
                    }
                    writeStarted.complete(Unit)
                    transaction.await()
                },
                discardFiles = { discarded += it },
            )
        }
        writeStarted.await()
        saving.cancel()
        allowCommit.complete(Unit)
        saving.join()

        assertEquals(1, committed.size)
        assertTrue("Files referenced by the committed rows must stay", discarded.isEmpty())
    }

    @Test
    fun `cancelling in the middle of converting still finishes the save`() = runTest {
        val convertStarted = CompletableDeferred<Unit>()
        val allowConvert = CompletableDeferred<Unit>()
        val committed = mutableListOf<Conversation>()
        val conversation = conversationWith(imageMessage(), imageMessage())
        val saving = launch {
            conversation.persistStorageForm(
                previous = null,
                convertMessages = { messages ->
                    convertStarted.complete(Unit)
                    allowConvert.await()
                    messages.map(::storeImages)
                },
                write = { committed += it },
                discardFiles = { fail("Nothing failed") },
            )
        }
        convertStarted.await()
        saving.cancel()
        allowConvert.complete(Unit)
        saving.join()

        // 已经转存的文件都随这次落库被引用，不会变成孤儿
        assertEquals(1, committed.size)
        assertTrue(committed.single().currentMessages.none { it.hasBase64Part() })
    }

    @Test
    fun `a failed write removes the files converted for it`() = runTest {
        val discarded = mutableListOf<String>()
        val conversation = conversationWith(imageMessage())

        val error = runCatching {
            conversation.persistStorageForm(
                previous = null,
                convertMessages = { it.map(::storeImages) },
                write = { throw IllegalStateException("disk full") },
                discardFiles = { discarded += it },
            )
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertEquals(listOf(fileFor(conversation.currentMessages.single())), discarded)
    }

    private fun conversationWith(vararg messages: UIMessage) =
        Conversation.ofId(Uuid.random()).copy(messageNodes = messages.map { it.toMessageNode() })

    private fun storeImages(message: UIMessage) = message.copy(
        parts = message.parts.map { if (it == dataImage) UIMessagePart.Image(fileFor(message)) else it }
    )

    private fun imageMessage() = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text("here"), dataImage, UIMessagePart.Image("file:///upload/kept.png")),
    )

    private fun fileFor(message: UIMessage) = "file:///upload/${message.id}.png"
}
