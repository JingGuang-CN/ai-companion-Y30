package com.yoruprism.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface NotifDao {

    @Insert
    suspend fun insert(record: NotifRecord): Long

    @Query("SELECT * FROM notifications ORDER BY postedAt DESC, id DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<NotifRecord>

    @Query("SELECT * FROM notifications ORDER BY postedAt DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<NotifRecord>>

    @Query("SELECT * FROM notifications WHERE pkg = :pkg ORDER BY postedAt DESC, id DESC LIMIT :limit")
    suspend fun recentByPkg(pkg: String, limit: Int): List<NotifRecord>

    @Query("SELECT * FROM notifications WHERE postedAt >= :since ORDER BY postedAt DESC, id DESC LIMIT :limit")
    suspend fun since(since: Long, limit: Int): List<NotifRecord>

    @Query(
        "SELECT * FROM notifications WHERE title LIKE '%' || :kw || '%' OR content LIKE '%' || :kw || '%' " +
            "OR appLabel LIKE '%' || :kw || '%' ORDER BY postedAt DESC, id DESC LIMIT :limit"
    )
    suspend fun search(kw: String, limit: Int): List<NotifRecord>

    @Query(
        "SELECT COUNT(*) FROM notifications WHERE pkg = :pkg AND title = :title AND content = :content " +
            "AND postedAt >= :since"
    )
    suspend fun existsSince(pkg: String, title: String, content: String, since: Long): Int

    @Query("SELECT * FROM notifications WHERE memorySynced = 0 ORDER BY postedAt DESC, id DESC LIMIT :limit")
    suspend fun pendingMemory(limit: Int): List<NotifRecord>

    @Query("UPDATE notifications SET memorySynced = 1 WHERE id = :id")
    suspend fun markSynced(id: Long)

    @Query("SELECT COUNT(*) FROM notifications")
    suspend fun count(): Int

    @Query("DELETE FROM notifications")
    suspend fun clearAll()

    @Query(
        "DELETE FROM notifications WHERE id NOT IN " +
            "(SELECT id FROM notifications ORDER BY postedAt DESC, id DESC LIMIT :keep)"
    )
    suspend fun trim(keep: Int)
}
