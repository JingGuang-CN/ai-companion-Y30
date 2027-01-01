package com.y30.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface PromptDao {

    @Query("SELECT * FROM prompts ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<Prompt>>

    /** 一次性取全部（按 updatedAt 升序：旧→新），用于拼装本轮要注入的提示词。 */
    @Query("SELECT * FROM prompts ORDER BY updatedAt ASC")
    suspend fun getAllOnce(): List<Prompt>

    @Query("SELECT * FROM prompts WHERE id = :id")
    suspend fun getById(id: Long): Prompt?

    @Insert
    suspend fun insert(prompt: Prompt): Long

    @Update
    suspend fun update(prompt: Prompt)

    @Query("DELETE FROM prompts WHERE id = :id")
    suspend fun deleteById(id: Long)
}