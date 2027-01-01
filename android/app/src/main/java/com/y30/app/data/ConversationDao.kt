package com.y30.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {

    /**
     * 抽屉列表：按最近活动时间倒序。
     * 预览取该会话最后一条消息（图片/语音消息正文为空时显示占位），条数用于显示「N 条」。
     * 两个子查询都引用 messages 表，Room 的 InvalidationTracker 会一并跟踪，
     * 所以新消息落库后列表会自动刷新，不必手动通知。
     */
    @Query(
        """
        SELECT c.id AS id, c.title AS title, c.createdAt AS createdAt, c.updatedAt AS updatedAt,
               (SELECT CASE WHEN m.text <> '' THEN m.text
                            WHEN m.audioPath IS NOT NULL THEN '[语音]'
                            WHEN m.imagePath IS NOT NULL THEN '[图片]'
                            ELSE '' END
                  FROM messages m WHERE m.conversationId = c.id ORDER BY m.id DESC LIMIT 1) AS preview,
               (SELECT COUNT(*) FROM messages m WHERE m.conversationId = c.id) AS messageCount
        FROM conversations c
        ORDER BY c.updatedAt DESC
        """
    )
    fun observeSummaries(): Flow<List<ConversationSummary>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun getById(id: String): Conversation?

    @Query("SELECT COUNT(*) FROM conversations")
    suspend fun count(): Int

    /**
     * 全部对话 id（心跳并行用）。
     *
     * 为什么不复用 `observeSummaries()`：那段 SQL 带两个子查询（预览 + 条数），心跳每秒轮询没必要付这个代价；
     * 只要 id 列表就能决定「哪些对话该采样」。
     */
    @Query("SELECT id FROM conversations ORDER BY id")
    suspend fun allIds(): List<String>

    @Insert
    suspend fun insert(conversation: Conversation)

    @Query("UPDATE conversations SET title = :title, updatedAt = :t WHERE id = :id")
    suspend fun rename(id: String, title: String, t: Long)

    /** 有新消息时刷新活动时间，让最近聊的对话排在抽屉最上面。 */
    @Query("UPDATE conversations SET updatedAt = :t WHERE id = :id")
    suspend fun touch(id: String, t: Long)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun deleteById(id: String)
}
