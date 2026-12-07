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
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.data.media.MediaDomScripts
import com.example.data.media.MediaPlatformParser
import com.example.domain.model.MediaPlatform
import kotlinx.coroutines.delay

private class GizmoMediaJsBridge(
    private val onPayload: (String) -> Unit,
) {
    @JavascriptInterface
    fun postMediaExtraction(payload: String) {
        onPayload(payload)
    }
}

/**
 * Silent, headless-sized WebView stream detector. Hooks fetch/XHR and intercepts
 * direct MP4/audio requests in the background without popping up a raw webpage.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MediaWebExtractorDialog(
    url: String,
    platform: MediaPlatform,
    onExtracted: (json: String, resolvedUrl: String?) -> Unit,
    onError: (String) -> Unit,
    @Suppress("UNUSED_PARAMETER") onDismiss: () -> Unit = {},
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var currentUrl by remember { mutableStateOf(url) }
    var pageFinished by remember { mutableStateOf(false) }
    var dispatched by remember { mutableStateOf(false) }
    var lastMainFrameError by remember { mutableStateOf<String?>(null) }
    val interceptedUrls = remember { mutableStateListOf<String>() }

    val latestOnExtracted by rememberUpdatedState(onExtracted)
    val latestOnError by rememberUpdatedState(onError)

    fun escapeJsStr(s: String): String =
        s.replace("\\", "\\\\").replace("'", "\\'")

    fun buildInterceptedFallbackJson(): String? {
        if (interceptedUrls.isEmpty()) return null
        val itemsJson = interceptedUrls.distinct().mapIndexed { idx, u ->
            val clean = u.replace("\"", "")
            val isAudio = clean.contains("mime=audio", true)
            val label = if (isAudio) "Audio (M4A)" else if (idx == 0) "MP4 HD (No Watermark)" else "MP4 Stream ${idx + 1}"
            val type = if (isAudio) "audio" else "video"
            """{"url":"$clean","label":"$label","type":"$type"}"""
        }.joinToString(",")
        val safeTitle = "${platform.displayName} Media".replace("\"", "")
        return """{"title":"$safeTitle","thumbnailUrl":"","candidates":[$itemsJson]}"""
    }

    fun handlePayload(payload: String) {
        if (dispatched || payload.isBlank()) return
        val err = MediaPlatformParser.extractBridgeError(payload)
        if (err != null) {
            dispatched = true
            latestOnError(err)
            return
        }
        if (MediaPlatformParser.isBridgeEmpty(payload)) {
            val interceptedFallback = buildInterceptedFallbackJson()
            if (interceptedFallback != null) {
                dispatched = true
                latestOnExtracted(interceptedFallback, webViewRef?.url ?: currentUrl)
            }
            return
        }
        dispatched = true
        latestOnExtracted(payload, webViewRef?.url ?: currentUrl)
    }

    fun triggerExtraction(view: WebView?) {
        if (view == null || dispatched) return
        view.evaluateJavascript(MediaDomScripts.MEDIA_DOM_EXTRACTION_JS, null)
    }

    fun recordResourceIfMedia(view: WebView?, resourceUrl: String?) {
        if (resourceUrl.isNullOrBlank()) return
        val lower = resourceUrl.lowercase()
        val isMedia = (
            lower.contains(".mp4") ||
                lower.contains("fbcdn.net/v/") ||
                lower.contains("cdninstagram.com/v/") ||
                lower.contains("video.twimg.com/") ||
                lower.contains("tiktokcdn") ||
                lower.contains("pinimg.com/videos/") ||
                lower.contains("googlevideo.com/videoplayback")
            ) && !lower.contains(".m3u8") && !lower.contains(".jpg") && !lower.contains(".png") && !lower.contains(".webp")

        if (!isMedia) return

        val normalized = if (lower.contains("googlevideo.com/videoplayback")) {
            resourceUrl
                .replace(Regex("""&range=[^&]+"""), "")
                .replace(Regex("""&rn=[^&]+"""), "")
                .replace(Regex("""&rbuf=[^&]+"""), "")
        } else {
            resourceUrl
        }

        if (!interceptedUrls.contains(normalized)) {
            interceptedUrls.add(normalized)
            val safeJsUrl = escapeJsStr(normalized)
            val isAudio = lower.contains("mime=audio")
            val label = if (isAudio) "Audio (M4A)" else "MP4 HD (No Watermark)"
            val type = if (isAudio) "audio" else "video"
            view?.post {
                view.evaluateJavascript(
                    "window.__gdPushSniffed && window.__gdPushSniffed('$safeJsUrl', '$label', '$type');",
                    null,
                )
            }
        }
    }

    LaunchedEffect(url) {
        var elapsed = 0L
        while (!dispatched && elapsed < 15_000L) {
            delay(750L)
            elapsed += 750L
            if (elapsed >= 6_000L && !pageFinished && lastMainFrameError != null && interceptedUrls.isEmpty()) {
                dispatched = true
                latestOnError("Could not reach ${platform.displayName} ($lastMainFrameError). Please try again.")
                return@LaunchedEffect
            }
            if (elapsed >= 3_750L && interceptedUrls.isNotEmpty()) {
                val fallback = buildInterceptedFallbackJson()
                if (fallback != null) {
                    dispatched = true
                    latestOnExtracted(fallback, webViewRef?.url ?: currentUrl)
                    return@LaunchedEffect
                }
            }
            if (pageFinished || elapsed >= 2_200L) {
                triggerExtraction(webViewRef)
            }
        }
        if (!dispatched) {
            val fallback = buildInterceptedFallbackJson()
            if (fallback != null) {
                dispatched = true
                latestOnExtracted(fallback, webViewRef?.url ?: currentUrl)
            } else {
                dispatched = true
                latestOnError("No playable video stream found. This post may be private or unsupported.")
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.stopLoading()
            webViewRef?.removeJavascriptInterface("ThreadPressMediaBridge")
            webViewRef?.destroy()
            webViewRef = null
        }
    }

    Box(
        modifier = Modifier
            .size(0.dp)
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
                        GizmoMediaJsBridge { payload ->
                            post { handlePayload(payload) }
                        },
                        "ThreadPressMediaBridge",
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
                            recordResourceIfMedia(view, resourceUrl)
                        }

                        override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                            super.onPageFinished(view, loadedUrl)
                            if (!loadedUrl.isNullOrBlank()) currentUrl = loadedUrl
                            pageFinished = true
                            CookieManager.getInstance().flush()
                            view?.evaluateJavascript(MediaDomScripts.MEDIA_EARLY_HOOK_JS, null)
                            view?.evaluateJavascript(
                                "document.querySelectorAll('video').forEach(function(v){try{v.muted=true;v.play();}catch(_){}});",
                                null,
                            )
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
