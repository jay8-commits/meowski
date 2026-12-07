package com.example.ui.screens

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.outlined.AutoAwesomeMotion
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.local.ConvertedPdfEntity
import com.example.domain.model.ConversionState
import com.example.domain.model.PageSizeFormat
import com.example.ui.components.WebVerificationSheet
import com.example.ui.viewmodel.ConvertViewModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConvertScreen(
    viewModel: ConvertViewModel,
    snackbarHostState: SnackbarHostState,
    onOpenReader: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()

    val urlInput by viewModel.urlInput.collectAsStateWithLifecycle()
    val validUrl by viewModel.validShareUrl.collectAsStateWithLifecycle()
    val detectedProvider by viewModel.detectedProvider.collectAsStateWithLifecycle()
    val options by viewModel.options.collectAsStateWithLifecycle()
    val conversionState by viewModel.conversionState.collectAsStateWithLifecycle()

    val pendingSafPdf = (conversionState as? ConversionState.Success)?.pdf
    val safSaveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/pdf"),
    ) { uri ->
        if (uri != null && pendingSafPdf != null) {
            viewModel.exportSuccessToCustomUri(pendingSafPdf, uri) { saved ->
                scope.launch {
                    snackbarHostState.showSnackbar(
                        if (saved) "PDF saved to selected folder." else "Could not write PDF file."
                    )
                }
            }
        }
    }

    fun pasteFromClipboard() {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
        if (clipText.isNullOrBlank()) {
            scope.launch {
                snackbarHostState.showSnackbar("Clipboard is empty. Copy an AI conversation share link first.")
            }
        } else {
            focusManager.clearFocus()
            viewModel.pasteAndConvert(clipText)
        }
    }

    fun sharePdf(entity: ConvertedPdfEntity) {
        val uri = viewModel.getShareUri(entity)
        if (uri == null) {
            scope.launch { snackbarHostState.showSnackbar("Offline PDF file is unavailable.") }
            return
        }
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, entity.title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(shareIntent, context.getString(R.string.action_share_pdf)))
    }

    val isProcessing = conversionState is ConversionState.FetchingPage ||
        conversionState is ConversionState.NeedsInteractiveVerification ||
        conversionState is ConversionState.ExtractingMessages ||
        conversionState is ConversionState.DownloadingImages ||
        conversionState is ConversionState.RenderingPdf ||
        conversionState is ConversionState.SavingFiles

    LaunchedEffect(conversionState) {
        val err = conversionState as? ConversionState.Error
        if (err != null) {
            snackbarHostState.showSnackbar(err.message)
        }
    }

    if (conversionState is ConversionState.NeedsInteractiveVerification) {
        val verifyState = conversionState as ConversionState.NeedsInteractiveVerification
        WebVerificationSheet(
            url = verifyState.url,
            onExtractedJson = { json, resolvedUrl ->
                viewModel.onBrowserBridgeExtracted(json, resolvedUrl)
            },
            onError = { msg -> viewModel.onBrowserVerificationFailed(msg) },
            onDismiss = { viewModel.cancelInteractiveVerification() },
        )
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 660.dp),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            // Luxury Editorial Header & Framed Banner
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = stringResource(R.string.tagline_editorial),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                    }

                    Text(
                        text = stringResource(R.string.convert_hero_title),
                        style = MaterialTheme.typography.displaySmall,
                        color = MaterialTheme.colorScheme.onBackground,
                    )

                    Card(
                        shape = MaterialTheme.shapes.large,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(132.dp),
                        ) {
                            Image(
                                painter = painterResource(id = R.drawable.img_editorial_press_1796231882763),
                                contentDescription = "Editorial paper sheets and archival ink seal",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(
                                        Brush.verticalGradient(
                                            colors = listOf(
                                                Color.Black.copy(alpha = 0.08f),
                                                Color.Black.copy(alpha = 0.68f),
                                            ),
                                        )
                                    ),
                            )
                            Column(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = "Paste a link for instant archival typesetting",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = Color.White,
                                )
                                Text(
                                    text = "Timestamps · Code blocks · Embedded & web images",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White.copy(alpha = 0.84f),
                                )
                            }
                        }
                    }
                }
            }

            // Supported AI Providers Rail
            item {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(
                        listOf(
                            "ChatGPT",
                            "Claude",
                            "Gemini",
                            "Perplexity",
                            "Grok",
                            "DeepSeek",
                            "Poe",
                            "Copilot",
                        )
                    ) { aiName ->
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Text(
                                text = aiName,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }

            // Primary Command Card
            item {
                Card(
                    shape = MaterialTheme.shapes.large,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                    ),
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.url_field_label),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )

                            FilledTonalButton(
                                onClick = ::pasteFromClipboard,
                                enabled = !isProcessing,
                                shape = MaterialTheme.shapes.small,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("paste_link_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentPaste,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.action_paste_link),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }

                        OutlinedTextField(
                            value = urlInput,
                            onValueChange = viewModel::updateUrlInput,
                            placeholder = {
                                Text(
                                    text = stringResource(R.string.url_field_placeholder),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            },
                            textStyle = MaterialTheme.typography.labelMedium,
                            singleLine = true,
                            enabled = !isProcessing,
                            isError = urlInput.isNotBlank() && validUrl == null,
                            trailingIcon = {
                                if (urlInput.isNotEmpty() && !isProcessing) {
                                    IconButton(
                                        onClick = viewModel::clearUrl,
                                        modifier = Modifier.testTag("clear_link_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Clear,
                                            contentDescription = stringResource(R.string.action_clear_link),
                                        )
                                    }
                                }
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = {
                                    focusManager.clearFocus()
                                    if (validUrl != null) viewModel.startConversion()
                                },
                            ),
                            shape = MaterialTheme.shapes.medium,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = MaterialTheme.colorScheme.primary,
                                unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.35f),
                                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.25f),
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("url_input_field"),
                        )

                        AnimatedVisibility(visible = urlInput.isNotBlank()) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (validUrl != null && detectedProvider != null) {
                                    Icon(
                                        imageVector = Icons.Rounded.Verified,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = stringResource(
                                            R.string.url_validation_ready,
                                            detectedProvider!!.displayName,
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.url_validation_error),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }

                        // Recessed Print Settings Tray
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.72f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.section_print_options),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )

                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    val chipColors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )

                                    FilterChip(
                                        selected = options.includeTimestamps,
                                        onClick = viewModel::toggleIncludeTimestamps,
                                        enabled = !isProcessing,
                                        colors = chipColors,
                                        label = { Text(stringResource(R.string.option_include_timestamps)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Outlined.Schedule,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        },
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("chip_timestamps"),
                                    )

                                    FilterChip(
                                        selected = options.includeImages,
                                        onClick = viewModel::toggleIncludeImages,
                                        enabled = !isProcessing,
                                        colors = chipColors,
                                        label = { Text(stringResource(R.string.option_embed_images)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Outlined.Image,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        },
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("chip_images"),
                                    )

                                    FilterChip(
                                        selected = options.autoSaveToDownloads,
                                        onClick = viewModel::toggleAutoSaveToDownloads,
                                        enabled = !isProcessing,
                                        colors = chipColors,
                                        label = { Text(stringResource(R.string.option_auto_downloads)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Outlined.Download,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        },
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("chip_auto_downloads"),
                                    )

                                    FilterChip(
                                        selected = options.pageSize == PageSizeFormat.A4,
                                        onClick = { viewModel.setPageSize(PageSizeFormat.A4) },
                                        enabled = !isProcessing,
                                        colors = chipColors,
                                        label = { Text(stringResource(R.string.option_page_a4)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Outlined.Description,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        },
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("chip_a4"),
                                    )

                                    FilterChip(
                                        selected = options.pageSize == PageSizeFormat.LETTER,
                                        onClick = { viewModel.setPageSize(PageSizeFormat.LETTER) },
                                        enabled = !isProcessing,
                                        colors = chipColors,
                                        label = { Text(stringResource(R.string.option_page_letter)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Outlined.AutoAwesomeMotion,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        },
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("chip_letter"),
                                    )
                                }
                            }
                        }

                        Button(
                            onClick = {
                                focusManager.clearFocus()
                                viewModel.startConversion()
                            },
                            enabled = !isProcessing && validUrl != null,
                            shape = MaterialTheme.shapes.medium,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 54.dp)
                                .testTag("convert_button"),
                        ) {
                            if (isProcessing) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.5.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = stringResource(R.string.action_converting),
                                    style = MaterialTheme.typography.titleSmall,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.PictureAsPdf,
                                    contentDescription = null,
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = stringResource(R.string.action_convert_pdf),
                                    style = MaterialTheme.typography.titleSmall,
                                )
                            }
                        }
                    }
                }
            }

            // Live Conversion Progress Card
            item {
                AnimatedVisibility(
                    visible = isProcessing,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    val stageLabel = when (val state = conversionState) {
                        is ConversionState.FetchingPage -> stringResource(R.string.stage_fetching)
                        is ConversionState.NeedsInteractiveVerification -> "Deep-scanning shared conversation…"
                        is ConversionState.ExtractingMessages -> stringResource(R.string.stage_extracting)
                        is ConversionState.DownloadingImages -> stringResource(
                            R.string.stage_images,
                            state.completed,
                            state.total,
                        )
                        is ConversionState.RenderingPdf -> stringResource(
                            R.string.stage_rendering,
                            state.currentPage,
                        )
                        is ConversionState.SavingFiles -> stringResource(R.string.stage_saving)
                        else -> ""
                    }

                    Card(
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        ),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stageLabel,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.weight(1f),
                                )
                                if (conversionState is ConversionState.NeedsInteractiveVerification) {
                                    TextButton(
                                        onClick = viewModel::cancelInteractiveVerification,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("cancel_background_extract_button"),
                                    ) {
                                        Text(stringResource(R.string.action_cancel))
                                    }
                                }
                            }
                            val imageProgress = (conversionState as? ConversionState.DownloadingImages)?.let {
                                if (it.total > 0) it.completed.toFloat() / it.total.toFloat() else null
                            }
                            if (imageProgress != null) {
                                LinearProgressIndicator(
                                    progress = { imageProgress },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.extraSmall),
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.extraSmall),
                                )
                            }
                        }
                    }
                }
            }

            // Error Card
            item {
                val errorState = conversionState as? ConversionState.Error
                AnimatedVisibility(
                    visible = errorState != null,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    if (errorState != null) {
                        Card(
                            shape = MaterialTheme.shapes.medium,
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                            ),
                            modifier = Modifier.testTag("conversion_error_card"),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                    )
                                    Text(
                                        text = errorState.message,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                    )
                                }
                                if (errorState.canRetryWithBrowser && validUrl != null) {
                                    TextButton(
                                        onClick = viewModel::openInteractiveVerification,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("retry_browser_button"),
                                    ) {
                                        Text("Retry Deep Extraction")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Success Result Card
            item {
                val successState = conversionState as? ConversionState.Success
                AnimatedVisibility(
                    visible = successState != null,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    if (successState != null) {
                        val pdf = successState.pdf
                        Card(
                            shape = MaterialTheme.shapes.large,
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                            ),
                            border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary),
                            elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
                            modifier = Modifier.testTag("success_card"),
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CheckCircle,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        text = stringResource(R.string.conversion_complete_title),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }

                                Text(
                                    text = pdf.title,
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )

                                Text(
                                    text = buildString {
                                        append("${pdf.pageCount} pages · ${pdf.messageCount} messages")
                                        if (pdf.imageCount > 0) append(" · ${pdf.imageCount} images")
                                        append(" · ${pdf.pageFormatLabel}")
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )

                                Text(
                                    text = if (successState.savedToDownloads) {
                                        "${stringResource(R.string.conversion_saved_downloads)} & ${stringResource(R.string.conversion_saved_in_app)}"
                                    } else {
                                        stringResource(R.string.conversion_saved_in_app)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )

                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Button(
                                        onClick = { onOpenReader(pdf.id) },
                                        shape = MaterialTheme.shapes.small,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("open_reader_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(stringResource(R.string.action_read_offline))
                                    }

                                    OutlinedButton(
                                        onClick = { sharePdf(pdf) },
                                        shape = MaterialTheme.shapes.small,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("share_pdf_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Share,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(stringResource(R.string.action_share_pdf))
                                    }

                                    if (successState.needsManualDownloadsPrompt) {
                                        OutlinedButton(
                                            onClick = {
                                                safSaveLauncher.launch("${pdf.title.take(36)}.pdf")
                                            },
                                            shape = MaterialTheme.shapes.small,
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("save_copy_saf_button"),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.Download,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Text(stringResource(R.string.action_save_copy))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Minimalist Tip Footer
            item {
                Text(
                    text = "Tip: Share any conversation link directly from your AI app to Gizmo Downloader for one-tap offline PDF export.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
        }
    }
}
