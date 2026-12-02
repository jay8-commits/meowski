package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.parser.MarkdownBlockParser
import com.example.data.pdf.EditorialPdfGenerator
import com.example.domain.model.ChatTurn
import com.example.domain.model.ConversationTranscript
import com.example.domain.model.PageSizeFormat
import com.example.domain.model.PdfExportOptions
import com.example.domain.model.SpeakerRole
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read ThreadPress app name from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("ThreadPress", appName)
    }

    @Test
    fun `editorial pdf generator creates non-empty multi-turn pdf file`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val generator = EditorialPdfGenerator(context)
        val transcript = ConversationTranscript(
            title = "Offline PDF Test Conversation",
            sourceUrl = "https://chatgpt.com/share/test-123",
            modelSlug = "gpt-4o",
            snapshotTimestampLabel = "Archived Dec 2, 2026",
            turns = listOf(
                ChatTurn(
                    index = 1,
                    role = SpeakerRole.USER,
                    timestampEpochSec = 1796231800.0,
                    timestampLabel = "Dec 2, 2026 · 9:10 AM",
                    rawText = "How do I export a clean PDF?",
                    blocks = MarkdownBlockParser.parse("How do I export a clean PDF?"),
                ),
                ChatTurn(
                    index = 2,
                    role = SpeakerRole.ASSISTANT,
                    timestampEpochSec = 1796231860.0,
                    timestampLabel = "Dec 2, 2026 · 9:11 AM",
                    rawText = "## Steps\n- Parse turns\n- Render pages\n\n```kotlin\nval ready = true\n```",
                    blocks = MarkdownBlockParser.parse(
                        "## Steps\n- Parse turns\n- Render pages\n\n```kotlin\nval ready = true\n```"
                    ),
                ),
            ),
        )

        val info = generator.generate(
            transcript = transcript,
            options = PdfExportOptions(
                includeTimestamps = true,
                includeImages = true,
                autoSaveToDownloads = false,
                pageSize = PageSizeFormat.A4,
            ),
            onPageStarted = {},
        )

        try {
            assertTrue(info.pageCount >= 1)
            assertTrue(info.tempFile.exists())
            assertTrue(info.tempFile.length() > 500)
        } finally {
            info.tempFile.delete()
        }
    }
}
