package com.yoruprism.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ToolCallDao {

    @Query("SELECT * FROM tool_calls ORDER BY time DESC")
    fun observeAll(): Flow<List<ToolRecord>>

    @Query("SELECT * FROM tool_calls WHERE id = :id")
    suspend fun getById(id: Long): ToolRecord?

    @Insert
    suspend fun insert(record: ToolRecord): Long

    @Query("DELETE FROM tool_calls WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM tool_calls")
    suspend fun clearAll()
}
