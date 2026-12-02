package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface PdfArchiveDao {
    @Query("SELECT * FROM converted_pdfs ORDER BY createdAtEpochMs DESC")
    fun observeAll(): Flow<List<ConvertedPdfEntity>>

    @Query(
        """
        SELECT * FROM converted_pdfs
        WHERE title LIKE '%' || :query || '%'
           OR searchSnippet LIKE '%' || :query || '%'
           OR sourceUrl LIKE '%' || :query || '%'
        ORDER BY createdAtEpochMs DESC
        """
    )
    fun search(query: String): Flow<List<ConvertedPdfEntity>>

    @Query("SELECT * FROM converted_pdfs WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): ConvertedPdfEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: ConvertedPdfEntity): Long

    @Query("UPDATE converted_pdfs SET downloadsUri = :downloadsUri WHERE id = :id")
    suspend fun updateDownloadsUri(id: Long, downloadsUri: String?)

    @Query("DELETE FROM converted_pdfs WHERE id = :id")
    suspend fun deleteById(id: Long)
}
