package com.example.data.media

import com.example.domain.model.HarvestedVideoItem
import com.example.domain.model.MediaPlatform
import com.squareup.moshi.JsonReader
import okio.Buffer
import java.net.URI
import java.util.Locale

object VideoHarvesterParser {

    private val anyHttpUrlRegex = Regex(
        """https?://[^\s"'<>]+""",
        RegexOption.IGNORE_CASE,
    )

    private sealed interface JsonVal {
        data class Obj(val map: Map<String, JsonVal>) : JsonVal {
            fun obj(key: String): Obj? = map[key] as? Obj
            fun arr(key: String): Arr? = map[key] as? Arr
            fun str(key: String): String? = (map[key] as? Str)?.value
            fun num(key: String): Double? = (map[key] as? Num)?.value
            fun bool(key: String): Boolean? = (map[key] as? Bool)?.value
        }

        data class Arr(val list: List<JsonVal>) : JsonVal
        data class Str(val value: String) : JsonVal
        data class Num(val value: Double) : JsonVal
        data class Bool(val value: Boolean) : JsonVal
        data object Null : JsonVal
    }

    fun extractUrl(rawInput: String): String? {
        val match = anyHttpUrlRegex.find(rawInput.trim()) ?: return null
        return match.value.trimEnd('.', ',', ')', ']', '"', '\'', '>')
    }

    fun parseYouTubeAtomFeed(xml: String, sourceUrl: String): Pair<String, List<HarvestedVideoItem>> {
        val feedTitle = Regex("""<feed[^>]*>.*?<title>([^<]+)</title>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .find(xml)?.groupValues?.getOrNull(1)?.let(::decodeHtmlEntities)?.trim()
            ?: "YouTube Videos"

        val entryRegex = Regex("""<entry>(.*?)</entry>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val items = mutableListOf<HarvestedVideoItem>()
        val seen = mutableSetOf<String>()

        for (match in entryRegex.findAll(xml)) {
            val block = match.groupValues[1]
            val videoId = Regex("""<yt:videoId>([^<]+)</yt:videoId>""").find(block)?.groupValues?.getOrNull(1)?.trim()
                ?: continue
            val watchUrl = "https://www.youtube.com/watch?v=$videoId"
            if (!seen.add(watchUrl)) continue

            val title = Regex("""<title>([^<]+)</title>""").find(block)?.groupValues?.getOrNull(1)
                ?.let(::decodeHtmlEntities)?.trim().orEmpty().ifBlank { "YouTube Video" }
            val thumb = Regex("""<media:thumbnail[^>]+url=["']([^"']+)["']""").find(block)?.groupValues?.getOrNull(1)
                ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            val author = Regex("""<author>\s*<name>([^<]+)</name>""").find(block)?.groupValues?.getOrNull(1)
                ?.let(::decodeHtmlEntities)?.trim().orEmpty()

            items.add(
                HarvestedVideoItem(
                    id = "yt_$videoId",
                    title = title,
                    sourceUrl = watchUrl,
                    thumbnailUrl = thumb,
                    platform = MediaPlatform.YOUTUBE,
                    author = author,
                )
            )
        }
        return feedTitle to items
    }

    fun parseYouTubeInitialData(html: String, sourceUrl: String): Pair<String, List<HarvestedVideoItem>> {
        val marker = "var ytInitialData = "
        val altMarker = "window[\"ytInitialData\"] = "
        val idx = html.indexOf(marker).takeIf { it >= 0 } ?: html.indexOf(altMarker)
        val pageTitle = Regex("""<title>([^<]+)</title>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)
            ?.replace(" - YouTube", "")
            ?.let(::decodeHtmlEntities)
            ?.trim()
            ?: "YouTube Harvest"

        val items = mutableListOf<HarvestedVideoItem>()
        val seenIds = mutableSetOf<String>()

        if (idx >= 0) {
            val startBrace = html.indexOf('{', idx)
            if (startBrace >= 0) {
                val jsonBlock = extractBalancedJson(html, startBrace)
                val root = jsonBlock?.let(::parseJsonObject)
                if (root != null) {
                    collectYouTubeRenderers(root, items, seenIds)
                }
            }
        }

        // Regex fallback on HTML for videoId pairs
        if (items.isEmpty()) {
            val idPattern = Regex("""/watch\?v=([A-Za-z0-9_-]{11})""")
            for (m in idPattern.findAll(html)) {
                val vid = m.groupValues[1]
                if (seenIds.add(vid)) {
                    items.add(
                        HarvestedVideoItem(
                            id = "yt_$vid",
                            title = "YouTube Video ($vid)",
                            sourceUrl = "https://www.youtube.com/watch?v=$vid",
                            thumbnailUrl = "https://i.ytimg.com/vi/$vid/hqdefault.jpg",
                            platform = MediaPlatform.YOUTUBE,
                        )
                    )
                }
            }
        }

        return pageTitle to items
    }

    private fun collectYouTubeRenderers(
        node: JsonVal,
        out: MutableList<HarvestedVideoItem>,
        seenIds: MutableSet<String>,
    ) {
        when (node) {
            is JsonVal.Obj -> {
                val videoId = node.str("videoId")
                if (videoId != null && videoId.length == 11 && seenIds.add(videoId)) {
                    val title = node.obj("title")?.let(::extractRunsText)
                        ?: node.obj("headline")?.let(::extractRunsText)
                        ?: node.obj("accessibility")?.obj("accessibilityData")?.str("label")
                        ?: "YouTube Video ($videoId)"
                    val thumbs = node.obj("thumbnail")?.arr("thumbnails")?.list.orEmpty()
                    val thumbUrl = (thumbs.lastOrNull() as? JsonVal.Obj)?.str("url")
                        ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                    val duration = node.obj("lengthText")?.str("simpleText").orEmpty()
                    out.add(
                        HarvestedVideoItem(
                            id = "yt_$videoId",
                            title = title.take(120),
                            sourceUrl = "https://www.youtube.com/watch?v=$videoId",
                            thumbnailUrl = thumbUrl,
                            platform = MediaPlatform.YOUTUBE,
                            durationLabel = duration,
                        )
                    )
                }
                for (child in node.map.values) {
                    collectYouTubeRenderers(child, out, seenIds)
                }
            }
            is JsonVal.Arr -> {
                for (child in node.list) {
                    collectYouTubeRenderers(child, out, seenIds)
                }
            }
            else -> Unit
        }
    }

    private fun extractRunsText(obj: JsonVal.Obj): String? {
        obj.str("simpleText")?.takeIf { it.isNotBlank() }?.let { return it }
        val runs = obj.arr("runs")?.list.orEmpty()
        val combined = runs.mapNotNull { (it as? JsonVal.Obj)?.str("text") }.joinToString("")
        return combined.takeIf { it.isNotBlank() }
    }

    fun extractYouTubeChannelId(html: String): String? {
        val patterns = listOf(
            Regex(""""externalId"\s*:\s*"(UC[A-Za-z0-9_-]{20,})""""),
            Regex(""""channelId"\s*:\s*"(UC[A-Za-z0-9_-]{20,})""""),
            Regex("""channel_id=(UC[A-Za-z0-9_-]{20,})"""),
        )
        for (re in patterns) {
            val m = re.find(html)
            if (m != null) return m.groupValues[1]
        }
        return null
    }

    fun parseRedditSubredditJson(json: String, sourceUrl: String): Pair<String, List<HarvestedVideoItem>> {
        val root = parseJsonObject(json) ?: return "Reddit Feed" to emptyList()
        val children = root.obj("data")?.arr("children")?.list.orEmpty()
        val items = mutableListOf<HarvestedVideoItem>()
        val seen = mutableSetOf<String>()
        var feedTitle = "Reddit Videos"

        for (child in children) {
            val post = (child as? JsonVal.Obj)?.obj("data") ?: continue
            val sub = post.str("subreddit_name_prefixed").orEmpty()
            if (sub.isNotBlank() && feedTitle == "Reddit Videos") {
                feedTitle = "$sub Videos"
            }

            val title = post.str("title").orEmpty().trim().ifBlank { "Reddit Video" }
            val permalink = post.str("permalink")?.let { "https://www.reddit.com$it" }.orEmpty()
            val destUrl = post.str("url_overridden_by_dest").orEmpty().ifBlank { post.str("url").orEmpty() }
            val thumb = post.str("thumbnail").orEmpty().takeIf { it.startsWith("http") }.orEmpty()

            val redditVideo = post.obj("secure_media")?.obj("reddit_video")
            val isExternalVideo = MediaPlatformParser.extractMediaUrl(destUrl) != null &&
                !destUrl.contains("reddit.com/gallery", true) &&
                !destUrl.endsWith(".jpg", true) && !destUrl.endsWith(".png", true)

            if (redditVideo != null || isExternalVideo) {
                val targetPostUrl = permalink.ifBlank { destUrl }
                if (targetPostUrl.isNotBlank() && seen.add(targetPostUrl)) {
                    val secs = redditVideo?.num("duration")?.toInt() ?: 0
                    val durLabel = if (secs > 0) String.format(Locale.US, "%d:%02d", secs / 60, secs % 60) else ""
                    val detectedPlatform = if (redditVideo != null) MediaPlatform.REDDIT else MediaPlatformParser.detectPlatform(destUrl)
                    items.add(
                        HarvestedVideoItem(
                            id = "rd_${items.size}_${targetPostUrl.hashCode()}",
                            title = title.take(120),
                            sourceUrl = if (redditVideo != null) targetPostUrl else destUrl,
                            thumbnailUrl = thumb,
                            platform = detectedPlatform,
                            durationLabel = durLabel,
                            author = sub,
                        )
                    )
                }
            }
        }
        return feedTitle to items
    }

    fun parseTikWmUserPostsJson(json: String, sourceUrl: String): Pair<String, List<HarvestedVideoItem>> {
        val root = parseJsonObject(json) ?: return "TikTok Profile" to emptyList()
        if (root.num("code")?.toInt() != 0) return "TikTok Profile" to emptyList()
        val data = root.obj("data") ?: return "TikTok Profile" to emptyList()
        val videos = data.arr("videos")?.list.orEmpty()
        val items = mutableListOf<HarvestedVideoItem>()
        var authorName = "TikTok Profile"

        fun absTikWm(raw: String?): String {
            val u = raw.orEmpty().trim()
            if (u.isBlank()) return ""
            return if (u.startsWith("/")) "https://www.tikwm.com$u" else u
        }

        for ((idx, vVal) in videos.withIndex()) {
            val v = vVal as? JsonVal.Obj ?: continue
            val authorObj = v.obj("author")
            val nick = authorObj?.str("nickname").orEmpty().trim()
            val uniq = authorObj?.str("unique_id").orEmpty().trim()
            if (nick.isNotBlank() && authorName == "TikTok Profile") authorName = nick

            val videoId = v.str("video_id").orEmpty()
            val playUrl = absTikWm(v.str("hdplay").orEmpty().ifBlank { v.str("play") })
            val cover = absTikWm(v.str("cover").orEmpty().ifBlank { v.str("origin_cover") })
            val title = v.str("title").orEmpty().trim().ifBlank { "TikTok Video ${idx + 1}" }
            val duration = v.num("duration")?.toInt() ?: 0
            val durLabel = if (duration > 0) String.format(Locale.US, "%d:%02d", duration / 60, duration % 60) else ""
            val postUrl = if (uniq.isNotBlank() && videoId.isNotBlank()) {
                "https://www.tiktok.com/@$uniq/video/$videoId"
            } else {
                playUrl
            }

            if (postUrl.startsWith("http")) {
                items.add(
                    HarvestedVideoItem(
                        id = "tt_user_${videoId.ifBlank { idx.toString() }}",
                        title = title.take(120),
                        sourceUrl = postUrl,
                        directMediaUrl = playUrl.takeIf { it.startsWith("http") },
                        thumbnailUrl = cover,
                        platform = MediaPlatform.TIKTOK,
                        durationLabel = durLabel,
                        author = nick,
                    )
                )
            }
        }
        return authorName to items
    }

    fun parseFacebookFeedHtml(html: String, baseUrl: String): Pair<String, List<HarvestedVideoItem>> {
        val rawTitle = Regex("""<title>([^<]+)</title>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)?.let(::decodeHtmlEntities)?.trim()
            ?.replace(Regex("""\s*[|\-–]\s*Facebook$""", RegexOption.IGNORE_CASE), "")
            ?.ifBlank { null }
            ?: "Facebook Videos"

        val normalized = html
            .replace("""\/""", "/")
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003D", "=", ignoreCase = true)
            .replace("&amp;", "&")

        val items = mutableListOf<HarvestedVideoItem>()
        val seenIds = mutableSetOf<String>()

        fun addFbVideo(videoId: String, canonicalUrl: String, label: String) {
            if (videoId.length < 6 || !seenIds.add(videoId)) return
            items.add(
                HarvestedVideoItem(
                    id = "fb_$videoId",
                    title = label.ifBlank { "Facebook Video ($videoId)" }.take(120),
                    sourceUrl = canonicalUrl,
                    directMediaUrl = null,
                    platform = MediaPlatform.FACEBOOK,
                )
            )
        }

        // 1. Reel URLs (/reel/123456)
        Regex("""https?://(?:www\.|m\.|mbasic\.|web\.)?facebook\.com/reel/(\d{6,})|"/reel/(\d{6,})""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .forEach { m ->
                val id = m.groupValues[1].ifBlank { m.groupValues[2] }
                addFbVideo(id, "https://www.facebook.com/reel/$id/", "Facebook Reel ($id)")
            }

        // 2. Named page/profile videos (/PageName/videos/123456)
        Regex("""https?://(?:www\.|m\.|mbasic\.|web\.)?facebook\.com/([A-Za-z0-9._-]+)/videos/(?:[^/"'\s<>]+/)?(\d{6,})|"/([A-Za-z0-9._-]+)/videos/(?:[^/"'\s<>]+/)?(\d{6,})""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .forEach { m ->
                val page = m.groupValues[1].ifBlank { m.groupValues[3] }
                val id = m.groupValues[2].ifBlank { m.groupValues[4] }
                if (!page.equals("plugins", true) && !page.equals("rsrc.php", true)) {
                    addFbVideo(id, "https://www.facebook.com/$page/videos/$id/", "Facebook Video ($id)")
                }
            }

        // 3. Watch / video.php URLs (/watch/?v=123456)
        Regex("""(?:facebook\.com)?/(?:watch/?\?v=|video\.php\?v=|videos/)(\d{6,})""", RegexOption.IGNORE_CASE)
            .findAll(normalized)
            .forEach { m ->
                val id = m.groupValues[1]
                addFbVideo(id, "https://www.facebook.com/watch/?v=$id", "Facebook Video ($id)")
            }

        return rawTitle to items
    }

    fun parseGenericHtmlVideos(html: String, baseUrl: String): Pair<String, List<HarvestedVideoItem>> {
        val platform = MediaPlatformParser.detectPlatform(baseUrl)
        if (platform == MediaPlatform.FACEBOOK) {
            return parseFacebookFeedHtml(html, baseUrl)
        }

        val pageTitle = Regex("""<title>([^<]+)</title>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)?.let(::decodeHtmlEntities)?.trim()
            ?: "Scraped Page"

        val normalizedHtml = html
            .replace("""\/""", "/")
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003D", "=", ignoreCase = true)
            .replace("&amp;", "&")

        val items = mutableListOf<HarvestedVideoItem>()
        val seen = mutableSetOf<String>()

        fun addItem(rawUrl: String?, directUrl: String?, title: String, thumb: String = "") {
            val cleaned = MediaPlatformParser.cleanEscapedUrl(resolveRelativeUrl(rawUrl, baseUrl)) ?: return
            val low = cleaned.lowercase(Locale.US)
            if (low.contains(".m3u8") || low.contains(".mpd") || low.contains("blob:") ||
                low.contains("mime=audio") || low.contains("bytestart=") || low.contains("byteend=") ||
                low.contains("ump=1") || low.contains("sabr=1") || low.contains("rsrc.php")
            ) {
                return
            }
            val canonical = canonicalizePostUrl(cleaned)
            if (!seen.add(canonical)) return
            val detected = MediaPlatformParser.detectPlatform(canonical)
            items.add(
                HarvestedVideoItem(
                    id = "html_${items.size}_${canonical.hashCode()}",
                    title = title.ifBlank { "Video ${items.size + 1}" }.take(120),
                    sourceUrl = canonical,
                    directMediaUrl = directUrl?.let { MediaPlatformParser.cleanEscapedUrl(resolveRelativeUrl(it, baseUrl)) },
                    thumbnailUrl = MediaPlatformParser.cleanEscapedUrl(resolveRelativeUrl(thumb, baseUrl)).orEmpty(),
                    platform = detected,
                )
            )
        }

        // 1. Social/video post links FIRST (TikTok, IG reels, FB reels/watch, YouTube watch/shorts, Pinterest pins, X status, Vimeo)
        val linkRe = Regex(
            """href=["']([^"']*(?:/watch\?v=[A-Za-z0-9_-]{11}|/shorts/[A-Za-z0-9_-]{11}|/@[^/"']+/video/\d+|/(?:reel|reels|tv|p)/[A-Za-z0-9_-]+|/facebook\.com/watch/\?v=\d+|/videos/\d+|/pin/[A-Za-z0-9_-]+|/status/\d+|vimeo\.com/\d+)[^"']*)["']""",
            RegexOption.IGNORE_CASE,
        )
        for (m in linkRe.findAll(normalizedHtml)) {
            val href = m.groupValues[1]
            addItem(href, null, "Discovered Video ${items.size + 1}")
        }

        // 2. Direct MP4/video URLs ONLY for non-social websites (avoid random suggested/ad scripts on IG/TikTok/X/YouTube)
        val isSocialSite = platform != MediaPlatform.OTHER && platform != MediaPlatform.VIMEO && platform != MediaPlatform.STREAMABLE
        if (!isSocialSite) {
            val directMp4Re = Regex("""https?://[^"'\s\\<>]+\.(?:mp4|m4v|webm)(?:\?[^"'\s\\<>]*)?""", RegexOption.IGNORE_CASE)
            for (m in directMp4Re.findAll(normalizedHtml)) {
                addItem(m.value, m.value, "Direct Video ${items.size + 1}")
            }
        }

        return pageTitle to items
    }

    fun parseBridgeHarvestJson(json: String): Pair<String, List<HarvestedVideoItem>> {
        val root = parseJsonObject(json) ?: return "Scraped Page" to emptyList()
        val pageTitle = root.str("pageTitle").orEmpty().ifBlank { "Scraped Page" }
        val arr = root.arr("items")?.list.orEmpty()
        val items = mutableListOf<HarvestedVideoItem>()
        val seen = mutableSetOf<String>()

        for ((idx, itemVal) in arr.withIndex()) {
            val obj = itemVal as? JsonVal.Obj ?: continue
            val rawSrc = obj.str("sourceUrl").orEmpty().trim()
            if (!rawSrc.startsWith("http")) continue
            val src = canonicalizePostUrl(rawSrc)
            val dedupeKey = MediaPlatformParser.extractFacebookVideoId(src)?.let { "fb:$it" } ?: src
            if (!seen.add(dedupeKey)) continue
            val direct = obj.str("directMediaUrl").orEmpty().trim().takeIf { dir ->
                val low = dir.lowercase(Locale.US)
                dir.startsWith("http") &&
                    !low.contains(".jpg") && !low.contains(".jpeg") &&
                    !low.contains(".png") && !low.contains(".webp") &&
                    !low.contains("mime=audio") && !low.contains("bytestart=") &&
                    !low.contains("ump=1") && !low.contains("sabr=1")
            }
            val title = obj.str("title").orEmpty().trim().ifBlank { "Scraped Video ${idx + 1}" }
            val thumb = obj.str("thumbnailUrl").orEmpty().trim()
            val duration = obj.str("durationLabel").orEmpty().trim()

            items.add(
                HarvestedVideoItem(
                    id = "web_${idx}_${src.hashCode()}",
                    title = title,
                    sourceUrl = src,
                    directMediaUrl = direct,
                    thumbnailUrl = thumb,
                    platform = MediaPlatformParser.detectPlatform(src),
                    durationLabel = duration,
                )
            )
        }
        return pageTitle to items
    }

    internal fun canonicalizePostUrl(url: String): String {
        val platform = MediaPlatformParser.detectPlatform(url)
        if (platform == MediaPlatform.FACEBOOK) {
            val fbId = MediaPlatformParser.extractFacebookVideoId(url)
            if (fbId != null) {
                return when {
                    url.contains("/reel/", ignoreCase = true) -> "https://www.facebook.com/reel/$fbId/"
                    url.contains("/videos/", ignoreCase = true) -> {
                        val pageMatch = Regex("""facebook\.com/([A-Za-z0-9._-]+)/videos/""", RegexOption.IGNORE_CASE).find(url)
                        val page = pageMatch?.groupValues?.getOrNull(1)
                        if (!page.isNullOrBlank() && !page.equals("watch", true)) {
                            "https://www.facebook.com/$page/videos/$fbId/"
                        } else {
                            "https://www.facebook.com/watch/?v=$fbId"
                        }
                    }
                    else -> "https://www.facebook.com/watch/?v=$fbId"
                }
            }
        }
        return url
    }

    private fun resolveRelativeUrl(raw: String?, baseUrl: String): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
        return runCatching { URI(baseUrl).resolve(trimmed).toString() }.getOrNull()
    }

    private fun decodeHtmlEntities(s: String): String =
        s.replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")

    private fun extractBalancedJson(text: String, startIndex: Int): String? {
        if (startIndex < 0 || startIndex >= text.length || text[startIndex] != '{') return null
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

    private fun parseJsonObject(jsonString: String): JsonVal.Obj? =
        runCatching {
            val reader = JsonReader.of(Buffer().writeUtf8(jsonString)).apply { isLenient = true }
            readValue(reader) as? JsonVal.Obj
        }.getOrNull()

    private fun readValue(reader: JsonReader): JsonVal {
        return when (reader.peek()) {
            JsonReader.Token.BEGIN_OBJECT -> {
                val map = LinkedHashMap<String, JsonVal>()
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    map[key] = readValue(reader)
                }
                reader.endObject()
                JsonVal.Obj(map)
            }
            JsonReader.Token.BEGIN_ARRAY -> {
                val list = mutableListOf<JsonVal>()
                reader.beginArray()
                while (reader.hasNext()) {
                    list.add(readValue(reader))
                }
                reader.endArray()
                JsonVal.Arr(list)
            }
            JsonReader.Token.STRING -> JsonVal.Str(reader.nextString())
            JsonReader.Token.NUMBER -> JsonVal.Num(reader.nextDouble())
            JsonReader.Token.BOOLEAN -> JsonVal.Bool(reader.nextBoolean())
            JsonReader.Token.NULL -> {
                reader.nextNull<Unit>()
                JsonVal.Null
            }
            else -> {
                reader.skipValue()
                JsonVal.Null
            }
        }
    }
}
