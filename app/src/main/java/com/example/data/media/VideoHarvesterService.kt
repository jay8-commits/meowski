package com.example.data.media

import com.example.domain.model.HarvestQualityPreset
import com.example.domain.model.HarvestedVideoItem
import com.example.domain.model.MediaFormatType
import com.example.domain.model.MediaPlatform
import com.example.domain.model.MediaQualityOption
import com.example.domain.model.ResolvedMediaInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

sealed interface HarvesterScrapeOutcome {
    data class Success(
        val sourceTitle: String,
        val sourceUrl: String,
        val items: List<HarvestedVideoItem>,
    ) : HarvesterScrapeOutcome

    data class NeedsWebScrape(val url: String) : HarvesterScrapeOutcome
    data class Error(val message: String, val canUseWebScraper: Boolean = true) : HarvesterScrapeOutcome
}

class VideoHarvesterService(
    private val mediaService: MediaDownloaderService,
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun scrapeVideos(url: String, desiredCount: Int): HarvesterScrapeOutcome = withContext(Dispatchers.IO) {
        val platform = MediaPlatformParser.detectPlatform(url)
        try {
            when (platform) {
                MediaPlatform.YOUTUBE -> scrapeYouTube(url, desiredCount)
                MediaPlatform.REDDIT -> scrapeReddit(url)
                MediaPlatform.TIKTOK -> scrapeTikTokProfile(url, desiredCount)
                MediaPlatform.FACEBOOK -> scrapeFacebook(url, desiredCount)
                MediaPlatform.INSTAGRAM -> scrapeInstagram(url, desiredCount)
                MediaPlatform.TWITTER_X -> scrapeTwitterX(url)
                MediaPlatform.PINTEREST -> scrapePinterest(url, desiredCount)
                else -> scrapeGenericOrFallback(url, desiredCount)
            }
        } catch (e: Exception) {
            HarvesterScrapeOutcome.Error(
                message = e.message ?: "Failed to scrape videos from page.",
                canUseWebScraper = true,
            )
        }
    }

    private fun scrapeYouTube(url: String, desiredCount: Int): HarvesterScrapeOutcome {
        val playlistId = Regex("""[?&]list=([A-Za-z0-9_-]+)""").find(url)?.groupValues?.getOrNull(1)
        val singleVideoId = MediaPlatformParser.extractYouTubeVideoId(url)
        val isChannelOrFeed = url.contains("/@", true) ||
            url.contains("/channel/", true) ||
            url.contains("/c/", true) ||
            url.contains("/user/", true) ||
            url.endsWith("/videos", true) ||
            url.endsWith("/streams", true)

        // Do NOT scrape unrelated "Up Next" sidebar videos when user pasted a single YouTube video link
        if (playlistId == null && singleVideoId != null && !isChannelOrFeed) {
            return HarvesterScrapeOutcome.Success(
                sourceTitle = "YouTube Video",
                sourceUrl = url,
                items = listOf(
                    HarvestedVideoItem(
                        id = "yt_$singleVideoId",
                        title = "YouTube Video ($singleVideoId)",
                        sourceUrl = "https://www.youtube.com/watch?v=$singleVideoId",
                        thumbnailUrl = "https://i.ytimg.com/vi/$singleVideoId/hqdefault.jpg",
                        platform = MediaPlatform.YOUTUBE,
                    )
                ),
            )
        }

        val collected = mutableListOf<HarvestedVideoItem>()
        val seenUrls = mutableSetOf<String>()
        var pageTitle = "YouTube Harvest"

        fun mergeItems(title: String, list: List<HarvestedVideoItem>) {
            if (title.isNotBlank() && pageTitle == "YouTube Harvest") pageTitle = title
            for (item in list) {
                if (seenUrls.add(item.sourceUrl)) {
                    collected.add(item)
                }
            }
        }

        if (playlistId != null) {
            val (_, feedXml) = mediaService.fetchText(
                "https://www.youtube.com/feeds/videos.xml?playlist_id=$playlistId",
                mediaService.desktopUa,
            )
            if (feedXml.isNotBlank()) {
                val (t, items) = VideoHarvesterParser.parseYouTubeAtomFeed(feedXml, url)
                mergeItems(t, items)
            }
            val (_, plHtml) = mediaService.fetchText(
                "https://www.youtube.com/playlist?list=$playlistId",
                mediaService.desktopUa,
            )
            if (plHtml.isNotBlank()) {
                val (t, items) = VideoHarvesterParser.parseYouTubeInitialData(plHtml, url)
                mergeItems(t, items)
            }
        } else {
            val channelUrl = normalizeYouTubeChannelVideosUrl(url)
            val (_, chHtml) = mediaService.fetchText(channelUrl, mediaService.desktopUa)
            if (chHtml.isNotBlank()) {
                val (t, items) = VideoHarvesterParser.parseYouTubeInitialData(chHtml, channelUrl)
                mergeItems(t, items)
                val channelId = VideoHarvesterParser.extractYouTubeChannelId(chHtml)
                if (channelId != null) {
                    val (_, feedXml) = mediaService.fetchText(
                        "https://www.youtube.com/feeds/videos.xml?channel_id=$channelId",
                        mediaService.desktopUa,
                    )
                    if (feedXml.isNotBlank()) {
                        val (ft, fItems) = VideoHarvesterParser.parseYouTubeAtomFeed(feedXml, channelUrl)
                        mergeItems(ft, fItems)
                    }
                }
            }
        }

        if (collected.isNotEmpty()) {
            return HarvesterScrapeOutcome.Success(
                sourceTitle = pageTitle,
                sourceUrl = url,
                items = collected,
            )
        }
        return HarvesterScrapeOutcome.NeedsWebScrape(url)
    }

    private fun normalizeYouTubeChannelVideosUrl(url: String): String {
        val clean = url.substringBefore("?").trimEnd('/')
        val lower = clean.lowercase(Locale.US)
        if (lower.endsWith("/videos") || lower.endsWith("/shorts") || lower.endsWith("/streams")) {
            return url
        }
        if (lower.contains("/@") || lower.contains("/channel/") || lower.contains("/c/") || lower.contains("/user/")) {
            return "$clean/videos"
        }
        return url
    }

    private fun scrapeReddit(url: String): HarvesterScrapeOutcome {
        val resolvedUrl = if (url.contains("redd.it", true)) mediaService.resolveRedirectUrl(url, mediaService.desktopUa) else url
        if (resolvedUrl.contains("/comments/", true)) {
            return HarvesterScrapeOutcome.Success(
                sourceTitle = "Reddit Post",
                sourceUrl = resolvedUrl,
                items = listOf(
                    HarvestedVideoItem(
                        id = "rd_single_${resolvedUrl.hashCode()}",
                        title = "Reddit Post Video",
                        sourceUrl = resolvedUrl,
                        platform = MediaPlatform.REDDIT,
                    )
                ),
            )
        }

        val cleanBase = resolvedUrl.substringBefore("?").trimEnd('/')
        val candidates = buildList {
            add("$cleanBase/.json?limit=50&raw_json=1")
            if (cleanBase.contains("www.reddit.com", true)) {
                add(cleanBase.replace("www.reddit.com", "old.reddit.com", true) + "/.json?limit=50&raw_json=1")
            }
        }
        val redditAppUa = "android:com.gizmo.downloader:v1.0 (by /u/gizmoapp)"
        for (jsonUrl in candidates) {
            for (ua in listOf(redditAppUa, mediaService.desktopUa)) {
                val (_, json) = mediaService.fetchText(jsonUrl, ua, acceptHeader = "application/json")
                if (json.isNotBlank() && json.trimStart().startsWith("{")) {
                    val (title, items) = VideoHarvesterParser.parseRedditSubredditJson(json, url)
                    if (items.isNotEmpty()) {
                        return HarvesterScrapeOutcome.Success(title, url, items)
                    }
                }
            }
        }
        return HarvesterScrapeOutcome.NeedsWebScrape(url)
    }

    private fun scrapeTikTokProfile(url: String, desiredCount: Int): HarvesterScrapeOutcome {
        val canonicalUrl = if (url.contains("vt.tiktok.com", true) || url.contains("vm.tiktok.com", true) || url.contains("/t/", true)) {
            mediaService.resolveRedirectUrl(url, mediaService.mobileUa)
        } else {
            url
        }
        if (canonicalUrl.contains("/video/", ignoreCase = true)) {
            return HarvesterScrapeOutcome.Success(
                sourceTitle = "TikTok Video",
                sourceUrl = canonicalUrl,
                items = listOf(
                    HarvestedVideoItem(
                        id = "tt_single_${canonicalUrl.hashCode()}",
                        title = "TikTok Video",
                        sourceUrl = canonicalUrl,
                        platform = MediaPlatform.TIKTOK,
                    )
                ),
            )
        }

        val userMatch = Regex("""tiktok\.com/@([A-Za-z0-9._]+)""", RegexOption.IGNORE_CASE).find(canonicalUrl)
        val username = userMatch?.groupValues?.getOrNull(1)
        if (username != null) {
            val form = FormBody.Builder()
                .add("unique_id", username)
                .add("count", desiredCount.coerceIn(10, 35).toString())
                .add("cursor", "0")
                .build()
            val req = Request.Builder()
                .url("https://www.tikwm.com/api/user/posts")
                .post(form)
                .header("User-Agent", mediaService.mobileUa)
                .header("Accept", "application/json")
                .build()
            runCatching {
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val json = resp.body?.string().orEmpty()
                        val (title, items) = VideoHarvesterParser.parseTikWmUserPostsJson(json, canonicalUrl)
                        if (items.isNotEmpty()) {
                            return HarvesterScrapeOutcome.Success(title, canonicalUrl, items)
                        }
                    }
                }
            }
        }
        return HarvesterScrapeOutcome.NeedsWebScrape(canonicalUrl)
    }

    private fun scrapeFacebook(url: String, desiredCount: Int): HarvesterScrapeOutcome {
        val expanded = if (url.contains("fb.watch", true) || url.contains("/share/", true)) {
            mediaService.resolveRedirectUrl(url, mediaService.desktopUa)
        } else {
            url
        }
        val unwrapped = if (expanded.contains("facebook.com/login", ignoreCase = true)) {
            Regex("""[?&]next=([^&]+)""").find(expanded)?.groupValues?.getOrNull(1)
                ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }
                ?.takeIf { it.startsWith("http") } ?: expanded
        } else {
            expanded
        }
        val wwwUrl = unwrapped
            .replace("https://m.facebook.com", "https://www.facebook.com", ignoreCase = true)
            .replace("https://mbasic.facebook.com", "https://www.facebook.com", ignoreCase = true)
            .replace("https://web.facebook.com", "https://www.facebook.com", ignoreCase = true)

        // Single Facebook reel/video/watch link -> lock onto ONLY this exact video (never scrape "More Reels" sidebar)
        val singleFbId = MediaPlatformParser.extractFacebookVideoId(wwwUrl)
        if (singleFbId != null) {
            val canonical = VideoHarvesterParser.canonicalizePostUrl(wwwUrl)
            return HarvesterScrapeOutcome.Success(
                sourceTitle = "Facebook Video",
                sourceUrl = canonical,
                items = listOf(
                    HarvestedVideoItem(
                        id = "fb_$singleFbId",
                        title = "Facebook Video ($singleFbId)",
                        sourceUrl = canonical,
                        platform = MediaPlatform.FACEBOOK,
                    )
                ),
            )
        }

        // Facebook Page / Profile / Reels tab / Watch feed
        val candidates = listOf(
            wwwUrl,
            wwwUrl.replace("www.facebook.com", "m.facebook.com", ignoreCase = true),
        ).distinct()

        for (target in candidates) {
            val (finalUrl, html) = mediaService.fetchTextWithBrowserNavHeaders(target, mediaService.desktopUa)
            if (html.isNotBlank()) {
                val (title, items) = VideoHarvesterParser.parseFacebookFeedHtml(html, finalUrl)
                if (items.size >= minOf(desiredCount, 2)) {
                    return HarvesterScrapeOutcome.Success(title, finalUrl, items)
                }
            }
        }
        return HarvesterScrapeOutcome.NeedsWebScrape(wwwUrl)
    }

    private fun scrapeInstagram(url: String, desiredCount: Int): HarvesterScrapeOutcome {
        val shortcode = MediaPlatformParser.extractInstagramShortcode(url)
        if (shortcode != null) {
            return HarvesterScrapeOutcome.Success(
                sourceTitle = "Instagram Video",
                sourceUrl = url,
                items = listOf(
                    HarvestedVideoItem(
                        id = "ig_$shortcode",
                        title = "Instagram Post ($shortcode)",
                        sourceUrl = url,
                        platform = MediaPlatform.INSTAGRAM,
                    )
                ),
            )
        }
        val (finalUrl, html) = mediaService.fetchTextWithBrowserNavHeaders(url, mediaService.desktopUa)
        if (html.isNotBlank()) {
            val (title, items) = VideoHarvesterParser.parseGenericHtmlVideos(html, finalUrl)
            if (items.size >= minOf(desiredCount, 2)) {
                return HarvesterScrapeOutcome.Success(title, finalUrl, items)
            }
        }
        return HarvesterScrapeOutcome.NeedsWebScrape(url)
    }

    private fun scrapeTwitterX(url: String): HarvesterScrapeOutcome {
        val resolved = if (url.contains("t.co/", true)) mediaService.resolveRedirectUrl(url, mediaService.desktopUa) else url
        val pair = MediaPlatformParser.extractXStatusPair(resolved)
        if (pair != null) {
            return HarvesterScrapeOutcome.Success(
                sourceTitle = "X Video",
                sourceUrl = resolved,
                items = listOf(
                    HarvestedVideoItem(
                        id = "x_${pair.second}",
                        title = "X Post (@${pair.first})",
                        sourceUrl = resolved,
                        platform = MediaPlatform.TWITTER_X,
                        author = "@${pair.first}",
                    )
                ),
            )
        }
        return HarvesterScrapeOutcome.NeedsWebScrape(resolved)
    }

    private fun scrapePinterest(url: String, desiredCount: Int): HarvesterScrapeOutcome {
        val expanded = if (url.contains("pin.it", true)) mediaService.resolveRedirectUrl(url, mediaService.desktopUa) else url
        if (Regex("""/pin/[A-Za-z0-9_-]+""").containsMatchIn(expanded)) {
            return HarvesterScrapeOutcome.Success(
                sourceTitle = "Pinterest Pin",
                sourceUrl = expanded,
                items = listOf(
                    HarvestedVideoItem(
                        id = "pin_${expanded.hashCode()}",
                        title = "Pinterest Video",
                        sourceUrl = expanded,
                        platform = MediaPlatform.PINTEREST,
                    )
                ),
            )
        }
        val (finalUrl, html) = mediaService.fetchTextWithBrowserNavHeaders(expanded, mediaService.desktopUa)
        if (html.isNotBlank()) {
            val (title, items) = VideoHarvesterParser.parseGenericHtmlVideos(html, finalUrl)
            if (items.size >= minOf(desiredCount, 2)) {
                return HarvesterScrapeOutcome.Success(title, finalUrl, items)
            }
        }
        return HarvesterScrapeOutcome.NeedsWebScrape(expanded)
    }

    private fun scrapeGenericOrFallback(url: String, desiredCount: Int): HarvesterScrapeOutcome {
        val (finalUrl, html) = mediaService.fetchTextWithBrowserNavHeaders(url, mediaService.desktopUa)
        if (html.isNotBlank()) {
            val (title, items) = VideoHarvesterParser.parseGenericHtmlVideos(html, finalUrl)
            if (items.size >= minOf(desiredCount, 2)) {
                return HarvesterScrapeOutcome.Success(title, finalUrl, items)
            }
        }
        return HarvesterScrapeOutcome.NeedsWebScrape(finalUrl)
    }

    suspend fun resolveAndDownloadItem(
        item: HarvestedVideoItem,
        preset: HarvestQualityPreset,
        onResolving: () -> Unit,
        onDownloading: (Long, Long) -> Unit,
        onMuxing: () -> Unit,
        onNeedsWebExtraction: (suspend (String, MediaPlatform) -> ResolvedMediaInfo?)? = null,
    ): MediaSaveResult {
        onResolving()

        // If the scraper already captured a direct clean MP4 URL (e.g. TikTok user feed HD/SD or direct .mp4)
        // and user wants MP4, use it directly or fall back to full resolution if Audio Only is requested.
        val resolvedPair: Pair<ResolvedMediaInfo, MediaQualityOption> =
            if (!item.directMediaUrl.isNullOrBlank() && preset != HarvestQualityPreset.AUDIO_ONLY) {
                val direct = item.directMediaUrl
                val referer = when (item.platform) {
                    MediaPlatform.TIKTOK -> if (direct.contains("tikwm.com", true)) "https://www.tikwm.com/" else "https://www.tiktok.com/"
                    else -> null
                }
                val opt = MediaQualityOption(
                    id = "harvest_direct_${item.id}",
                    label = if (preset == HarvestQualityPreset.BEST_MP4) "MP4 HD (No Watermark)" else "MP4 Video",
                    resolutionLabel = "MP4",
                    formatType = MediaFormatType.MP4_VIDEO,
                    extension = "mp4",
                    mimeType = "video/mp4",
                    downloadUrl = direct,
                    noWatermark = true,
                    customReferer = referer,
                )
                val info = ResolvedMediaInfo(
                    title = item.title,
                    author = item.author,
                    platform = item.platform,
                    sourceUrl = item.sourceUrl,
                    thumbnailUrl = item.thumbnailUrl,
                    options = listOf(opt),
                )
                info to opt
            } else {
                when (val outcome = mediaService.resolveMedia(item.sourceUrl)) {
                    is MediaResolveOutcome.Success -> {
                        val picked = pickOptionForPreset(outcome.info, preset)
                            ?: throw IllegalStateException("No matching download format found.")
                        outcome.info to picked
                    }
                    is MediaResolveOutcome.NeedsWebExtraction -> {
                        val webResolved = onNeedsWebExtraction?.invoke(outcome.url, outcome.platform)
                        val webPicked = webResolved?.let { pickOptionForPreset(it, preset) }
                        if (webResolved != null && webPicked != null) {
                            webResolved to webPicked
                        } else if (!item.directMediaUrl.isNullOrBlank()) {
                            val opt = MediaQualityOption(
                                id = "harvest_fallback_${item.id}",
                                label = "MP4 Video",
                                resolutionLabel = "MP4",
                                formatType = MediaFormatType.MP4_VIDEO,
                                extension = "mp4",
                                mimeType = "video/mp4",
                                downloadUrl = item.directMediaUrl,
                                noWatermark = true,
                            )
                            ResolvedMediaInfo(
                                title = item.title,
                                platform = item.platform,
                                sourceUrl = item.sourceUrl,
                                options = listOf(opt),
                            ) to opt
                        } else {
                            throw IllegalStateException("Could not resolve playable stream from ${item.platform.displayName}.")
                        }
                    }
                    is MediaResolveOutcome.Error -> {
                        throw IllegalStateException(outcome.message)
                    }
                }
            }

        return mediaService.downloadAndSaveMedia(
            info = resolvedPair.first,
            option = resolvedPair.second,
            onDownloading = onDownloading,
            onMuxing = onMuxing,
            onSaving = {},
        )
    }

    fun pickOptionForPreset(info: ResolvedMediaInfo, preset: HarvestQualityPreset): MediaQualityOption? {
        val videos = info.options.filter { it.formatType == MediaFormatType.MP4_VIDEO }
        val audios = info.options.filter { it.formatType == MediaFormatType.AUDIO }
        val images = info.options.filter { it.formatType == MediaFormatType.IMAGE }

        return when (preset) {
            HarvestQualityPreset.BEST_MP4 -> videos.firstOrNull() ?: images.firstOrNull() ?: audios.firstOrNull()
            HarvestQualityPreset.STANDARD_MP4 -> {
                videos.lastOrNull() ?: videos.firstOrNull() ?: images.firstOrNull() ?: audios.firstOrNull()
            }
            HarvestQualityPreset.AUDIO_ONLY -> audios.firstOrNull() ?: videos.firstOrNull()
        }
    }
}
