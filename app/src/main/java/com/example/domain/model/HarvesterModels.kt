package com.example.domain.model

enum class HarvestQualityPreset(val label: String) {
    BEST_MP4("Best MP4 (HD)"),
    STANDARD_MP4("Standard MP4"),
    AUDIO_ONLY("Audio (M4A/MP3)"),
}

enum class HarvestItemStatus {
    IDLE,
    QUEUED,
    RESOLVING,
    DOWNLOADING,
    MUXING,
    SAVED,
    FAILED,
}

data class HarvestedVideoItem(
    val id: String,
    val title: String,
    val sourceUrl: String,
    val directMediaUrl: String? = null,
    val thumbnailUrl: String = "",
    val platform: MediaPlatform,
    val durationLabel: String = "",
    val author: String = "",
    val selected: Boolean = true,
    val status: HarvestItemStatus = HarvestItemStatus.IDLE,
    val progress: Float? = null,
    val errorMessage: String? = null,
    val savedEntityId: Long? = null,
)

sealed interface HarvesterState {
    data object Idle : HarvesterState
    data class Scraping(val statusText: String) : HarvesterState
    data class NeedsWebScrape(val url: String, val targetCount: Int, val foundCount: Int = 0) : HarvesterState
    data class Ready(
        val sourceTitle: String,
        val sourceUrl: String,
        val items: List<HarvestedVideoItem>,
    ) : HarvesterState
    data class Harvesting(
        val sourceTitle: String,
        val sourceUrl: String,
        val items: List<HarvestedVideoItem>,
        val completedCount: Int,
        val totalSelected: Int,
        val failedCount: Int,
    ) : HarvesterState
    data class Completed(
        val sourceTitle: String,
        val sourceUrl: String,
        val items: List<HarvestedVideoItem>,
        val savedCount: Int,
        val failedCount: Int,
    ) : HarvesterState
    data class Error(
        val message: String,
        val canUseWebScraper: Boolean = true,
    ) : HarvesterState
}
