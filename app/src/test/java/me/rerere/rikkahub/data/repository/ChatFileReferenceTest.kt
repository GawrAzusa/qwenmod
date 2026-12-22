package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatFileReferenceTest {
    private val shared = "file:///data/files/upload/shared.png"
    private val ownOnly = "file:///data/files/upload/own.png"

    @Test
    fun `deleting one of two conversations sharing a file keeps the file`() = runTest {
        val dao = FakeMessageNodeDAO()
        dao.insert(node("a", UIMessagePart.Image(shared), UIMessagePart.Image(ownOnly)))
        dao.insert(node("b", UIMessagePart.Image(shared)))
        val deleted = mutableListOf<String>()

        dao.deleteByConversation("a")
        deleteUnreferencedFileUrls(dao, listOf(shared, ownOnly), deleted::addAll)

        assertEquals(listOf(ownOnly), deleted)
    }

    @Test
    fun `file referenced by only the deleted conversation is deleted`() = runTest {
        val dao = FakeMessageNodeDAO()
        dao.insert(node("a", UIMessagePart.Image(shared)))
        dao.insert(node("b", UIMessagePart.Image(shared)))
        val deleted = mutableListOf<String>()

        dao.deleteByConversation("a")
        dao.deleteByConversation("b")
        deleteUnreferencedFileUrls(dao, listOf(shared), deleted::addAll)

        assertEquals(listOf(shared), deleted)
    }

    @Test
    fun `reference in an unselected branch keeps the file`() = runTest {
        val dao = FakeMessageNodeDAO()
        dao.insert(
            MessageNodeEntity(
                id = "b-node",
                conversationId = "b",
                nodeIndex = 0,
                messages = JsonInstant.encodeToString(
                    listOf(
                        UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("current"))),
                        UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Document(shared, "a.pdf"))),
                    )
                ),
                selectIndex = 0,
            )
        )
        val deleted = mutableListOf<String>()

        deleteUnreferencedFileUrls(dao, listOf(shared), deleted::addAll)

        assertEquals(emptyList<String>(), deleted)
    }

    @Test
    fun `url that is only a prefix of a referenced url is not treated as referenced`() = runTest {
        val dao = FakeMessageNodeDAO()
        dao.insert(node("b", UIMessagePart.Image("$shared.bak")))

        assertEquals(emptySet<String>(), dao.findReferencedFileUrls(listOf(shared)))
    }

    private fun node(conversationId: String, vararg parts: UIMessagePart) = MessageNodeEntity(
        id = "$conversationId-node",
        conversationId = conversationId,
        nodeIndex = 0,
        messages = JsonInstant.encodeToString(listOf(UIMessage(role = MessageRole.USER, parts = parts.toList()))),
        selectIndex = 0,
    )
}

/** 按 SQL 的 json_each + instr 语义在内存里匹配 */
private class FakeMessageNodeDAO : MessageNodeDAO {
    private val nodes = mutableListOf<MessageNodeEntity>()

    override suspend fun findReferencedFiles(encodedFileUrlsJson: String): List<String> {
        val encodedUrls = JsonInstant.decodeFromString<List<String>>(encodedFileUrlsJson)
        return encodedUrls.filter { encoded -> nodes.any { it.messages.contains(encoded) } }
    }

    override suspend fun getNodesOfConversation(conversationId: String): List<MessageNodeEntity> =
        nodes.filter { it.conversationId == conversationId }.sortedBy { it.nodeIndex }

    override suspend fun getNodesOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int,
    ): List<MessageNodeEntity> = getNodesOfConversation(conversationId).drop(offset).take(limit)

    override suspend fun insertAll(nodes: List<MessageNodeEntity>) = nodes.forEach { insert(it) }

    override suspend fun insert(node: MessageNodeEntity) {
        nodes.removeAll { it.id == node.id }
        nodes += node
    }

    override suspend fun update(node: MessageNodeEntity) = insert(node)

    override suspend fun deleteByConversation(conversationId: String) {
        nodes.removeAll { it.conversationId == conversationId }
    }

    override suspend fun deleteById(nodeId: String) {
        nodes.removeAll { it.id == nodeId }
    }

    override suspend fun deleteByIds(ids: List<String>) {
        nodes.removeAll { it.id in ids }
    }

    override suspend fun updateNodeIndex(id: String, nodeIndex: Int) {
        val index = nodes.indexOfFirst { it.id == id }
        if (index >= 0) nodes[index] = nodes[index].copy(nodeIndex = nodeIndex)
    }

    override suspend fun countAll(): Int = nodes.size
}
