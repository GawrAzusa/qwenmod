package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.Conversation

/**
 * 记录每次落库的内存实现；[beforeWrite] 可以让测试在写入前挂起，
 * [toStored] 模拟写入时把内容换成存储用的形式
 */
class FakeConversationStore(var persisted: Conversation? = null) : ConversationStore {
    val writes = mutableListOf<Pair<Conversation?, Conversation>>()
    var beforeWrite: suspend () -> Unit = {}
    var toStored: (previous: Conversation?, current: Conversation) -> Conversation = { _, current -> current }

    override suspend fun prepareWrite(): (Conversation) -> Conversation = { it }

    override suspend fun write(previous: Conversation?, current: Conversation): Conversation {
        beforeWrite()
        val stored = toStored(previous, current)
        writes.add(previous to stored)
        persisted = stored
        return stored
    }
}
