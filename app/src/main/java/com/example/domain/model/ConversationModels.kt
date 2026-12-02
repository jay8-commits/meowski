package com.example.domain.model

import com.example.data.local.ConvertedPdfEntity

enum class AiProvider(val displayName: String) {
    CHATGPT("ChatGPT"),
    CLAUDE("Claude"),
    GEMINI("Gemini"),
    PERPLEXITY("Perplexity"),
    GROK("Grok"),
    DEEPSEEK("DeepSeek"),
    POE("Poe"),
    COPILOT("Copilot"),
    AI_CHAT("AI Chat"),
}

enum class SpeakerRole(val displayName: String) {
    USER("You"),
    ASSISTANT("AI"),
    SYSTEM("Context"),
}

enum class PageSizeFormat(
    val label: String,
    val widthPoints: Int,
    val heightPoints: Int,
) {
    A4("A4", 595, 842),
    LETTER("US Letter", 612, 792),
}

data class PdfExportOptions(
    val includeTimestamps: Boolean = true,
    val includeImages: Boolean = true,
    val autoSaveToDownloads: Boolean = true,
    val pageSize: PageSizeFormat = PageSizeFormat.A4,
)

sealed interface ContentBlock {
    data class Paragraph(val text: String) : ContentBlock
    data class Heading(val level: Int, val text: String) : ContentBlock
    data class CodeBlock(val language: String, val code: String) : ContentBlock
    data class BulletList(val items: List<String>, val ordered: Boolean = false) : ContentBlock
    data class Quote(val text: String) : ContentBlock
}

data class ImageAttachment(
    val sourceUrl: String,
    val altText: String = "",
    val localFilePath: String? = null,
)

data class ChatTurn(
    val index: Int,
    val role: SpeakerRole,
    val timestampEpochSec: Double? = null,
    val timestampLabel: String? = null,
    val rawText: String,
    val blocks: List<ContentBlock>,
    val images: List<ImageAttachment> = emptyList(),
)

data class ConversationTranscript(
    val title: String,
    val sourceUrl: String,
    val provider: AiProvider = AiProvider.CHATGPT,
    val modelSlug: String? = null,
    val snapshotTimestampLabel: String? = null,
    val capturedAtEpochMs: Long = System.currentTimeMillis(),
    val turns: List<ChatTurn>,
)

sealed interface ConversionState {
    data object Idle : ConversionState
    data object FetchingPage : ConversionState
    data class NeedsInteractiveVerification(val url: String) : ConversionState
    data object ExtractingMessages : ConversionState
    data class DownloadingImages(val completed: Int, val total: Int) : ConversionState
    data class RenderingPdf(val currentPage: Int) : ConversionState
    data object SavingFiles : ConversionState
    data class Success(
        val pdf: ConvertedPdfEntity,
        val savedToDownloads: Boolean,
        val needsManualDownloadsPrompt: Boolean = false,
    ) : ConversionState
    data class Error(
        val message: String,
        val canRetryWithBrowser: Boolean = false,
    ) : ConversionState
}
