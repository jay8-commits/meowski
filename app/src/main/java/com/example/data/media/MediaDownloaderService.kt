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

    private suspend fun resolveYouTube(url: String): MediaResolveOutcome {
        val videoId = MediaPlatformParser.extractYouTubeVideoId(url)
            ?: return MediaResolveOutcome.NeedsWebExtraction(url, MediaPlatform.YOUTUBE)

        data class InnerTubeClient(
            val clientIdHeader: String,
            val clientVersion: String,
            val userAgent: String,
            val bodyJson: String,
        )

        val clients = listOf(
            InnerTubeClient(
                clientIdHeader = "28",
                clientVersion = "1.61.48",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.61.48 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                bodyJson = """{"context":{"client":{"clientName":"ANDROID_VR","clientVersion":"1.61.48","deviceMake":"Oculus","deviceModel":"Quest 3","osName":"Android","osVersion":"12L","androidSdkVersion":32,"hl":"en","gl":"US"}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "28",
                clientVersion = "1.60.19",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                bodyJson = """{"context":{"client":{"clientName":"ANDROID_VR","clientVersion":"1.60.19","deviceMake":"Oculus","deviceModel":"Quest 3","osName":"Android","osVersion":"12L","androidSdkVersion":32,"hl":"en","gl":"US"}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "5",
                clientVersion = "20.10.4",
                userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_1 like Mac OS X)",
                bodyJson = """{"context":{"client":{"clientName":"IOS","clientVersion":"20.10.4","deviceMake":"Apple","deviceModel":"iPhone16,2","osName":"iPhone","osVersion":"18.3.1.22D72","hl":"en","gl":"US"}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "14",
                clientVersion = "24.30.100",
                userAgent = "com.google.android.apps.youtube.creator/24.30.100 (Linux; U; Android 15; en_US; Pixel 9 Build/AP3A.241005.015) gzip",
                bodyJson = """{"context":{"client":{"clientName":"ANDROID_CREATOR","clientVersion":"24.30.100","androidSdkVersion":35,"hl":"en","gl":"US"}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "85",
                clientVersion = "2.0",
                userAgent = desktopUa,
                bodyJson = """{"context":{"client":{"clientName":"TVHTML5_SIMPLY_EMBEDDED_PLAYER","clientVersion":"2.0","hl":"en","gl":"US"},"thirdParty":{"embedUrl":"https://www.youtube.com/"}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "30",
                clientVersion = "1.9",
                userAgent = "com.google.android.youtube/1.9 (Linux; U; Android 14) gzip",
                bodyJson = """{"context":{"client":{"clientName":"ANDROID_TESTSUITE","clientVersion":"1.9","androidSdkVersion":34,"hl":"en","gl":"US"}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "3",
                clientVersion = "20.10.38",
                userAgent = "com.google.android.youtube/20.10.38 (Linux; U; Android 15; en_US; Pixel 9 Build/AP3A.241005.015) gzip",
                bodyJson = """{"context":{"client":{"clientName":"ANDROID","clientVersion":"20.10.38","androidSdkVersion":35,"hl":"en","gl":"US"}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
            InnerTubeClient(
                clientIdHeader = "2",
                clientVersion = "2.20250214.01.00",
                userAgent = mobileUa,
                bodyJson = """{"context":{"client":{"clientName":"MWEB","clientVersion":"2.20250214.01.00","hl":"en","gl":"US"}},"videoId":"$videoId","contentCheckOk":true,"racyCheckOk":true}""",
            ),
        )

        for (ytClient in clients) {
            val body = ytClient.bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                .post(body)
                .header("Content-Type", "application/json")
                .header("Origin", "https://www.youtube.com")
                .header("X-YouTube-Client-Name", ytClient.clientIdHeader)
                .header("X-YouTube-Client-Version", ytClient.clientVersion)
                .header("User-Agent", ytClient.userAgent)
                .build()

            val parsed = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val json = resp.body?.string().orEmpty()
                    MediaPlatformParser.parseYouTubePlayerJson(json, url, ytClient.userAgent)
                }
            }.getOrNull()

            if (parsed != null) {
                val verified = filterReachableYouTubeOptions(parsed, ytClient.userAgent)
                if (verified != null) {
                    return MediaResolveOutcome.Success(verified)
                }
            }
        }

        // Fallback: watch HTML ytInitialPlayerResponse (only if stream URLs verify reachable)
        val html = fetchText("https://www.youtube.com/watch?v=$videoId&bpctr=9999999999&has_verified=1", desktopUa).second
        val marker = "var ytInitialPlayerResponse = "
        val start = html.indexOf(marker)
        if (start >= 0) {
            extractJsonBlock(html, start + marker.length)?.let { json ->
                MediaPlatformParser.parseYouTubePlayerJson(json, url, desktopUa)?.let { parsed ->
                    filterReachableYouTubeOptions(parsed, desktopUa)?.let { verified ->
                        return MediaResolveOutcome.Success(verified)
                    }
                }
            }
        }

        // Fallback: Chromium WebView executes official JS signature/PO-token & captures live videoplayback streams
        return MediaResolveOutcome.NeedsWebExtraction("https://m.youtube.com/watch?v=$videoId", MediaPlatform.YOUTUBE)
    }

    /**
     * Verifies at least progressive MP4, adaptive MP4+audio, or M4A audio streams from a YouTube
     * InnerTube response actually return HTTP 200/206 before exposing them to the UI.
     */
    private suspend fun filterReachableYouTubeOptions(
        info: ResolvedMediaInfo,
        clientUa: String,
    ): ResolvedMediaInfo? = coroutineScope {
        val progressiveOpt = info.options.firstOrNull {
            it.formatType == MediaFormatType.MP4_VIDEO && it.pairedAudioUrl.isNullOrBlank()
        }
        val adaptiveOpt = info.options.firstOrNull {
            it.formatType == MediaFormatType.MP4_VIDEO && !it.pairedAudioUrl.isNullOrBlank()
        }
        val audioOpt = info.options.firstOrNull { it.formatType == MediaFormatType.AUDIO }

        val progCheck = async {
            progressiveOpt?.let {
                probeStreamDownloadable(it.downloadUrl, null, it.customUserAgent ?: clientUa, attachWebCookies = false)
            } ?: false
        }
        val adaptVideoCheck = async {
            adaptiveOpt?.let {
                probeStreamDownloadable(it.downloadUrl, null, it.customUserAgent ?: clientUa, attachWebCookies = false)
            } ?: false
        }
        val audioCheck = async {
            val audioUrl = adaptiveOpt?.pairedAudioUrl ?: audioOpt?.downloadUrl
            val audioUa = adaptiveOpt?.customUserAgent ?: audioOpt?.customUserAgent ?: clientUa
            audioUrl?.let { probeStreamDownloadable(it, null, audioUa, attachWebCookies = false) } ?: false
        }

        val progOk = progCheck.await()
        val audioOk = audioCheck.await()
        val adaptOk = adaptVideoCheck.await() && audioOk

        val filtered = info.options.filter { opt ->
            when {
                opt.formatType == MediaFormatType.MP4_VIDEO && opt.pairedAudioUrl.isNullOrBlank() -> progOk
                opt.formatType == MediaFormatType.MP4_VIDEO && !opt.pairedAudioUrl.isNullOrBlank() -> adaptOk
                opt.formatType == MediaFormatType.AUDIO -> audioOk
                else -> false
            }
        }
        if (filtered.isEmpty()) null else info.copy(options = filtered)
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
                val first = parsed.options.firstOrNull()
                if (first != null && probeStreamDownloadable(
                        first.downloadUrl,
                        first.customReferer,
                        first.customUserAgent ?: mobileUa,
                        attachWebCookies = false,
                    )
                ) {
                    return MediaResolveOutcome.Success(parsed)
                }
            }
            if (attempt == 0) delay(1100L)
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
            resolveRedirectUrl(url, desktopUa)
        } else {
            url
        }

        val candidates = mutableListOf(expanded)
        if (expanded.contains("www.facebook.com", true)) {
            candidates.add(expanded.replace("www.facebook.com", "m.facebook.com", ignoreCase = true))
            candidates.add(expanded.replace("www.facebook.com", "mbasic.facebook.com", ignoreCase = true))
        }
        val encoded = runCatching { URLEncoder.encode(expanded, "UTF-8") }.getOrNull()
        if (encoded != null) {
            candidates.add("https://www.facebook.com/plugins/video.php?href=$encoded&show_text=0")
        }

        for (target in candidates.distinct()) {
            val (finalUrl, html) = fetchTextWithBrowserNavHeaders(target, desktopUa)
            if (html.isNotBlank()) {
                MediaPlatformParser.parseSocialHtml(html, finalUrl, MediaPlatform.FACEBOOK)?.let {
                    return MediaResolveOutcome.Success(it)
                }
            }
        }
        return MediaResolveOutcome.NeedsWebExtraction(expanded, MediaPlatform.FACEBOOK)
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
                        probeUrlExists(candidate, "https://www.reddit.com/")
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
            val (_, apiJson) = fetchText(apiUrl, desktopUa, acceptHeader = "application/json")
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
            val mp4Candidates = MediaPlatformParser.extractPinterestHlsToMp4Candidates(html)
            for (mp4Url in mp4Candidates) {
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

            // Second-chance re-resolve for YouTube/TikTok if existing signed URLs expired or were blocked
            if (!isUsableDownload(activeOption, downloadedOk, audioOk) &&
                (info.platform == MediaPlatform.YOUTUBE || info.platform == MediaPlatform.TIKTOK)
            ) {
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
     * falling back to 64KB streaming + no-Referer / no-Cookie / desktop-UA retries on failure.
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
        if (!isGoogleVideo) {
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

    private fun probeUrlExists(url: String, referer: String?): Boolean {
        return runCatching {
            val req = buildDownloadRequest(url, referer, desktopUa)
                .header("Range", "bytes=0-0")
                .build()
            client.newCall(req).execute().use { resp ->
                resp.isSuccessful || resp.code == 206
            }
        }.getOrDefault(false)
    }

    private fun resolveRedirectUrl(url: String, userAgent: String): String {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,*/*")
                .build()
            client.newCall(req).execute().use { resp ->
                resp.request.url.toString()
            }
        }.getOrDefault(url)
    }

    internal fun fetchText(
        url: String,
        userAgent: String,
        acceptHeader: String = "text/html,application/json,application/xhtml+xml;q=0.9,*/*;q=0.8",
    ): Pair<String, String> {
        val cookieHeader = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", acceptHeader)
            .header("Accept-Language", "en-US,en;q=0.9")
        if (!cookieHeader.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookieHeader)
        }
        return runCatching {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                val text = if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                finalUrl to text
            }
        }.getOrDefault(url to "")
    }

    private fun fetchTextWithBrowserNavHeaders(url: String, userAgent: String): Pair<String, String> {
        val cookieHeader = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Sec-Fetch-Dest", "document")
            .header("Sec-Fetch-Mode", "navigate")
            .header("Sec-Fetch-Site", "none")
            .header("Upgrade-Insecure-Requests", "1")
        if (!cookieHeader.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookieHeader)
        }
        return runCatching {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                val text = if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                finalUrl to text
            }
        }.getOrDefault(url to "")
    }

    private fun fetchTextWithReferer(url: String, userAgent: String, referer: String): Pair<String, String> {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Referer", referer)
            .header("Accept", "application/json,text/html,*/*")
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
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
        return runCatching {
            val req = buildDownloadRequest(url, referer, userAgent, attachWebCookies)
                .header("Range", "bytes=0-1023")
                .build()
            client.newCall(req).execute().use { resp ->
                (resp.isSuccessful || resp.code == 206) &&
                    !isTextErrorContentType(resp.header("Content-Type"))
            }
        }.getOrDefault(false)
    }

    private fun isTextErrorContentType(contentType: String?): Boolean {
        val lower = contentType.orEmpty().lowercase(Locale.US)
        return lower.contains("text/html") ||
            lower.contains("application/json") ||
            lower.contains("application/xml") ||
            lower.contains("text/plain")
    }

    private fun buildDownloadRequest(
        url: String,
        referer: String?,
        userAgent: String,
        attachWebCookies: Boolean = true,
    ): Request.Builder {
        val cookieHeader = if (attachWebCookies) {
            runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        } else null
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
                downloaded > 0L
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
