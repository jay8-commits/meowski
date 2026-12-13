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
        val normalizedUrl = url
            .replace("https://m.youtube.com", "https://www.youtube.com", ignoreCase = true)
            .replace("http://m.youtube.com", "https://www.youtube.com", ignoreCase = true)
        val cleanPath = normalizedUrl.substringBefore("?").trimEnd('/')
        val playlistId = Regex("""[?&]list=([A-Za-z0-9_-]+)""").find(normalizedUrl)?.groupValues?.getOrNull(1)
        val singleVideoId = MediaPlatformParser.extractYouTubeVideoId(normalizedUrl)
        val isChannelOrFeed = normalizedUrl.contains("/@", true) ||
            normalizedUrl.contains("/channel/", true) ||
            normalizedUrl.contains("/c/", true) ||
            normalizedUrl.contains("/user/", true) ||
            cleanPath.endsWith("/videos", true) ||
            cleanPath.endsWith("/shorts", true) ||
            cleanPath.endsWith("/streams", true)

        // Do NOT scrape unrelated "Up Next" sidebar videos when user pasted a single YouTube video link
        if (playlistId == null && singleVideoId != null && !isChannelOrFeed) {
            return HarvesterScrapeOutcome.Success(
                sourceTitle = "YouTube Video",
                sourceUrl = normalizedUrl,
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
                val (t, items) = VideoHarvesterParser.parseYouTubeAtomFeed(feedXml, normalizedUrl)
                mergeItems(t, items)
            }
            val (_, plHtml) = mediaService.fetchTextWithBrowserNavHeaders(
                "https://www.youtube.com/playlist?list=$playlistId",
                mediaService.desktopUa,
            )
            if (plHtml.isNotBlank()) {
                val (t, items) = VideoHarvesterParser.parseYouTubeInitialData(plHtml, normalizedUrl)
                mergeItems(t, items)
            }
        } else {
            val channelUrl = normalizeYouTubeChannelVideosUrl(normalizedUrl)
            val (_, chHtml) = mediaService.fetchTextWithBrowserNavHeaders(channelUrl, mediaService.desktopUa)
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
            if (collected.isEmpty() && !channelUrl.endsWith("/shorts", true)) {
                val shortsUrl = channelUrl.replace(Regex("""/(?:videos|streams)$""", RegexOption.IGNORE_CASE), "") + "/shorts"
                val (_, shortsHtml) = mediaService.fetchTextWithBrowserNavHeaders(shortsUrl, mediaService.desktopUa)
                if (shortsHtml.isNotBlank()) {
                    val (st, sItems) = VideoHarvesterParser.parseYouTubeInitialData(shortsHtml, shortsUrl)
                    mergeItems(st, sItems)
                }
            }
        }

        if (collected.isNotEmpty()) {
            return HarvesterScrapeOutcome.Success(
                sourceTitle = pageTitle,
                sourceUrl = normalizedUrl,
                items = collected,
            )
        }
        return HarvesterScrapeOutcome.NeedsWebScrape(normalizeYouTubeChannelVideosUrl(normalizedUrl))
    }

    private fun normalizeYouTubeChannelVideosUrl(url: String): String {
        val clean = url.substringBefore("?").trimEnd('/')
        val lower = clean.lowercase(Locale.US)
        if (lower.endsWith("/videos") || lower.endsWith("/shorts") || lower.endsWith("/streams")) {
            return clean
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

        var cleanBase = resolvedUrl.substringBefore("?").trimEnd('/')
        if (Regex("""reddit\.com/(?:user|u)/[^/]+$""", RegexOption.IGNORE_CASE).containsMatchIn(cleanBase)) {
            cleanBase = "$cleanBase/submitted"
        }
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

        // Fallback: Shreddit HTML SSR
        val (finalUrl, html) = mediaService.fetchTextWithBrowserNavHeaders(resolvedUrl, mediaService.desktopUa)
        if (html.isNotBlank()) {
            val (title, items) = VideoHarvesterParser.parseRedditHtmlFeed(html, finalUrl)
            if (items.isNotEmpty()) {
                return HarvesterScrapeOutcome.Success(title, finalUrl, items)
            }
        }
        return HarvesterScrapeOutcome.NeedsWebScrape(resolvedUrl)
    }

    private fun scrapeTikTokProfile(url: String, desiredCount: Int): HarvesterScrapeOutcome {
        val canonicalUrl = if (url.contains("vt.tiktok.com", true) || url.contains("vm.tiktok.com", true) || url.contains("/t/", true)) {
            mediaService.resolveRedirectUrl(url, mediaService.mobileUa)
        } else {
            url
        }
        if (canonicalUrl.contains("/video/", ignoreCase = true) || canonicalUrl.contains("/photo/", ignoreCase = true)) {
            return HarvesterScrapeOutcome.Success(
                sourceTitle = "TikTok Post",
                sourceUrl = canonicalUrl,
                items = listOf(
                    HarvestedVideoItem(
                        id = "tt_single_${canonicalUrl.hashCode()}",
                        title = "TikTok Media",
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

        // SSR rehydration fallback when TikWM is unavailable
        val (finalUrl, html) = mediaService.fetchTextWithBrowserNavHeaders(canonicalUrl, mediaService.desktopUa)
        if (html.isNotBlank()) {
            val (title, items) = VideoHarvesterParser.parseTikTokFeedHtml(html, finalUrl)
            if (items.isNotEmpty()) {
                return HarvesterScrapeOutcome.Success(title, finalUrl, items)
            }
        }
        return HarvesterScrapeOutcome.NeedsWebScrape(canonicalUrl)
    }

    private fun scrapeFacebook(url: String, desiredCount: Int): HarvesterScrapeOutcome {
        val expanded = if (url.contains("fb.watch", true) || url.contains("/share/", true)) {
            mediaService.resolveRedirectWithHtmlCanonical(url, mediaService.desktopUa)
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

        // Try Instagram public web_profile_info API for profile / reels pages
        val cleanPath = url.substringBefore("?").trimEnd('/')
        val profileMatch = Regex("""instagram\.com/([A-Za-z0-9._]+)(?:/(?:reels|tagged)?)?$""", RegexOption.IGNORE_CASE)
            .find(cleanPath)
        val username = profileMatch?.groupValues?.getOrNull(1)?.takeIf {
            !it.equals("explore", true) && !it.equals("accounts", true) && !it.equals("reels", true)
        }
        if (username != null) {
            val apiUrl = "https://www.instagram.com/api/v1/users/web_profile_info/?username=$username"
            val req = mediaService.buildSessionRequest(apiUrl, mediaService.desktopUa, "application/json")
                .header("X-IG-App-ID", "936619743392459")
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", "https://www.instagram.com/")
                .build()
            val apiJson = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
            }.getOrDefault("")
            if (apiJson.isNotBlank()) {
                val (title, items) = VideoHarvesterParser.parseInstagramProfileJson(apiJson, url)
                if (items.isNotEmpty()) {
                    return HarvesterScrapeOutcome.Success(title, url, items)
                }
            }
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

        // X / Twitter user profile syndication feed (works without login!)
        val cleanPath = resolved.substringBefore("?").trimEnd('/')
        val profileMatch = Regex(
            """(?:x\.com|twitter\.com)/([A-Za-z0-9_]{1,15})(?:/(?:media|with_replies|likes|highlights))?$""",
            RegexOption.IGNORE_CASE,
        ).find(cleanPath)
        val screenName = profileMatch?.groupValues?.getOrNull(1)?.takeIf {
            !it.equals("explore", true) && !it.equals("home", true) && !it.equals("search", true) && !it.equals("i", true)
        }
        if (screenName != null) {
            val syndUrl = "https://syndication.twitter.com/srv/timeline-profile/screen-name/$screenName"
            val (_, syndHtml) = mediaService.fetchTextWithBrowserNavHeaders(syndUrl, mediaService.desktopUa)
            if (syndHtml.isNotBlank()) {
                val (title, items) = VideoHarvesterParser.parseTwitterSyndicationHtml(syndHtml, resolved)
                if (items.isNotEmpty()) {
                    return HarvesterScrapeOutcome.Success(title, resolved, items)
                }
            }
        }
        return HarvesterScrapeOutcome.NeedsWebScrape(resolved)
    }

    private fun scrapePinterest(url: String, desiredCount: Int): HarvesterScrapeOutcome {
        val expanded = if (url.contains("pin.it", true)) mediaService.resolveRedirectUrl(url, mediaService.desktopUa) else url
        if (Regex("""/pin/\d{6,}""").containsMatchIn(expanded)) {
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
            val (title, items) = VideoHarvesterParser.parsePinterestFeedHtml(html, finalUrl)
            if (items.size >= minOf(desiredCount, 2) || items.isNotEmpty()) {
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

        suspend fun resolveFreshViaSource(): Pair<ResolvedMediaInfo, MediaQualityOption> {
            return when (val outcome = mediaService.resolveMedia(item.sourceUrl)) {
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
                    } else {
                        throw IllegalStateException("Could not resolve playable stream from ${item.platform.displayName}.")
                    }
                }
                is MediaResolveOutcome.Error -> {
                    throw IllegalStateException(outcome.message)
                }
            }
        }

        // Try directMediaUrl fast-path when available and not AUDIO_ONLY, falling back to full sourceUrl resolution on failure
        if (!item.directMediaUrl.isNullOrBlank() && preset != HarvestQualityPreset.AUDIO_ONLY) {
            val direct = item.directMediaUrl
            val referer = when (item.platform) {
                MediaPlatform.TIKTOK -> if (direct.contains("tikwm.com", true)) "https://www.tikwm.com/" else "https://www.tiktok.com/"
                MediaPlatform.INSTAGRAM -> "https://www.instagram.com/"
                MediaPlatform.TWITTER_X -> "https://x.com/"
                MediaPlatform.PINTEREST -> "https://www.pinterest.com/"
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
            val directAttempt = runCatching {
                mediaService.downloadAndSaveMedia(
                    info = info,
                    option = opt,
                    onDownloading = onDownloading,
                    onMuxing = onMuxing,
                    onSaving = {},
                )
            }
            if (directAttempt.isSuccess) {
                return directAttempt.getOrThrow()
            }
            // If directMediaUrl equaled sourceUrl (generic direct MP4), propagate the error directly
            if (direct == item.sourceUrl) {
                throw directAttempt.exceptionOrNull()!!
            }
        }

        val resolvedPair = resolveFreshViaSource()
        val firstAttempt = runCatching {
            mediaService.downloadAndSaveMedia(
                info = resolvedPair.first,
                option = resolvedPair.second,
                onDownloading = onDownloading,
                onMuxing = onMuxing,
                onSaving = {},
            )
        }
        if (firstAttempt.isSuccess) {
            return firstAttempt.getOrThrow()
        }
        val firstErr = firstAttempt.exceptionOrNull()!!
        val alreadyFromWebBridge = resolvedPair.second.id.startsWith("bridge_", ignoreCase = true)
        if (!alreadyFromWebBridge && onNeedsWebExtraction != null) {
            val webUrl = if (item.platform == MediaPlatform.YOUTUBE) {
                MediaPlatformParser.extractYouTubeVideoId(item.sourceUrl)
                    ?.let { "https://m.youtube.com/watch?v=$it" }
                    ?: item.sourceUrl
            } else {
                item.sourceUrl
            }
            val webResolved = onNeedsWebExtraction.invoke(webUrl, item.platform)
            val webPicked = webResolved?.let { pickOptionForPreset(it, preset) }
            if (webResolved != null && webPicked != null) {
                return mediaService.downloadAndSaveMedia(
                    info = webResolved,
                    option = webPicked,
                    onDownloading = onDownloading,
                    onMuxing = onMuxing,
                    onSaving = {},
                )
            }
        }
        throw firstErr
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
