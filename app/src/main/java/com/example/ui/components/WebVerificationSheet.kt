package com.example.ui.components

import android.annotation.SuppressLint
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
import androidx.compose.material.icons.rounded.Info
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

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebVerificationSheet(
    url: String,
    autoExtract: Boolean,
    onExtractedJson: (json: String, resolvedUrl: String?) -> Unit,
    onError: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var currentUrl by remember { mutableStateOf(url) }
    var loadProgress by remember { mutableIntStateOf(0) }
    var hasDispatchedExtraction by remember { mutableStateOf(false) }
    var lastTriggerWasManual by remember { mutableStateOf(false) }
    var statusText by remember {
        mutableStateOf(
            if (autoExtract) "Loading ChatGPT conversation…" else "Sign in, open any chat, then tap Extract Chat to PDF."
        )
    }

    val isAuthPage = currentUrl.contains("auth.openai.com", ignoreCase = true) ||
        currentUrl.contains("accounts.google.com", ignoreCase = true) ||
        currentUrl.contains("login.microsoftonline.com", ignoreCase = true) ||
        currentUrl.contains("/auth/login", ignoreCase = true)

    val latestIsAuthPage by rememberUpdatedState(isAuthPage)
    val latestOnExtracted by rememberUpdatedState(onExtractedJson)
    val latestOnError by rememberUpdatedState(onError)

    fun handleBridgePayload(payload: String) {
        if (hasDispatchedExtraction || payload.isBlank()) return

        val explicitError = ChatGptShareParser.extractBridgeError(payload)
        if (explicitError != null) {
            if (lastTriggerWasManual || !latestIsAuthPage) {
                hasDispatchedExtraction = true
                latestOnError(explicitError)
            }
            return
        }

        val debugInfo = ChatGptShareParser.extractBridgeDebug(payload)
        if (debugInfo != null) {
            if (lastTriggerWasManual) {
                statusText = "No chat messages found yet ($debugInfo). Open a conversation first."
            }
            return
        }

        val activeUrl = webViewRef?.url ?: currentUrl
        hasDispatchedExtraction = true
        latestOnExtracted(payload, activeUrl)
    }

    fun triggerExtraction(view: WebView?, manualTrigger: Boolean) {
        if (view == null || hasDispatchedExtraction) return
        lastTriggerWasManual = manualTrigger
        if (manualTrigger) {
            statusText = "Extracting conversation…"
        }
        view.evaluateJavascript(ChatGptShareParser.DOM_ASYNC_EXTRACTION_JS, null)
    }

    LaunchedEffect(url, autoExtract) {
        if (autoExtract) {
            while (!hasDispatchedExtraction) {
                delay(1200L)
                if (!latestIsAuthPage) {
                    triggerExtraction(webViewRef, manualTrigger = false)
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.removeJavascriptInterface("ThreadPressBridge")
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
                            text = stringResource(R.string.verification_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (isAuthPage) {
                                "Sign in below — your session stays saved for future exports."
                            } else {
                                statusText
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    IconButton(
                        onClick = { webViewRef?.reload() },
                        modifier = Modifier.testTag("verification_reload_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Reload page",
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("verification_close_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.verification_cancel),
                        )
                    }
                }

                if (isAuthPage) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            Text(
                                text = "Tip: If 'Continue with Google' says browser not secure, go back and choose 'Continue with email' using your Gmail address and 6-digit login code.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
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
                                settings.loadsImagesAutomatically = true
                                settings.javaScriptCanOpenWindowsAutomatically = true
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
                                        CookieManager.getInstance().flush()
                                        statusText = if (autoExtract) {
                                            "Waiting for conversation messages to render…"
                                        } else {
                                            "Open any conversation, then tap Extract Chat to PDF."
                                        }
                                        if (autoExtract && !latestIsAuthPage) {
                                            triggerExtraction(view, manualTrigger = false)
                                        }
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?,
                                    ) {
                                        super.onReceivedError(view, request, error)
                                        if (request?.isForMainFrame == true) {
                                            statusText = "Page load issue: ${error?.description ?: "Network error"}"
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
                            onClick = { triggerExtraction(webViewRef, manualTrigger = true) },
                            modifier = Modifier.testTag("verification_extract_now_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DownloadDone,
                                contentDescription = null,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.verification_extract_now))
                        }
                    }
                }
            }
        }
    }
}
