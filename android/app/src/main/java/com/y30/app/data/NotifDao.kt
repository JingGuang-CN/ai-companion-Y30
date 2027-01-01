package com.y30.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * 「谁来找我了」的通知记录表。
 *
 * 时间线统一用 postedAt（系统通知时间），查询按它倒序；receivedAt 用于排查记录延迟。
 */
@Dao
interface NotifDao {

    @Insert
    suspend fun insert(record: NotifRecord): Long

    /** 最近 N 条（新→旧）。 */
    @Query("SELECT * FROM notifications ORDER BY postedAt DESC, id DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<NotifRecord>

    /** 最近 N 条（观察流，供界面或后台消费）。 */
    @Query("SELECT * FROM notifications ORDER BY postedAt DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<NotifRecord>>

    /** 某应用最近 N 条。 */
    @Query("SELECT * FROM notifications WHERE pkg = :pkg ORDER BY postedAt DESC, id DESC LIMIT :limit")
    suspend fun recentByPkg(pkg: String, limit: Int): List<NotifRecord>

    /** 时间窗内的记录（since 起）。 */
    @Query("SELECT * FROM notifications WHERE postedAt >= :since ORDER BY postedAt DESC, id DESC LIMIT :limit")
    suspend fun since(since: Long, limit: Int): List<NotifRecord>

    /** 内容/标题模糊搜索（AI 主动翻历史用）。 */
    @Query(
        "SELECT * FROM notifications WHERE title LIKE '%' || :kw || '%' OR content LIKE '%' || :kw || '%' " +
            "OR appLabel LIKE '%' || :kw || '%' ORDER BY postedAt DESC, id DESC LIMIT :limit"
    )
    suspend fun search(kw: String, limit: Int): List<NotifRecord>

    /** 去重：同包名 + 同标题 + 同正文 + 时间在 withinMs 内视为同一条。 */
    @Query(
        "SELECT COUNT(*) FROM notifications WHERE pkg = :pkg AND title = :title AND content = :content " +
            "AND postedAt >= :since"
    )
    suspend fun existsSince(pkg: String, title: String, content: String, since: Long): Int

    /** 待写入向量记忆的记录（新→旧，最多 limit 条）。 */
    @Query("SELECT * FROM notifications WHERE memorySynced = 0 ORDER BY postedAt DESC, id DESC LIMIT :limit")
    suspend fun pendingMemory(limit: Int): List<NotifRecord>

    @Query("UPDATE notifications SET memorySynced = 1 WHERE id = :id")
    suspend fun markSynced(id: Long)

    @Query("SELECT COUNT(*) FROM notifications")
    suspend fun count(): Int

    @Query("DELETE FROM notifications")
    suspend fun clearAll()

    /** 只保留最近 [keep] 条，防止无限增长。 */
    @Query(
        "DELETE FROM notifications WHERE id NOT IN " +
            "(SELECT id FROM notifications ORDER BY postedAt DESC, id DESC LIMIT :keep)"
    )
    suspend fun trim(keep: Int)
}
