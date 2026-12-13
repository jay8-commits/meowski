package com.example.ui.components

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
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

/**
 * Silent, headless-sized WebView auto-scroller that extracts multiple videos from
 * dynamic feeds/profiles/pages without displaying a raw webpage modal.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun HarvesterWebScraperDialog(
    url: String,
    targetCount: Int,
    onHarvested: (json: String, resolvedUrl: String?) -> Unit,
    onProgressUpdate: (Int) -> Unit = {},
    onError: (String) -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onDismiss: () -> Unit = {},
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var currentUrl by remember { mutableStateOf(url) }
    var pageFinished by remember { mutableStateOf(false) }
    var latestPayload by remember { mutableStateOf<String?>(null) }
    var scrapedCount by remember { mutableIntStateOf(0) }
    var staleTicks by remember { mutableIntStateOf(0) }
    var dispatched by remember { mutableStateOf(false) }
    var lastMainFrameError by remember { mutableStateOf<String?>(null) }

    val latestOnHarvested by rememberUpdatedState(onHarvested)
    val latestOnProgress by rememberUpdatedState(onProgressUpdate)
    val latestOnError by rememberUpdatedState(onError)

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
            latestOnProgress(scrapedCount)
        } else if (pageFinished) {
            staleTicks++
        }
        val autoGoal = (targetCount + 3).coerceAtMost(30)
        if (pageFinished && (
                scrapedCount >= autoGoal ||
                    (staleTicks >= 4 && scrapedCount >= targetCount) ||
                    (staleTicks >= 8 && scrapedCount > 0)
                )
        ) {
            finishWithLatest()
        }
    }

    LaunchedEffect(url) {
        var elapsed = 0L
        while (!dispatched && elapsed < 22_000L) {
            delay(900L)
            elapsed += 900L
            if (elapsed >= 6_000L && !pageFinished && lastMainFrameError != null && scrapedCount == 0) {
                dispatched = true
                latestOnError("Could not load page ($lastMainFrameError). Please check the link and try again.")
                return@LaunchedEffect
            }
            val view = webViewRef ?: continue
            if (pageFinished) {
                view.evaluateJavascript("window.scrollBy({top: 1400, behavior: 'smooth'});", null)
            }
            if (pageFinished || elapsed >= 2_500L) {
                view.evaluateJavascript(MediaDomScripts.HARVESTER_SCRAPE_JS, null)
            }
        }
        if (!dispatched) {
            if (latestPayload != null && scrapedCount > 0) {
                finishWithLatest()
            } else {
                dispatched = true
                latestOnError("No playable videos found on that page. Make sure the profile or page is public.")
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.stopLoading()
            webViewRef?.removeJavascriptInterface("GizmoHarvesterBridge")
            webViewRef?.destroy()
            webViewRef = null
        }
    }

    Box(
        modifier = Modifier
            .size(1.dp)
            .alpha(0f)
            .clipToBounds(),
    ) {
        AndroidView(
            modifier = Modifier.requiredSize(390.dp, 780.dp),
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
                            val isNonVideoAsset = low.contains(".m3u8") ||
                                low.contains(".mpd") ||
                                low.contains(".jpg") ||
                                low.contains(".jpeg") ||
                                low.contains(".png") ||
                                low.contains(".webp") ||
                                low.contains(".gif") ||
                                low.contains(".svg") ||
                                low.contains(".css") ||
                                low.contains(".js") ||
                                low.contains("mime=audio") ||
                                low.contains("bytestart=") ||
                                low.contains("byteend=") ||
                                low.contains("ump=1") ||
                                low.contains("sabr=1") ||
                                low.contains("rsrc.php")
                            val isActualVideo = low.contains(".mp4") ||
                                low.contains(".m4v") ||
                                low.contains("video.twimg.com/") ||
                                low.contains("pinimg.com/videos/")
                            if (!isNonVideoAsset && isActualVideo) {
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

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?,
                        ) {
                            super.onReceivedError(view, request, error)
                            if (request?.isForMainFrame == true) {
                                lastMainFrameError = error?.description?.toString()
                            }
                        }
                    }
                    loadUrl(url)
                    webViewRef = this
                }
            },
        )
    }
}
