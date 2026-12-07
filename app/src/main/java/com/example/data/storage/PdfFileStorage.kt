package com.example.data.storage

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface DownloadExportResult {
    data class SavedToDownloads(val uriString: String) : DownloadExportResult
    data class RequiresSafSave(val suggestedFileName: String) : DownloadExportResult
    data class Failed(val reason: String) : DownloadExportResult
}

class PdfFileStorage(private val context: Context) {

    private val privatePdfDir: File
        get() = File(context.filesDir, "pdfs").apply { if (!exists()) mkdirs() }

    suspend fun saveOfflinePdf(tempPdfFile: File, title: String): File = withContext(Dispatchers.IO) {
        val safeName = buildSafeFileName(title)
        val destination = File(privatePdfDir, safeName)
        tempPdfFile.inputStream().use { input ->
            destination.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        destination
    }

    suspend fun exportToDownloads(sourceFile: File, title: String): DownloadExportResult =
        withContext(Dispatchers.IO) {
            if (!sourceFile.exists()) {
                return@withContext DownloadExportResult.Failed("Offline PDF file is missing.")
            }

            val fileName = buildSafeFileName(title)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                return@withContext DownloadExportResult.RequiresSafSave(fileName)
            }

            try {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                    put(
                        MediaStore.Downloads.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/GizmoDownloader",
                    )
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }

                val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return@withContext DownloadExportResult.Failed("Could not create file in Downloads.")

                resolver.openOutputStream(itemUri)?.use { out ->
                    sourceFile.inputStream().use { input ->
                        input.copyTo(out)
                    }
                } ?: run {
                    resolver.delete(itemUri, null, null)
                    return@withContext DownloadExportResult.Failed("Could not write to Downloads.")
                }

                val publishValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(itemUri, publishValues, null, null)
                DownloadExportResult.SavedToDownloads(itemUri.toString())
            } catch (e: Exception) {
                DownloadExportResult.Failed(e.message ?: "Failed to save to Downloads.")
            }
        }

    suspend fun writeToUri(sourceFile: File, destinationUri: Uri): Boolean =
        withContext(Dispatchers.IO) {
            if (!sourceFile.exists()) return@withContext false
            try {
                context.contentResolver.openOutputStream(destinationUri)?.use { out ->
                    sourceFile.inputStream().use { input ->
                        input.copyTo(out)
                    }
                } != null
            } catch (_: Exception) {
                false
            }
        }

    fun getShareUri(localPdfPath: String): Uri? {
        val file = File(localPdfPath)
        if (!file.exists()) return null
        return FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
    }

    suspend fun deleteLocalPdf(localPdfPath: String) = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(localPdfPath)
            if (file.exists()) file.delete()
        }
    }

    fun buildSafeFileName(title: String): String {
        val slug = title
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(44)
            .ifBlank { "chatgpt-conversation" }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return "${slug}_${stamp}.pdf"
    }
}
