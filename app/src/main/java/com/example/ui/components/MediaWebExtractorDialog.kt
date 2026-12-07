package com.example.ui.components

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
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
import androidx.compose.material.icons.rounded.Refresh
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
import androidx.compose.runtime.mutableStateListOf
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

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MediaWebExtractorDialog(
    url: String,
    platform: MediaPlatform,
    onExtracted: (json: String, resolvedUrl: String?) -> Unit,
    onError: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var currentUrl by remember { mutableStateOf(url) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var pageFinished by remember { mutableStateOf(false) }
    var dispatched by remember { mutableStateOf(false) }
    var lastManual by remember { mutableStateOf(false) }
    var statusText by remember {
        mutableStateOf("Loading ${platform.displayName} page to locate video stream…")
    }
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
                return
            }
            if (lastManual) {
                statusText = "Waiting for video to play or finish loading…"
            }
            return
        }
        dispatched = true
        latestOnExtracted(payload, webViewRef?.url ?: currentUrl)
    }

    fun triggerExtraction(view: WebView?, manual: Boolean) {
        if (view == null || dispatched) return
        lastManual = manual
        if (manual) statusText = "Scanning page & network streams…"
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
        while (!dispatched) {
            delay(750L)
            elapsed += 750L
            if (pageFinished || elapsed >= 2200L) {
                triggerExtraction(webViewRef, manual = false)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.removeJavascriptInterface("ThreadPressMediaBridge")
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
                            text = "Detecting ${platform.displayName} Media",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    IconButton(onClick = { webViewRef?.reload() }) {
                        Icon(imageVector = Icons.Rounded.Refresh, contentDescription = "Reload page")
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
                                    GizmoMediaJsBridge { payload ->
                                        post { handlePayload(payload) }
                                    },
                                    "ThreadPressMediaBridge",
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
                                        recordResourceIfMedia(view, resourceUrl)
                                    }

                                    override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                                        super.onPageFinished(view, loadedUrl)
                                        if (!loadedUrl.isNullOrBlank()) currentUrl = loadedUrl
                                        pageFinished = true
                                        CookieManager.getInstance().flush()
                                        view?.evaluateJavascript(MediaDomScripts.MEDIA_EARLY_HOOK_JS, null)
                                        statusText = "Checking for playable video/audio streams…"
                                        triggerExtraction(view, manual = false)
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?,
                                    ) {
                                        super.onReceivedError(view, request, error)
                                        if (request?.isForMainFrame == true) {
                                            statusText = "Load issue: ${error?.description ?: "Network error"}"
                                        }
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
                            onClick = { triggerExtraction(webViewRef, manual = true) },
                            modifier = Modifier.testTag("media_extract_now_button"),
                        ) {
                            Icon(imageVector = Icons.Rounded.DownloadDone, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.verification_extract_now))
                        }
                    }
                }
            }
        }
    }
}
