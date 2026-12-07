package com.example.ui.screens

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.PlaylistAddCheck
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.example.R
import com.example.domain.model.HarvestItemStatus
import com.example.domain.model.HarvestQualityPreset
import com.example.domain.model.HarvestedVideoItem
import com.example.domain.model.HarvesterState
import com.example.ui.components.HarvesterWebScraperDialog
import com.example.ui.components.MediaWebExtractorDialog
import com.example.ui.viewmodel.HarvesterViewModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HarvesterScreen(
    viewModel: HarvesterViewModel,
    snackbarHostState: SnackbarHostState,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()

    val urlInput by viewModel.urlInput.collectAsStateWithLifecycle()
    val validUrl by viewModel.validUrl.collectAsStateWithLifecycle()
    val targetCount by viewModel.targetCount.collectAsStateWithLifecycle()
    val selectAllMode by viewModel.selectAllMode.collectAsStateWithLifecycle()
    val qualityPreset by viewModel.qualityPreset.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()

    val isScraping = state is HarvesterState.Scraping || state is HarvesterState.NeedsWebScrape
    val isHarvesting = state is HarvesterState.Harvesting
    val isBusy = isScraping || isHarvesting

    LaunchedEffect(state) {
        val err = state as? HarvesterState.Error
        if (err != null) {
            snackbarHostState.showSnackbar(err.message)
        }
    }

    val webState = state as? HarvesterState.NeedsWebScrape
    var liveScrapedCount by remember(webState?.url) { mutableIntStateOf(0) }
    if (webState != null) {
        androidx.compose.runtime.key(webState.url) {
            HarvesterWebScraperDialog(
                url = webState.url,
                targetCount = webState.targetCount,
                onHarvested = { json, resolved -> viewModel.onWebScrapeFinished(json, resolved) },
                onProgressUpdate = { liveScrapedCount = it },
                onError = { msg -> viewModel.onWebScrapeError(msg) },
                onDismiss = { viewModel.cancelWebScrape() },
            )
        }
    }

    val pendingWebExtract by viewModel.pendingWebExtract.collectAsStateWithLifecycle()
    val extractPair = pendingWebExtract
    if (extractPair != null) {
        androidx.compose.runtime.key(extractPair.first) {
            MediaWebExtractorDialog(
                url = extractPair.first,
                platform = extractPair.second,
                onExtracted = { json, resolved -> viewModel.onItemWebExtracted(json, resolved) },
                onError = { viewModel.onItemWebExtractionError() },
                onDismiss = { viewModel.onItemWebExtractionError() },
            )
        }
    }

    fun pasteFromClipboard() {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
        if (clipText.isNullOrBlank()) {
            scope.launch {
                snackbarHostState.showSnackbar("Clipboard is empty. Copy a channel, profile, playlist, or page link first.")
            }
        } else {
            focusManager.clearFocus()
            viewModel.pasteAndScrape(clipText)
        }
    }

    val displayedItems: List<HarvestedVideoItem> = when (val s = state) {
        is HarvesterState.Ready -> s.items
        is HarvesterState.Harvesting -> s.items
        is HarvesterState.Completed -> s.items
        else -> emptyList()
    }
    val selectedCount = displayedItems.count { it.selected }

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
            // Luxury Header & Supported Feeds
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                text = stringResource(R.string.harvester_tagline),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }

                    Text(
                        text = stringResource(R.string.harvester_hero_title),
                        style = MaterialTheme.typography.displaySmall,
                        color = MaterialTheme.colorScheme.onBackground,
                    )

                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(
                            listOf(
                                "YouTube Channels & Playlists",
                                "TikTok Profiles",
                                "Reddit Subreddits",
                                "Pinterest Boards",
                                "FB & IG Reels",
                                "Any Webpage",
                            )
                        ) { chip ->
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            ) {
                                Text(
                                    text = chip,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
            }

            // URL & Quota Command Card
            item {
                androidx.compose.material3.Card(
                    shape = MaterialTheme.shapes.large,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    colors = androidx.compose.material3.CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                    ),
                    elevation = androidx.compose.material3.CardDefaults.cardElevation(defaultElevation = 2.dp),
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
                                text = stringResource(R.string.harvester_url_label),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )

                            FilledTonalButton(
                                onClick = ::pasteFromClipboard,
                                enabled = !isBusy,
                                shape = MaterialTheme.shapes.small,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("harvester_paste_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentPaste,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.media_action_paste),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }

                        OutlinedTextField(
                            value = urlInput,
                            onValueChange = viewModel::updateUrlInput,
                            placeholder = {
                                Text(
                                    text = stringResource(R.string.harvester_url_placeholder),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            },
                            textStyle = MaterialTheme.typography.labelMedium,
                            singleLine = true,
                            enabled = !isBusy,
                            trailingIcon = {
                                if (urlInput.isNotEmpty() && !isBusy) {
                                    IconButton(
                                        onClick = viewModel::clearUrl,
                                        modifier = Modifier.testTag("harvester_clear_button"),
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
                                    if (validUrl != null) viewModel.startAutoScrape()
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
                                .testTag("harvester_url_input"),
                        )

                        // Recessed Count & Format Quota Tray
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.72f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column {
                                        Text(
                                            text = "HOW MANY TO DOWNLOAD",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            text = if (selectAllMode) "All discovered videos" else "Top $targetCount videos",
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }

                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        FilledTonalIconButton(
                                            onClick = { viewModel.setTargetCount((targetCount - 1).coerceAtLeast(1)) },
                                            enabled = !isHarvesting,
                                            modifier = Modifier
                                                .size(48.dp)
                                                .testTag("harvester_count_minus"),
                                        ) {
                                            Icon(Icons.Rounded.Remove, contentDescription = "Decrease video count")
                                        }
                                        Text(
                                            text = if (selectAllMode) "ALL" else "$targetCount",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.padding(horizontal = 6.dp),
                                        )
                                        FilledTonalIconButton(
                                            onClick = { viewModel.setTargetCount((targetCount + 1).coerceAtMost(50)) },
                                            enabled = !isHarvesting,
                                            modifier = Modifier
                                                .size(48.dp)
                                                .testTag("harvester_count_plus"),
                                        ) {
                                            Icon(Icons.Rounded.Add, contentDescription = "Increase video count")
                                        }
                                    }
                                }

                                val chipColors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                )

                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    listOf(3, 5, 10, 15, 25).forEach { count ->
                                        FilterChip(
                                            selected = !selectAllMode && targetCount == count,
                                            onClick = { viewModel.setTargetCount(count) },
                                            enabled = !isHarvesting,
                                            colors = chipColors,
                                            label = { Text("$count videos") },
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        )
                                    }
                                    FilterChip(
                                        selected = selectAllMode,
                                        onClick = viewModel::setSelectAllMode,
                                        enabled = !isHarvesting,
                                        colors = chipColors,
                                        label = { Text("All") },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    )
                                }

                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                                Text(
                                    text = "PREFERRED FORMAT",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )

                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    HarvestQualityPreset.entries.forEach { preset ->
                                        FilterChip(
                                            selected = qualityPreset == preset,
                                            onClick = { viewModel.setQualityPreset(preset) },
                                            enabled = !isHarvesting,
                                            colors = chipColors,
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = if (preset == HarvestQualityPreset.AUDIO_ONLY) {
                                                        Icons.Outlined.AudioFile
                                                    } else {
                                                        Icons.Outlined.VideoFile
                                                    },
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            },
                                            label = { Text(preset.label) },
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        )
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Button(
                                onClick = {
                                    focusManager.clearFocus()
                                    viewModel.startAutoScrape(forceBrowser = false)
                                },
                                enabled = !isBusy && validUrl != null,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 52.dp)
                                    .testTag("harvester_scrape_button"),
                            ) {
                                if (isScraping) {
                                    CircularProgressIndicator(
                                        strokeWidth = 2.5.dp,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Scraping…")
                                } else {
                                    Icon(Icons.Rounded.PlaylistAddCheck, contentDescription = null)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(stringResource(R.string.harvester_action_scrape))
                                }
                            }

                            OutlinedButton(
                                onClick = {
                                    focusManager.clearFocus()
                                    viewModel.startAutoScrape(forceBrowser = true)
                                },
                                enabled = !isBusy && validUrl != null,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier
                                    .heightIn(min = 52.dp)
                                    .testTag("harvester_browser_scrape_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.TravelExplore,
                                    contentDescription = "Deep auto-scrape",
                                )
                            }
                        }
                    }
                }
            }

            // Scraping or Batch Harvesting Progress Banner
            item {
                AnimatedVisibility(
                    visible = state is HarvesterState.Scraping ||
                        state is HarvesterState.NeedsWebScrape ||
                        state is HarvesterState.Harvesting,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    androidx.compose.material3.Card(
                        shape = MaterialTheme.shapes.medium,
                        colors = androidx.compose.material3.CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        ),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            when (val cur = state) {
                                is HarvesterState.Scraping -> {
                                    Text(
                                        text = cur.statusText,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                    LinearProgressIndicator(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(MaterialTheme.shapes.extraSmall),
                                    )
                                }
                                is HarvesterState.NeedsWebScrape -> {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = if (liveScrapedCount > 0) {
                                                "Auto-scraping videos… ($liveScrapedCount found)"
                                            } else {
                                                "Deep-scanning page for videos…"
                                            },
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(
                                            onClick = viewModel::cancelWebScrape,
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("harvester_cancel_scrape_button"),
                                        ) {
                                            Text(stringResource(R.string.action_cancel))
                                        }
                                    }
                                    LinearProgressIndicator(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(MaterialTheme.shapes.extraSmall),
                                    )
                                }
                                is HarvesterState.Harvesting -> {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "Harvesting ${cur.completedCount} / ${cur.totalSelected} saved",
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        )
                                        TextButton(
                                            onClick = viewModel::cancelBatchHarvest,
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        ) {
                                            Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("Stop")
                                        }
                                    }
                                    val totalRatio = if (cur.totalSelected > 0) {
                                        (cur.completedCount + cur.failedCount).toFloat() / cur.totalSelected.toFloat()
                                    } else 0f
                                    LinearProgressIndicator(
                                        progress = { totalRatio.coerceIn(0f, 1f) },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(MaterialTheme.shapes.extraSmall),
                                    )
                                }
                                else -> Unit
                            }
                        }
                    }
                }
            }

            // Error Card
            item {
                val err = state as? HarvesterState.Error
                if (err != null) {
                    androidx.compose.material3.Card(
                        shape = MaterialTheme.shapes.medium,
                        colors = androidx.compose.material3.CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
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
                                    text = err.message,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                            if (err.canUseWebScraper && validUrl != null) {
                                TextButton(
                                    onClick = { viewModel.startAutoScrape(forceBrowser = true) },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text("Retry Deep Auto-Scrape")
                                }
                            }
                        }
                    }
                }
            }

            // Completed Batch Summary Banner
            item {
                val completed = state as? HarvesterState.Completed
                if (completed != null) {
                    androidx.compose.material3.Card(
                        shape = MaterialTheme.shapes.large,
                        colors = androidx.compose.material3.CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                        ),
                        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary),
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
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
                                    text = "Harvest Complete · ${completed.savedCount} Saved" +
                                        if (completed.failedCount > 0) " (${completed.failedCount} failed)" else "",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Text(
                                text = "All downloaded videos are saved in your device Gallery / Music and in the Downloader tab history.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (completed.failedCount > 0) {
                                    Button(
                                        onClick = { viewModel.startBatchHarvest(retryFailedOnly = true) },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Icon(Icons.Rounded.Refresh, contentDescription = null)
                                        Spacer(Modifier.width(6.dp))
                                        Text("Retry Failed")
                                    }
                                }
                                OutlinedButton(
                                    onClick = viewModel::backToSelection,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text("Pick More")
                                }
                            }
                        }
                    }
                }
            }

            // Harvested Videos Header + Action Bar
            if (displayedItems.isNotEmpty()) {
                item {
                    val sourceTitle = when (val s = state) {
                        is HarvesterState.Ready -> s.sourceTitle
                        is HarvesterState.Harvesting -> s.sourceTitle
                        is HarvesterState.Completed -> s.sourceTitle
                        else -> "Scraped Videos"
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = sourceTitle,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${displayedItems.size} scraped · $selectedCount selected to download",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            if (state is HarvesterState.Ready) {
                                TextButton(
                                    onClick = viewModel::deselectAll,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text("Clear")
                                }
                            }
                        }

                        if (state is HarvesterState.Ready) {
                            Button(
                                onClick = { viewModel.startBatchHarvest() },
                                enabled = selectedCount > 0,
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 52.dp)
                                    .testTag("harvester_download_button"),
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text("Harvest & Download ($selectedCount)")
                            }
                        }
                    }
                }

                items(displayedItems, key = { it.id }) { item ->
                    HarvestedVideoRow(
                        item = item,
                        selectable = state is HarvesterState.Ready,
                        onToggle = { viewModel.toggleItemSelection(item.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun HarvestedVideoRow(
    item: HarvestedVideoItem,
    selectable: Boolean,
    onToggle: () -> Unit,
) {
    androidx.compose.material3.Card(
        shape = MaterialTheme.shapes.medium,
        colors = androidx.compose.material3.CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (item.selected) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable(enabled = selectable, onClick = onToggle),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (item.thumbnailUrl.isNotBlank()) {
                    AsyncImage(
                        model = item.thumbnailUrl,
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(width = 88.dp, height = 56.dp)
                            .clip(MaterialTheme.shapes.small),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(width = 88.dp, height = 56.dp)
                            .clip(MaterialTheme.shapes.small)
                            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.VideoFile,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            shape = MaterialTheme.shapes.extraSmall,
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                        ) {
                            Text(
                                text = item.platform.displayName,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                        if (item.durationLabel.isNotBlank()) {
                            Text(
                                text = item.durationLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (selectable) {
                    Checkbox(
                        checked = item.selected,
                        onCheckedChange = { onToggle() },
                    )
                } else {
                    val statusLabel = when (item.status) {
                        HarvestItemStatus.IDLE -> "Skipped"
                        HarvestItemStatus.QUEUED -> "Queued"
                        HarvestItemStatus.RESOLVING -> "Resolving"
                        HarvestItemStatus.DOWNLOADING -> {
                            val pct = item.progress?.let { "${(it * 100).toInt()}%" } ?: "..."
                            pct
                        }
                        HarvestItemStatus.MUXING -> "Muxing"
                        HarvestItemStatus.SAVED -> "Saved"
                        HarvestItemStatus.FAILED -> "Failed"
                    }
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = when (item.status) {
                            HarvestItemStatus.SAVED -> MaterialTheme.colorScheme.primaryContainer
                            HarvestItemStatus.FAILED -> MaterialTheme.colorScheme.errorContainer
                            else -> MaterialTheme.colorScheme.secondaryContainer
                        },
                    ) {
                        Text(
                            text = statusLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = when (item.status) {
                                HarvestItemStatus.SAVED -> MaterialTheme.colorScheme.onPrimaryContainer
                                HarvestItemStatus.FAILED -> MaterialTheme.colorScheme.onErrorContainer
                                else -> MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            if (item.status == HarvestItemStatus.DOWNLOADING ||
                item.status == HarvestItemStatus.RESOLVING ||
                item.status == HarvestItemStatus.MUXING
            ) {
                val p = item.progress
                if (p != null) {
                    LinearProgressIndicator(
                        progress = { p },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(MaterialTheme.shapes.extraSmall),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(MaterialTheme.shapes.extraSmall),
                    )
                }
            }

            if (item.status == HarvestItemStatus.FAILED && !item.errorMessage.isNullOrBlank()) {
                Text(
                    text = item.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
