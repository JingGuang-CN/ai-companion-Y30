package com.yoruprism.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface PromptDao {

    @Query("SELECT * FROM prompts ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<Prompt>>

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
