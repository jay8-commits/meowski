package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "converted_pdfs")
data class ConvertedPdfEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String,
    val sourceUrl: String,
    val localPdfPath: String,
    val downloadsUri: String?,
    val fileSizeBytes: Long,
    val pageCount: Int,
    val messageCount: Int,
    val imageCount: Int,
    val includesTimestamps: Boolean,
    val pageFormatLabel: String,
    val snapshotLabel: String?,
    val searchSnippet: String,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
)
