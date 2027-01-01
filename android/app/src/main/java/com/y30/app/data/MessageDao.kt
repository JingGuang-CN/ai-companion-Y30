package com.y30.app.data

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

    /** 同步版：供 ImageStore 在后台线程统计「仍被消息引用的图片」，避免淘汰掉历史图。 */
    @Query("SELECT * FROM messages")
    fun getAllSync(): List<Message>

    /** 当前会话的时间线（聊天页订阅它，切换会话时由 ViewModel flatMapLatest 换源）。 */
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

    /**
     * 批量插入（单事务）。
     *
     * 为什么需要它：逐条 insert 是「每条一次事务 + 一次 fsync」，200 条在真机上是秒级乃至十秒级，
     * 期间应用一旦退到后台就会被系统冻结，导入半途而废（实测停在 178/192 条）。
     * 批量接口把 200 条压进一个事务，毫秒级完成，不会被冻结窗口捕获。
     */
    @Insert
    suspend fun insertAll(messages: List<Message>): List<Long>

    @Query("UPDATE messages SET text = :text, imagePath = :imagePath WHERE id = :id")
    suspend fun updateContent(id: Long, text: String, imagePath: String?)

    /** 首看识别完成后回填图片简介 / 复查结论；text 与 imagePath 保持不变。 */
    @Query("UPDATE messages SET imageRefs = :refs WHERE id = :id")
    suspend fun updateImageRefs(id: Long, refs: String)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM messages")
    suspend fun clearAll()
}