package com.yoruprism.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {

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

    @Query("SELECT id FROM conversations ORDER BY id")
    suspend fun allIds(): List<String>

    @Insert
    suspend fun insert(conversation: Conversation)

    @Query("UPDATE conversations SET title = :title, updatedAt = :t WHERE id = :id")
    suspend fun rename(id: String, title: String, t: Long)

    @Query("UPDATE conversations SET updatedAt = :t WHERE id = :id")
    suspend fun touch(id: String, t: Long)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun deleteById(id: String)
}
