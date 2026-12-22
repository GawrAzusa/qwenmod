package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity

@Dao
interface MessageNodeDAO {
    /**
     * 返回 [encodedFileUrlsJson]（JSON 数组，元素是按 messages 列同样方式 JSON 编码后的 URL）里
     * 在任一节点任一分支中出现过的元素
     *
     * CROSS JOIN 固定 message_node 为外层：message_node 只读一遍，不再每个 URL 各扫一次全表
     */
    @Query(
        "SELECT DISTINCT u.value FROM message_node AS m CROSS JOIN json_each(:encodedFileUrlsJson) AS u " +
            "WHERE instr(m.messages, u.value) > 0"
    )
    suspend fun findReferencedFiles(encodedFileUrlsJson: String): List<String>

    @Query("SELECT * FROM message_node WHERE conversation_id = :conversationId ORDER BY node_index ASC")
    suspend fun getNodesOfConversation(conversationId: String): List<MessageNodeEntity>

    @Query(
        "SELECT * FROM message_node WHERE conversation_id = :conversationId " +
            "ORDER BY node_index ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getNodesOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int
    ): List<MessageNodeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(nodes: List<MessageNodeEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(node: MessageNodeEntity)

    @Update
    suspend fun update(node: MessageNodeEntity)

    @Query("DELETE FROM message_node WHERE conversation_id = :conversationId")
    suspend fun deleteByConversation(conversationId: String)

    @Query("DELETE FROM message_node WHERE id = :nodeId")
    suspend fun deleteById(nodeId: String)

    @Query("DELETE FROM message_node WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    // r13: 只有顺序变了、内容没变的节点只改 node_index 列，不重新编码消息 JSON
    @Query("UPDATE message_node SET node_index = :nodeIndex WHERE id = :id")
    suspend fun updateNodeIndex(id: String, nodeIndex: Int)

    // 消息节点数（重新生成的分支不另算）
    @Query("SELECT COUNT(*) FROM message_node")
    suspend fun countAll(): Int
}
