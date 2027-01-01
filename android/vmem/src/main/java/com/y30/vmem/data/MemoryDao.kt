package com.y30.vmem.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update

@Dao
interface MemoryDao {

    @Insert
    suspend fun insert(e: MemoryEntity): Long

    @Update
    suspend fun update(e: MemoryEntity)

    @Delete
    suspend fun delete(e: MemoryEntity)

    /** 全量取出（内存里做余弦检索；个人级数据量小，足够）。 */
    @Query("SELECT * FROM memories")
    suspend fun all(): List<MemoryEntity>

    @Query("SELECT * FROM memories ORDER BY id DESC")
    suspend fun allDesc(): List<MemoryEntity>

    @Query("SELECT COUNT(*) FROM memories")
    suspend fun count(): Int

    @Query("SELECT * FROM memories WHERE id = :id LIMIT 1")
    suspend fun byId(id: Long): MemoryEntity?

    @Query("DELETE FROM memories")
    suspend fun clearAll()

    // —— 按来源批量操作（用于"一键清理通知来源的记忆"）——

    @Query("SELECT COUNT(*) FROM memories WHERE source = :source")
    suspend fun countBySource(source: Int): Int

    @Query("DELETE FROM memories WHERE source = :source")
    suspend fun deleteBySource(source: Int): Int

    // —— 回收：OVER 状态且久未触碰的记忆物理删除 ——

    @Query("SELECT COUNT(*) FROM memories WHERE state = :state")
    suspend fun countByState(state: Int): Int

    @Query(
        "DELETE FROM memories WHERE state = :overState AND touchedAt > 0 AND touchedAt < :before"
    )
    suspend fun deleteOverOlderThan(overState: Int, before: Long): Int
}
