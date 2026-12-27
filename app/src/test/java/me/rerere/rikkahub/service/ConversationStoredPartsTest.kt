package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationStoredPartsTest {
    private val dataImage = UIMessagePart.Image("data:image/png;base64,QUJD")

    @Test
    fun `parts converted while saving replace the in-memory ones so later saves do not convert again`() =
        runBlocking {
            val id = Uuid.random()
            val store = FakeConversationStore(Conversation.ofId(id))
            val converted = mutableListOf<String>()
            store.toStored = { _, current -> current.withDataImagesStored(converted) }
            val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
            session.initialize(load = { store.persisted })
            val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("look"), dataImage))
            session.update { it.copy(messageNodes = it.messageNodes + reply.toMessageNode()) }

            session.flush()
            session.update { it.copy(title = "renamed") }
            session.flush()

            assertEquals(listOf("file:///upload/1.png"), converted)
            assertEquals(
                UIMessagePart.Image("file:///upload/1.png"),
                session.state.value.currentMessages.single().parts[1],
            )
            assertEquals(session.state.value, store.persisted)
            assertSame("Nothing left to write after both saves", session.state.value, session.flush())
        }

    @Test
    fun `the next save compares against the converted files so deleting the message releases them`() =
        runBlocking {
            val id = Uuid.random()
            val store = FakeConversationStore(Conversation.ofId(id))
            store.toStored = { _, current -> current.withDataImagesStored(mutableListOf()) }
            val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
            session.initialize(load = { store.persisted })
            val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(dataImage))
            session.update { it.copy(messageNodes = it.messageNodes + reply.toMessageNode()) }
            session.flush()

            session.update { it.copy(messageNodes = emptyList()) }
            session.flush()

            // 回收按上次落库的内容和这次的差集计算，上次落库的必须是转存后的文件
            val (previous, _) = store.writes.last()
            assertEquals(
                UIMessagePart.Image("file:///upload/1.png"),
                previous!!.currentMessages.single().parts.single(),
            )
        }

    @Test
    fun `edits made while saving are kept and the converted part is still adopted`() = runBlocking {
        val id = Uuid.random()
        val store = FakeConversationStore(Conversation.ofId(id))
        store.toStored = { _, current -> current.withDataImagesStored(mutableListOf()) }
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { store.persisted })
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(dataImage))
        val replyNode = reply.toMessageNode()
        session.update { it.copy(messageNodes = it.messageNodes + replyNode) }
        val allowWrite = CompletableDeferred<Unit>()
        store.beforeWrite = { allowWrite.await() }

        val saving = launch(start = CoroutineStart.UNDISPATCHED) { session.flush() }
        // 生成还在继续：同一条回复又流出了文字，后面也多了一条消息
        session.update { it.upsertMessage(replyNode.id, reply.copy(parts = reply.parts + UIMessagePart.Text("more"))) }
        session.update { it.copy(messageNodes = it.messageNodes + UIMessage.user("next").toMessageNode()) }
        allowWrite.complete(Unit)
        saving.join()

        val messages = session.state.value.currentMessages
        assertEquals(
            listOf(UIMessagePart.Image("file:///upload/1.png"), UIMessagePart.Text("more")),
            messages.first().parts,
        )
        assertEquals("next", messages.last().toText())
    }

    @Test
    fun `a save cancelled while committing still adopts what was written`() = runBlocking {
        val id = Uuid.random()
        val converted = mutableListOf<String>()
        val writeStarted = CompletableDeferred<Unit>()
        val allowCommit = CompletableDeferred<Unit>()
        val scope = this
        val store = object : ConversationStore {
            override suspend fun prepareWrite(): (Conversation) -> Conversation = { it }

            // 和 Room 一样：等待提交的调用方被取消时立刻抛出，事务在别处照样提交
            override suspend fun write(previous: Conversation?, current: Conversation): Conversation {
                val transaction = scope.async {
                    allowCommit.await()
                    current.withDataImagesStored(converted)
                }
                writeStarted.complete(Unit)
                return transaction.await()
            }
        }
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        session.initialize(load = { Conversation.ofId(id) })
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(dataImage))
        session.update { it.copy(messageNodes = it.messageNodes + reply.toMessageNode()) }

        val saving = launch { session.flush() }
        writeStarted.await()
        saving.cancel()
        allowCommit.complete(Unit)
        saving.join()
        session.update { it.copy(title = "renamed") }
        session.flush()

        assertEquals("The image must not be converted again", listOf("file:///upload/1.png"), converted)
        assertEquals(
            UIMessagePart.Image("file:///upload/1.png"),
            session.state.value.currentMessages.single().parts.single(),
        )
    }

    // 模拟仓库落库：把 data: 图片换成按顺序编号的本地文件，没有要换的就原样返回
    private fun Conversation.withDataImagesStored(converted: MutableList<String>): Conversation {
        if (messageNodes.none { node -> node.messages.any { it.hasBase64Part() } }) return this
        return copy(
            messageNodes = messageNodes.map { node ->
                node.copy(messages = node.messages.map { it.withDataImagesStored(converted) })
            }
        )
    }

    private fun UIMessage.withDataImagesStored(converted: MutableList<String>): UIMessage = copy(
        parts = parts.map { part ->
            if (part !is UIMessagePart.Image || !part.url.startsWith("data:")) return@map part
            val url = "file:///upload/${converted.size + 1}.png"
            converted += url
            part.copy(url = url)
        }
    )
}
