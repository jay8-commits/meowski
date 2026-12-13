package com.example.data.media

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.CookieManager
import androidx.core.content.FileProvider
import com.example.data.local.DownloadedMediaDao
import com.example.data.local.DownloadedMediaEntity
import com.example.domain.model.MediaFormatType
import com.example.domain.model.MediaPlatform
import com.example.domain.model.MediaQualityOption
import com.example.domain.model.ResolvedMediaInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

sealed interface MediaResolveOutcome {
    data class Success(val info: ResolvedMediaInfo) : MediaResolveOutcome
    data class NeedsWebExtraction(val url: String, val platform: MediaPlatform) : MediaResolveOutcome
    data class Error(val message: String) : MediaResolveOutcome
}

data class MediaSaveResult(
    val entity: DownloadedMediaEntity,
    val savedToPublicGallery: Boolean,
    val needsManualSavePrompt: Boolean,
)

class MediaDownloaderService(
    private val context: Context,
    private val mediaDao: DownloadedMediaDao,
) {
    private val client = OkHttpClient.Builder()
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 12
            }
        )
        .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val mirrorClient = client.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    private val sessionCookies = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()
    @Volatile
    private var cachedYtVisitorData: String? = null
    @Volatile
    private var cachedYtNativeVisitorData: String? = null
    @Volatile
    private var cachedYtSts: Int? = null
    @Volatile
    private var cachedYtPlayerJsUrl: String? = null
    @Volatile
    private var cachedYtTokensAtMs: Long = 0L

    internal val desktopUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"

    internal val mobileUa =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

    suspend fun resolveMedia(url: String): MediaResolveOutcome = withContext(Dispatchers.IO) {
        val platform = MediaPlatformParser.detectPlatform(url)
        try {
            when (platform) {
                MediaPlatform.YOUTUBE -> resolveYouTube(url)
                MediaPlatform.TIKTOK -> resolveTikTok(url)
                MediaPlatform.TWITTER_X -> resolveTwitterX(url)
                MediaPlatform.REDDIT -> resolveReddit(url)
                MediaPlatform.STREAMABLE -> resolveStreamable(url)
                MediaPlatform.VIMEO -> resolveVimeo(url)
                MediaPlatform.INSTAGRAM -> resolveInstagram(url)
                MediaPlatform.PINTEREST -> resolvePinterest(url)
                MediaPlatform.FACEBOOK -> resolveFacebook(url)
                MediaPlatform.THREADS -> resolveViaHtmlOrWeb(url, platform)
                MediaPlatform.OTHER -> resolveOtherOrDirect(url)
            }
        } catch (e: Exception) {
            MediaResolveOutcome.Error(e.message ?: "Failed to inspect ${platform.displayName} link.")
        }
    }

    private fun resolveOtherOrDirect(url: String): MediaResolveOutcome {
        val lower = url.lowercase(Locale.US).substringBefore("?")
        if (lower.endsWith(".mp4") || lower.endsWith(".m4v") || lower.endsWith(".mov") || lower.endsWith(".webm")) {
            val fileTitle = url.substringBefore("?").substringAfterLast("/").substringBeforeLast(".").ifBlank { "Web Video" }
            return MediaResolveOutcome.Success(
                ResolvedMediaInfo(
                    title = fileTitle,
                    platform = MediaPlatform.OTHER,
                    sourceUrl = url,
                    options = listOf(
                        MediaQualityOption(
                            id = "direct_mp4",
                            label = "Direct MP4 Video",
                            resolutionLabel = "MP4",
                            formatType = MediaFormatType.MP4_VIDEO,
                            extension = "mp4",
                            mimeType = "video/mp4",
                            downloadUrl = url,
                            noWatermark = true,
                        )
                    ),
                )
            )
        }
        if (lower.endsWith(".mp3") || lower.endsWith(".m4a")) {
            val ext = if (lower.endsWith(".mp3")) "mp3" else "m4a"
            val mime = if (ext == "mp3") "audio/mpeg" else "audio/mp4"
            return MediaResolveOutcome.Success(
                ResolvedMediaInfo(
                    title = "Direct Audio",
                    platform = MediaPlatform.OTHER,
                    sourceUrl = url,
                    options = listOf(
                        MediaQualityOption(
                            id = "direct_audio",
                            label = "Audio · ${ext.uppercase(Locale.US)}",
                            resolutionLabel = ext.uppercase(Locale.US),
                            formatType = MediaFormatType.AUDIO,
                            extension = ext,
                            mimeType = mime,
                            downloadUrl = url,
                            noWatermark = true,
                        )
                    ),
                )
            )
        }
        return resolveViaHtmlOrWeb(url, MediaPlatform.OTHER)
    }

    private fun fetchYouTubeSessionTokens(videoId: String): Pair<String?, Int?> {
        val now = System.currentTimeMillis()
        if (now - cachedYtTokensAtMs < 10 * 60_000L && cachedYtVisitorData != null && cachedYtSts != null) {
            return cachedYtVisitorData to cachedYtSts
        }
        var visitor = cachedYtVisitorData
        var sts = cachedYtSts

        val (_, swData) = fetchText("https://www.youtube.com/sw.js_data", desktopUa, "application/json,*/*")
        if (swData.isNotBlank()) {
            val vMatch = Regex(""""(Cgt[^"]{8,}|Cg[a-zA-Z0-9_%-]{10,})"""").find(swData)
            if (vMatch != null) visitor = vMatch.groupValues[1]
        }

        val (_, embedHtml) = fetchTextWithBrowserNavHeaders("https://www.youtube.com/embed/$videoId", desktopUa)
        if (embedHtml.isNotBlank()) {
            Regex(""""visitorData"\s*:\s*"([^"]+)"""").find(embedHtml)?.groupValues?.getOrNull(1)?.let {
                if (it.isNotBlank()) visitor = it
            }
            Regex(""""sts"\s*:\s*(\d+)""").find(embedHtml)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
                sts = it
            }
            YouTubeCipherSolver.extractPlayerJsUrl(embedHtml)?.let { jsUrl ->
                cachedYtPlayerJsUrl = jsUrl
            }
        }

        cachedYtVisitorData = visitor
        cachedYtSts = sts
        cachedYtTokensAtMs = now
        return visitor to sts
    }

    private fun fetchYouTubeNativeVisitorData(): String? {
        val now = System.currentTimeMillis()
        cachedYtNativeVisitorData?.takeIf { now - cachedYtTokensAtMs < 10 * 60_000L }?.let { return it }
        val payload = """{"context":{"client":{"clientName":"ANDROID_VR","clientVersion":"1.71.26","deviceMake":"Oculus","deviceModel":"Quest 3","osName":"Android","osVersion":"12L","androidSdkVersion":32,"hl":"en","gl":"US"}}}"""
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Content-Type", "application/json")
            .header("X-YouTube-Client-Name", "28")
            .header("X-YouTube-Client-Version", "1.71.26")
            .header("X-Goog-Api-Format-Version", "2")
            .header("User-Agent", "com.google.android.apps.youtube.vr.oculus/1.71.26 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip")
            .build()
        val fetched = runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                Regex(""""visitorData"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
        if (fetched != null) cachedYtNativeVisitorData = fetched
        return fetched
    }

    private fun fetchYouTubeCipherOps(videoId: String, htmlHint: String = ""): List<YouTubeCipherSolver.CipherOp>? {
        var jsUrl = htmlHint.takeIf { it.isNotBlank() }?.let { YouTubeCipherSolver.extractPlayerJsUrl(it) }
            ?: cachedYtPlayerJsUrl
        if (jsUrl == null) {
            val (_, embedHtml) = fetchTextWithBrowserNavHeaders("https://www.youtube.com/embed/$videoId", desktopUa)
            jsUrl = YouTubeCipherSolver.extractPlayerJsUrl(embedHtml)
        }
        if (jsUrl == null) {
            val (_, watchHtml) = fetchTextWithBrowserNavHeaders("https://www.youtube.com/watch?v=$videoId", desktopUa)
            jsUrl = YouTubeCipherSolver.extractPlayerJsUrl(watchHtml)
        }
        if (jsUrl == null) return null
        cachedYtPlayerJsUrl = jsUrl
        return YouTubeCipherSolver.getOrParseProgram(jsUrl) {
            fetchText(jsUrl, desktopUa, "application/javascript,*/*").second
        }
    }

    private suspend fun resolveYouTube(url: String): MediaResolveOutcome {
        val videoId = MediaPlatformParser.extractYouTubeVideoId(url)
            ?: return MediaResolveOutcome.NeedsWebExtraction(url, MediaPlatform.YOUTUBE)

        val (visitorData, sts) = fetchYouTubeSessionTokens(videoId)
        val nativeVisitor = fetchYouTubeNativeVisitorData()
        val nativeVisitorField = nativeVisitor?.let { ""","visitorData":"$it"""" }.orEmpty()
        val visitorField = visitorData?.let { ""","visitorData":"$it"""" }.orEmpty()
        val playbackCtxField = sts?.let {
            ""","playbackContext":{"contentPlaybackContext":{"signatureTimestamp":$it,"html5Preference":"HTML5_PREF_WANTS"}}"""
        }.orEmpty()

        data class InnerTubeClient(
            val clientIdHeader: String,
            val clientVersion: String,
            val userAgent: String,
            val isNativeClient: Boolean,
            val apiHost: String,
            val bodyJson: String,
        )

        val clients = listOf(
            InnerTubeClient(
                clientIdHeader = "28",
                clientVersion = "1.71.26",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.71.26 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                isNativeClient = true,
                apiHost = "https://www.youtube.com",
                bodyJson = """{"context":{"client":{"clientName":"ANDROID_VR","clientVersion":"1.71.26","deviceMake":"Oculus","deviceModel":"Quest 3","osName":"Android","osVersion":"12L","androidSdkVersion":32,"hl":"en","gl":"US"$nativeVisitorField}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "28",
                clientVersion = "1.65.10",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                isNativeClient = true,
                apiHost = "https://www.youtube.com",
                bodyJson = """{"context":{"client":{"clientName":"ANDROID_VR","clientVersion":"1.65.10","deviceMake":"Oculus","deviceModel":"Quest 3","osName":"Android","osVersion":"12L","androidSdkVersion":32,"hl":"en","gl":"US"$nativeVisitorField}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "28",
                clientVersion = "1.47.48",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.47.48 (Linux; U; Android 10; Quest 2 Build/QQ3A.200805.001) gzip",
                isNativeClient = true,
                apiHost = "https://www.youtube.com",
                bodyJson = """{"context":{"client":{"clientName":"ANDROID_VR","clientVersion":"1.47.48","deviceMake":"Oculus","deviceModel":"Quest","osName":"Android","osVersion":"10","androidSdkVersion":29,"hl":"en","gl":"US"$nativeVisitorField}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "7",
                clientVersion = "7.20250401.14.00",
                userAgent = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version",
                isNativeClient = false,
                apiHost = "https://www.youtube.com",
                bodyJson = """{"context":{"client":{"clientName":"TVHTML5","clientVersion":"7.20250401.14.00","hl":"en","gl":"US"$visitorField}},"videoId":"$videoId"$playbackCtxField,"contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "85",
                clientVersion = "2.0",
                userAgent = desktopUa,
                isNativeClient = false,
                apiHost = "https://www.youtube.com",
                bodyJson = """{"context":{"client":{"clientName":"TVHTML5_SIMPLY_EMBEDDED_PLAYER","clientVersion":"2.0","hl":"en","gl":"US"$visitorField},"thirdParty":{"embedUrl":"https://www.youtube.com/"}},"videoId":"$videoId"$playbackCtxField,"contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "56",
                clientVersion = "1.20250401.01.00",
                userAgent = desktopUa,
                isNativeClient = false,
                apiHost = "https://www.youtube.com",
                bodyJson = """{"context":{"client":{"clientName":"WEB_EMBEDDED_PLAYER","clientVersion":"1.20250401.01.00","hl":"en","gl":"US"$visitorField},"thirdParty":{"embedUrl":"https://www.youtube.com/"}},"videoId":"$videoId"$playbackCtxField,"contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "30",
                clientVersion = "1.9",
                userAgent = "com.google.android.youtube/1.9 (Linux; U; Android 14; en_US) gzip",
                isNativeClient = true,
                apiHost = "https://www.youtube.com",
                bodyJson = """{"context":{"client":{"clientName":"ANDROID_TESTSUITE","clientVersion":"1.9","androidSdkVersion":34,"hl":"en","gl":"US"$nativeVisitorField}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "5",
                clientVersion = "20.14.2",
                userAgent = "com.google.ios.youtube/20.14.2 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X)",
                isNativeClient = true,
                apiHost = "https://www.youtube.com",
                bodyJson = """{"context":{"client":{"clientName":"IOS","clientVersion":"20.14.2","deviceMake":"Apple","deviceModel":"iPhone16,2","osName":"iPhone","osVersion":"18.3.2.22D82","hl":"en","gl":"US"$nativeVisitorField}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "14",
                clientVersion = "24.30.100",
                userAgent = "com.google.android.apps.youtube.creator/24.30.100 (Linux; U; Android 15; en_US; Pixel 9 Build/AP3A.241005.015) gzip",
                isNativeClient = true,
                apiHost = "https://www.youtube.com",
                bodyJson = """{"context":{"client":{"clientName":"ANDROID_CREATOR","clientVersion":"24.30.100","androidSdkVersion":35,"hl":"en","gl":"US"$nativeVisitorField}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "3",
                clientVersion = "20.10.38",
                userAgent = "com.google.android.youtube/20.10.38 (Linux; U; Android 15; en_US; Pixel 9 Build/AP3A.241005.015) gzip",
                isNativeClient = true,
                apiHost = "https://www.youtube.com",
                bodyJson = """{"context":{"client":{"clientName":"ANDROID","clientVersion":"20.10.38","androidSdkVersion":35,"hl":"en","gl":"US"$nativeVisitorField}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "2",
                clientVersion = "2.20250401.01.00",
                userAgent = mobileUa,
                isNativeClient = false,
                apiHost = "https://www.youtube.com",
                bodyJson = """{"context":{"client":{"clientName":"MWEB","clientVersion":"2.20250401.01.00","hl":"en","gl":"US"$visitorField}},"videoId":"$videoId"$playbackCtxField,"contentCheckOk":true,"racyCheckOk":true}""",
            ),
        )

        var lazyCipherOps: List<YouTubeCipherSolver.CipherOp>? = null
        var cipherFetched = false

        for (ytClient in clients) {
            val body = ytClient.bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType())
            val reqBuilder = Request.Builder()
                .url("${ytClient.apiHost}/youtubei/v1/player?prettyPrint=false")
                .post(body)
                .header("Content-Type", "application/json")
                .header("X-YouTube-Client-Name", ytClient.clientIdHeader)
                .header("X-YouTube-Client-Version", ytClient.clientVersion)
                .header("X-Goog-Api-Format-Version", "2")
                .header("User-Agent", ytClient.userAgent)
            if (ytClient.isNativeClient) {
                if (!nativeVisitor.isNullOrBlank()) {
                    reqBuilder.header("X-Goog-Visitor-Id", nativeVisitor)
                }
            } else {
                reqBuilder.header("Origin", "https://www.youtube.com")
                reqBuilder.header("Referer", "https://www.youtube.com/")
                if (!visitorData.isNullOrBlank()) {
                    reqBuilder.header("X-Goog-Visitor-Id", visitorData)
                }
            }

            val clientReferer = if (ytClient.isNativeClient) null else "https://www.youtube.com/"
            val rawJson = runCatching {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
            }.getOrDefault("")

            if (rawJson.isNotBlank()) {
                if (!cipherFetched && MediaPlatformParser.hasYouTubeSignatureCipher(rawJson)) {
                    cipherFetched = true
                    lazyCipherOps = fetchYouTubeCipherOps(videoId)
                }
                val parsed = MediaPlatformParser.parseYouTubePlayerJson(
                    json = rawJson,
                    sourceUrl = url,
                    clientUserAgent = ytClient.userAgent,
                    clientReferer = clientReferer,
                    cipherOps = lazyCipherOps,
                )
                if (parsed != null) {
                    val verified = filterReachableYouTubeOptions(parsed, ytClient.userAgent)
                    if (verified != null) {
                        return MediaResolveOutcome.Success(verified)
                    }
                }
            }
        }

        // Fallback 1: Watch HTML ytInitialPlayerResponse (supports both direct URLs and base.js signatureCipher)
        val html = fetchTextWithBrowserNavHeaders("https://www.youtube.com/watch?v=$videoId&bpctr=9999999999&has_verified=1", desktopUa).second
        val marker = "var ytInitialPlayerResponse = "
        val start = html.indexOf(marker)
        if (start >= 0) {
            extractJsonBlock(html, start + marker.length)?.let { json ->
                if (!cipherFetched && MediaPlatformParser.hasYouTubeSignatureCipher(json)) {
                    cipherFetched = true
                    lazyCipherOps = fetchYouTubeCipherOps(videoId, html)
                }
                MediaPlatformParser.parseYouTubePlayerJson(
                    json = json,
                    sourceUrl = url,
                    clientUserAgent = desktopUa,
                    clientReferer = "https://www.youtube.com/",
                    cipherOps = lazyCipherOps,
                )?.let { parsed ->
                    filterReachableYouTubeOptions(parsed, desktopUa)?.let { verified ->
                        return MediaResolveOutcome.Success(verified)
                    }
                }
            }
        }

        // Fallback 2: Concurrent Piped / Invidious / Cobalt relay extractors
        tryYouTubeMirrorApis(videoId, url)?.let { verifiedMirror ->
            return MediaResolveOutcome.Success(verifiedMirror)
        }

        // Fallback 3: Chromium WebView executes official JS signature/PO-token & captures live videoplayback streams
        return MediaResolveOutcome.NeedsWebExtraction("https://m.youtube.com/watch?v=$videoId", MediaPlatform.YOUTUBE)
    }

    private suspend fun tryYouTubeMirrorApis(videoId: String, sourceUrl: String): ResolvedMediaInfo? = coroutineScope {
        val pipedInstances = listOf(
            "https://pipedapi.kavin.rocks",
            "https://pipedapi.adminforge.de",
            "https://api.piped.private.coffee",
            "https://pipedapi.leptons.xyz",
        )
        val invidiousInstances = listOf(
            "https://inv.nadeko.net",
            "https://invidious.nerdvpn.de",
            "https://yewtu.be",
            "https://inv.tux.pizza",
            "https://invidious.jing.rocks",
        )
        val cobaltInstances = listOf(
            "https://api.cobalt.tools/",
            "https://cobalt-api.kwiatekmiki.com/",
        )

        val jobs = buildList {
            for (origin in pipedInstances) {
                add(async {
                    val json = fetchMirrorJson("$origin/streams/$videoId") ?: return@async null
                    val parsed = MediaPlatformParser.parsePipedJson(json, sourceUrl) ?: return@async null
                    filterReachableYouTubeOptions(parsed, desktopUa)
                })
            }
            for (origin in invidiousInstances) {
                add(async {
                    val json = fetchMirrorJson("$origin/api/v1/videos/$videoId") ?: return@async null
                    MediaPlatformParser.parseInvidiousJson(
                        json = json,
                        sourceUrl = sourceUrl,
                        instanceOrigin = origin,
                        videoId = videoId,
                        preferLocalProxy = false,
                    )?.let { direct ->
                        filterReachableYouTubeOptions(direct, desktopUa)?.let { return@async it }
                    }
                    MediaPlatformParser.parseInvidiousJson(
                        json = json,
                        sourceUrl = sourceUrl,
                        instanceOrigin = origin,
                        videoId = videoId,
                        preferLocalProxy = true,
                    )?.let { proxy ->
                        filterReachableYouTubeOptions(proxy, desktopUa)
                    }
                })
            }
            for (endpoint in cobaltInstances) {
                add(async {
                    val json = postCobaltJson(endpoint, "https://www.youtube.com/watch?v=$videoId") ?: return@async null
                    val parsed = MediaPlatformParser.parseCobaltJson(json, sourceUrl) ?: return@async null
                    filterReachableYouTubeOptions(parsed, desktopUa)
                })
            }
        }

        val results = jobs.awaitAll().filterNotNull()
        results.maxByOrNull { it.options.size }
    }

    private fun postCobaltJson(endpoint: String, targetUrl: String): String? {
        return runCatching {
            val payload = """{"url":"$targetUrl","videoQuality":"720","filenameStyle":"basic"}"""
            val req = Request.Builder()
                .url(endpoint)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .header("User-Agent", desktopUa)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .build()
            mirrorClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string()?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()
    }

    private fun fetchMirrorJson(url: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", desktopUa)
                .header("Accept", "application/json")
                .build()
            mirrorClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string()?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()
    }

    /**
     * Verifies YouTube progressive, adaptive, and audio streams individually so dead formats never surface.
     */
    private suspend fun filterReachableYouTubeOptions(
        info: ResolvedMediaInfo,
        clientUa: String,
    ): ResolvedMediaInfo? = coroutineScope {
        val progressiveOpts = info.options.filter {
            it.formatType == MediaFormatType.MP4_VIDEO && it.pairedAudioUrl.isNullOrBlank()
        }
        val adaptiveOpts = info.options.filter {
            it.formatType == MediaFormatType.MP4_VIDEO && !it.pairedAudioUrl.isNullOrBlank()
        }
        val audioOpts = info.options.filter { it.formatType == MediaFormatType.AUDIO }

        val distinctAudioUrls = (adaptiveOpts.mapNotNull { it.pairedAudioUrl } + audioOpts.map { it.downloadUrl }).distinct().take(3)
        val audioResults = distinctAudioUrls.associateWith { aUrl ->
            val ref = adaptiveOpts.firstOrNull { it.pairedAudioUrl == aUrl }?.customReferer
                ?: audioOpts.firstOrNull { it.downloadUrl == aUrl }?.customReferer
            val ua = adaptiveOpts.firstOrNull { it.pairedAudioUrl == aUrl }?.customUserAgent
                ?: audioOpts.firstOrNull { it.downloadUrl == aUrl }?.customUserAgent
                ?: clientUa
            async { probeStreamDownloadable(aUrl, ref, ua, attachWebCookies = false) }
        }

        val progChecks = progressiveOpts.take(2).associate { opt ->
            opt.id to async {
                probeStreamDownloadable(opt.downloadUrl, opt.customReferer, opt.customUserAgent ?: clientUa, attachWebCookies = false)
            }
        }
        val adaptChecks = adaptiveOpts.take(4).associate { opt ->
            opt.id to async {
                val aOk = audioResults[opt.pairedAudioUrl]?.await() ?: false
                if (!aOk) false
                else probeStreamDownloadable(opt.downloadUrl, opt.customReferer, opt.customUserAgent ?: clientUa, attachWebCookies = false)
            }
        }

        val verified = mutableListOf<MediaQualityOption>()
        for (opt in info.options) {
            val ok = when {
                opt.formatType == MediaFormatType.MP4_VIDEO && opt.pairedAudioUrl.isNullOrBlank() -> {
                    progChecks[opt.id]?.await() ?: (progChecks.values.any { it.await() } && progressiveOpts.indexOf(opt) > 1)
                }
                opt.formatType == MediaFormatType.MP4_VIDEO && !opt.pairedAudioUrl.isNullOrBlank() -> {
                    adaptChecks[opt.id]?.await() ?: false
                }
                opt.formatType == MediaFormatType.AUDIO -> {
                    audioResults[opt.downloadUrl]?.await() ?: false
                }
                else -> false
            }
            if (ok) verified.add(opt)
        }
        if (verified.isEmpty()) null else info.copy(options = verified)
    }

    private suspend fun resolveTikTok(url: String): MediaResolveOutcome {
        val canonicalUrl = if (url.contains("vt.tiktok.com", true) || url.contains("vm.tiktok.com", true) || url.contains("/t/", true)) {
            resolveRedirectUrl(url, mobileUa)
        } else {
            url
        }

        repeat(2) { attempt ->
            val formBody = FormBody.Builder()
                .add("url", canonicalUrl)
                .add("hd", "1")
                .build()
            val req = Request.Builder()
                .url("https://www.tikwm.com/api/")
                .post(formBody)
                .header("User-Agent", mobileUa)
                .header("Accept", "application/json")
                .build()

            val parsed = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val json = resp.body?.string().orEmpty()
                    MediaPlatformParser.parseTikWmJson(json, url)
                }
            }.getOrNull()

            if (parsed != null) {
                val reachable = coroutineScope {
                    parsed.options.map { opt ->
                        async {
                            val ok = probeStreamDownloadable(
                                opt.downloadUrl,
                                opt.customReferer,
                                opt.customUserAgent ?: mobileUa,
                                attachWebCookies = !opt.downloadUrl.contains("tikwm.com", true),
                            )
                            if (ok) opt else null
                        }
                    }.awaitAll().filterNotNull()
                }
                if (reachable.isNotEmpty()) {
                    return MediaResolveOutcome.Success(parsed.copy(options = reachable))
                }
            }
            if (attempt == 0) delay(900L)
        }

        // Fallback to TikTok HTML rehydration JSON
        val (finalUrl, html) = fetchTextWithBrowserNavHeaders(canonicalUrl, desktopUa)
        if (html.isNotBlank()) {
            MediaPlatformParser.parseTikTokRehydrationHtml(html, finalUrl)?.let {
                return MediaResolveOutcome.Success(it)
            }
        }

        return MediaResolveOutcome.NeedsWebExtraction(canonicalUrl, MediaPlatform.TIKTOK)
    }

    private fun resolveFacebook(url: String): MediaResolveOutcome {
        val expanded = if (url.contains("fb.watch", true) || url.contains("/share/", true)) {
            resolveRedirectWithHtmlCanonical(url, desktopUa)
        } else {
            url
        }.let(::unwrapFacebookLoginNext)

        val wwwUrl = expanded
            .replace("https://m.facebook.com", "https://www.facebook.com", ignoreCase = true)
            .replace("https://mbasic.facebook.com", "https://www.facebook.com", ignoreCase = true)
            .replace("https://web.facebook.com", "https://www.facebook.com", ignoreCase = true)
        val fbId = MediaPlatformParser.extractFacebookVideoId(wwwUrl)
        val candidates = mutableListOf(wwwUrl, expanded)
        val encoded = runCatching { URLEncoder.encode(wwwUrl, "UTF-8") }.getOrNull()
        if (encoded != null) {
            candidates.add("https://www.facebook.com/plugins/video.php?href=$encoded&show_text=0")
        }
        if (fbId != null) {
            candidates.add("https://www.facebook.com/watch/?v=$fbId")
        }
        if (wwwUrl.contains("www.facebook.com", true)) {
            candidates.add(wwwUrl.replace("www.facebook.com", "m.facebook.com", ignoreCase = true))
            candidates.add(wwwUrl.replace("www.facebook.com", "mbasic.facebook.com", ignoreCase = true))
        }

        for (target in candidates.distinct()) {
            val (finalUrl, html) = fetchTextWithBrowserNavHeaders(target, desktopUa)
            val cleanedFinal = unwrapFacebookLoginNext(finalUrl)
            if (html.isNotBlank()) {
                val hintUrl = if (cleanedFinal.contains("plugins/video.php", true)) wwwUrl else cleanedFinal
                MediaPlatformParser.parseSocialHtml(html, hintUrl, MediaPlatform.FACEBOOK)?.let {
                    return MediaResolveOutcome.Success(it)
                }
            }
        }
        return MediaResolveOutcome.NeedsWebExtraction(wwwUrl, MediaPlatform.FACEBOOK)
    }

    private fun unwrapFacebookLoginNext(url: String): String {
        if (!url.contains("facebook.com/login", ignoreCase = true)) return url
        val nextParam = Regex("""[?&]next=([^&]+)""").find(url)?.groupValues?.getOrNull(1) ?: return url
        val decoded = runCatching { java.net.URLDecoder.decode(nextParam, "UTF-8") }.getOrNull()
        return if (!decoded.isNullOrBlank() && decoded.startsWith("http")) decoded else url
    }

    private fun resolveTwitterX(url: String): MediaResolveOutcome {
        val resolvedUrl = if (url.contains("t.co/", true)) resolveRedirectUrl(url, desktopUa) else url
        val pair = MediaPlatformParser.extractXStatusPair(resolvedUrl)
        if (pair != null) {
            val (user, statusId) = pair
            val apiUrls = listOf(
                "https://api.fxtwitter.com/$user/status/$statusId",
                "https://api.vxtwitter.com/$user/status/$statusId",
            )
            for (apiUrl in apiUrls) {
                val (_, json) = fetchText(apiUrl, mobileUa)
                if (json.isNotBlank()) {
                    MediaPlatformParser.parseFxTwitterJson(json, url)?.let {
                        return MediaResolveOutcome.Success(it)
                    }
                }
            }
        }
        return MediaResolveOutcome.NeedsWebExtraction(resolvedUrl, MediaPlatform.TWITTER_X)
    }

    private fun resolveReddit(url: String): MediaResolveOutcome {
        val resolvedUrl = resolveRedirectUrl(url, desktopUa)
        val cleanBase = resolvedUrl.substringBefore("?").trimEnd('/')
        val jsonCandidates = buildList {
            add("$cleanBase.json?raw_json=1")
            if (cleanBase.contains("www.reddit.com", true)) {
                add(cleanBase.replace("www.reddit.com", "old.reddit.com", true) + ".json?raw_json=1")
            }
        }
        val redditAppUa = "android:com.gizmo.downloader:v1.0 (by /u/gizmoapp)"

        for (jsonUrl in jsonCandidates) {
            var json = fetchText(jsonUrl, redditAppUa, acceptHeader = "application/json").second
            if (!json.trimStart().startsWith("[")) {
                json = fetchText(jsonUrl, desktopUa, acceptHeader = "application/json").second
            }
            if (json.isNotBlank() && json.trimStart().startsWith("[")) {
                // Probe DASH MPD + exact audio URL so muxing succeeds cleanly
                var verifiedAudio: String? = null
                val mpdUrl = MediaPlatformParser.extractRedditDashMpdUrl(json)
                val initialParsed = MediaPlatformParser.parseRedditJson(json, url)
                val fallbackVideo = initialParsed?.options?.firstOrNull()?.downloadUrl
                if (fallbackVideo != null && initialParsed.options.firstOrNull()?.pairedAudioUrl != null) {
                    val mpdXml = if (mpdUrl != null) fetchText(mpdUrl, redditAppUa).second else ""
                    val candidates = if (mpdXml.isNotBlank()) {
                        MediaPlatformParser.extractRedditAudioCandidatesFromMpd(mpdXml, fallbackVideo)
                    } else {
                        MediaPlatformParser.buildRedditAudioCandidateUrls(fallbackVideo)
                    }
                    verifiedAudio = candidates.firstOrNull { candidate ->
                        probeStreamDownloadable(candidate, "https://www.reddit.com/", desktopUa, attachWebCookies = false)
                    }
                }
                MediaPlatformParser.parseRedditJson(json, url, verifiedAudio)?.let {
                    return MediaResolveOutcome.Success(it)
                }
            }
        }
        return MediaResolveOutcome.NeedsWebExtraction(resolvedUrl, MediaPlatform.REDDIT)
    }

    private fun resolveStreamable(url: String): MediaResolveOutcome {
        val code = Regex("""streamable\.com/(?:e/)?([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.getOrNull(1)
        if (code != null) {
            val (_, json) = fetchText("https://api.streamable.com/videos/$code", mobileUa)
            MediaPlatformParser.parseStreamableJson(json, url)?.let {
                return MediaResolveOutcome.Success(it)
            }
        }
        return resolveViaHtmlOrWeb(url, MediaPlatform.STREAMABLE)
    }

    private fun resolveVimeo(url: String): MediaResolveOutcome {
        val m = Regex("""vimeo\.com/(?:video/)?(\d+)(?:/([A-Za-z0-9]+))?""").find(url)
        val id = m?.groupValues?.getOrNull(1)
        val hash = m?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }
        if (id != null) {
            val configUrl = buildString {
                append("https://player.vimeo.com/video/$id/config")
                if (hash != null) append("?h=$hash")
            }
            val (_, json) = fetchTextWithReferer(configUrl, desktopUa, "https://vimeo.com/")
            MediaPlatformParser.parseVimeoConfigJson(json, url)?.let {
                return MediaResolveOutcome.Success(it)
            }
            // Fallback: fetch vimeo page HTML for signed configUrl
            val (_, html) = fetchTextWithBrowserNavHeaders(url, desktopUa)
            val signedConfigUrl = MediaPlatformParser.extractVimeoConfigUrl(html)
            if (signedConfigUrl != null) {
                val (_, signedJson) = fetchTextWithReferer(signedConfigUrl, desktopUa, "https://vimeo.com/")
                MediaPlatformParser.parseVimeoConfigJson(signedJson, url)?.let {
                    return MediaResolveOutcome.Success(it)
                }
            }
        }
        return resolveViaHtmlOrWeb(url, MediaPlatform.VIMEO)
    }

    private fun resolveInstagram(url: String): MediaResolveOutcome {
        var shortcode = MediaPlatformParser.extractInstagramShortcode(url)
        var targetUrl = url
        var initialHtml = ""
        if (shortcode == null) {
            val (finalUrl, html) = fetchTextWithBrowserNavHeaders(url, desktopUa)
            targetUrl = finalUrl
            initialHtml = html
            shortcode = MediaPlatformParser.extractInstagramShortcode(finalUrl)
        }
        if (shortcode != null) {
            val embedUrls = listOf(
                "https://www.instagram.com/p/$shortcode/embed/captioned/",
                "https://www.instagram.com/reel/$shortcode/embed/captioned/",
            )
            for (embedUrl in embedUrls) {
                val (_, embedHtml) = fetchTextWithBrowserNavHeaders(embedUrl, desktopUa)
                MediaPlatformParser.parseSocialHtml(embedHtml, targetUrl, MediaPlatform.INSTAGRAM)?.let {
                    return MediaResolveOutcome.Success(it)
                }
            }
            val apiUrl = "https://www.instagram.com/p/$shortcode/?__a=1&__d=dis"
            val igReq = buildSessionRequest(apiUrl, desktopUa, "application/json")
                .header("X-IG-App-ID", "936619743392459")
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", "https://www.instagram.com/")
                .build()
            val apiJson = runCatching {
                client.newCall(igReq).execute().use { resp ->
                    captureCookies(apiUrl, resp.headers("Set-Cookie"))
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
            }.getOrDefault("")
            MediaPlatformParser.parseInstagramApiJson(apiJson, targetUrl)?.let {
                return MediaResolveOutcome.Success(it)
            }
        }
        if (initialHtml.isNotBlank()) {
            MediaPlatformParser.parseSocialHtml(initialHtml, targetUrl, MediaPlatform.INSTAGRAM)?.let {
                return MediaResolveOutcome.Success(it)
            }
        }
        return resolveViaHtmlOrWeb(targetUrl, MediaPlatform.INSTAGRAM)
    }

    private fun resolvePinterest(url: String): MediaResolveOutcome {
        val expanded = if (url.contains("pin.it", true)) resolveRedirectUrl(url, desktopUa) else url
        val (finalUrl, html) = fetchTextWithBrowserNavHeaders(expanded, desktopUa)
        val parsed = MediaPlatformParser.parseSocialHtml(html, finalUrl, MediaPlatform.PINTEREST)
        // If Pinterest only exposed HLS in HTML, check direct MP4 sibling before settling for image or WebView
        if (parsed == null || parsed.options.all { it.formatType == MediaFormatType.IMAGE }) {
            val baseCandidates = MediaPlatformParser.extractPinterestHlsToMp4Candidates(html)
            val expandedCandidates = (baseCandidates + baseCandidates.map {
                it.replace("/mc/720p/", "/mc/expMp4/")
            } + baseCandidates.map {
                it.replace("/mc/720p/", "/iht/expMp4/")
            }).distinct()

            for (mp4Url in expandedCandidates) {
                if (probeStreamDownloadable(mp4Url, "https://www.pinterest.com/", desktopUa, attachWebCookies = true)) {
                    val existing = parsed?.options.orEmpty()
                    val videoOpt = MediaQualityOption(
                        id = "pin_mp4_720p",
                        label = "MP4 HD (No Watermark)",
                        resolutionLabel = "720p",
                        formatType = MediaFormatType.MP4_VIDEO,
                        extension = "mp4",
                        mimeType = "video/mp4",
                        downloadUrl = mp4Url,
                        noWatermark = true,
                    )
                    return MediaResolveOutcome.Success(
                        ResolvedMediaInfo(
                            title = parsed?.title ?: "Pinterest Video",
                            platform = MediaPlatform.PINTEREST,
                            sourceUrl = finalUrl,
                            thumbnailUrl = parsed?.thumbnailUrl.orEmpty(),
                            options = listOf(videoOpt) + existing,
                        )
                    )
                }
            }
        }
        if (parsed != null) return MediaResolveOutcome.Success(parsed)
        return MediaResolveOutcome.NeedsWebExtraction(finalUrl, MediaPlatform.PINTEREST)
    }

    private fun resolveViaHtmlOrWeb(url: String, platform: MediaPlatform): MediaResolveOutcome {
        val (finalUrl, html) = fetchTextWithBrowserNavHeaders(url, desktopUa)
        MediaPlatformParser.parseSocialHtml(html, finalUrl, platform)?.let {
            return MediaResolveOutcome.Success(it)
        }
        return MediaResolveOutcome.NeedsWebExtraction(finalUrl, platform)
    }

    suspend fun downloadAndSaveMedia(
        info: ResolvedMediaInfo,
        option: MediaQualityOption,
        onDownloading: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        onMuxing: () -> Unit,
        onSaving: () -> Unit,
    ): MediaSaveResult = withContext(Dispatchers.IO) {
        val cacheDir = File(context.cacheDir, "media_tmp").apply { if (!exists()) mkdirs() }
        val stamp = System.currentTimeMillis()
        val mainTemp = File(cacheDir, "main_$stamp.${option.extension}")
        val audioTemp = File(cacheDir, "audio_$stamp.m4a")
        val muxTemp = File(cacheDir, "muxed_$stamp.mp4")

        try {
            var activeOption = option
            var downloadedOk = false
            var audioOk = false
            val lastError = AtomicReference<String?>(null)

            suspend fun attemptDownload(opt: MediaQualityOption): Pair<Boolean, Boolean> {
                runCatching { mainTemp.delete() }
                runCatching { audioTemp.delete() }
                val defaultReferer = when (info.platform) {
                    MediaPlatform.YOUTUBE -> opt.customReferer
                    MediaPlatform.TIKTOK -> opt.customReferer ?: "https://www.tiktok.com/"
                    MediaPlatform.VIMEO -> opt.customReferer ?: "https://vimeo.com/"
                    MediaPlatform.REDDIT -> opt.customReferer ?: "https://www.reddit.com/"
                    else -> opt.customReferer ?: extractOrigin(info.sourceUrl)
                }
                val ua = opt.customUserAgent ?: mobileUa
                val attachWebCookies = shouldAttachWebCookies(info.platform, opt)
                val needsPairedAudio = !opt.pairedAudioUrl.isNullOrBlank() && opt.formatType == MediaFormatType.MP4_VIDEO

                return coroutineScope {
                    val mainJob = async {
                        fastDownloadToFile(
                            url = opt.downloadUrl,
                            referer = defaultReferer,
                            userAgent = ua,
                            attachWebCookies = attachWebCookies,
                            targetFile = mainTemp,
                            lastError = lastError,
                            onProgress = onDownloading,
                        )
                    }
                    val audioJob = if (needsPairedAudio) {
                        async {
                            fastDownloadToFile(
                                url = opt.pairedAudioUrl!!,
                                referer = defaultReferer,
                                userAgent = ua,
                                attachWebCookies = attachWebCookies,
                                targetFile = audioTemp,
                                lastError = lastError,
                                onProgress = { _, _ -> },
                            )
                        }
                    } else null

                    mainJob.await() to (audioJob?.await() ?: false)
                }
            }

            fun isUsableDownload(opt: MediaQualityOption, mainOk: Boolean, audOk: Boolean): Boolean {
                if (!mainOk || !mainTemp.exists() || mainTemp.length() <= 0L) return false
                val needsMux = !opt.pairedAudioUrl.isNullOrBlank() && opt.formatType == MediaFormatType.MP4_VIDEO
                // For Reddit, posts labeled as audio-capable can actually be silent GIFs without an audio file
                if (needsMux && !audOk && info.platform != MediaPlatform.REDDIT) {
                    return false
                }
                return true
            }

            val firstAttempt = attemptDownload(activeOption)
            downloadedOk = firstAttempt.first
            audioOk = firstAttempt.second

            // Self-healing retry: if chosen quality/stream 403s or audio fails, try compatible fallback option
            if (!isUsableDownload(activeOption, downloadedOk, audioOk)) {
                val alternateOptions = info.options.filter {
                    it.id != activeOption.id && it.formatType == activeOption.formatType
                }
                for (alt in alternateOptions) {
                    val altAttempt = attemptDownload(alt)
                    if (isUsableDownload(alt, altAttempt.first, altAttempt.second)) {
                        activeOption = alt
                        downloadedOk = altAttempt.first
                        audioOk = altAttempt.second
                        break
                    }
                }
            }

            // Second-chance re-resolve if signed CDN URLs expired or were blocked
            if (!isUsableDownload(activeOption, downloadedOk, audioOk) && info.platform != MediaPlatform.OTHER) {
                if (info.platform == MediaPlatform.YOUTUBE) {
                    val vid = MediaPlatformParser.extractYouTubeVideoId(info.sourceUrl)
                    val mirror = if (vid != null) tryYouTubeMirrorApis(vid, info.sourceUrl) else null
                    val mirrorMatch = mirror?.options?.firstOrNull {
                        it.formatType == activeOption.formatType && it.resolutionLabel == activeOption.resolutionLabel
                    } ?: mirror?.options?.firstOrNull { it.formatType == activeOption.formatType }
                    if (mirrorMatch != null) {
                        val mAttempt = attemptDownload(mirrorMatch)
                        if (isUsableDownload(mirrorMatch, mAttempt.first, mAttempt.second)) {
                            activeOption = mirrorMatch
                            downloadedOk = mAttempt.first
                            audioOk = mAttempt.second
                        }
                    }
                }
                if (!isUsableDownload(activeOption, downloadedOk, audioOk)) {
                    val fresh = resolveMedia(info.sourceUrl)
                    if (fresh is MediaResolveOutcome.Success) {
                        val freshMatch = fresh.info.options.firstOrNull {
                            it.formatType == activeOption.formatType && it.resolutionLabel == activeOption.resolutionLabel
                        } ?: fresh.info.options.firstOrNull { it.formatType == activeOption.formatType }
                        if (freshMatch != null) {
                            val freshAttempt = attemptDownload(freshMatch)
                            if (isUsableDownload(freshMatch, freshAttempt.first, freshAttempt.second)) {
                                activeOption = freshMatch
                                downloadedOk = freshAttempt.first
                                audioOk = freshAttempt.second
                            }
                        }
                    }
                }
            }

            if (!isUsableDownload(activeOption, downloadedOk, audioOk)) {
                val detail = lastError.get()?.let { " ($it)" }.orEmpty()
                throw IllegalStateException("Could not download media stream from ${info.platform.displayName}$detail.")
            }

            val hasPairedAudio = !activeOption.pairedAudioUrl.isNullOrBlank() && activeOption.formatType == MediaFormatType.MP4_VIDEO
            var finalSourceFile = mainTemp
            if (hasPairedAudio && audioOk && audioTemp.exists() && audioTemp.length() > 0L) {
                onMuxing()
                val muxed = MediaMuxerHelper.muxVideoAndAudio(mainTemp, audioTemp, muxTemp)
                if (muxed && muxTemp.exists() && muxTemp.length() > 0L) {
                    finalSourceFile = muxTemp
                } else if (info.platform != MediaPlatform.REDDIT) {
                    // Fall back to a non-muxed progressive MP4 option if muxing fails (e.g., incompatible codec)
                    val progAlt = info.options.firstOrNull {
                        it.id != activeOption.id &&
                            it.formatType == MediaFormatType.MP4_VIDEO &&
                            it.pairedAudioUrl.isNullOrBlank()
                    }
                    var recovered = false
                    if (progAlt != null) {
                        val progAttempt = attemptDownload(progAlt)
                        if (progAttempt.first && mainTemp.exists() && mainTemp.length() > 0L) {
                            activeOption = progAlt
                            finalSourceFile = mainTemp
                            recovered = true
                        }
                    }
                    if (!recovered) {
                        throw IllegalStateException("Could not combine video and audio stream for ${info.platform.displayName}.")
                    }
                }
            }

            onSaving()
            val mediaArchiveDir = File(context.filesDir, "media").apply { if (!exists()) mkdirs() }
            val safeTitle = info.title
                .replace(Regex("[^A-Za-z0-9._ -]"), "")
                .trim()
                .replace(Regex("\\s+"), "_")
                .take(48)
                .ifBlank { "${info.platform.displayName}_Media" }
            val fileName = "${safeTitle}_${stamp}.${activeOption.extension}"
            val permanentFile = File(mediaArchiveDir, fileName)
            finalSourceFile.copyTo(permanentFile, overwrite = true)

            val publicUri = exportToPublicGallery(permanentFile, fileName, activeOption)
            val entity = DownloadedMediaEntity(
                title = info.title,
                platformName = info.platform.displayName,
                formatLabel = activeOption.label,
                extension = activeOption.extension,
                mimeType = activeOption.mimeType,
                sourceUrl = info.sourceUrl,
                localFilePath = permanentFile.absolutePath,
                publicUri = publicUri?.toString(),
                fileSizeBytes = permanentFile.length(),
                noWatermark = activeOption.noWatermark,
            )
            val id = mediaDao.insert(entity)
            MediaSaveResult(
                entity = entity.copy(id = id),
                savedToPublicGallery = publicUri != null,
                needsManualSavePrompt = publicUri == null && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q,
            )
        } finally {
            runCatching { mainTemp.delete() }
            runCatching { audioTemp.delete() }
            runCatching { muxTemp.delete() }
        }
    }

    private fun shouldAttachWebCookies(platform: MediaPlatform, option: MediaQualityOption): Boolean {
        if (option.downloadUrl.contains("tikwm.com", true)) return false
        if (platform == MediaPlatform.YOUTUBE) {
            val ua = option.customUserAgent.orEmpty()
            // Native InnerTube app UAs (Oculus/iOS/Android) must NOT send browser cookies
            if (ua.startsWith("com.google.", ignoreCase = true)) return false
        }
        return true
    }

    /**
     * Multi-connection parallel Range chunk downloader (4 threads for >= 1.5 MB when supported),
     * sequential 1.5 MB chunked Range downloader for googlevideo.com (prevents YouTube throttles/403 drops),
     * and fallback 64KB streaming with header retries.
     */
    private suspend fun fastDownloadToFile(
        url: String,
        referer: String?,
        userAgent: String,
        attachWebCookies: Boolean,
        targetFile: File,
        lastError: AtomicReference<String?>,
        onProgress: (Long, Long) -> Unit,
    ): Boolean {
        val isGoogleVideo = url.contains("googlevideo.com", ignoreCase = true)
        if (isGoogleVideo) {
            if (downloadGoogleVideoChunked(url, referer, userAgent, attachWebCookies, targetFile, lastError, onProgress)) {
                return true
            }
            if (referer.isNullOrBlank() &&
                downloadGoogleVideoChunked(url, "https://www.youtube.com/", userAgent, false, targetFile, lastError, onProgress)
            ) {
                return true
            }
        } else {
            val probe = probeRangeSupport(url, referer, userAgent, attachWebCookies)
                ?: if (!referer.isNullOrBlank()) probeRangeSupport(url, null, userAgent, attachWebCookies) else null

            if (probe != null && probe.supportsRanges && probe.contentLength >= 1_500_000L) {
                val ok = parallelChunkDownload(
                    url = url,
                    referer = probe.effectiveReferer,
                    userAgent = userAgent,
                    attachWebCookies = attachWebCookies,
                    totalBytes = probe.contentLength,
                    targetFile = targetFile,
                    onProgress = onProgress,
                )
                if (ok) return true
            }
        }

        if (streamToFile(url, referer, userAgent, attachWebCookies, targetFile, lastError, onProgress)) return true
        if (!referer.isNullOrBlank() &&
            streamToFile(url, null, userAgent, attachWebCookies, targetFile, lastError, onProgress)
        ) return true
        if (attachWebCookies &&
            streamToFile(url, null, userAgent, false, targetFile, lastError, onProgress)
        ) return true
        if (userAgent != desktopUa &&
            streamToFile(url, null, desktopUa, false, targetFile, lastError, onProgress)
        ) return true
        return false
    }

    private fun hasSignedRangeParam(url: String): Boolean =
        Regex("""[?&]sparams=[^&]*\brange\b""", RegexOption.IGNORE_CASE).containsMatchIn(url)

    private fun buildGoogleVideoQueryRangeUrl(url: String, start: Long, end: Long): String {
        val cleaned = url
            .replace(Regex("""\?range=[^&]+&"""), "?")
            .replace(Regex("""[?&]range=[^&]+"""), "")
        val sep = if (cleaned.contains("?")) "&" else "?"
        return "${cleaned}${sep}range=$start-$end"
    }

    private fun downloadGoogleVideoChunked(
        url: String,
        referer: String?,
        userAgent: String,
        attachWebCookies: Boolean,
        targetFile: File,
        lastError: AtomicReference<String?>,
        onProgress: (Long, Long) -> Unit,
    ): Boolean {
        val chunkBytes = 1_572_864L // 1.5 MB slices avoid YouTube single-GET throttling and mid-stream drops
        var totalSize = Regex("""[?&]clen=(\d+)""").find(url)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: -1L
        var offset = 0L
        var lastEmit = 0L
        val canUseQueryRange = !hasSignedRangeParam(url)
        val usePostForQueryRange = url.contains("c=ANDROID", ignoreCase = true) || url.contains("c=IOS", ignoreCase = true)
        var queryRangeMode = false

        return runCatching {
            targetFile.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (totalSize < 0L || offset < totalSize) {
                    val endByte = if (totalSize > 0L) minOf(offset + chunkBytes - 1L, totalSize - 1L) else (offset + chunkBytes - 1L)
                    var chunkDone = false
                    var attempt = 0
                    while (!chunkDone && attempt < 3) {
                        attempt++
                        val reqStartOffset = offset
                        val requestedSpan = endByte - reqStartOffset + 1L
                        val reqBuilder = if (queryRangeMode && canUseQueryRange) {
                            val qUrl = buildGoogleVideoQueryRangeUrl(url, reqStartOffset, endByte)
                            val b = buildDownloadRequest(qUrl, referer, userAgent, attachWebCookies)
                            if (usePostForQueryRange) {
                                b.post(byteArrayOf(0x78, 0x00).toRequestBody("application/octet-stream".toMediaType()))
                            }
                            b
                        } else {
                            buildDownloadRequest(url, referer, userAgent, attachWebCookies)
                                .header("Range", "bytes=$reqStartOffset-$endByte")
                        }
                        val req = reqBuilder.build()
                        val result = runCatching {
                            client.newCall(req).execute().use { resp ->
                                if (resp.code == 416 && offset > 0L) {
                                    totalSize = offset
                                    return@use 1
                                }
                                if (resp.code == 403 && !queryRangeMode && canUseQueryRange) {
                                    queryRangeMode = true
                                    return@use 0
                                }
                                if (!resp.isSuccessful && resp.code != 206) {
                                    lastError.set("HTTP ${resp.code}")
                                    return@use -1
                                }
                                if (isTextErrorContentType(resp.header("Content-Type"))) {
                                    lastError.set("Blocked stream (${resp.header("Content-Type")})")
                                    return@use -1
                                }
                                val contentRange = resp.header("Content-Range").orEmpty()
                                val rangeTotal = contentRange.substringAfter("/", "").toLongOrNull()
                                if (rangeTotal != null && rangeTotal > 0L) {
                                    totalSize = rangeTotal
                                } else if (resp.code == 200 && !queryRangeMode) {
                                    val fullLen = resp.body?.contentLength() ?: -1L
                                    if (fullLen > 0L) totalSize = fullLen
                                }
                                val body = resp.body ?: return@use -1
                                var bytesThisCall = 0L
                                body.byteStream().use { input ->
                                    while (true) {
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        out.write(buffer, 0, read)
                                        bytesThisCall += read
                                        offset += read
                                        val now = System.currentTimeMillis()
                                        if (now - lastEmit >= 100L) {
                                            lastEmit = now
                                            onProgress(offset, totalSize)
                                        }
                                    }
                                }
                                if ((resp.code == 200 && !queryRangeMode) || (totalSize < 0L && bytesThisCall < requestedSpan)) {
                                    totalSize = offset
                                }
                                if (bytesThisCall == 0L && totalSize < 0L) {
                                    totalSize = offset
                                }
                                1
                            }
                        }.getOrElse { ex ->
                            lastError.set(ex.javaClass.simpleName)
                            -1
                        }
                        if (result == 1) {
                            chunkDone = true
                        }
                    }
                    if (!chunkDone) {
                        runCatching { targetFile.delete() }
                        return false
                    }
                    if (offset == 0L) {
                        runCatching { targetFile.delete() }
                        return false
                    }
                }
            }
            onProgress(offset, totalSize.coerceAtLeast(offset))
            targetFile.exists() && targetFile.length() > 0L
        }.getOrElse { ex ->
            lastError.set(ex.javaClass.simpleName)
            runCatching { targetFile.delete() }
            false
        }
    }

    private data class RangeProbeResult(
        val contentLength: Long,
        val supportsRanges: Boolean,
        val effectiveReferer: String?,
    )

    private fun probeRangeSupport(
        url: String,
        referer: String?,
        userAgent: String,
        attachWebCookies: Boolean,
    ): RangeProbeResult? {
        return runCatching {
            val req = buildDownloadRequest(url, referer, userAgent, attachWebCookies)
                .header("Range", "bytes=0-0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                if (isTextErrorContentType(resp.header("Content-Type"))) return null
                val acceptRanges = resp.header("Accept-Ranges").orEmpty()
                val contentRange = resp.header("Content-Range").orEmpty()
                val totalFromRange = contentRange.substringAfter("/", "").toLongOrNull()
                val len = totalFromRange ?: resp.body?.contentLength() ?: -1L
                val supports = resp.code == 206 || acceptRanges.equals("bytes", ignoreCase = true)
                RangeProbeResult(
                    contentLength = len,
                    supportsRanges = supports && len > 0L,
                    effectiveReferer = referer,
                )
            }
        }.getOrNull()
    }

    private suspend fun parallelChunkDownload(
        url: String,
        referer: String?,
        userAgent: String,
        attachWebCookies: Boolean,
        totalBytes: Long,
        targetFile: File,
        onProgress: (Long, Long) -> Unit,
    ): Boolean = coroutineScope {
        val chunkCount = 4
        val chunkSize = totalBytes / chunkCount
        val downloadedCounter = AtomicLong(0L)
        val lastEmitMs = AtomicLong(0L)

        runCatching {
            RandomAccessFile(targetFile, "rw").use { raf ->
                raf.setLength(totalBytes)
            }

            val jobs = (0 until chunkCount).map { idx ->
                val start = idx * chunkSize
                val end = if (idx == chunkCount - 1) totalBytes - 1 else (start + chunkSize - 1)
                async(Dispatchers.IO) {
                    val req = buildDownloadRequest(url, referer, userAgent, attachWebCookies)
                        .header("Range", "bytes=$start-$end")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.code != 206) {
                            throw IllegalStateException("Expected 206 Partial Content, got HTTP ${resp.code}")
                        }
                        if (isTextErrorContentType(resp.header("Content-Type"))) {
                            throw IllegalStateException("Unexpected text/HTML response")
                        }
                        val body = resp.body ?: throw IllegalStateException("Empty chunk body")
                        val buffer = ByteArray(64 * 1024)
                        var offset = start
                        RandomAccessFile(targetFile, "rw").use { raf ->
                            raf.seek(offset)
                            body.byteStream().use { input ->
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    raf.write(buffer, 0, read)
                                    offset += read
                                    val totalRead = downloadedCounter.addAndGet(read.toLong())
                                    val now = System.currentTimeMillis()
                                    val prev = lastEmitMs.get()
                                    if (now - prev >= 100L && lastEmitMs.compareAndSet(prev, now)) {
                                        onProgress(totalRead, totalBytes)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            jobs.awaitAll()
            onProgress(totalBytes, totalBytes)
            targetFile.length() == totalBytes
        }.getOrElse {
            runCatching { targetFile.delete() }
            false
        }
    }

    suspend fun exportToCustomUri(entity: DownloadedMediaEntity, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val file = File(entity.localFilePath)
        if (!file.exists()) return@withContext false
        runCatching {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out) }
            } ?: return@withContext false
            true
        }.getOrDefault(false)
    }

    suspend fun deleteMedia(entity: DownloadedMediaEntity) = withContext(Dispatchers.IO) {
        runCatching { File(entity.localFilePath).delete() }
        mediaDao.delete(entity)
    }

    fun getShareUri(entity: DownloadedMediaEntity): Uri? {
        val file = File(entity.localFilePath)
        if (!file.exists()) return null
        return runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull()
    }

    private fun exportToPublicGallery(
        sourceFile: File,
        fileName: String,
        option: MediaQualityOption,
    ): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val resolver = context.contentResolver
            val (collection, relativePath) = when (option.formatType) {
                MediaFormatType.MP4_VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_MOVIES}/GizmoDownloader"
                MediaFormatType.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_MUSIC}/GizmoDownloader"
                MediaFormatType.IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_PICTURES}/GizmoDownloader"
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, option.mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            } ?: run {
                resolver.delete(uri, null, null)
                return null
            }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            uri
        }.getOrNull()
    }

    private fun cookieDomainKey(url: String): String? = runCatching {
        val host = URI(url).host?.lowercase(Locale.US) ?: return@runCatching null
        val parts = host.split(".")
        if (parts.size >= 2) "${parts[parts.size - 2]}.${parts[parts.size - 1]}" else host
    }.getOrNull()

    private fun captureCookies(url: String, setCookieHeaders: List<String>) {
        if (setCookieHeaders.isEmpty()) return
        val domainKey = cookieDomainKey(url) ?: return
        val jar = sessionCookies.getOrPut(domainKey) { ConcurrentHashMap() }
        for (raw in setCookieHeaders) {
            val nv = raw.substringBefore(";").trim()
            val eq = nv.indexOf('=')
            if (eq > 0) {
                val name = nv.substring(0, eq).trim()
                val value = nv.substring(eq + 1).trim()
                if (name.isNotBlank()) jar[name] = value
            }
        }
    }

    private fun mergedCookiesFor(url: String): String? {
        val merged = LinkedHashMap<String, String>()
        val webCookies = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull().orEmpty()
        for (part in webCookies.split(";")) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                merged[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
            }
        }
        val domainKey = cookieDomainKey(url)
        if (domainKey != null) {
            sessionCookies[domainKey]?.forEach { (k, v) -> merged[k] = v }
        }
        if (domainKey == "youtube.com") {
            merged.putIfAbsent("SOCS", "CAESEwgDEgk0ODE3Nzk3MjQaAmVuIAEaBgiA_LyaBg")
            merged.putIfAbsent("CONSENT", "YES+cb.20250101-00-p0.en+FX+999")
        }
        if (merged.isEmpty()) return null
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    internal fun buildSessionRequest(url: String, userAgent: String, acceptHeader: String): Request.Builder {
        val cookieHeader = mergedCookiesFor(url)
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", acceptHeader)
            .header("Accept-Language", "en-US,en;q=0.9")
        if (!cookieHeader.isNullOrBlank()) {
            builder.header("Cookie", cookieHeader)
        }
        return builder
    }

    internal fun resolveRedirectUrl(url: String, userAgent: String): String {
        return runCatching {
            val req = buildSessionRequest(url, userAgent, "text/html,*/*").build()
            client.newCall(req).execute().use { resp ->
                captureCookies(resp.request.url.toString(), resp.headers("Set-Cookie"))
                resp.request.url.toString()
            }
        }.getOrDefault(url)
    }

    internal fun resolveRedirectWithHtmlCanonical(url: String, userAgent: String): String {
        val (finalUrl, html) = fetchTextWithBrowserNavHeaders(url, userAgent)
        if (finalUrl != url && !finalUrl.contains("/share/", true) && !finalUrl.contains("fb.watch", true)) {
            return finalUrl
        }
        if (html.isNotBlank()) {
            val ogUrl = Regex("""<meta[^>]+property=["']og:url["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)?.replace("&amp;", "&")
                ?: Regex("""<link[^>]+rel=["']canonical["'][^>]+href=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .find(html)?.groupValues?.getOrNull(1)?.replace("&amp;", "&")
            if (!ogUrl.isNullOrBlank() && ogUrl.startsWith("http") && !ogUrl.contains("/share/", true)) {
                return ogUrl
            }
        }
        return finalUrl
    }

    internal fun fetchText(
        url: String,
        userAgent: String,
        acceptHeader: String = "text/html,application/json,application/xhtml+xml;q=0.9,*/*;q=0.8",
    ): Pair<String, String> {
        val reqBuilder = buildSessionRequest(url, userAgent, acceptHeader)
        return runCatching {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                captureCookies(finalUrl, resp.headers("Set-Cookie"))
                val text = if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                finalUrl to text
            }
        }.getOrDefault(url to "")
    }

    internal fun fetchTextWithBrowserNavHeaders(url: String, userAgent: String): Pair<String, String> {
        val reqBuilder = buildSessionRequest(
            url,
            userAgent,
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        )
            .header("Sec-Fetch-Dest", "document")
            .header("Sec-Fetch-Mode", "navigate")
            .header("Sec-Fetch-Site", "none")
            .header("Upgrade-Insecure-Requests", "1")
        return runCatching {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                captureCookies(finalUrl, resp.headers("Set-Cookie"))
                val text = if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                finalUrl to text
            }
        }.getOrDefault(url to "")
    }

    private fun fetchTextWithReferer(url: String, userAgent: String, referer: String): Pair<String, String> {
        val req = buildSessionRequest(url, userAgent, "application/json,text/html,*/*")
            .header("Referer", referer)
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                captureCookies(finalUrl, resp.headers("Set-Cookie"))
                val text = if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                finalUrl to text
            }
        }.getOrDefault(url to "")
    }

    private fun probeStreamDownloadable(
        url: String,
        referer: String?,
        userAgent: String,
        attachWebCookies: Boolean,
    ): Boolean {
        val isGoogleVideo = url.contains("googlevideo.com", ignoreCase = true) ||
            url.contains("/latest_version?", ignoreCase = true)
        val clen = Regex("""[?&]clen=(\d+)""").find(url)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: -1L
        val probeRange = when {
            isGoogleVideo && clen > 2_200_000L -> "bytes=2097152-2113535"
            isGoogleVideo && clen > 250_000L -> {
                val mid = clen / 2L
                "bytes=$mid-${mid + 16383L}"
            }
            isGoogleVideo -> "bytes=0-16383"
            else -> "bytes=0-1023"
        }

        val headerProbeOk = runCatching {
            val req = buildDownloadRequest(url, referer, userAgent, attachWebCookies)
                .header("Range", probeRange)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 206) return@use false
                if (isTextErrorContentType(resp.header("Content-Type"))) return@use false
                val stream = resp.body?.byteStream() ?: return@use false
                val minBytes = if (isGoogleVideo) 2048 else 1
                val buf = ByteArray(4096)
                var totalRead = 0
                while (totalRead < minBytes) {
                    val r = stream.read(buf)
                    if (r < 0) break
                    totalRead += r
                }
                totalRead > 0
            }
        }.getOrDefault(false)

        if (headerProbeOk) return true

        // Some YouTube clients accept &range= query param when HTTP Range header returns 403
        if (isGoogleVideo && !hasSignedRangeParam(url)) {
            val qStart = if (clen > 2_200_000L) 2_097_152L else 0L
            val qUrl = buildGoogleVideoQueryRangeUrl(url, qStart, qStart + 16383L)
            val usePost = url.contains("c=ANDROID", ignoreCase = true) || url.contains("c=IOS", ignoreCase = true)
            return runCatching {
                val b = buildDownloadRequest(qUrl, referer, userAgent, attachWebCookies)
                if (usePost) {
                    b.post(byteArrayOf(0x78, 0x00).toRequestBody("application/octet-stream".toMediaType()))
                }
                client.newCall(b.build()).execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) return@use false
                    if (isTextErrorContentType(resp.header("Content-Type"))) return@use false
                    val stream = resp.body?.byteStream() ?: return@use false
                    val buf = ByteArray(4096)
                    var totalRead = 0
                    while (totalRead < 2048) {
                        val r = stream.read(buf)
                        if (r < 0) break
                        totalRead += r
                    }
                    totalRead > 0
                }
            }.getOrDefault(false)
        }

        return false
    }

    private fun isTextErrorContentType(contentType: String?): Boolean {
        val lower = contentType.orEmpty().lowercase(Locale.US)
        return lower.contains("text/html") ||
            lower.contains("application/json") ||
            lower.contains("application/xml") ||
            lower.contains("text/plain") ||
            lower.contains("yt-ump") ||
            lower.contains("mpegurl")
    }

    private fun buildDownloadRequest(
        url: String,
        referer: String?,
        userAgent: String,
        attachWebCookies: Boolean = true,
    ): Request.Builder {
        val cookieHeader = if (attachWebCookies) mergedCookiesFor(url) else null
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "*/*")
        if (!referer.isNullOrBlank()) {
            reqBuilder.header("Referer", referer)
            if (url.contains("googlevideo.com", ignoreCase = true)) {
                extractOrigin(referer)?.trimEnd('/')?.let { origin ->
                    reqBuilder.header("Origin", origin)
                }
            }
        }
        if (!cookieHeader.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookieHeader)
        }
        return reqBuilder
    }

    private fun streamToFile(
        url: String,
        referer: String?,
        userAgent: String,
        attachWebCookies: Boolean,
        targetFile: File,
        lastError: AtomicReference<String?>,
        onProgress: (Long, Long) -> Unit,
    ): Boolean {
        return runCatching {
            client.newCall(buildDownloadRequest(url, referer, userAgent, attachWebCookies).build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    lastError.set("HTTP ${resp.code}")
                    return false
                }
                val contentType = resp.header("Content-Type")
                if (isTextErrorContentType(contentType)) {
                    lastError.set("Blocked or expired stream ($contentType)")
                    return false
                }
                val body = resp.body ?: return false
                val total = body.contentLength()
                val buffer = ByteArray(64 * 1024)
                var downloaded = 0L
                var lastEmit = 0L

                targetFile.outputStream().use { out ->
                    body.byteStream().use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 100L) {
                                lastEmit = now
                                onProgress(downloaded, total)
                            }
                        }
                    }
                }
                onProgress(downloaded, total)
                if (downloaded <= 0L) {
                    lastError.set("Empty stream (0 bytes)")
                    false
                } else {
                    true
                }
            }
        }.getOrElse { ex ->
            lastError.set(ex.javaClass.simpleName)
            false
        }
    }

    private fun extractOrigin(url: String): String? = runCatching {
        val uri = URI(url)
        if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
            "${uri.scheme}://${uri.host}/"
        } else null
    }.getOrNull()

    internal fun extractJsonBlock(text: String, startIndex: Int): String? {
        if (startIndex >= text.length || text[startIndex] != '{') return null
        var inStr = false
        var escaped = false
        var depth = 0
        for (i in startIndex until text.length) {
            val ch = text[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inStr) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inStr = !inStr
                continue
            }
            if (!inStr) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) return text.substring(startIndex, i + 1)
                }
            }
        }
        return null
    }
}
