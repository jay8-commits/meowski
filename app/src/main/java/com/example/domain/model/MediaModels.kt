package com.example.domain.model

import com.example.data.local.DownloadedMediaEntity

enum class MediaPlatform(val displayName: String) {
    YOUTUBE("YouTube"),
    TIKTOK("TikTok"),
    FACEBOOK("Facebook"),
    INSTAGRAM("Instagram"),
    PINTEREST("Pinterest"),
    TWITTER_X("X / Twitter"),
    REDDIT("Reddit"),
    THREADS("Threads"),
    VIMEO("Vimeo"),
    STREAMABLE("Streamable"),
    OTHER("Web Media"),
}

enum class MediaFormatType(val displayLabel: String) {
    MP4_VIDEO("MP4 Video"),
    AUDIO("Audio"),
    IMAGE("Image"),
}

data class MediaQualityOption(
    val id: String,
    val label: String,
    val resolutionLabel: String,
    val formatType: MediaFormatType,
    val extension: String,
    val mimeType: String,
    val downloadUrl: String,
    val pairedAudioUrl: String? = null,
    val sizeBytes: Long = 0L,
    val noWatermark: Boolean = true,
    val customUserAgent: String? = null,
    val customReferer: String? = null,
)

data class ResolvedMediaInfo(
    val title: String,
    val author: String = "",
    val platform: MediaPlatform,
    val sourceUrl: String,
    val thumbnailUrl: String = "",
    val durationSeconds: Int = 0,
    val options: List<MediaQualityOption>,
)

sealed interface MediaDownloadState {
    data object Idle : MediaDownloadState
    data class Resolving(val platform: MediaPlatform) : MediaDownloadState
    data class NeedsWebExtraction(val url: String, val platform: MediaPlatform) : MediaDownloadState
    data class Ready(val info: ResolvedMediaInfo) : MediaDownloadState
    data class Downloading(
        val optionLabel: String,
        val progress: Float?,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : MediaDownloadState
    data class Muxing(val optionLabel: String) : MediaDownloadState
    data object Saving : MediaDownloadState
    data class Success(
        val media: DownloadedMediaEntity,
        val savedToPublicGallery: Boolean,
        val needsManualSavePrompt: Boolean = false,
    ) : MediaDownloadState
    data class Error(
        val message: String,
        val canRetryWithBrowser: Boolean = false,
    ) : MediaDownloadState
}
