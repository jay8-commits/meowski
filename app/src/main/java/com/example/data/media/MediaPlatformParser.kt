package com.example.data.media

import com.example.domain.model.MediaFormatType
import com.example.domain.model.MediaPlatform
import com.example.domain.model.MediaQualityOption
import com.example.domain.model.ResolvedMediaInfo
import com.squareup.moshi.JsonReader
import okio.Buffer
import java.util.Locale

object MediaPlatformParser {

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

    private val mediaUrlRegex = Regex(
        """https?://(?:[\w\-]+\.)?(?:youtube\.com|youtu\.be|music\.youtube\.com|tiktok\.com|facebook\.com|fb\.watch|fb\.com|instagram\.com|instagr\.am|pinterest\.[a-z.]+|pin\.it|x\.com|twitter\.com|reddit\.com|redd\.it|v\.redd\.it|threads\.net|threads\.com|vimeo\.com|streamable\.com)/[^\s"'<>]+""",
        RegexOption.IGNORE_CASE,
    )

    private val ytIdRegex = Regex(
        """(?:v=|/shorts/|/live/|/embed/|youtu\.be/)([A-Za-z0-9_-]{11})""",
    )

    private val xStatusRegex = Regex(
        """https?://(?:www\.|mobile\.)?(?:x\.com|twitter\.com)/([^/]+)/status/(\d+)""",
        RegexOption.IGNORE_CASE,
    )

    private val igShortcodeRegex = Regex(
        """instagram\.com/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)""",
        RegexOption.IGNORE_CASE,
    )

    fun extractMediaUrl(rawInput: String): String? {
        val trimmed = rawInput.trim()
        val match = mediaUrlRegex.find(trimmed) ?: return null
        val cleaned = match.value.trimEnd('.', ',', ')', ']', '"', '\'', '>')
        // Avoid capturing Grok AI share links meant for AI-to-PDF
        if (cleaned.contains("/i/grok/share/", ignoreCase = true)) return null
        return cleaned
    }

    fun detectPlatform(url: String): MediaPlatform {
        val lower = url.lowercase(Locale.US)
        return when {
            lower.contains("youtube.com") || lower.contains("youtu.be") -> MediaPlatform.YOUTUBE
            lower.contains("tiktok.com") -> MediaPlatform.TIKTOK
            lower.contains("facebook.com") || lower.contains("fb.watch") || lower.contains("fb.com") -> MediaPlatform.FACEBOOK
            lower.contains("instagram.com") || lower.contains("instagr.am") -> MediaPlatform.INSTAGRAM
            lower.contains("pinterest.") || lower.contains("pin.it") -> MediaPlatform.PINTEREST
            lower.contains("x.com") || lower.contains("twitter.com") -> MediaPlatform.TWITTER_X
            lower.contains("reddit.com") || lower.contains("redd.it") -> MediaPlatform.REDDIT
            lower.contains("threads.net") || lower.contains("threads.com") -> MediaPlatform.THREADS
            lower.contains("vimeo.com") -> MediaPlatform.VIMEO
            lower.contains("streamable.com") -> MediaPlatform.STREAMABLE
            else -> MediaPlatform.OTHER
        }
    }

    fun extractYouTubeVideoId(url: String): String? =
        ytIdRegex.find(url)?.groupValues?.getOrNull(1)

    fun extractXStatusPair(url: String): Pair<String, String>? {
        val m = xStatusRegex.find(url) ?: return null
        return m.groupValues[1] to m.groupValues[2]
    }

    fun extractInstagramShortcode(url: String): String? =
        igShortcodeRegex.find(url)?.groupValues?.getOrNull(1)

    fun parseYouTubePlayerJson(json: String, sourceUrl: String): ResolvedMediaInfo? {
        val root = parseJsonObject(json) ?: return null
        return parseYouTubePlayerObject(root, sourceUrl)
    }

    private fun parseYouTubePlayerObject(root: JsonVal.Obj, sourceUrl: String): ResolvedMediaInfo? {
        val details = root.obj("videoDetails") ?: return null
        val streaming = root.obj("streamingData") ?: return null
        val title = details.str("title").orEmpty().ifBlank { "YouTube Video" }
        val author = details.str("author").orEmpty()
        val duration = details.str("lengthSeconds")?.toIntOrNull() ?: 0
        val thumbs = details.obj("thumbnail")?.arr("thumbnails")?.list.orEmpty()
        val thumbUrl = (thumbs.lastOrNull() as? JsonVal.Obj)?.str("url").orEmpty()

        val options = mutableListOf<MediaQualityOption>()
        val seenIds = mutableSetOf<String>()

        // 1. Progressive MP4 streams (already have video + audio)
        val progressive = streaming.arr("formats")?.list.orEmpty()
        for (itemVal in progressive) {
            val fmt = itemVal as? JsonVal.Obj ?: continue
            val directUrl = fmt.str("url")?.takeIf { it.startsWith("http") } ?: continue
            val mime = fmt.str("mimeType").orEmpty()
            if (!mime.startsWith("video/mp4")) continue
            val height = fmt.num("height")?.toInt() ?: 0
            val qLabel = fmt.str("qualityLabel").orEmpty().ifBlank { if (height > 0) "${height}p" else "MP4" }
            val size = fmt.str("contentLength")?.toLongOrNull() ?: 0L
            val id = "yt_prog_${qLabel}"
            if (seenIds.add(id)) {
                options.add(
                    MediaQualityOption(
                        id = id,
                        label = "MP4 Video · $qLabel",
                        resolutionLabel = qLabel,
                        formatType = MediaFormatType.MP4_VIDEO,
                        extension = "mp4",
                        mimeType = "video/mp4",
                        downloadUrl = directUrl,
                        sizeBytes = size,
                        noWatermark = true,
                    )
                )
            }
        }

        // 2. Adaptive audio streams (M4A AAC)
        val adaptive = streaming.arr("adaptiveFormats")?.list.orEmpty()
        var bestAudioUrl: String? = null
        var bestAudioBitrate = -1.0
        var bestAudioSize = 0L

        val audioOptions = mutableListOf<MediaQualityOption>()
        for (itemVal in adaptive) {
            val fmt = itemVal as? JsonVal.Obj ?: continue
            val directUrl = fmt.str("url")?.takeIf { it.startsWith("http") } ?: continue
            val mime = fmt.str("mimeType").orEmpty()
            if (mime.startsWith("audio/mp4")) {
                val bitrate = fmt.num("bitrate") ?: 0.0
                val size = fmt.str("contentLength")?.toLongOrNull() ?: 0L
                if (bitrate > bestAudioBitrate) {
                    bestAudioBitrate = bitrate
                    bestAudioUrl = directUrl
                    bestAudioSize = size
                }
                val kbps = (bitrate / 1000.0).toInt().coerceAtLeast(64)
                val id = "yt_audio_$kbps"
                if (seenIds.add(id)) {
                    audioOptions.add(
                        MediaQualityOption(
                            id = id,
                            label = "Audio (M4A) · ${kbps}kbps",
                            resolutionLabel = "${kbps}kbps",
                            formatType = MediaFormatType.AUDIO,
                            extension = "m4a",
                            mimeType = "audio/mp4",
                            downloadUrl = directUrl,
                            sizeBytes = size,
                            noWatermark = true,
                        )
                    )
                }
            }
        }

        // 3. Adaptive H.264 MP4 video streams paired with AAC audio (for 1080p / 720p / 480p muxing)
        if (bestAudioUrl != null) {
            val adaptiveVideos = adaptive.mapNotNull { it as? JsonVal.Obj }
                .filter { fmt ->
                    val mime = fmt.str("mimeType").orEmpty()
                    val url = fmt.str("url").orEmpty()
                    url.startsWith("http") && mime.startsWith("video/mp4") && mime.contains("avc1", ignoreCase = true)
                }
                .sortedByDescending { it.num("height") ?: 0.0 }

            for (fmt in adaptiveVideos) {
                val height = fmt.num("height")?.toInt() ?: continue
                if (height < 360) continue
                val qLabel = fmt.str("qualityLabel").orEmpty().ifBlank { "${height}p" }
                val id = "yt_hd_${height}p"
                if (options.any { it.resolutionLabel == qLabel }) continue
                if (seenIds.add(id)) {
                    val vSize = fmt.str("contentLength")?.toLongOrNull() ?: 0L
                    options.add(
                        MediaQualityOption(
                            id = id,
                            label = "MP4 Video · $qLabel",
                            resolutionLabel = qLabel,
                            formatType = MediaFormatType.MP4_VIDEO,
                            extension = "mp4",
                            mimeType = "video/mp4",
                            downloadUrl = fmt.str("url")!!,
                            pairedAudioUrl = bestAudioUrl,
                            sizeBytes = if (vSize > 0) vSize + bestAudioSize else 0L,
                            noWatermark = true,
                        )
                    )
                }
            }
        }

        // Sort highest resolution MP4 first, then Audio options
        val videoList = options.filter { it.formatType == MediaFormatType.MP4_VIDEO }
            .sortedByDescending { parseResolutionNumber(it.resolutionLabel) }
        val sortedAudio = audioOptions.sortedByDescending { parseResolutionNumber(it.resolutionLabel) }.take(2)

        val finalOptions = videoList + sortedAudio
        if (finalOptions.isEmpty()) return null

        return ResolvedMediaInfo(
            title = title,
            author = author,
            platform = MediaPlatform.YOUTUBE,
            sourceUrl = sourceUrl,
            thumbnailUrl = thumbUrl,
            durationSeconds = duration,
            options = finalOptions,
        )
    }

    fun parseTikWmJson(json: String, sourceUrl: String): ResolvedMediaInfo? {
        val root = parseJsonObject(json) ?: return null
        if (root.num("code")?.toInt() != 0) return null
        val data = root.obj("data") ?: return null

        fun absUrl(raw: String?): String {
            val u = raw.orEmpty().trim()
            if (u.isBlank()) return ""
            return if (u.startsWith("/")) "https://www.tikwm.com$u" else u
        }

        val title = data.str("title").orEmpty().trim().ifBlank { "TikTok Video" }
        val author = data.obj("author")?.str("nickname").orEmpty().trim()
        val thumb = absUrl(data.str("cover"))
        val duration = data.num("duration")?.toInt() ?: 0

        val options = mutableListOf<MediaQualityOption>()
        val hdUrl = absUrl(data.str("hdplay"))
        val sdUrl = absUrl(data.str("play"))
        val musicUrl = absUrl(data.str("music"))
        val hdSize = data.num("hd_size")?.toLong() ?: 0L
        val sdSize = data.num("size")?.toLong() ?: 0L

        if (hdUrl.startsWith("http")) {
            options.add(
                MediaQualityOption(
                    id = "tt_hd_nowm",
                    label = "MP4 HD (No Watermark)",
                    resolutionLabel = "HD",
                    formatType = MediaFormatType.MP4_VIDEO,
                    extension = "mp4",
                    mimeType = "video/mp4",
                    downloadUrl = hdUrl,
                    sizeBytes = hdSize,
                    noWatermark = true,
                )
            )
        }
        if (sdUrl.startsWith("http") && sdUrl != hdUrl) {
            options.add(
                MediaQualityOption(
                    id = "tt_sd_nowm",
                    label = "MP4 Standard (No Watermark)",
                    resolutionLabel = "SD",
                    formatType = MediaFormatType.MP4_VIDEO,
                    extension = "mp4",
                    mimeType = "video/mp4",
                    downloadUrl = sdUrl,
                    sizeBytes = sdSize,
                    noWatermark = true,
                )
            )
        }
        val imgs = data.arr("images")?.list.orEmpty()
        imgs.forEachIndexed { idx, imgVal ->
            val imgUrl = absUrl((imgVal as? JsonVal.Str)?.value)
            if (imgUrl.startsWith("http")) {
                options.add(
                    MediaQualityOption(
                        id = "tt_img_$idx",
                        label = "Photo ${idx + 1} (No Watermark)",
                        resolutionLabel = "JPG",
                        formatType = MediaFormatType.IMAGE,
                        extension = "jpg",
                        mimeType = "image/jpeg",
                        downloadUrl = imgUrl,
                        noWatermark = true,
                    )
                )
            }
        }
        if (musicUrl.startsWith("http")) {
            options.add(
                MediaQualityOption(
                    id = "tt_mp3",
                    label = "Audio · MP3",
                    resolutionLabel = "MP3",
                    formatType = MediaFormatType.AUDIO,
                    extension = "mp3",
                    mimeType = "audio/mpeg",
                    downloadUrl = musicUrl,
                    noWatermark = true,
                )
            )
        }

        if (options.isEmpty()) return null
        return ResolvedMediaInfo(
            title = title,
            author = author,
            platform = MediaPlatform.TIKTOK,
            sourceUrl = sourceUrl,
            thumbnailUrl = thumb,
            durationSeconds = duration,
            options = options,
        )
    }

    fun parseFxTwitterJson(json: String, sourceUrl: String): ResolvedMediaInfo? {
        val root = parseJsonObject(json) ?: return null
        val tweet = root.obj("tweet") ?: return null
        val author = tweet.obj("author")?.str("name").orEmpty()
        val title = tweet.str("text").orEmpty().trim().take(120).ifBlank { "X Post" }
        val media = tweet.obj("media") ?: return null

        val options = mutableListOf<MediaQualityOption>()
        var thumb = ""

        val videos = media.arr("videos")?.list.orEmpty()
        videos.forEachIndexed { idx, vVal ->
            val vObj = vVal as? JsonVal.Obj ?: return@forEachIndexed
            val url = vObj.str("url").orEmpty()
            if (thumb.isBlank()) thumb = vObj.str("thumbnail_url").orEmpty()
            if (url.startsWith("http")) {
                options.add(
                    MediaQualityOption(
                        id = "x_vid_$idx",
                        label = if (videos.size > 1) "MP4 Video ${idx + 1}" else "MP4 Video (Original)",
                        resolutionLabel = "HD",
                        formatType = MediaFormatType.MP4_VIDEO,
                        extension = "mp4",
                        mimeType = "video/mp4",
                        downloadUrl = url,
                        noWatermark = true,
                    )
                )
            }
        }

        val photos = media.arr("photos")?.list.orEmpty()
        photos.forEachIndexed { idx, pVal ->
            val pObj = pVal as? JsonVal.Obj ?: return@forEachIndexed
            val url = pObj.str("url").orEmpty()
            if (thumb.isBlank()) thumb = url
            if (url.startsWith("http")) {
                options.add(
                    MediaQualityOption(
                        id = "x_img_$idx",
                        label = "Photo ${idx + 1}",
                        resolutionLabel = "JPG",
                        formatType = MediaFormatType.IMAGE,
                        extension = "jpg",
                        mimeType = "image/jpeg",
                        downloadUrl = url,
                        noWatermark = true,
                    )
                )
            }
        }

        if (options.isEmpty()) return null
        return ResolvedMediaInfo(
            title = title,
            author = author,
            platform = MediaPlatform.TWITTER_X,
            sourceUrl = sourceUrl,
            thumbnailUrl = thumb,
            options = options,
        )
    }

    fun parseRedditJson(json: String, sourceUrl: String): ResolvedMediaInfo? {
        val rootArr = parseJsonArray(json) ?: return null
        val listing = rootArr.list.firstOrNull() as? JsonVal.Obj ?: return null
        val postData = (listing.obj("data")?.arr("children")?.list?.firstOrNull() as? JsonVal.Obj)
            ?.obj("data") ?: return null

        val title = postData.str("title").orEmpty().ifBlank { "Reddit Video" }
        val author = postData.str("subreddit_name_prefixed").orEmpty()
        val thumb = postData.str("thumbnail").orEmpty().takeIf { it.startsWith("http") }.orEmpty()

        val redditVideo = postData.obj("secure_media")?.obj("reddit_video")
            ?: (postData.arr("crosspost_parent_list")?.list?.firstOrNull() as? JsonVal.Obj)
                ?.obj("secure_media")?.obj("reddit_video")

        val options = mutableListOf<MediaQualityOption>()
        val fallbackUrl = redditVideo?.str("fallback_url")?.replace("&amp;", "&").orEmpty()
        if (fallbackUrl.startsWith("http")) {
            val audioCandidate = fallbackUrl.replace(Regex("""DASH_\d+(\.mp4)?"""), "DASH_AUDIO_128.mp4")
            val height = redditVideo?.num("height")?.toInt() ?: 720
            options.add(
                MediaQualityOption(
                    id = "reddit_mp4",
                    label = "MP4 Video · ${height}p",
                    resolutionLabel = "${height}p",
                    formatType = MediaFormatType.MP4_VIDEO,
                    extension = "mp4",
                    mimeType = "video/mp4",
                    downloadUrl = fallbackUrl,
                    pairedAudioUrl = if (audioCandidate != fallbackUrl) audioCandidate else null,
                    noWatermark = true,
                )
            )
        } else {
            val imageUrl = postData.str("url_overridden_by_dest").orEmpty().ifBlank { postData.str("url").orEmpty() }
            if (imageUrl.endsWith(".jpg", true) || imageUrl.endsWith(".png", true) || imageUrl.endsWith(".webp", true)) {
                options.add(
                    MediaQualityOption(
                        id = "reddit_img",
                        label = "Original Image",
                        resolutionLabel = "IMG",
                        formatType = MediaFormatType.IMAGE,
                        extension = "jpg",
                        mimeType = "image/jpeg",
                        downloadUrl = imageUrl,
                        noWatermark = true,
                    )
                )
            }
        }

        if (options.isEmpty()) return null
        return ResolvedMediaInfo(
            title = title,
            author = author,
            platform = MediaPlatform.REDDIT,
            sourceUrl = sourceUrl,
            thumbnailUrl = thumb,
            options = options,
        )
    }

    fun parseStreamableJson(json: String, sourceUrl: String): ResolvedMediaInfo? {
        val root = parseJsonObject(json) ?: return null
        val title = root.str("title").orEmpty().ifBlank { "Streamable Video" }
        val thumb = root.str("thumbnail_url").orEmpty().let { if (it.startsWith("//")) "https:$it" else it }
        val files = root.obj("files") ?: return null

        val options = mutableListOf<MediaQualityOption>()
        listOf("mp4" to "MP4 HD", "mp4-mobile" to "MP4 Mobile").forEach { (key, label) ->
            val f = files.obj(key) ?: return@forEach
            val u = f.str("url").orEmpty().let { if (it.startsWith("//")) "https:$it" else it }
            if (u.startsWith("http")) {
                options.add(
                    MediaQualityOption(
                        id = "streamable_$key",
                        label = label,
                        resolutionLabel = if (key == "mp4") "HD" else "SD",
                        formatType = MediaFormatType.MP4_VIDEO,
                        extension = "mp4",
                        mimeType = "video/mp4",
                        downloadUrl = u,
                        sizeBytes = f.num("size")?.toLong() ?: 0L,
                        noWatermark = true,
                    )
                )
            }
        }

        if (options.isEmpty()) return null
        return ResolvedMediaInfo(
            title = title,
            platform = MediaPlatform.STREAMABLE,
            sourceUrl = sourceUrl,
            thumbnailUrl = thumb,
            options = options,
        )
    }

    fun parseVimeoConfigJson(json: String, sourceUrl: String): ResolvedMediaInfo? {
        val root = parseJsonObject(json) ?: return null
        val title = root.obj("video")?.str("title").orEmpty().ifBlank { "Vimeo Video" }
        val duration = root.obj("video")?.num("duration")?.toInt() ?: 0
        val thumb = root.obj("video")?.obj("thumbs")?.str("base").orEmpty()
        val progressive = root.obj("request")?.obj("files")?.arr("progressive")?.list.orEmpty()

        val options = progressive.mapNotNull { it as? JsonVal.Obj }
            .sortedByDescending { it.num("height") ?: 0.0 }
            .mapIndexedNotNull { idx, item ->
                val url = item.str("url").orEmpty()
                if (!url.startsWith("http")) return@mapIndexedNotNull null
                val quality = item.str("quality").orEmpty().ifBlank { "MP4" }
                MediaQualityOption(
                    id = "vimeo_$idx",
                    label = "MP4 Video · $quality",
                    resolutionLabel = quality,
                    formatType = MediaFormatType.MP4_VIDEO,
                    extension = "mp4",
                    mimeType = "video/mp4",
                    downloadUrl = url,
                    noWatermark = true,
                )
            }

        if (options.isEmpty()) return null
        return ResolvedMediaInfo(
            title = title,
            platform = MediaPlatform.VIMEO,
            sourceUrl = sourceUrl,
            thumbnailUrl = thumb,
            durationSeconds = duration,
            options = options,
        )
    }

    fun parseSocialHtml(html: String, sourceUrl: String, platform: MediaPlatform): ResolvedMediaInfo? {
        val title = extractOgMeta(html, "og:title")?.ifBlank { null }
            ?: "${platform.displayName} Media"
        val thumb = extractOgMeta(html, "og:image").orEmpty()

        val options = mutableListOf<MediaQualityOption>()
        val seenUrls = mutableSetOf<String>()

        fun addVideo(raw: String?, label: String, res: String) {
            val cleaned = cleanEscapedUrl(raw) ?: return
            if (!cleaned.startsWith("http") || cleaned.contains(".m3u8")) return
            if (seenUrls.add(cleaned)) {
                options.add(
                    MediaQualityOption(
                        id = "${platform.name.lowercase(Locale.US)}_${options.size}",
                        label = label,
                        resolutionLabel = res,
                        formatType = MediaFormatType.MP4_VIDEO,
                        extension = "mp4",
                        mimeType = "video/mp4",
                        downloadUrl = cleaned,
                        noWatermark = true,
                    )
                )
            }
        }

        // Facebook & Instagram & TikTok & Threads & Pinterest patterns
        val hdPatterns = listOf(
            Regex(""""browser_native_hd_url"\s*:\s*"([^"]+)""""),
            Regex(""""playable_url_quality_hd"\s*:\s*"([^"]+)""""),
            Regex(""""hd_src_no_ratelimit"\s*:\s*"([^"]+)""""),
            Regex(""""hd_src"\s*:\s*"([^"]+)""""),
            Regex(""""video_url"\s*:\s*"([^"]+)""""),
            Regex(""""video_versions"\s*:\s*\[\s*\{[^}]*"url"\s*:\s*"([^"]+)""""),
            Regex(""""playAddr"\s*:\s*"([^"]+)""""),
            Regex(""""downloadAddr"\s*:\s*"([^"]+)""""),
            Regex("""https://v\d*\.pinimg\.com/videos/[^"'\s\\]+\.mp4"""),
        )
        for (re in hdPatterns) {
            re.findAll(html).forEach { m ->
                val raw = m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: m.value
                addVideo(raw, "MP4 HD (No Watermark)", "HD")
            }
        }

        val sdPatterns = listOf(
            Regex(""""browser_native_sd_url"\s*:\s*"([^"]+)""""),
            Regex(""""playable_url"\s*:\s*"([^"]+)""""),
            Regex(""""sd_src"\s*:\s*"([^"]+)""""),
        )
        for (re in sdPatterns) {
            re.findAll(html).forEach { m ->
                val raw = m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: m.value
                addVideo(raw, "MP4 Standard (No Watermark)", "SD")
            }
        }

        listOf("og:video:secure_url", "og:video:url", "og:video").forEach { prop ->
            extractOgMeta(html, prop)?.let { addVideo(it, "MP4 Video (No Watermark)", "MP4") }
        }

        // Pinterest or Instagram original image fallback
        if (options.isEmpty() && (platform == MediaPlatform.PINTEREST || platform == MediaPlatform.INSTAGRAM)) {
            val origPin = Regex("""https://i\.pinimg\.com/(?:originals|736x)/[^"'\s\\]+\.(?:jpg|jpeg|png|webp)""", RegexOption.IGNORE_CASE)
                .find(html)?.value
            val imgUrl = cleanEscapedUrl(origPin ?: thumb)
            if (imgUrl != null && imgUrl.startsWith("http")) {
                options.add(
                    MediaQualityOption(
                        id = "${platform.name.lowercase(Locale.US)}_img",
                        label = "Original Image (HD)",
                        resolutionLabel = "HD",
                        formatType = MediaFormatType.IMAGE,
                        extension = if (imgUrl.contains(".png", true)) "png" else "jpg",
                        mimeType = if (imgUrl.contains(".png", true)) "image/png" else "image/jpeg",
                        downloadUrl = imgUrl,
                        noWatermark = true,
                    )
                )
            }
        }

        if (options.isEmpty()) return null
        return ResolvedMediaInfo(
            title = title,
            platform = platform,
            sourceUrl = sourceUrl,
            thumbnailUrl = cleanEscapedUrl(thumb).orEmpty(),
            options = options,
        )
    }

    fun parseBridgeMediaJson(json: String, sourceUrl: String): ResolvedMediaInfo? {
        val root = parseJsonObject(json) ?: return null
        if (root.str("error") != null || root.bool("empty") == true) return null

        val ytPayload = root.obj("ytPlayerResponse")
        if (ytPayload != null) {
            parseYouTubePlayerObject(ytPayload, sourceUrl)?.let { return it }
        }

        val platform = detectPlatform(sourceUrl)
        val title = root.str("title").orEmpty().trim().ifBlank { "${platform.displayName} Media" }
        val thumb = root.str("thumbnailUrl").orEmpty().trim()
        val candidates = root.arr("candidates")?.list.orEmpty()

        val options = mutableListOf<MediaQualityOption>()
        candidates.forEachIndexed { idx, item ->
            val obj = item as? JsonVal.Obj ?: return@forEachIndexed
            val url = obj.str("url").orEmpty().trim()
            if (!url.startsWith("http")) return@forEachIndexed
            val label = obj.str("label").orEmpty().ifBlank { "MP4 Video" }
            val type = obj.str("type").orEmpty()
            val isImage = type == "image"
            options.add(
                MediaQualityOption(
                    id = "bridge_$idx",
                    label = label,
                    resolutionLabel = if (isImage) "IMG" else if (label.contains("HD", true)) "HD" else "MP4",
                    formatType = if (isImage) MediaFormatType.IMAGE else MediaFormatType.MP4_VIDEO,
                    extension = if (isImage) "jpg" else "mp4",
                    mimeType = if (isImage) "image/jpeg" else "video/mp4",
                    downloadUrl = url,
                    noWatermark = true,
                )
            )
        }

        if (options.isEmpty()) return null
        return ResolvedMediaInfo(
            title = title,
            platform = platform,
            sourceUrl = sourceUrl,
            thumbnailUrl = thumb,
            options = options,
        )
    }

    fun extractBridgeError(json: String): String? =
        parseJsonObject(json)?.str("error")?.trim()?.ifBlank { null }

    fun isBridgeEmpty(json: String): Boolean =
        parseJsonObject(json)?.bool("empty") == true

    private fun extractOgMeta(html: String, property: String): String? {
        val escaped = Regex.escape(property)
        val re1 = Regex("""<meta[^>]+property=["']$escaped["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val re2 = Regex("""<meta[^>]+content=["']([^"']+)["'][^>]+property=["']$escaped["']""", RegexOption.IGNORE_CASE)
        return (re1.find(html) ?: re2.find(html))?.groupValues?.getOrNull(1)?.replace("&amp;", "&")?.trim()
    }

    private fun cleanEscapedUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return raw.trim()
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003D", "=", ignoreCase = true)
            .replace("\\u0025", "%", ignoreCase = true)
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    private fun parseResolutionNumber(label: String): Int =
        Regex("""(\d+)""").find(label)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

    private fun parseJsonObject(jsonString: String): JsonVal.Obj? =
        runCatching {
            val reader = JsonReader.of(Buffer().writeUtf8(jsonString)).apply { isLenient = true }
            readValue(reader) as? JsonVal.Obj
        }.getOrNull()

    private fun parseJsonArray(jsonString: String): JsonVal.Arr? =
        runCatching {
            val reader = JsonReader.of(Buffer().writeUtf8(jsonString)).apply { isLenient = true }
            readValue(reader) as? JsonVal.Arr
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
