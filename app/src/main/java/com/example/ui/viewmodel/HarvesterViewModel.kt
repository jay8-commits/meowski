package com.example.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.media.HarvesterScrapeOutcome
import com.example.data.media.MediaPlatformParser
import com.example.data.media.VideoHarvesterParser
import com.example.data.media.VideoHarvesterService
import com.example.domain.model.HarvestItemStatus
import com.example.domain.model.HarvestQualityPreset
import com.example.domain.model.HarvestedVideoItem
import com.example.domain.model.HarvesterState
import com.example.domain.model.MediaPlatform
import com.example.domain.model.ResolvedMediaInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class HarvesterViewModel(
    private val harvesterService: VideoHarvesterService,
) : ViewModel() {

    private val _urlInput = MutableStateFlow("")
    val urlInput: StateFlow<String> = _urlInput.asStateFlow()

    val validUrl: StateFlow<String?> = _urlInput
        .map { VideoHarvesterParser.extractUrl(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /**
     * Number of videos the user wants to harvest/download ("ako pipili kung ilan yung idodownload").
     * Null or <= 0 means "All scraped videos".
     */
    private val _targetCount = MutableStateFlow(5)
    val targetCount: StateFlow<Int> = _targetCount.asStateFlow()

    private val _selectAllMode = MutableStateFlow(false)
    val selectAllMode: StateFlow<Boolean> = _selectAllMode.asStateFlow()

    private val _qualityPreset = MutableStateFlow(HarvestQualityPreset.BEST_MP4)
    val qualityPreset: StateFlow<HarvestQualityPreset> = _qualityPreset.asStateFlow()

    private val _state = MutableStateFlow<HarvesterState>(HarvesterState.Idle)
    val state: StateFlow<HarvesterState> = _state.asStateFlow()

    private val _pendingWebExtract = MutableStateFlow<Pair<String, MediaPlatform>?>(null)
    val pendingWebExtract: StateFlow<Pair<String, MediaPlatform>?> = _pendingWebExtract.asStateFlow()

    private var webExtractDeferred: CompletableDeferred<ResolvedMediaInfo?>? = null
    private var lastAutoScrapedUrl: String? = null
    private var batchJob: Job? = null

    private fun isBusy(): Boolean {
        return when (_state.value) {
            is HarvesterState.Scraping,
            is HarvesterState.NeedsWebScrape,
            is HarvesterState.Harvesting,
            -> true
            else -> false
        }
    }

    fun updateUrlInput(raw: String) {
        val previous = _urlInput.value
        _urlInput.value = raw
        if (_state.value is HarvesterState.Error || _state.value is HarvesterState.Completed) {
            _state.value = HarvesterState.Idle
        }
        val extracted = VideoHarvesterParser.extractUrl(raw)
        val lengthDelta = kotlin.math.abs(raw.length - previous.length)
        val isReplacedPaste = previous.isNotBlank() &&
            raw != previous &&
            lengthDelta != 1 &&
            !raw.startsWith(previous) &&
            !previous.startsWith(raw)
        val looksLikePaste = (raw.length - previous.length) >= 6 || previous.isBlank() || isReplacedPaste
        if (extracted != null && looksLikePaste && extracted != lastAutoScrapedUrl && !isBusy()) {
            startAutoScrape()
        }
    }

    fun pasteAndScrape(pastedText: String) {
        val extracted = VideoHarvesterParser.extractUrl(pastedText)
        _urlInput.value = extracted ?: pastedText.trim()
        _state.value = HarvesterState.Idle
        lastAutoScrapedUrl = null
        if (extracted != null && !isBusy()) {
            startAutoScrape()
        }
    }

    fun clearUrl() {
        batchJob?.cancel()
        webExtractDeferred?.complete(null)
        _pendingWebExtract.value = null
        _urlInput.value = ""
        lastAutoScrapedUrl = null
        _state.value = HarvesterState.Idle
    }

    fun setTargetCount(count: Int) {
        val clamped = count.coerceIn(1, 50)
        _selectAllMode.value = false
        _targetCount.value = clamped
        applySelectionQuota(limit = clamped)
    }

    fun setSelectAllMode() {
        _selectAllMode.value = true
        applySelectionQuota(limit = Int.MAX_VALUE)
    }

    fun setQualityPreset(preset: HarvestQualityPreset) {
        _qualityPreset.value = preset
    }

    private fun applySelectionQuota(limit: Int) {
        val current = _state.value
        val updatedItems = when (current) {
            is HarvesterState.Ready -> current.items.mapIndexed { idx, item ->
                item.copy(selected = idx < limit)
            }
            is HarvesterState.Completed -> current.items.mapIndexed { idx, item ->
                item.copy(selected = idx < limit, status = HarvestItemStatus.IDLE, progress = null, errorMessage = null)
            }
            else -> null
        } ?: return

        when (current) {
            is HarvesterState.Ready -> _state.value = current.copy(items = updatedItems)
            is HarvesterState.Completed -> _state.value = HarvesterState.Ready(
                sourceTitle = current.sourceTitle,
                sourceUrl = current.sourceUrl,
                items = updatedItems,
            )
            else -> Unit
        }
    }

    fun startAutoScrape(forceBrowser: Boolean = false) {
        if (isBusy()) return
        val targetUrl = VideoHarvesterParser.extractUrl(_urlInput.value)
        if (targetUrl == null) {
            _state.value = HarvesterState.Error(
                message = "Paste a valid channel, profile, playlist, subreddit, board, or webpage link.",
                canUseWebScraper = false,
            )
            return
        }

        lastAutoScrapedUrl = targetUrl
        _urlInput.value = targetUrl

        val desired = if (_selectAllMode.value) 25 else _targetCount.value
        if (forceBrowser) {
            _state.value = HarvesterState.NeedsWebScrape(targetUrl, desired)
            return
        }

        viewModelScope.launch {
            _state.value = HarvesterState.Scraping("Auto-scraping videos from page…")
            when (val outcome = harvesterService.scrapeVideos(targetUrl, desired)) {
                is HarvesterScrapeOutcome.Success -> {
                    val limit = if (_selectAllMode.value) Int.MAX_VALUE else _targetCount.value
                    val quotaItems = outcome.items.mapIndexed { idx, item ->
                        item.copy(selected = idx < limit)
                    }
                    _state.value = HarvesterState.Ready(
                        sourceTitle = outcome.sourceTitle,
                        sourceUrl = outcome.sourceUrl,
                        items = quotaItems,
                    )
                }
                is HarvesterScrapeOutcome.NeedsWebScrape -> {
                    _state.value = HarvesterState.NeedsWebScrape(outcome.url, desired)
                }
                is HarvesterScrapeOutcome.Error -> {
                    lastAutoScrapedUrl = null
                    _state.value = HarvesterState.Error(
                        message = outcome.message,
                        canUseWebScraper = outcome.canUseWebScraper,
                    )
                }
            }
        }
    }

    fun onWebScrapeProgress(foundCount: Int) {
        val cur = _state.value as? HarvesterState.NeedsWebScrape ?: return
        if (foundCount > cur.foundCount) {
            _state.value = cur.copy(foundCount = foundCount)
        }
    }

    fun onWebScrapeFinished(jsonPayload: String, resolvedUrl: String?) {
        val (title, parsedItems) = VideoHarvesterParser.parseBridgeHarvestJson(jsonPayload)
        if (parsedItems.isEmpty()) {
            lastAutoScrapedUrl = null
            _state.value = HarvesterState.Error(
                message = "No playable videos found on that page. Try scrolling down first or paste another URL.",
                canUseWebScraper = true,
            )
            return
        }
        val limit = if (_selectAllMode.value) Int.MAX_VALUE else _targetCount.value
        val quotaItems = parsedItems.mapIndexed { idx, item ->
            item.copy(selected = idx < limit)
        }
        _state.value = HarvesterState.Ready(
            sourceTitle = title,
            sourceUrl = resolvedUrl ?: _urlInput.value,
            items = quotaItems,
        )
    }

    fun onWebScrapeError(message: String) {
        lastAutoScrapedUrl = null
        _state.value = HarvesterState.Error(
            message = message,
            canUseWebScraper = true,
        )
    }

    fun cancelWebScrape() {
        lastAutoScrapedUrl = null
        _state.value = HarvesterState.Idle
    }

    fun toggleItemSelection(id: String) {
        val ready = _state.value as? HarvesterState.Ready ?: return
        val updated = ready.items.map { if (it.id == id) it.copy(selected = !it.selected) else it }
        _state.value = ready.copy(items = updated)
    }

    fun deselectAll() {
        val ready = _state.value as? HarvesterState.Ready ?: return
        _state.value = ready.copy(items = ready.items.map { it.copy(selected = false) })
    }

    fun startBatchHarvest(retryFailedOnly: Boolean = false) {
        if (_state.value is HarvesterState.Harvesting) return

        val (sourceTitle, sourceUrl, baseItems) = when (val cur = _state.value) {
            is HarvesterState.Ready -> Triple(cur.sourceTitle, cur.sourceUrl, cur.items)
            is HarvesterState.Completed -> Triple(cur.sourceTitle, cur.sourceUrl, cur.items)
            else -> return
        }

        val itemsToRun = baseItems.map { item ->
            val shouldRun = if (retryFailedOnly) {
                item.status == HarvestItemStatus.FAILED
            } else {
                item.selected
            }
            if (shouldRun) {
                item.copy(
                    status = HarvestItemStatus.QUEUED,
                    progress = null,
                    errorMessage = null,
                )
            } else {
                item
            }
        }

        val totalSelected = itemsToRun.count { it.status == HarvestItemStatus.QUEUED }
        if (totalSelected == 0) return

        val preset = _qualityPreset.value

        batchJob = viewModelScope.launch {
            var working = itemsToRun
            var savedCount = working.count { it.status == HarvestItemStatus.SAVED }
            var failedCount = 0

            fun emitProgress() {
                _state.value = HarvesterState.Harvesting(
                    sourceTitle = sourceTitle,
                    sourceUrl = sourceUrl,
                    items = working,
                    completedCount = savedCount,
                    totalSelected = totalSelected,
                    failedCount = failedCount,
                )
            }

            fun updateItem(id: String, transform: (HarvestedVideoItem) -> HarvestedVideoItem) {
                working = working.map { if (it.id == id) transform(it) else it }
                emitProgress()
            }

            emitProgress()

            try {
                for (item in working) {
                    if (item.status != HarvestItemStatus.QUEUED) continue

                    try {
                        val saved = harvesterService.resolveAndDownloadItem(
                            item = item,
                            preset = preset,
                            onResolving = {
                                updateItem(item.id) {
                                    it.copy(status = HarvestItemStatus.RESOLVING, progress = null)
                                }
                            },
                            onDownloading = { downloaded, total ->
                                val ratio = if (total > 0L) (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
                                updateItem(item.id) {
                                    it.copy(status = HarvestItemStatus.DOWNLOADING, progress = ratio)
                                }
                            },
                            onMuxing = {
                                updateItem(item.id) {
                                    it.copy(status = HarvestItemStatus.MUXING, progress = null)
                                }
                            },
                            onNeedsWebExtraction = { extractUrl, extractPlatform ->
                                requestSilentWebExtraction(extractUrl, extractPlatform)
                            },
                        )
                        savedCount++
                        updateItem(item.id) {
                            it.copy(
                                status = HarvestItemStatus.SAVED,
                                progress = 1f,
                                savedEntityId = saved.entity.id,
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failedCount++
                        updateItem(item.id) {
                            it.copy(
                                status = HarvestItemStatus.FAILED,
                                progress = null,
                                errorMessage = e.message ?: "Download failed",
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                working = working.map {
                    if (it.status == HarvestItemStatus.QUEUED ||
                        it.status == HarvestItemStatus.RESOLVING ||
                        it.status == HarvestItemStatus.DOWNLOADING ||
                        it.status == HarvestItemStatus.MUXING
                    ) {
                        it.copy(status = HarvestItemStatus.IDLE, progress = null)
                    } else it
                }
            }

            _state.value = HarvesterState.Completed(
                sourceTitle = sourceTitle,
                sourceUrl = sourceUrl,
                items = working,
                savedCount = savedCount,
                failedCount = failedCount,
            )
        }
    }

    fun cancelBatchHarvest() {
        batchJob?.cancel()
        batchJob = null
        webExtractDeferred?.complete(null)
        _pendingWebExtract.value = null
    }

    private suspend fun requestSilentWebExtraction(url: String, platform: MediaPlatform): ResolvedMediaInfo? {
        webExtractDeferred?.cancel()
        val deferred = CompletableDeferred<ResolvedMediaInfo?>()
        webExtractDeferred = deferred
        _pendingWebExtract.value = url to platform
        return try {
            withTimeoutOrNull(20_000L) {
                deferred.await()
            }
        } finally {
            if (_pendingWebExtract.value?.first == url) {
                _pendingWebExtract.value = null
            }
            if (webExtractDeferred === deferred) {
                webExtractDeferred = null
            }
        }
    }

    fun onItemWebExtracted(jsonPayload: String, resolvedUrl: String?) {
        val sourceUrl = resolvedUrl ?: _pendingWebExtract.value?.first.orEmpty()
        val parsed = MediaPlatformParser.parseBridgeMediaJson(jsonPayload, sourceUrl)
        webExtractDeferred?.complete(parsed)
        _pendingWebExtract.value = null
    }

    fun onItemWebExtractionError() {
        webExtractDeferred?.complete(null)
        _pendingWebExtract.value = null
    }

    fun backToSelection() {
        val comp = _state.value as? HarvesterState.Completed ?: return
        _state.value = HarvesterState.Ready(
            sourceTitle = comp.sourceTitle,
            sourceUrl = comp.sourceUrl,
            items = comp.items.map { it.copy(status = HarvestItemStatus.IDLE, progress = null, errorMessage = null) },
        )
    }
}
