package com.yoruprism.vmem.data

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

    @Update
    suspend fun updateAll(entries: List<MemoryEntity>)

    @Delete
    suspend fun delete(e: MemoryEntity)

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


    @Query("SELECT COUNT(*) FROM memories WHERE source = :source")
    suspend fun countBySource(source: Int): Int

    @Query("DELETE FROM memories WHERE source = :source")
    suspend fun deleteBySource(source: Int): Int


    @Query("SELECT COUNT(*) FROM memories WHERE state = :state")
    suspend fun countByState(state: Int): Int

    @Query(
        "DELETE FROM memories WHERE state = :overState AND touchedAt > 0 AND touchedAt < :before"
    )
    suspend fun deleteOverOlderThan(overState: Int, before: Long): Int
}
