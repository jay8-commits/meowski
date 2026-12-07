package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.ConvertedPdfEntity
import com.example.data.storage.PdfFileStorage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read Gizmo Downloader app name from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Gizmo Downloader", appName)
    }

    @Test
    fun `room archive dao inserts searches and deletes offline pdf records`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = db.pdfArchiveDao()
            val id = dao.insert(
                ConvertedPdfEntity(
                    title = "Kotlin Coroutines Guide",
                    sourceUrl = "https://chatgpt.com/share/test-coroutines",
                    localPdfPath = "/tmp/coroutines.pdf",
                    downloadsUri = null,
                    fileSizeBytes = 2400L,
                    pageCount = 3,
                    messageCount = 6,
                    imageCount = 1,
                    includesTimestamps = true,
                    pageFormatLabel = "A4",
                    snapshotLabel = "Archived Dec 2, 2026",
                    searchSnippet = "Structured concurrency and dispatchers explained",
                )
            )

            val all = dao.observeAll().first()
            assertEquals(1, all.size)
            assertEquals(id, all.first().id)

            val searched = dao.search("Coroutines").first()
            assertEquals(1, searched.size)

            dao.deleteById(id)
            assertTrue(dao.observeAll().first().isEmpty())

            val mediaDao = db.downloadedMediaDao()
            val mediaId = mediaDao.insert(
                com.example.data.local.DownloadedMediaEntity(
                    title = "Sample Reel",
                    platformName = "TikTok",
                    formatLabel = "MP4 HD (No Watermark)",
                    extension = "mp4",
                    mimeType = "video/mp4",
                    sourceUrl = "https://vt.tiktok.com/test/",
                    localFilePath = "/tmp/sample.mp4",
                    fileSizeBytes = 102400L,
                    noWatermark = true,
                )
            )
            val savedMedia = mediaDao.observeAll().first()
            assertEquals(1, savedMedia.size)
            assertEquals(mediaId, savedMedia.first().id)
            mediaDao.delete(savedMedia.first())
            assertTrue(mediaDao.observeAll().first().isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun `pdf file storage saves and deletes private offline pdf`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = PdfFileStorage(context)
        val temp = File(context.cacheDir, "sample_source.pdf").apply {
            writeText("%PDF-1.4 sample")
        }

        val saved = storage.saveOfflinePdf(temp, "My ChatGPT Thread!")
        assertTrue(saved.exists())
        assertTrue(saved.name.startsWith("my-chatgpt-thread_"))
        assertTrue(saved.name.endsWith(".pdf"))

        storage.deleteLocalPdf(saved.absolutePath)
        assertFalse(saved.exists())
        temp.delete()
    }
}
