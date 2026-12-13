package com.example.ui.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.AppDatabase
import com.example.data.local.ConvertedPdfEntity
import com.example.data.network.ChatGptFetcher
import com.example.data.network.FetchOutcome
import com.example.data.parser.ChatGptShareParser
import com.example.data.pdf.EditorialPdfGenerator
import com.example.data.repository.PdfArchiveRepository
import com.example.data.storage.DownloadExportResult
import com.example.data.storage.PdfFileStorage
import com.example.domain.model.AiProvider
import com.example.domain.model.ConversationTranscript
import com.example.domain.model.ConversionState
import com.example.domain.model.PageSizeFormat
import com.example.domain.model.PdfExportOptions
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

class ConvertViewModel(
    private val fetcher: ChatGptFetcher,
    private val pdfGenerator: EditorialPdfGenerator,
    private val repository: PdfArchiveRepository,
) : ViewModel() {

    private val _urlInput = MutableStateFlow("")
    val urlInput: StateFlow<String> = _urlInput.asStateFlow()

    val validShareUrl: StateFlow<String?> = _urlInput
        .map { ChatGptShareParser.extractValidShareUrl(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val detectedProvider: StateFlow<AiProvider?> = validShareUrl
        .map { url -> url?.let { ChatGptShareParser.detectProvider(it) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _options = MutableStateFlow(PdfExportOptions())
    val options: StateFlow<PdfExportOptions> = _options.asStateFlow()

    private val _conversionState = MutableStateFlow<ConversionState>(ConversionState.Idle)
    val conversionState: StateFlow<ConversionState> = _conversionState.asStateFlow()

    private var lastAutoStartedUrl: String? = null

    private fun isBusy(): Boolean {
        return when (_conversionState.value) {
            is ConversionState.FetchingPage,
            is ConversionState.NeedsInteractiveVerification,
            is ConversionState.ExtractingMessages,
            is ConversionState.DownloadingImages,
            is ConversionState.RenderingPdf,
            is ConversionState.SavingFiles,
            -> true
            else -> false
        }
    }

    fun updateUrlInput(raw: String) {
        val previous = _urlInput.value
        _urlInput.value = raw
        if (_conversionState.value is ConversionState.Error || _conversionState.value is ConversionState.Success) {
            _conversionState.value = ConversionState.Idle
        }
        val extracted = ChatGptShareParser.extractValidShareUrl(raw)
        val lengthDelta = kotlin.math.abs(raw.length - previous.length)
        val isReplacedPaste = previous.isNotBlank() &&
            raw != previous &&
            lengthDelta != 1 &&
            !raw.startsWith(previous) &&
            !previous.startsWith(raw)
        val looksLikePaste = (raw.length - previous.length) >= 6 || previous.isBlank() || isReplacedPaste
        if (extracted != null && looksLikePaste && extracted != lastAutoStartedUrl && !isBusy()) {
            startConversion()
        }
    }

    fun pasteAndConvert(pastedText: String) {
        val extracted = ChatGptShareParser.extractValidShareUrl(pastedText)
        _urlInput.value = extracted ?: pastedText.trim()
        _conversionState.value = ConversionState.Idle
        lastAutoStartedUrl = null
        if (extracted != null && !isBusy()) {
            startConversion()
        }
    }

    fun applySharedText(sharedText: String) {
        val extracted = ChatGptShareParser.extractValidShareUrl(sharedText)
        val normalized = extracted ?: sharedText.trim()
        if (normalized.isNotEmpty()) {
            _urlInput.value = normalized
            _conversionState.value = ConversionState.Idle
            lastAutoStartedUrl = null
            if (extracted != null && !isBusy()) {
                startConversion()
            }
        }
    }

    fun clearUrl() {
        _urlInput.value = ""
        lastAutoStartedUrl = null
        _conversionState.value = ConversionState.Idle
    }

    fun toggleIncludeTimestamps() {
        _options.update { it.copy(includeTimestamps = !it.includeTimestamps) }
    }

    fun toggleIncludeImages() {
        _options.update { it.copy(includeImages = !it.includeImages) }
    }

    fun toggleAutoSaveToDownloads() {
        _options.update { it.copy(autoSaveToDownloads = !it.autoSaveToDownloads) }
    }

    fun setPageSize(format: PageSizeFormat) {
        _options.update { it.copy(pageSize = format) }
    }

    fun startConversion() {
        if (isBusy()) return
        val shareUrl = ChatGptShareParser.extractValidShareUrl(_urlInput.value)
        if (shareUrl == null) {
            _conversionState.value = ConversionState.Error(
                message = "Please enter a valid AI conversation share link (ChatGPT, Claude, Gemini, Perplexity, Grok, DeepSeek, Poe, or Copilot).",
                canRetryWithBrowser = false,
            )
            return
        }

        lastAutoStartedUrl = shareUrl
        _urlInput.value = shareUrl

        viewModelScope.launch {
            _conversionState.value = ConversionState.FetchingPage
            when (val outcome = fetcher.fetchSharePage(shareUrl)) {
                is FetchOutcome.Success -> {
                    finalizeTranscript(outcome.transcript)
                }
                is FetchOutcome.NeedsBrowserVerification -> {
                    _conversionState.value = ConversionState.NeedsInteractiveVerification(outcome.url)
                }
                is FetchOutcome.Error -> {
                    lastAutoStartedUrl = null
                    _conversionState.value = ConversionState.Error(
                        message = outcome.message,
                        canRetryWithBrowser = true,
                    )
                }
            }
        }
    }

    fun openInteractiveVerification() {
        val shareUrl = ChatGptShareParser.extractValidShareUrl(_urlInput.value) ?: return
        _conversionState.value = ConversionState.NeedsInteractiveVerification(url = shareUrl)
    }

    fun onBrowserBridgeExtracted(jsonPayload: String, resolvedUrl: String? = null) {
        val currentUrl = ChatGptShareParser.extractValidShareUrl(_urlInput.value)
            ?: resolvedUrl?.takeIf { it.isNotBlank() }
            ?: _urlInput.value.trim()
        viewModelScope.launch {
            _conversionState.value = ConversionState.ExtractingMessages
            val transcript = ChatGptShareParser.parseBridgeJson(jsonPayload, currentUrl)
            if (transcript == null || transcript.turns.isEmpty()) {
                lastAutoStartedUrl = null
                _conversionState.value = ConversionState.Error(
                    message = "Could not extract messages from this shared link. Please verify the link is public and try again.",
                    canRetryWithBrowser = true,
                )
            } else {
                finalizeTranscript(transcript)
            }
        }
    }

    fun cancelInteractiveVerification() {
        lastAutoStartedUrl = null
        _conversionState.value = ConversionState.Idle
    }

    fun onBrowserVerificationFailed(message: String) {
        lastAutoStartedUrl = null
        _conversionState.value = ConversionState.Error(
            message = message,
            canRetryWithBrowser = true,
        )
    }

    fun resetState() {
        _conversionState.value = ConversionState.Idle
    }

    fun getShareUri(entity: ConvertedPdfEntity): Uri? = repository.getShareUri(entity)

    fun exportSuccessToCustomUri(entity: ConvertedPdfEntity, uri: Uri, onDone: (Boolean) -> Unit) {
        viewModelScope.launch {
            val ok = repository.exportToCustomUri(entity, uri)
            if (ok) {
                val updated = repository.getById(entity.id) ?: entity
                val current = _conversionState.value
                if (current is ConversionState.Success) {
                    _conversionState.value = current.copy(
                        pdf = updated,
                        savedToDownloads = true,
                        needsManualDownloadsPrompt = false,
                    )
                }
            }
            onDone(ok)
        }
    }

    private suspend fun finalizeTranscript(initialTranscript: ConversationTranscript) {
        val currentOptions = _options.value
        var tempPdfFile: File? = null
        try {
            val totalImages = if (currentOptions.includeImages) {
                initialTranscript.turns.sumOf { it.images.size }
            } else 0

            val enrichedTranscript = if (totalImages > 0) {
                _conversionState.value = ConversionState.DownloadingImages(0, totalImages)
                fetcher.downloadImages(initialTranscript) { done, total ->
                    _conversionState.value = ConversionState.DownloadingImages(done, total)
                }
            } else {
                initialTranscript
            }

            _conversionState.value = ConversionState.RenderingPdf(1)
            val generated = pdfGenerator.generate(
                transcript = enrichedTranscript,
                options = currentOptions,
                onPageStarted = { page ->
                    _conversionState.value = ConversionState.RenderingPdf(page)
                },
            )
            tempPdfFile = generated.tempFile

            _conversionState.value = ConversionState.SavingFiles
            val snippet = enrichedTranscript.turns
                .take(4)
                .joinToString(" ") { it.rawText }
                .replace(Regex("\\s+"), " ")
                .take(260)

            val embeddedImageCount = if (currentOptions.includeImages) {
                enrichedTranscript.turns.sumOf { turn -> turn.images.count { it.localFilePath != null } }
            } else 0

            val (savedEntity, downloadResult) = repository.saveConvertedPdf(
                tempPdfFile = generated.tempFile,
                title = enrichedTranscript.title,
                sourceUrl = enrichedTranscript.sourceUrl,
                pageCount = generated.pageCount,
                messageCount = enrichedTranscript.turns.size,
                imageCount = embeddedImageCount,
                includesTimestamps = currentOptions.includeTimestamps,
                pageFormatLabel = currentOptions.pageSize.label,
                snapshotLabel = enrichedTranscript.snapshotTimestampLabel,
                searchSnippet = snippet,
                autoSaveToDownloads = currentOptions.autoSaveToDownloads,
            )

            _conversionState.value = ConversionState.Success(
                pdf = savedEntity,
                savedToDownloads = downloadResult is DownloadExportResult.SavedToDownloads,
                needsManualDownloadsPrompt = downloadResult is DownloadExportResult.RequiresSafSave,
            )
        } catch (e: Exception) {
            lastAutoStartedUrl = null
            _conversionState.value = ConversionState.Error(
                message = e.message ?: "Failed to generate PDF from conversation.",
                canRetryWithBrowser = false,
            )
        } finally {
            runCatching { tempPdfFile?.delete() }
            fetcher.clearCachedImages()
        }
    }
}

class LibraryViewModel(
    private val repository: PdfArchiveRepository,
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val pdfs: StateFlow<List<ConvertedPdfEntity>> = _searchQuery
        .flatMapLatest { query -> repository.search(query) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun deletePdf(entity: ConvertedPdfEntity) {
        viewModelScope.launch {
            repository.delete(entity)
        }
    }

    fun reExportToDownloads(entity: ConvertedPdfEntity, onResult: (DownloadExportResult) -> Unit) {
        viewModelScope.launch {
            onResult(repository.reExportToDownloads(entity))
        }
    }

    fun exportToCustomUri(entity: ConvertedPdfEntity, uri: Uri, onDone: (Boolean) -> Unit) {
        viewModelScope.launch {
            onDone(repository.exportToCustomUri(entity, uri))
        }
    }

    suspend fun getPdfById(id: Long): ConvertedPdfEntity? = repository.getById(id)

    fun getShareUri(entity: ConvertedPdfEntity): Uri? = repository.getShareUri(entity)
}

class ThreadPressViewModelFactory(application: Application) : ViewModelProvider.Factory {
    private val appContext = application.applicationContext
    private val database by lazy { AppDatabase.getInstance(appContext) }
    private val storage by lazy { PdfFileStorage(appContext) }
    private val repository by lazy { PdfArchiveRepository(database.pdfArchiveDao(), storage) }
    private val fetcher by lazy { ChatGptFetcher(appContext) }
    private val pdfGenerator by lazy { EditorialPdfGenerator(appContext) }
    private val mediaService by lazy {
        com.example.data.media.MediaDownloaderService(appContext, database.downloadedMediaDao())
    }
    private val harvesterService by lazy {
        com.example.data.media.VideoHarvesterService(mediaService)
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return when {
            modelClass.isAssignableFrom(ConvertViewModel::class.java) ->
                ConvertViewModel(fetcher, pdfGenerator, repository) as T
            modelClass.isAssignableFrom(LibraryViewModel::class.java) ->
                LibraryViewModel(repository) as T
            modelClass.isAssignableFrom(DownloaderViewModel::class.java) ->
                DownloaderViewModel(mediaService, database.downloadedMediaDao()) as T
            modelClass.isAssignableFrom(HarvesterViewModel::class.java) ->
                HarvesterViewModel(harvesterService) as T
            else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}
