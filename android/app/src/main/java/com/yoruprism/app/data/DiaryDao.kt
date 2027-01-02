package com.yoruprism.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface DiaryDao {

    @Query("SELECT * FROM diaries ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<Diary>>

    @Query("SELECT * FROM diaries WHERE id = :id")
    suspend fun getById(id: Long): Diary?

    @Insert
    suspend fun insert(diary: Diary): Long

    @Query("UPDATE diaries SET title = :title, content = :content, tags = :tags WHERE id = :id")
    suspend fun updateContent(id: Long, title: String, content: String, tags: String)

    @Query("DELETE FROM diaries WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM diaries")
    suspend fun clearAll()
}
