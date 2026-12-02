package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "downloaded_media")
data class DownloadedMediaEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val title: String,
    val platformName: String,
    val formatLabel: String,
    val extension: String,
    val mimeType: String,
    val sourceUrl: String,
    val localFilePath: String,
    val publicUri: String? = null,
    val fileSizeBytes: Long,
    val noWatermark: Boolean = true,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
)
