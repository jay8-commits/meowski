package com.example

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material.icons.outlined.DynamicFeed
import androidx.compose.material.icons.outlined.FolderCopy
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.DynamicFeed
import androidx.compose.material.icons.rounded.FolderCopy
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.data.media.MediaPlatformParser
import com.example.data.parser.ChatGptShareParser
import com.example.domain.model.ConversionState
import com.example.domain.model.HarvesterState
import com.example.domain.model.MediaDownloadState
import com.example.ui.components.HarvesterWebScraperDialog
import com.example.ui.components.MediaWebExtractorDialog
import com.example.ui.components.WebVerificationSheet
import com.example.ui.screens.ConvertScreen
import com.example.ui.screens.DownloaderScreen
import com.example.ui.screens.HarvesterScreen
import com.example.ui.screens.LibraryScreen
import com.example.ui.screens.PdfReaderScreen
import com.example.ui.theme.EditorialBackdrop
import com.example.ui.theme.ThreadPressTheme
import com.example.ui.viewmodel.ConvertViewModel
import com.example.ui.viewmodel.DownloaderViewModel
import com.example.ui.viewmodel.HarvesterViewModel
import com.example.ui.viewmodel.LibraryViewModel
import com.example.ui.viewmodel.ThreadPressViewModelFactory

const val ROUTE_CONVERT = "convert"
const val ROUTE_MEDIA = "media"
const val ROUTE_HARVESTER = "harvester"
const val ROUTE_LIBRARY = "library"
const val ROUTE_READER = "reader/{pdfId}"

private data class TopDestination(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String,
)

class MainActivity : ComponentActivity() {

    private val viewModelFactory by lazy { ThreadPressViewModelFactory(application) }
    private val convertViewModel: ConvertViewModel by viewModels { viewModelFactory }
    private val downloaderViewModel: DownloaderViewModel by viewModels { viewModelFactory }
    private val harvesterViewModel: HarvesterViewModel by viewModels { viewModelFactory }
    private val libraryViewModel: LibraryViewModel by viewModels { viewModelFactory }
    private val pendingRouteState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        setContent {
            ThreadPressTheme {
                GizmoDownloaderApp(
                    convertViewModel = convertViewModel,
                    downloaderViewModel = downloaderViewModel,
                    harvesterViewModel = harvesterViewModel,
                    libraryViewModel = libraryViewModel,
                    pendingRoute = pendingRouteState.value,
                    onConsumePendingRoute = { pendingRouteState.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true) {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!sharedText.isNullOrBlank()) {
                when {
                    ChatGptShareParser.extractValidShareUrl(sharedText) != null -> {
                        convertViewModel.applySharedText(sharedText)
                        pendingRouteState.value = ROUTE_CONVERT
                    }
                    looksLikeBulkFeedUrl(sharedText) -> {
                        harvesterViewModel.pasteAndScrape(sharedText)
                        pendingRouteState.value = ROUTE_HARVESTER
                    }
                    MediaPlatformParser.extractMediaUrl(sharedText) != null -> {
                        downloaderViewModel.applySharedMediaUrl(sharedText)
                        pendingRouteState.value = ROUTE_MEDIA
                    }
                    else -> {
                        convertViewModel.applySharedText(sharedText)
                    }
                }
            }
        }
    }

    private fun looksLikeBulkFeedUrl(text: String): Boolean {
        val low = text.lowercase()
        val isRedditSub = (low.contains("reddit.com/r/") || low.contains("reddit.com/user/") || low.contains("reddit.com/u/")) &&
            !low.contains("/comments/")
        val isYtFeed = (low.contains("youtube.com/@") || low.contains("youtube.com/channel/") ||
            low.contains("youtube.com/playlist") || low.contains("youtube.com/c/")) &&
            !low.contains("/watch?v=") && !low.contains("/shorts/")
        val isTikTokProfile = low.contains("tiktok.com/@") && !low.contains("/video/") && !low.contains("/photo/")
        val isFbFeed = low.contains("facebook.com/") && (low.endsWith("/reels") || low.endsWith("/reels/") ||
            low.endsWith("/videos") || low.endsWith("/videos/") || (low.endsWith("/watch") && !low.contains("v=")))
        val isIgProfile = low.contains("instagram.com/") && !low.contains("/reel/") &&
            !low.contains("/reels/") && !low.contains("/p/") && !low.contains("/tv/")
        val isXProfile = (low.contains("x.com/") || low.contains("twitter.com/")) &&
            !low.contains("/status/") && !low.contains("/i/grok/")
        val isPinBoard = low.contains("pinterest.") && !low.contains("/pin/")
        return isRedditSub || isYtFeed || isTikTokProfile || isFbFeed || isIgProfile || isXProfile || isPinBoard
    }
}

@Composable
fun GizmoDownloaderApp(
    convertViewModel: ConvertViewModel,
    downloaderViewModel: DownloaderViewModel,
    harvesterViewModel: HarvesterViewModel,
    libraryViewModel: LibraryViewModel,
    pendingRoute: String? = null,
    onConsumePendingRoute: () -> Unit = {},
) {
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    LaunchedEffect(pendingRoute) {
        if (pendingRoute != null && pendingRoute != currentRoute) {
            navController.navigate(pendingRoute) {
                popUpTo(ROUTE_CONVERT) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
            onConsumePendingRoute()
        } else if (pendingRoute != null) {
            onConsumePendingRoute()
        }
    }

    val destinations = remember {
        listOf(
            TopDestination(
                route = ROUTE_CONVERT,
                labelRes = R.string.nav_convert,
                selectedIcon = Icons.Rounded.PictureAsPdf,
                unselectedIcon = Icons.Outlined.PictureAsPdf,
                testTag = "nav_tab_convert",
            ),
            TopDestination(
                route = ROUTE_MEDIA,
                labelRes = R.string.nav_media,
                selectedIcon = Icons.Rounded.DownloadForOffline,
                unselectedIcon = Icons.Outlined.DownloadForOffline,
                testTag = "nav_tab_media",
            ),
            TopDestination(
                route = ROUTE_HARVESTER,
                labelRes = R.string.nav_harvester,
                selectedIcon = Icons.Rounded.DynamicFeed,
                unselectedIcon = Icons.Outlined.DynamicFeed,
                testTag = "nav_tab_harvester",
            ),
            TopDestination(
                route = ROUTE_LIBRARY,
                labelRes = R.string.nav_library,
                selectedIcon = Icons.Rounded.FolderCopy,
                unselectedIcon = Icons.Outlined.FolderCopy,
                testTag = "nav_tab_library",
            ),
        )
    }

    val showTopLevelNav = currentRoute == ROUTE_CONVERT ||
        currentRoute == ROUTE_MEDIA ||
        currentRoute == ROUTE_HARVESTER ||
        currentRoute == ROUTE_LIBRARY

    EditorialBackdrop {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val useNavRail = maxWidth >= 600.dp

            // Hoisted background WebView extractors survive tab switches without cancelling active scrapes/downloads
            val convertState by convertViewModel.conversionState.collectAsStateWithLifecycle()
            val verifyState = convertState as? ConversionState.NeedsInteractiveVerification
            if (verifyState != null) {
                key(verifyState.url) {
                    WebVerificationSheet(
                        url = verifyState.url,
                        onExtractedJson = { json, resolvedUrl ->
                            convertViewModel.onBrowserBridgeExtracted(json, resolvedUrl)
                        },
                        onError = { msg -> convertViewModel.onBrowserVerificationFailed(msg) },
                        onDismiss = { convertViewModel.cancelInteractiveVerification() },
                    )
                }
            }

            val downloaderState by downloaderViewModel.state.collectAsStateWithLifecycle()
            val mediaWebState = downloaderState as? MediaDownloadState.NeedsWebExtraction
            if (mediaWebState != null) {
                key(mediaWebState.url) {
                    MediaWebExtractorDialog(
                        url = mediaWebState.url,
                        platform = mediaWebState.platform,
                        onExtracted = { json, resolved -> downloaderViewModel.onBridgeMediaExtracted(json, resolved) },
                        onError = { msg -> downloaderViewModel.onBridgeMediaError(msg) },
                        onDismiss = { downloaderViewModel.cancelWebExtractor() },
                    )
                }
            }

            val harvesterState by harvesterViewModel.state.collectAsStateWithLifecycle()
            val scrapeWebState = harvesterState as? HarvesterState.NeedsWebScrape
            if (scrapeWebState != null) {
                key(scrapeWebState.url) {
                    HarvesterWebScraperDialog(
                        url = scrapeWebState.url,
                        targetCount = scrapeWebState.targetCount,
                        onHarvested = { json, resolved -> harvesterViewModel.onWebScrapeFinished(json, resolved) },
                        onProgressUpdate = { count -> harvesterViewModel.onWebScrapeProgress(count) },
                        onError = { msg -> harvesterViewModel.onWebScrapeError(msg) },
                        onDismiss = { harvesterViewModel.cancelWebScrape() },
                    )
                }
            }

            val pendingBatchExtract by harvesterViewModel.pendingWebExtract.collectAsStateWithLifecycle()
            val batchExtractPair = pendingBatchExtract
            if (batchExtractPair != null) {
                key(batchExtractPair.first) {
                    MediaWebExtractorDialog(
                        url = batchExtractPair.first,
                        platform = batchExtractPair.second,
                        onExtracted = { json, resolved -> harvesterViewModel.onItemWebExtracted(json, resolved) },
                        onError = { harvesterViewModel.onItemWebExtractionError() },
                        onDismiss = { harvesterViewModel.onItemWebExtractionError() },
                    )
                }
            }

            Scaffold(
                containerColor = androidx.compose.ui.graphics.Color.Transparent,
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                bottomBar = {
                    if (showTopLevelNav && !useNavRail) {
                        Column {
                            HorizontalDivider(
                                thickness = 0.5.dp,
                                color = MaterialTheme.colorScheme.outlineVariant,
                            )
                            NavigationBar(
                                containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                                tonalElevation = 0.dp,
                            ) {
                                destinations.forEach { dest ->
                                    val selected = currentRoute == dest.route
                                    NavigationBarItem(
                                        selected = selected,
                                        onClick = {
                                            if (!selected) {
                                                navController.navigate(dest.route) {
                                                    popUpTo(ROUTE_CONVERT) { saveState = true }
                                                    launchSingleTop = true
                                                    restoreState = true
                                                }
                                            }
                                        },
                                        colors = NavigationBarItemDefaults.colors(
                                            selectedIconColor = MaterialTheme.colorScheme.primary,
                                            selectedTextColor = MaterialTheme.colorScheme.primary,
                                            indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                            unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        ),
                                        icon = {
                                            Icon(
                                                imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                                contentDescription = stringResource(dest.labelRes),
                                            )
                                        },
                                        label = {
                                            Text(
                                                text = stringResource(dest.labelRes),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                        modifier = Modifier.testTag(dest.testTag),
                                    )
                                }
                            }
                        }
                    }
                },
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                ) {
                    if (showTopLevelNav && useNavRail) {
                        NavigationRail(
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                            modifier = Modifier.fillMaxHeight(),
                        ) {
                            destinations.forEach { dest ->
                                val selected = currentRoute == dest.route
                                NavigationRailItem(
                                    selected = selected,
                                    onClick = {
                                        if (!selected) {
                                            navController.navigate(dest.route) {
                                                popUpTo(ROUTE_CONVERT) { saveState = true }
                                                launchSingleTop = true
                                                restoreState = true
                                            }
                                        }
                                    },
                                    colors = NavigationRailItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.primary,
                                        selectedTextColor = MaterialTheme.colorScheme.primary,
                                        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    ),
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                            contentDescription = stringResource(dest.labelRes),
                                        )
                                    },
                                    label = {
                                        Text(
                                            text = stringResource(dest.labelRes),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    modifier = Modifier.testTag(dest.testTag),
                                )
                            }
                        }
                    }

                    NavHost(
                        navController = navController,
                        startDestination = ROUTE_CONVERT,
                        modifier = Modifier.weight(1f),
                    ) {
                        composable(ROUTE_CONVERT) {
                            ConvertScreen(
                                viewModel = convertViewModel,
                                snackbarHostState = snackbarHostState,
                                onOpenReader = { pdfId ->
                                    navController.navigate("reader/$pdfId")
                                },
                            )
                        }

                        composable(ROUTE_MEDIA) {
                            DownloaderScreen(
                                viewModel = downloaderViewModel,
                                snackbarHostState = snackbarHostState,
                            )
                        }

                        composable(ROUTE_HARVESTER) {
                            HarvesterScreen(
                                viewModel = harvesterViewModel,
                                snackbarHostState = snackbarHostState,
                            )
                        }

                        composable(ROUTE_LIBRARY) {
                            LibraryScreen(
                                viewModel = libraryViewModel,
                                snackbarHostState = snackbarHostState,
                                onOpenReader = { pdfId ->
                                    navController.navigate("reader/$pdfId")
                                },
                            )
                        }

                        composable(
                            route = ROUTE_READER,
                            arguments = listOf(navArgument("pdfId") { type = NavType.LongType }),
                        ) { entry ->
                            val pdfId = entry.arguments?.getLong("pdfId") ?: -1L
                            PdfReaderScreen(
                                pdfId = pdfId,
                                viewModel = libraryViewModel,
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }
                }
            }
        }
    }
}
