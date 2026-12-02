package com.example.data.local

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadedMediaDao {

    @Query("SELECT * FROM downloaded_media ORDER BY createdAtEpochMs DESC")
    fun observeAll(): Flow<List<DownloadedMediaEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: DownloadedMediaEntity): Long

    @Delete
    suspend fun delete(entity: DownloadedMediaEntity)

    @Query("SELECT * FROM downloaded_media WHERE id = :id")
    suspend fun getById(id: Long): DownloadedMediaEntity?
}
