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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.data.media.MediaDomScripts
import com.example.data.media.MediaPlatformParser
import com.example.domain.model.MediaPlatform
import kotlinx.coroutines.delay
import java.net.URI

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
    val initialLoadUrl = remember(url, platform) {
        if (platform == MediaPlatform.YOUTUBE) {
            MediaPlatformParser.extractYouTubeVideoId(url)
                ?.let { "https://www.youtube.com/embed/$it?autoplay=1&mute=1&playsinline=1" }
                ?: url
        } else {
            url
        }
    }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var currentUrl by remember { mutableStateOf(initialLoadUrl) }
    var webViewUa by remember { mutableStateOf("") }
    var pageFinished by remember { mutableStateOf(false) }
    var dispatched by remember { mutableStateOf(false) }
    var lastMainFrameError by remember { mutableStateOf<String?>(null) }
    val interceptedUrls = remember { mutableStateListOf<String>() }

    val latestOnExtracted by rememberUpdatedState(onExtracted)
    val latestOnError by rememberUpdatedState(onError)

    fun escapeJsStr(s: String): String =
        s.replace("\\", "\\\\").replace("'", "\\'")

    fun escapeJsonStr(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"")

    fun originOf(u: String): String = runCatching {
        val uri = URI(u)
        if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
            "${uri.scheme}://${uri.host}/"
        } else ""
    }.getOrDefault("")

    fun buildInterceptedFallbackJson(): String? {
        if (interceptedUrls.isEmpty()) return null
        val distinct = interceptedUrls.distinct().filterNot { u ->
            val low = u.lowercase()
            low.contains("ump=1") || low.contains("sabr=1")
        }
        if (distinct.isEmpty()) return null
        val mp4Audios = distinct.filter {
            val low = it.lowercase()
            low.contains("mime=audio%2fmp4") || low.contains("mime=audio/mp4") || low.endsWith(".m4a")
        }
        val otherAudios = distinct.filter {
            val low = it.lowercase()
            (low.contains("mime=audio") || low.endsWith(".mp3")) && it !in mp4Audios
        }
        val anyAudios = mp4Audios + otherAudios
        // Only pair MP4/AAC audio with MP4 video; WebM Opus audio cannot be muxed into MP4 via MediaMuxer
        val bestMp4Audio = mp4Audios.firstOrNull()

        val mp4Videos = distinct.filter {
            val low = it.lowercase()
            !low.contains("mime=audio") && !low.contains("mime=video/webm") && !low.contains("mime=video%2fwebm")
        }
        val webmVideos = distinct.filter {
            val low = it.lowercase()
            low.contains("mime=video/webm") || low.contains("mime=video%2fwebm")
        }
        val orderedVideos = mp4Videos + webmVideos

        val items = mutableListOf<String>()
        orderedVideos.forEachIndexed { idx, vUrl ->
            val clean = escapeJsonStr(vUrl)
            val isWebm = vUrl.contains("webm", true)
            val label = when {
                isWebm -> "WebM Video ${idx + 1}"
                idx == 0 && bestMp4Audio != null -> "MP4 HD (Muxed Audio)"
                idx == 0 -> "MP4 HD (No Watermark)"
                else -> "MP4 Stream ${idx + 1}"
            }
            val pairedField = if (!isWebm && bestMp4Audio != null && vUrl.contains("googlevideo.com", true)) {
                ""","pairedAudioUrl":"${escapeJsonStr(bestMp4Audio)}""""
            } else ""
            items.add("""{"url":"$clean","label":"$label","type":"video"$pairedField}""")
        }
        anyAudios.forEachIndexed { idx, aUrl ->
            val clean = escapeJsonStr(aUrl)
            val label = if (idx == 0) "Audio (M4A)" else "Audio Stream ${idx + 1}"
            items.add("""{"url":"$clean","label":"$label","type":"audio"}""")
        }

        if (items.isEmpty()) return null
        val safeTitle = escapeJsonStr("${platform.displayName} Media")
        val uaJson = if (webViewUa.isNotBlank()) ""","userAgent":"${escapeJsonStr(webViewUa)}"""" else ""
        val ref = originOf(webViewRef?.url ?: currentUrl)
        val refJson = if (ref.isNotBlank()) ""","referer":"${escapeJsonStr(ref)}"""" else ""
        return """{"title":"$safeTitle","thumbnailUrl":""$uaJson$refJson,"candidates":[${items.joinToString(",")}]}"""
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
            return
        }
        // If YouTube captured adaptive video+audio in interceptedUrls, prefer paired buildInterceptedFallbackJson
        if (platform == MediaPlatform.YOUTUBE && interceptedUrls.any { it.contains("googlevideo.com", true) }) {
            val paired = buildInterceptedFallbackJson()
            if (paired != null) {
                dispatched = true
                latestOnExtracted(paired, webViewRef?.url ?: currentUrl)
                return
            }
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
            ) && !lower.contains(".m3u8") &&
            !lower.contains(".mpd") &&
            !lower.contains("ump=1") &&
            !lower.contains("sabr=1") &&
            !lower.contains(".jpg") &&
            !lower.contains(".jpeg") &&
            !lower.contains(".png") &&
            !lower.contains(".webp") &&
            !lower.contains(".gif") &&
            !lower.contains(".svg") &&
            !lower.contains(".css") &&
            !lower.contains(".js?") &&
            !lower.endsWith(".js") &&
            !lower.contains("rsrc.php")

        if (!isMedia) return
        if (lower.contains("googlevideo.com") && (lower.contains("&oad=") || lower.contains("?oad=") || lower.contains("&ctier=l"))) {
            return
        }

        val normalized = when {
            lower.contains("googlevideo.com/videoplayback") -> {
                val rangeSigned = Regex("""[?&]sparams=[^&]*\brange\b""", RegexOption.IGNORE_CASE)
                    .containsMatchIn(resourceUrl)
                if (rangeSigned) {
                    resourceUrl
                        .replace(Regex("""\?(?:rn|rbuf)=[^&]+&"""), "?")
                        .replace(Regex("""[?&](?:rn|rbuf)=[^&]+"""), "")
                } else {
                    resourceUrl
                        .replace(Regex("""\?(?:range|rn|rbuf)=[^&]+&"""), "?")
                        .replace(Regex("""[?&](?:range|rn|rbuf)=[^&]+"""), "")
                }
            }
            lower.contains("fbcdn.net/v/") || lower.contains("cdninstagram.com/v/") -> resourceUrl
                .replace(Regex("""\?(?:bytestart|byteend)=[^&]+&"""), "?")
                .replace(Regex("""[?&](?:bytestart|byteend)=[^&]+"""), "")
            else -> resourceUrl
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

    LaunchedEffect(initialLoadUrl) {
        var elapsed = 0L
        var maxWaitMs = 15_000L
        var switchedYtFallback = false
        while (!dispatched && elapsed < maxWaitMs) {
            delay(750L)
            elapsed += 750L
            if (elapsed >= 6_000L && !pageFinished && lastMainFrameError != null && interceptedUrls.isEmpty()) {
                dispatched = true
                latestOnError("Could not reach ${platform.displayName} ($lastMainFrameError). Please try again.")
                return@LaunchedEffect
            }
            if (platform == MediaPlatform.YOUTUBE &&
                !switchedYtFallback &&
                elapsed >= 5_250L &&
                interceptedUrls.isEmpty()
            ) {
                val vid = MediaPlatformParser.extractYouTubeVideoId(url)
                if (vid != null) {
                    switchedYtFallback = true
                    maxWaitMs = 22_500L
                    pageFinished = false
                    val nextUrl = if (currentUrl.contains("/embed/", ignoreCase = true)) {
                        "https://m.youtube.com/watch?v=$vid"
                    } else {
                        "https://www.youtube.com/embed/$vid?autoplay=1&mute=1&playsinline=1"
                    }
                    currentUrl = nextUrl
                    webViewRef?.loadUrl(nextUrl)
                }
            }
            val hasYtAudio = interceptedUrls.any {
                val low = it.lowercase()
                low.contains("mime=audio%2fmp4") || low.contains("mime=audio/mp4")
            }
            val hasYtProgressive = interceptedUrls.any {
                val low = it.lowercase()
                (low.contains("itag=18") || low.contains("itag=22")) && !low.contains("mime=audio")
            }
            val readyBySniff = if (platform == MediaPlatform.YOUTUBE) {
                (hasYtProgressive && elapsed >= 2_250L) ||
                    (elapsed >= 4_500L && hasYtAudio) ||
                    elapsed >= 8_250L
            } else {
                elapsed >= 5_500L
            }
            if (readyBySniff && interceptedUrls.isNotEmpty()) {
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
                    val configuredUa = WebSettings
                        .getDefaultUserAgent(context)
                        .replace("; wv)", ")")
                        .replace("; wv;", ";")
                    settings.userAgentString = configuredUa
                    webViewUa = configuredUa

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
                    loadUrl(initialLoadUrl)
                    webViewRef = this
                }
            },
        )
    }
}
