package com.example.data.repository

import android.net.Uri
import com.example.data.local.ConvertedPdfEntity
import com.example.data.local.PdfArchiveDao
import com.example.data.storage.DownloadExportResult
import com.example.data.storage.PdfFileStorage
import kotlinx.coroutines.flow.Flow
import java.io.File

class PdfArchiveRepository(
    private val dao: PdfArchiveDao,
    private val storage: PdfFileStorage,
) {
    fun observeAll(): Flow<List<ConvertedPdfEntity>> = dao.observeAll()

    fun search(query: String): Flow<List<ConvertedPdfEntity>> =
        if (query.isBlank()) dao.observeAll() else dao.search(query.trim())

    suspend fun getById(id: Long): ConvertedPdfEntity? = dao.getById(id)

    suspend fun saveConvertedPdf(
        tempPdfFile: File,
        title: String,
        sourceUrl: String,
        pageCount: Int,
        messageCount: Int,
        imageCount: Int,
        includesTimestamps: Boolean,
        pageFormatLabel: String,
        snapshotLabel: String?,
        searchSnippet: String,
        autoSaveToDownloads: Boolean,
    ): Pair<ConvertedPdfEntity, DownloadExportResult?> {
        val offlineFile = storage.saveOfflinePdf(tempPdfFile, title)
        val exportResult = if (autoSaveToDownloads) {
            storage.exportToDownloads(offlineFile, title)
        } else {
            null
        }
        val downloadsUri = (exportResult as? DownloadExportResult.SavedToDownloads)?.uriString

        val draft = ConvertedPdfEntity(
            title = title,
            sourceUrl = sourceUrl,
            localPdfPath = offlineFile.absolutePath,
            downloadsUri = downloadsUri,
            fileSizeBytes = offlineFile.length(),
            pageCount = pageCount,
            messageCount = messageCount,
            imageCount = imageCount,
            includesTimestamps = includesTimestamps,
            pageFormatLabel = pageFormatLabel,
            snapshotLabel = snapshotLabel,
            searchSnippet = searchSnippet,
        )
        val insertedId = dao.insert(draft)
        return draft.copy(id = insertedId) to exportResult
    }

    suspend fun reExportToDownloads(entity: ConvertedPdfEntity): DownloadExportResult {
        val file = File(entity.localPdfPath)
        val result = storage.exportToDownloads(file, entity.title)
        if (result is DownloadExportResult.SavedToDownloads) {
            dao.updateDownloadsUri(entity.id, result.uriString)
        }
        return result
    }

    suspend fun exportToCustomUri(entity: ConvertedPdfEntity, uri: Uri): Boolean {
        val file = File(entity.localPdfPath)
        val ok = storage.writeToUri(file, uri)
        if (ok) {
            dao.updateDownloadsUri(entity.id, uri.toString())
        }
        return ok
    }

    fun getShareUri(entity: ConvertedPdfEntity): Uri? = storage.getShareUri(entity.localPdfPath)

    suspend fun delete(entity: ConvertedPdfEntity) {
        storage.deleteLocalPdf(entity.localPdfPath)
        dao.deleteById(entity.id)
    }
}
