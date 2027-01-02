package com.yoruprism.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {

    @Query("SELECT * FROM messages ORDER BY id ASC")
    fun observeAll(): Flow<List<Message>>

    @Query("SELECT * FROM messages ORDER BY id ASC")
    suspend fun getAll(): List<Message>

    @Query("SELECT * FROM messages")
    fun getAllSync(): List<Message>

    @Query("SELECT * FROM messages WHERE conversationId = :cid ORDER BY id ASC")
    fun observeByConversation(cid: String): Flow<List<Message>>

    @Query("SELECT * FROM messages WHERE conversationId = :cid ORDER BY id ASC")
    suspend fun getByConversation(cid: String): List<Message>

    @Query("SELECT COUNT(*) FROM messages WHERE conversationId = :cid")
    suspend fun countByConversation(cid: String): Int

    @Query("DELETE FROM messages WHERE conversationId = :cid")
    suspend fun clearByConversation(cid: String)

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun getById(id: Long): Message?

    @Insert
    suspend fun insert(message: Message): Long

    @Insert
    suspend fun insertAll(messages: List<Message>): List<Long>

    @Query("UPDATE messages SET text = :text, imagePath = :imagePath WHERE id = :id")
    suspend fun updateContent(id: Long, text: String, imagePath: String?)

    @Query("UPDATE messages SET imageRefs = :refs WHERE id = :id")
    suspend fun updateImageRefs(id: Long, refs: String)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM messages")
    suspend fun clearAll()
}
