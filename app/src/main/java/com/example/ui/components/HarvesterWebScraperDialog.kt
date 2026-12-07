package com.example.ui.components

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.data.media.MediaDomScripts
import com.example.data.media.VideoHarvesterParser
import kotlinx.coroutines.delay

private class GizmoHarvesterJsBridge(
    private val onPayload: (String) -> Unit,
) {
    @JavascriptInterface
    fun postHarvest(payload: String) {
        onPayload(payload)
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun HarvesterWebScraperDialog(
    url: String,
    targetCount: Int,
    onHarvested: (json: String, resolvedUrl: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var currentUrl by remember { mutableStateOf(url) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var pageFinished by remember { mutableStateOf(false) }
    var autoScrollEnabled by remember { mutableStateOf(true) }
    var latestPayload by remember { mutableStateOf<String?>(null) }
    var scrapedCount by remember { mutableIntStateOf(0) }
    var staleTicks by remember { mutableIntStateOf(0) }
    var dispatched by remember { mutableStateOf(false) }

    val latestOnHarvested by rememberUpdatedState(onHarvested)

    fun escapeJsStr(s: String): String =
        s.replace("\\", "\\\\").replace("'", "\\'")

    fun finishWithLatest() {
        val payload = latestPayload ?: return
        if (dispatched) return
        dispatched = true
        latestOnHarvested(payload, webViewRef?.url ?: currentUrl)
    }

    fun handlePayload(json: String) {
        if (dispatched || json.isBlank()) return
        val (_, items) = VideoHarvesterParser.parseBridgeHarvestJson(json)
        if (items.size > scrapedCount) {
            latestPayload = json
            scrapedCount = items.size
            staleTicks = 0
        } else if (pageFinished) {
            staleTicks++
        }
        // Auto-finish if we comfortably collected enough videos
        val autoGoal = (targetCount + 3).coerceAtMost(30)
        if (pageFinished && scrapedCount >= autoGoal) {
            finishWithLatest()
        }
    }

    LaunchedEffect(url, autoScrollEnabled) {
        while (!dispatched) {
            delay(950L)
            val view = webViewRef ?: continue
            if (autoScrollEnabled && pageFinished) {
                view.evaluateJavascript("window.scrollBy({top: 800, behavior: 'smooth'});", null)
            }
            view.evaluateJavascript(MediaDomScripts.HARVESTER_SCRAPE_JS, null)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.removeJavascriptInterface("GizmoHarvesterBridge")
            webViewRef?.destroy()
            webViewRef = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Auto-Scraping Videos ($scrapedCount found)",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = when {
                                staleTicks >= 4 && scrapedCount > 0 ->
                                    "Reached end of feed · Tap Use $scrapedCount Videos"
                                autoScrollEnabled ->
                                    "Scrolling automatically · Target: $targetCount+"
                                else ->
                                    "Auto-scroll paused · Tap Use Videos when ready"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    IconButton(onClick = { autoScrollEnabled = !autoScrollEnabled }) {
                        Icon(
                            imageVector = if (autoScrollEnabled) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (autoScrollEnabled) "Pause auto-scroll" else "Resume auto-scroll",
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.verification_cancel),
                        )
                    }
                }

                if (loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { loadProgress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { context ->
                            WebView(context).apply {
                                val cookieManager = CookieManager.getInstance()
                                cookieManager.setAcceptCookie(true)
                                cookieManager.setAcceptThirdPartyCookies(this, true)

                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.mediaPlaybackRequiresUserGesture = false
                                settings.loadWithOverviewMode = true
                                settings.useWideViewPort = true
                                settings.userAgentString = WebSettings
                                    .getDefaultUserAgent(context)
                                    .replace("; wv)", ")")
                                    .replace("; wv;", ";")

                                addJavascriptInterface(
                                    GizmoHarvesterJsBridge { payload ->
                                        post { handlePayload(payload) }
                                    },
                                    "GizmoHarvesterBridge",
                                )

                                webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                        loadProgress = newProgress
                                    }
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): Boolean {
                                        val scheme = request?.url?.scheme?.lowercase()
                                        return scheme != "http" && scheme != "https"
                                    }

                                    override fun onPageStarted(view: WebView?, startedUrl: String?, favicon: Bitmap?) {
                                        super.onPageStarted(view, startedUrl, favicon)
                                        view?.evaluateJavascript(MediaDomScripts.MEDIA_EARLY_HOOK_JS, null)
                                    }

                                    override fun onLoadResource(view: WebView?, resourceUrl: String?) {
                                        super.onLoadResource(view, resourceUrl)
                                        val u = resourceUrl.orEmpty()
                                        val low = u.lowercase()
                                        if ((low.contains(".mp4") || low.contains("fbcdn.net/v/") ||
                                                low.contains("cdninstagram.com/v/") || low.contains("video.twimg.com/") ||
                                                low.contains("tiktokcdn") || low.contains("pinimg.com/videos/")) &&
                                            !low.contains(".m3u8")
                                        ) {
                                            val safe = escapeJsStr(u)
                                            view?.post {
                                                view.evaluateJavascript(
                                                    "window.__gdPushSniffed && window.__gdPushSniffed('$safe', 'MP4 Stream', 'video');",
                                                    null,
                                                )
                                            }
                                        }
                                    }

                                    override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                                        super.onPageFinished(view, loadedUrl)
                                        if (!loadedUrl.isNullOrBlank()) currentUrl = loadedUrl
                                        pageFinished = true
                                        CookieManager.getInstance().flush()
                                        view?.evaluateJavascript(MediaDomScripts.MEDIA_EARLY_HOOK_JS, null)
                                        view?.evaluateJavascript(MediaDomScripts.HARVESTER_SCRAPE_JS, null)
                                    }
                                }
                                loadUrl(url)
                                webViewRef = this
                            }
                        },
                    )
                }

                Surface(
                    tonalElevation = 2.dp,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(onClick = onDismiss) {
                            Text(stringResource(R.string.verification_cancel))
                        }
                        Button(
                            onClick = {
                                if (latestPayload != null) {
                                    finishWithLatest()
                                } else {
                                    webViewRef?.evaluateJavascript(MediaDomScripts.HARVESTER_SCRAPE_JS, null)
                                }
                            },
                            enabled = scrapedCount > 0,
                            modifier = Modifier.testTag("harvester_finish_scrape_button"),
                        ) {
                            Icon(imageVector = Icons.Rounded.DownloadDone, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(if (scrapedCount > 0) "Use $scrapedCount Videos" else "Scanning…")
                        }
                    }
                }
            }
        }
    }
}
