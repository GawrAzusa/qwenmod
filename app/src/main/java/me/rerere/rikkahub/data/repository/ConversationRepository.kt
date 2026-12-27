package me.rerere.rikkahub.data.repository

import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.map
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.ConversationSortOrder
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.computePreview
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import me.rerere.rikkahub.utils.splitSqliteMergedSurrogates
import java.time.Instant
import java.util.IdentityHashMap
import kotlin.uuid.Uuid

private const val TAG = "ConversationRepository"

class ConversationRepository(
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val database: AppDatabase,
    private val filesManager: FilesManager,
    private val messageFtsManager: MessageFtsManager,
    private val rebuildScope: CoroutineScope? = null,
) {
    companion object {
        private const val PAGE_SIZE = 20
        private const val INITIAL_LOAD_SIZE = 40
    }

    private val rebuildIndexMutex = Mutex()

    /** [fileUrls] 中仍被某个已落库会话（任一分支）引用的那些 */
    suspend fun findReferencedFileUrls(fileUrls: Collection<String>): Set<String> =
        messageNodeDAO.findReferencedFileUrls(fileUrls)

    /**
     * 删除 [files] 中已没有任何已落库会话引用的文件
     *
     * Chatbox 导入、源附件已不存在时保留原引用的分支会话等会让多个会话共用同一个文件，所以删除前要查全库；
     * 调用方必须先把自己不再引用这些文件的改动写进数据库，否则会被自己的旧引用挡住而漏删
     */
    suspend fun deleteUnreferencedChatFiles(files: Collection<Uri>) {
        if (files.isEmpty()) return
        try {
            deleteUnreferencedFileUrls(messageNodeDAO, files.map { it.toString() }) { urls ->
                filesManager.deleteChatFiles(urls.map { it.toUri() })
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // 查不到引用就保留文件，宁可留垃圾也不误删
            Log.w(TAG, "deleteUnreferencedChatFiles: reference check failed, keeping ${files.size} files", e)
        }
    }

    suspend fun getRecentConversations(assistantId: Uuid, limit: Int = 10): List<Conversation> {
        return conversationDAO.getRecentConversationsOfAssistant(
            assistantId = assistantId.toString(),
            limit = limit
        ).map { entity ->
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        }
    }

    fun getConversationsOfAssistant(assistantId: Uuid): Flow<List<Conversation>> {
        return conversationDAO
            .getConversationsOfAssistant(assistantId.toString())
            .map { flow ->
                flow.map { entity ->
                    // 列表视图不需要完整的 nodes，使用空列表
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    suspend fun getTitlesOfAssistant(assistantId: Uuid): Set<String> =
        conversationDAO.getTitlesOfAssistant(assistantId.toString()).toSet()

    fun getConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    /** 不分助手、不分文件夹的全部会话，IM 模式的会话列表用 */
    fun getAllConversationsPaging(
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getAllPaging(sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME)
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getUnfiledConversationsOfAssistantPaging(
        assistantId: Uuid,
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getUnfiledConversationsOfAssistantPaging(
                assistantId = assistantId.toString(),
                sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME,
            )
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getConversationsOfFolderPaging(
        folderId: Uuid,
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getConversationsOfFolderPaging(
                folderId = folderId.toString(),
                sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME,
            )
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    suspend fun getConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.getConversationsOfAssistantPaging(assistantId.toString())
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun searchConversationsOfAssistantPage(
        assistantId: Uuid,
        titleKeyword: String,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.searchConversationsOfAssistantPaging(
            assistantId = assistantId.toString(),
            searchText = titleKeyword
        )
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun getUnfiledConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString(), sortByCreateTime = false),
        offset,
        limit,
    )

    suspend fun getConversationsOfFolderPage(
        folderId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getConversationsOfFolderPaging(folderId.toString(), sortByCreateTime = false),
        offset,
        limit,
    )

    private suspend fun loadConversationPage(
        pagingSource: PagingSource<Int, LightConversationEntity>,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    fun searchConversations(titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversations(titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsPaging(titleKeyword: String): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.searchConversationsPaging(titleKeyword) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun searchConversationsOfAssistant(assistantId: Uuid, titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversationsOfAssistant(assistantId.toString(), titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsOfAssistantPaging(assistantId: Uuid, titleKeyword: String): Flow<PagingData<Conversation>> =
        Pager(
            config = PagingConfig(
                pageSize = PAGE_SIZE,
                initialLoadSize = INITIAL_LOAD_SIZE,
                enablePlaceholders = false
            ),
            pagingSourceFactory = {
                conversationDAO.searchConversationsOfAssistantPaging(
                    assistantId.toString(),
                    titleKeyword
                )
            }
        ).flow.map { pagingData ->
            pagingData.map { entity ->
                conversationSummaryToConversation(entity)
            }
        }

    suspend fun getConversationById(uuid: Uuid): Conversation? {
        val entity = conversationDAO.getConversationById(uuid.toString())
        return if (entity != null) {
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        } else {
            null
        }
    }

    suspend fun existsConversationById(uuid: Uuid): Boolean {
        return conversationDAO.existsById(uuid.toString())
    }

    suspend fun countConversations(): Int {
        return conversationDAO.countAll()
    }

    suspend fun countConversationsByAssistant(): Map<Uuid, Int> {
        return conversationDAO.countByAssistant().mapNotNull { row ->
            runCatching { Uuid.parse(row.assistantId) }.getOrNull()?.let { it to row.count }
        }.toMap()
    }

/**
     * 新建会话，返回实际写入的内容：data: 图片已转存成本地文件。
     * 不可取消，抛出异常时一定没有写入，见 [persistStorageForm]
     */
    suspend fun insertConversation(conversation: Conversation): Conversation {
        val stored = conversation.persistStorageForm(
            previous = null,
            convertMessages = filesManager::convertBase64ImagesToLocalFiles,
            write = { stored ->
                database.withTransaction {
                    conversationDAO.insert(conversationToConversationEntity(stored))
                    saveMessageNodes(stored.id.toString(), stored.messageNodes)
                }
            },
            discardFiles = ::discardFiles,
        )
        withIndexRecovery(Unit) { messageFtsManager.indexConversation(stored) }
        return stored
    }

    /**
     * r13: 增量保存会话。传入上一次落库的 [previous] 时只更新新增/内容变化的节点、
     * 只调整顺序变化节点的 node_index、删除已移除节点，并只重算这些节点的全文索引；
     * [previous] 为空（边界情况）时退回“整会话重写”，保证结果与旧行为一致。
     * 返回实际写入的内容：新增或改动节点里的 data: 图片已转存成本地文件。
     * 不可取消，抛出异常时一定没有写入，见 [persistStorageForm]
     */
    suspend fun updateConversation(conversation: Conversation, previous: Conversation? = null): Conversation =
        conversation.persistStorageForm(
            previous = previous,
            convertMessages = filesManager::convertBase64ImagesToLocalFiles,
            write = { stored -> writeConversationUpdate(stored, previous) },
            discardFiles = ::discardFiles,
        )

    private suspend fun writeConversationUpdate(conversation: Conversation, previous: Conversation?) {
        val conversationId = conversation.id.toString()
var indexWhole: Conversation? = null
        var incrementalNodes: List<MessageNode> = emptyList()
        var removedNodeIds: List<String> = emptyList()
        database.withTransaction {
            conversationDAO.update(
                conversationToConversationEntity(conversation)
            )
            if (previous == null) {
                // 删除旧的节点，插入新的节点
                messageNodeDAO.deleteByConversation(conversationId)
                saveMessageNodes(conversationId, conversation.messageNodes)
                indexWhole = conversation
                return@withTransaction
            }
            val previousNodes = previous.messageNodes
            val previousById = HashMap<Uuid, MessageNode>(previousNodes.size)
            val previousIndexById = HashMap<Uuid, Int>(previousNodes.size)
            previousNodes.forEachIndexed { index, node ->
                previousById[node.id] = node
                previousIndexById[node.id] = index
            }
            val currentIds = HashSet<Uuid>(conversation.messageNodes.size)
            val changed = ArrayList<Pair<Int, MessageNode>>()
            val reordered = ArrayList<Pair<Uuid, Int>>()
            conversation.messageNodes.forEachIndexed { index, node ->
                currentIds += node.id
                val old = previousById[node.id]
                when {
                    old == null -> changed += index to node
                    old.messages != node.messages || old.selectIndex != node.selectIndex -> changed += index to node
                    previousIndexById[node.id] != index -> reordered += node.id to index
                }
            }
            val removedIds = previousNodes.mapNotNull { node ->
                node.id.takeIf { it !in currentIds }?.toString()
            }
            if (removedIds.isNotEmpty()) {
                removedIds.chunked(500).forEach { messageNodeDAO.deleteByIds(it) }
            }
            if (reordered.isNotEmpty()) {
                reordered.forEach { (nodeId, index) ->
                    messageNodeDAO.updateNodeIndex(nodeId.toString(), index)
                }
            }
            if (changed.isNotEmpty()) {
                val entities = changed.map { (index, node) -> nodeEntity(conversationId, index, node) }
                messageNodeDAO.insertAll(entities)
            }
            incrementalNodes = changed.map { (_, node) -> node }
            removedNodeIds = removedIds
        }
        // 会话数据已提交后再更新全文索引：索引是派生数据，索引损坏不能回滚会话保存
        indexWhole?.let { target ->
            withIndexRecovery(Unit) { messageFtsManager.indexConversation(target) }
        }
        if (indexWhole == null && (incrementalNodes.isNotEmpty() || removedNodeIds.isNotEmpty())) {
            withIndexRecovery(Unit) {
                messageFtsManager.indexNodes(
                    conversationId = conversationId,
nodes = incrementalNodes,
                    removedNodeIds = removedNodeIds,
                )
            }
        }
    }

    suspend fun deleteConversation(conversation: Conversation) {
        // 获取完整的 Conversation（包含 messageNodes）以正确清理文件
        val fullConversation = if (conversation.messageNodes.isEmpty()) {
            getConversationById(conversation.id) ?: conversation
        } else {
            conversation
        }
        val conversationId = conversation.id.toString()
        database.withTransaction {
            // 收藏表和会话没有外键，要单独删
            favoriteDAO.deleteNodeFavoritesOfConversation(conversationId)
            // message_node 会通过 CASCADE 自动删除
            conversationDAO.delete(
                conversationToConversationEntity(conversation)
            )
        }
        // 会话已删除后再清索引，避免索引重建时把已删会话又写回来
        withIndexRecovery(Unit) { messageFtsManager.deleteConversation(conversationId) }
        deleteUnreferencedChatFiles(fullConversation.files)
    }

    /** 删除这些节点的收藏，节点从会话里移除后调用 */
    suspend fun deleteNodeFavorites(conversationId: Uuid, nodeIds: Collection<Uuid>) {
        nodeIds
            .map { NodeFavoriteAdapter.buildRefKey(conversationId.toString(), it.toString()) }
            .chunked(500)
            .forEach { favoriteDAO.deleteByRefKeys(it) }
    }

    suspend fun searchMessages(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: Uuid? = null,
    ): List<MessageSearchResult> = withIndexRecovery(emptyList()) {
        messageFtsManager.search(keyword, sort, assistantId?.let { listOf(it.toString()) })
    }

    /** 只在 [assistantIds] 这些助手的对话里搜索 */
    suspend fun searchMessagesOfAssistants(
        keyword: String,
        assistantIds: Set<Uuid>,
    ): List<MessageSearchResult> = withIndexRecovery(emptyList()) {
        messageFtsManager.search(keyword, MessageSearchSort.RELEVANCE, assistantIds.map { it.toString() })
    }

    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) =
        rebuildIndexMutex.withLock {
            messageFtsManager.deleteAll()
            val allIds = conversationDAO.getAllIds()
            val total = allIds.size
            allIds.forEachIndexed { index, id ->
                val entity = conversationDAO.getConversationById(id)
                if (entity != null) {
                    val nodes = loadMessageNodes(entity.id)
                    val conversation = conversationEntityToConversation(entity, nodes)
                    messageFtsManager.indexConversation(conversation)
                }
                onProgress(index + 1, total)
            }
        }

    /**
     * 消息索引是派生数据：索引损坏时只重建索引，不影响会话/消息的读写。
     * 只有 quick_check 确认损坏局限于 message_fts（或主库 quick_check 正常）才吞掉异常并走 [fallback]；
     * 主库本身损坏则原样抛出，保留库文件让安全模式接管和导出。
     */
    private suspend fun <T> withIndexRecovery(fallback: T, block: suspend () -> T): T = try {
        block()
    } catch (e: SQLiteDatabaseCorruptException) {
        Log.e(TAG, "withIndexRecovery: message index operation hit corruption", e)
        val reset = withContext(NonCancellable) {
            val reset = messageFtsManager.resetIfOnlyIndexCorrupt()
            if (reset) {
                val scope = rebuildScope
                if (scope != null) {
                    scope.launch(Dispatchers.IO) { rebuildIndexesSafely() }
                } else {
                    rebuildIndexesSafely()
                }
            }
            reset
        }
        if (!reset) throw e
        fallback
    }

    private suspend fun rebuildIndexesSafely() {
        runCatching { rebuildAllIndexes() }.onFailure { e ->
            if (e is CancellationException) throw e
            Log.e(TAG, "rebuildIndexesSafely: rebuilding message index failed", e)
        }
    }

    fun conversationToConversationEntity(conversation: Conversation): ConversationEntity {
        // r29 (F-CXG1-1): 不再用 require 硬拒绝带 data: 图片的会话（单张损坏图会让整个会话永久无法保存）。
        // 节点落库前由 toStorageForm 转存，转存失败的换成文字占位。
        return ConversationEntity(
            id = conversation.id.toString(),
            title = conversation.title,
            nodes = "[]", // nodes 现在存储在单独的表中
            createAt = conversation.createAt.toEpochMilli(),
            updateAt = conversation.updateAt.toEpochMilli(),
            assistantId = conversation.assistantId.toString(),
            chatSuggestions = JsonInstant.encodeToString(conversation.chatSuggestions).replaceLoneSurrogates(),
            isPinned = conversation.isPinned,
            customSystemPrompt = conversation.customSystemPrompt ?: "",
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            workspaceCwd = conversation.workspaceCwd ?: "",
            folderId = conversation.folderId?.toString() ?: "",
            config = conversation.config?.let { JsonInstant.encodeToString(it).replaceLoneSurrogates() } ?: "",
            preview = conversation.computePreview().replaceLoneSurrogates(),
        )
    }

    fun conversationEntityToConversation(
        conversationEntity: ConversationEntity,
        messageNodes: List<MessageNode>
    ): Conversation {
        return Conversation(
            id = Uuid.parse(conversationEntity.id),
            title = conversationEntity.title,
            messageNodes = messageNodes.filter { it.messages.isNotEmpty() },
            createAt = Instant.ofEpochMilli(conversationEntity.createAt),
            updateAt = Instant.ofEpochMilli(conversationEntity.updateAt),
            assistantId = Uuid.parse(conversationEntity.assistantId),
            chatSuggestions = JsonInstant.decodeFromString(conversationEntity.chatSuggestions),
            isPinned = conversationEntity.isPinned,
            customSystemPrompt = conversationEntity.customSystemPrompt.ifEmpty { null },
            modeInjectionIds = JsonInstant.decodeFromString(conversationEntity.modeInjectionIds),
            lorebookIds = JsonInstant.decodeFromString(conversationEntity.lorebookIds),
            workspaceCwd = conversationEntity.workspaceCwd.ifEmpty { null },
            folderId = conversationEntity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
            config = conversationEntity.config.ifEmpty { null }?.let { JsonInstant.decodeFromString(it) },
            preview = conversationEntity.preview,
        )
    }

    fun getPinnedConversations(): Flow<List<Conversation>> {
        return conversationDAO
            .getPinnedConversations()
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    suspend fun updatePinStatus(conversationId: Uuid, isPinned: Boolean) {
        conversationDAO.updatePinStatus(
            id = conversationId.toString(),
            isPinned = isPinned,
        )
    }

    suspend fun updateConversationAssistant(conversationId: Uuid, assistantId: Uuid) {
        conversationDAO.updateAssistantId(conversationId.toString(), assistantId.toString())
    }

    /**
     * 只更新会话持有的配置（含注入绑定和工作目录），不重写消息节点。
     */
    suspend fun updateConversationConfig(conversation: Conversation) {
        conversationDAO.updateConfig(
            id = conversation.id.toString(),
            config = conversation.config?.let { JsonInstant.encodeToString(it).replaceLoneSurrogates() } ?: "",
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            workspaceCwd = conversation.workspaceCwd ?: "",
        )
    }

    suspend fun updateTitle(conversationId: Uuid, title: String) {
        conversationDAO.updateTitle(conversationId.toString(), title)
    }

    suspend fun updateCustomSystemPrompt(conversationId: Uuid, customSystemPrompt: String?) {
        conversationDAO.updateCustomSystemPrompt(conversationId.toString(), customSystemPrompt ?: "")
    }

    suspend fun updateChatSuggestions(conversationId: Uuid, chatSuggestions: List<String>) {
        conversationDAO.updateChatSuggestions(
            id = conversationId.toString(),
            chatSuggestions = JsonInstant.encodeToString(chatSuggestions).replaceLoneSurrogates(),
        )
    }

    /**
     * 单列更新会话的文件夹归属，folderId 为 null 表示移出文件夹（未归类）。
     */
    suspend fun updateConversationFolderId(conversationId: Uuid, folderId: Uuid?) {
        conversationDAO.updateFolderId(
            id = conversationId.toString(),
            folderId = folderId?.toString() ?: ""
        )
    }

    private fun conversationSummaryToConversation(entity: LightConversationEntity): Conversation {
        return Conversation(
            id = Uuid.parse(entity.id),
            assistantId = Uuid.parse(entity.assistantId),
            title = entity.title,
            isPinned = entity.isPinned,
            createAt = Instant.ofEpochMilli(entity.createAt),
            updateAt = Instant.ofEpochMilli(entity.updateAt),
            messageNodes = emptyList(),
            folderId = entity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
            preview = entity.preview,
        )
    }

    private suspend fun loadMessageNodes(conversationId: String): List<MessageNode> {
        val favoriteNodeIds = favoriteDAO
            .getFavoriteNodeIdsOfConversation(conversationId)
            .mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            .toSet()

        return database.withTransaction {
            val nodes = mutableListOf<MessageNode>()
            var offset = 0
            val pageSize = 64
            while (true) {
                val page = try {
                    messageNodeDAO.getNodesOfConversationPaged(conversationId, pageSize, offset)
                } catch (e: SQLiteBlobTooBigException) {
                    e.printStackTrace()
                    offset += pageSize
                    continue
                } catch (e: CancellationException) {
                    // CancellationException 是 IllegalStateException 的子类，必须先重新抛出，否则取消后会在事务内无限循环
                    throw e
                } catch (e: IllegalStateException) {
                    e.printStackTrace()
                    offset += pageSize
                    continue
                }
                if (page.isEmpty()) break
                page.forEach { entity ->
                    val messages = decodeNodeMessages(entity) ?: return@forEach
                    val nodeId = Uuid.parse(entity.id)
                    nodes.add(
                        MessageNode(
                            id = nodeId,
                            messages = messages,
                            selectIndex = entity.selectIndex,
                            isFavorite = favoriteNodeIds.contains(nodeId)
                        )
                    )
                }
                offset += page.size
            }
            nodes
        }
    }

    private fun decodeNodeMessages(entity: MessageNodeEntity): List<UIMessage>? {
        try {
            return JsonInstant.decodeFromString<List<UIMessage>>(entity.messages)
        } catch (e: SerializationException) {
            // 旧版本写入的落单代理字符可能吞掉了 JSON 里的引号或反斜杠，先尝试还原
            val repaired = entity.messages.splitSqliteMergedSurrogates()
            if (repaired != entity.messages) {
                try {
                    return JsonInstant.decodeFromString<List<UIMessage>>(repaired).also {
                        Log.w(TAG, "decodeNodeMessages: repaired node ${entity.id}", e)
                    }
                } catch (_: SerializationException) {
                }
            }
            Log.e(TAG, "decodeNodeMessages: skip broken node ${entity.id}", e)
            return null
        }
    }

    private fun discardFiles(urls: List<String>) = filesManager.deleteChatFiles(urls.map { it.toUri() })

    private fun nodeEntity(conversationId: String, index: Int, node: MessageNode) = MessageNodeEntity(
        id = node.id.toString(),
        conversationId = conversationId,
        nodeIndex = index,
        messages = JsonInstant.encodeToString(node.messages).replaceLoneSurrogates(),
        selectIndex = node.selectIndex
    )

    private suspend fun saveMessageNodes(conversationId: String, nodes: List<MessageNode>) {
        val entities = nodes.mapIndexed { index, node -> nodeEntity(conversationId, index, node) }
        messageNodeDAO.insertAll(entities)
    }
}

/** 落库用的会话，[createdFiles] 是这次转存 data: 图片新生成的文件 */
internal class ConversationStorageForm(val conversation: Conversation, val createdFiles: List<String>)

/**
 * 转存新增或改动节点里的 data: 图片；和 [previous] 相比没变的节点上次落库时已经转存过，不再处理。
 * 要转存的消息一次交给 [convertMessages]，它抛出时自己删掉已经生成的文件。
 * 没有要转存的内容时返回的就是这个实例
 */
internal suspend fun Conversation.toStorageForm(
    previous: Conversation?,
    convertMessages: suspend (List<UIMessage>) -> List<UIMessage>,
): ConversationStorageForm {
    val previousById = previous?.messageNodes?.associateBy { it.id }.orEmpty()
    val pending = messageNodes
        .filter { node -> previousById[node.id]?.messages != node.messages }
        .flatMap { node -> node.messages.filter { it.hasBase64Part() } }
    if (pending.isEmpty()) return ConversationStorageForm(this, emptyList())
    val converted = IdentityHashMap<UIMessage, UIMessage>()
    pending.zip(convertMessages(pending)).forEach { (before, after) -> converted[before] = after }
    val createdFiles = converted.flatMap { (before, after) ->
        after.parts.localFileUrls() - before.parts.localFileUrls()
    }
    val nodes = messageNodes.map { node ->
        if (node.messages.none { it in converted }) return@map node
        node.copy(messages = node.messages.map { converted[it] ?: it })
    }
    return ConversationStorageForm(copy(messageNodes = nodes), createdFiles)
}

/**
 * 转存 data: 图片后用 [write] 落库，整个过程不可取消，调用方取消时也执行到底。
 * 所以 [write] 抛出异常就一定没有提交（Room 的事务被取消时会先抛出、之后照样提交，这里不会发生），
 * 这时这次转存出来的文件没有任何地方引用，交给 [discardFiles] 删掉。转存本身失败时由 [convertMessages] 自己清理
 */
internal suspend fun Conversation.persistStorageForm(
    previous: Conversation?,
    convertMessages: suspend (List<UIMessage>) -> List<UIMessage>,
    write: suspend (stored: Conversation) -> Unit,
    discardFiles: (List<String>) -> Unit,
): Conversation = withContext(NonCancellable) {
    val storage = toStorageForm(previous, convertMessages)
    try {
        write(storage.conversation)
    } catch (e: Throwable) {
        if (storage.createdFiles.isNotEmpty()) discardFiles(storage.createdFiles)
        throw e
    }
    storage.conversation
}

internal suspend fun MessageNodeDAO.findReferencedFileUrls(fileUrls: Collection<String>): Set<String> {
    if (fileUrls.isEmpty()) return emptySet()
    // messages 列里的 URL 是 JSON 字符串形式，按同样的编码去匹配
    val urlByEncoded = fileUrls.associateBy { JsonInstant.encodeToString(it) }
    return findReferencedFiles(JsonInstant.encodeToString(urlByEncoded.keys.toList()))
        .mapNotNullTo(HashSet()) { urlByEncoded[it] }
}

internal suspend fun deleteUnreferencedFileUrls(
    messageNodeDAO: MessageNodeDAO,
    fileUrls: Collection<String>,
    deleteFiles: (List<String>) -> Unit,
) {
    val candidates = fileUrls.distinct()
    val referenced = messageNodeDAO.findReferencedFileUrls(candidates)
    val deletable = candidates.filterNot { it in referenced }
    if (deletable.isNotEmpty()) deleteFiles(deletable)
}

/**
 * 轻量级的会话查询结果，不包含 nodes 和 suggestions 字段
 */
data class LightConversationEntity(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val createAt: Long,
    val updateAt: Long,
    val folderId: String = "",
    val preview: String = "",
)

data class ConversationPageResult(
    val items: List<Conversation>,
    val nextOffset: Int?,
)
