package com.example.ui.components

import android.annotation.SuppressLint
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.data.parser.ChatGptShareParser
import kotlinx.coroutines.delay

private class ThreadPressJsBridge(
    private val onPayloadReceived: (String) -> Unit,
) {
    @JavascriptInterface
    fun postExtraction(payload: String) {
        onPayloadReceived(payload)
    }
}

/**
 * Runs an invisible, headless-sized WebView in the background to render JS-gated
 * AI conversation share pages and extract messages automatically—without popping up
 * a raw webpage or requiring an "Extract Now" button tap.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebVerificationSheet(
    url: String,
    onExtractedJson: (json: String, resolvedUrl: String?) -> Unit,
    onError: (String) -> Unit,
    @Suppress("UNUSED_PARAMETER") onDismiss: () -> Unit = {},
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var currentUrl by remember { mutableStateOf(url) }
    var pageFinished by remember { mutableStateOf(false) }
    var hasDispatchedExtraction by remember { mutableStateOf(false) }
    var lastMainFrameError by remember { mutableStateOf<String?>(null) }

    val latestOnExtracted by rememberUpdatedState(onExtractedJson)
    val latestOnError by rememberUpdatedState(onError)

    fun handleBridgePayload(payload: String) {
        if (hasDispatchedExtraction || payload.isBlank()) return

        val explicitError = ChatGptShareParser.extractBridgeError(payload)
        if (explicitError != null) {
            hasDispatchedExtraction = true
            latestOnError(explicitError)
            return
        }

        if (ChatGptShareParser.extractBridgeDebug(payload) != null) {
            return
        }

        val activeUrl = webViewRef?.url ?: currentUrl
        hasDispatchedExtraction = true
        latestOnExtracted(payload, activeUrl)
    }

    fun triggerExtraction(view: WebView?) {
        if (view == null || hasDispatchedExtraction) return
        view.evaluateJavascript(ChatGptShareParser.DOM_ASYNC_EXTRACTION_JS, null)
    }

    LaunchedEffect(url) {
        var elapsedMs = 0L
        while (!hasDispatchedExtraction && elapsedMs < 15_000L) {
            delay(850L)
            elapsedMs += 850L
            if (elapsedMs >= 6_000L && !pageFinished && lastMainFrameError != null) {
                hasDispatchedExtraction = true
                latestOnError("Could not load shared link ($lastMainFrameError). Check your connection and try again.")
                return@LaunchedEffect
            }
            if (pageFinished || elapsedMs >= 2_500L) {
                triggerExtraction(webViewRef)
            }
        }
        if (!hasDispatchedExtraction) {
            hasDispatchedExtraction = true
            latestOnError("Could not extract messages automatically. Make sure the shared link is public and try again.")
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.stopLoading()
            webViewRef?.removeJavascriptInterface("ThreadPressBridge")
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
                    settings.loadsImagesAutomatically = false
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    settings.setSupportMultipleWindows(false)
                    settings.loadWithOverviewMode = true
                    settings.useWideViewPort = true
                    settings.userAgentString = WebSettings
                        .getDefaultUserAgent(context)
                        .replace("; wv)", ")")
                        .replace("; wv;", ";")

                    addJavascriptInterface(
                        ThreadPressJsBridge { payload ->
                            post { handleBridgePayload(payload) }
                        },
                        "ThreadPressBridge",
                    )

                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val scheme = request?.url?.scheme?.lowercase()
                            return scheme != "http" && scheme != "https"
                        }

                        override fun doUpdateVisitedHistory(
                            view: WebView?,
                            url: String?,
                            isReload: Boolean,
                        ) {
                            super.doUpdateVisitedHistory(view, url, isReload)
                            if (!url.isNullOrBlank()) {
                                currentUrl = url
                            }
                        }

                        override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                            super.onPageFinished(view, loadedUrl)
                            if (!loadedUrl.isNullOrBlank()) {
                                currentUrl = loadedUrl
                            }
                            pageFinished = true
                            CookieManager.getInstance().flush()
                            triggerExtraction(view)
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
