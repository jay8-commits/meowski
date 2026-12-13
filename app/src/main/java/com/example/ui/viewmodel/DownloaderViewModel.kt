package com.example.ui.viewmodel

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.local.DownloadedMediaDao
import com.example.data.local.DownloadedMediaEntity
import com.example.data.media.MediaDownloaderService
import com.example.data.media.MediaPlatformParser
import com.example.data.media.MediaResolveOutcome
import com.example.domain.model.MediaDownloadState
import com.example.domain.model.MediaPlatform
import com.example.domain.model.MediaQualityOption
import com.example.domain.model.ResolvedMediaInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class DownloaderViewModel(
    private val service: MediaDownloaderService,
    private val mediaDao: DownloadedMediaDao,
) : ViewModel() {

    private val _urlInput = MutableStateFlow("")
    val urlInput: StateFlow<String> = _urlInput.asStateFlow()

    val validMediaUrl: StateFlow<String?> = _urlInput
        .map { MediaPlatformParser.extractMediaUrl(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val detectedPlatform: StateFlow<MediaPlatform?> = validMediaUrl
        .map { url -> url?.let { MediaPlatformParser.detectPlatform(it) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _state = MutableStateFlow<MediaDownloadState>(MediaDownloadState.Idle)
    val state: StateFlow<MediaDownloadState> = _state.asStateFlow()

    val recentMedia: StateFlow<List<DownloadedMediaEntity>> = mediaDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private var lastAutoResolvedUrl: String? = null
    private var autoWebRetriedUrl: String? = null
    private var pendingAutoDownloadOptionLabel: String? = null

    private fun isBusy(): Boolean {
        return when (_state.value) {
            is MediaDownloadState.Resolving,
            is MediaDownloadState.NeedsWebExtraction,
            is MediaDownloadState.Downloading,
            is MediaDownloadState.Muxing,
            is MediaDownloadState.Saving,
            -> true
            else -> false
        }
    }

    fun updateUrlInput(raw: String) {
        val previous = _urlInput.value
        _urlInput.value = raw
        if (_state.value is MediaDownloadState.Error || _state.value is MediaDownloadState.Success) {
            _state.value = MediaDownloadState.Idle
        }
        val extracted = MediaPlatformParser.extractMediaUrl(raw)
        val lengthDelta = kotlin.math.abs(raw.length - previous.length)
        val isReplacedPaste = previous.isNotBlank() &&
            raw != previous &&
            lengthDelta != 1 &&
            !raw.startsWith(previous) &&
            !previous.startsWith(raw)
        val looksLikePaste = (raw.length - previous.length) >= 6 || previous.isBlank() || isReplacedPaste
        if (extracted != null && looksLikePaste && extracted != lastAutoResolvedUrl && !isBusy()) {
            resolveMedia()
        }
    }

    fun pasteAndResolve(pastedText: String) {
        val extracted = MediaPlatformParser.extractMediaUrl(pastedText)
        _urlInput.value = extracted ?: pastedText.trim()
        _state.value = MediaDownloadState.Idle
        lastAutoResolvedUrl = null
        autoWebRetriedUrl = null
        pendingAutoDownloadOptionLabel = null
        if (extracted != null && !isBusy()) {
            resolveMedia()
        }
    }

    fun applySharedMediaUrl(sharedText: String) {
        val extracted = MediaPlatformParser.extractMediaUrl(sharedText) ?: return
        _urlInput.value = extracted
        _state.value = MediaDownloadState.Idle
        lastAutoResolvedUrl = null
        autoWebRetriedUrl = null
        pendingAutoDownloadOptionLabel = null
        if (!isBusy()) {
            resolveMedia()
        }
    }

    fun clearUrl() {
        _urlInput.value = ""
        lastAutoResolvedUrl = null
        autoWebRetriedUrl = null
        pendingAutoDownloadOptionLabel = null
        _state.value = MediaDownloadState.Idle
    }

    fun resolveMedia() {
        if (isBusy()) return
        autoWebRetriedUrl = null
        pendingAutoDownloadOptionLabel = null
        val mediaUrl = MediaPlatformParser.extractMediaUrl(_urlInput.value)
        if (mediaUrl == null) {
            _state.value = MediaDownloadState.Error(
                message = "Paste a valid YouTube, TikTok, Facebook, Instagram, Pinterest, X, Reddit, Threads, Vimeo, or Streamable link.",
                canRetryWithBrowser = false,
            )
            return
        }

        lastAutoResolvedUrl = mediaUrl
        _urlInput.value = mediaUrl
        val platform = MediaPlatformParser.detectPlatform(mediaUrl)

        viewModelScope.launch {
            _state.value = MediaDownloadState.Resolving(platform)
            when (val outcome = service.resolveMedia(mediaUrl)) {
                is MediaResolveOutcome.Success -> {
                    _state.value = MediaDownloadState.Ready(outcome.info)
                }
                is MediaResolveOutcome.NeedsWebExtraction -> {
                    _state.value = MediaDownloadState.NeedsWebExtraction(outcome.url, outcome.platform)
                }
                is MediaResolveOutcome.Error -> {
                    lastAutoResolvedUrl = null
                    _state.value = MediaDownloadState.Error(
                        message = outcome.message,
                        canRetryWithBrowser = true,
                    )
                }
            }
        }
    }

    fun openWebExtractor() {
        val mediaUrl = MediaPlatformParser.extractMediaUrl(_urlInput.value) ?: return
        _state.value = MediaDownloadState.NeedsWebExtraction(
            url = mediaUrl,
            platform = MediaPlatformParser.detectPlatform(mediaUrl),
        )
    }

    fun onBridgeMediaExtracted(jsonPayload: String, resolvedUrl: String?) {
        val targetUrl = MediaPlatformParser.extractMediaUrl(_urlInput.value)
            ?: resolvedUrl?.takeIf { it.isNotBlank() }
            ?: _urlInput.value.trim()
        val info = MediaPlatformParser.parseBridgeMediaJson(jsonPayload, targetUrl)
        val autoLabel = pendingAutoDownloadOptionLabel
        pendingAutoDownloadOptionLabel = null
        if (info == null || info.options.isEmpty()) {
            lastAutoResolvedUrl = null
            _state.value = MediaDownloadState.Error(
                message = "No playable video or image stream found on this page.",
                canRetryWithBrowser = true,
            )
        } else if (autoLabel != null) {
            val matched = info.options.firstOrNull { it.resolutionLabel == autoLabel } ?: info.options.first()
            _state.value = MediaDownloadState.Ready(info)
            downloadOption(info, matched)
        } else {
            _state.value = MediaDownloadState.Ready(info)
        }
    }

    fun onBridgeMediaError(message: String) {
        lastAutoResolvedUrl = null
        pendingAutoDownloadOptionLabel = null
        _state.value = MediaDownloadState.Error(message = message, canRetryWithBrowser = true)
    }

    fun cancelWebExtractor() {
        lastAutoResolvedUrl = null
        pendingAutoDownloadOptionLabel = null
        _state.value = MediaDownloadState.Idle
    }

    fun downloadOption(info: ResolvedMediaInfo, option: MediaQualityOption) {
        if (isBusy()) return
        viewModelScope.launch {
            try {
                _state.value = MediaDownloadState.Downloading(
                    optionLabel = option.label,
                    progress = null,
                    downloadedBytes = 0L,
                    totalBytes = option.sizeBytes,
                )
                val saved = service.downloadAndSaveMedia(
                    info = info,
                    option = option,
                    onDownloading = { downloaded, total ->
                        val effectiveTotal = if (total > 0L) total else option.sizeBytes
                        val ratio = if (effectiveTotal > 0L) {
                            (downloaded.toFloat() / effectiveTotal.toFloat()).coerceIn(0f, 1f)
                        } else null
                        _state.value = MediaDownloadState.Downloading(
                            optionLabel = option.label,
                            progress = ratio,
                            downloadedBytes = downloaded,
                            totalBytes = effectiveTotal,
                        )
                    },
                    onMuxing = {
                        _state.value = MediaDownloadState.Muxing(option.label)
                    },
                    onSaving = {
                        _state.value = MediaDownloadState.Saving
                    },
                )
                pendingAutoDownloadOptionLabel = null
                _state.value = MediaDownloadState.Success(
                    media = saved.entity,
                    savedToPublicGallery = saved.savedToPublicGallery,
                    needsManualSavePrompt = saved.needsManualSavePrompt,
                )
            } catch (e: Exception) {
                lastAutoResolvedUrl = null
                val alreadyFromBridge = option.id.startsWith("bridge_", ignoreCase = true)
                if (!alreadyFromBridge &&
                    info.platform == MediaPlatform.YOUTUBE &&
                    autoWebRetriedUrl != info.sourceUrl
                ) {
                    autoWebRetriedUrl = info.sourceUrl
                    pendingAutoDownloadOptionLabel = option.resolutionLabel
                    val webUrl = MediaPlatformParser.extractYouTubeVideoId(info.sourceUrl)
                        ?.let { "https://m.youtube.com/watch?v=$it" }
                        ?: info.sourceUrl
                    _state.value = MediaDownloadState.NeedsWebExtraction(
                        url = webUrl,
                        platform = MediaPlatform.YOUTUBE,
                    )
                } else {
                    pendingAutoDownloadOptionLabel = null
                    _state.value = MediaDownloadState.Error(
                        message = e.message ?: "Download failed. Try another quality or re-open the link.",
                        canRetryWithBrowser = true,
                    )
                }
            }
        }
    }

    fun exportToCustomUri(entity: DownloadedMediaEntity, uri: Uri, onDone: (Boolean) -> Unit) {
        viewModelScope.launch {
            onDone(service.exportToCustomUri(entity, uri))
        }
    }

    fun deleteMedia(entity: DownloadedMediaEntity) {
        viewModelScope.launch {
            service.deleteMedia(entity)
        }
    }

    fun getShareUri(entity: DownloadedMediaEntity): Uri? = service.getShareUri(entity)
}
