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
        """https?://(?:[\w\-]+\.)?(?:youtube\.com|youtu\.be|music\.youtube\.com|tiktok\.com|facebook\.com|fb\.watch|fb\.com|instagram\.com|instagr\.am|ddinstagram\.com|kkinstagram\.com|pinterest\.[a-z.]+|pin\.it|x\.com|twitter\.com|fxtwitter\.com|vxtwitter\.com|fixupx\.com|reddit\.com|redd\.it|v\.redd\.it|threads\.net|threads\.com|vimeo\.com|streamable\.com)/[^\s"'<>]+""",
        RegexOption.IGNORE_CASE,
    )

    private val directMediaFileRegex = Regex(
        """https?://[^\s"'<>]+\.(?:mp4|m4v|webm|mov|m4a|mp3)(?:\?[^\s"'<>]*)?""",
        RegexOption.IGNORE_CASE,
    )

    private val ytIdRegex = Regex(
        """(?:[?&]v=|/shorts/|/live/|/embed/|youtu\.be/)([A-Za-z0-9_-]{11})""",
    )

    private val xStatusRegex = Regex(
        """https?://(?:www\.|mobile\.)?(?:x\.com|twitter\.com|fxtwitter\.com|vxtwitter\.com|fixupx\.com)/([^/]+)/status/(\d+)""",
        RegexOption.IGNORE_CASE,
    )

    private val igShortcodeRegex = Regex(
        """(?:instagram\.com|ddinstagram\.com|kkinstagram\.com)/(?:[^/]+/)?(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)""",
        RegexOption.IGNORE_CASE,
    )

    private val fbVideoIdRegex = Regex(
        """(?:/reel/|/videos/(?:[^/?#]+/)?|[?&]v=|[?&]story_fbid=)(\d{6,})""",
        RegexOption.IGNORE_CASE,
    )

    private val bareMediaHostRegex = Regex(
        """(?:^|[\s"'<])((?:[\w\-]+\.)?(?:youtube\.com|youtu\.be|music\.youtube\.com|tiktok\.com|facebook\.com|fb\.watch|fb\.com|instagram\.com|instagr\.am|ddinstagram\.com|kkinstagram\.com|pinterest\.[a-z.]+|pin\.it|x\.com|twitter\.com|fxtwitter\.com|vxtwitter\.com|fixupx\.com|reddit\.com|redd\.it|v\.redd\.it|threads\.net|threads\.com|vimeo\.com|streamable\.com)/[^\s"'<>]+)""",
        RegexOption.IGNORE_CASE,
    )

    fun extractMediaUrl(rawInput: String): String? {
        val trimmed = rawInput.trim()
        val match = mediaUrlRegex.find(trimmed) ?: directMediaFileRegex.find(trimmed)
        val raw = if (match != null) {
            match.value
        } else {
            val bare = bareMediaHostRegex.find(trimmed)?.groupValues?.getOrNull(1) ?: return null
            "https://$bare"
        }
        val cleaned = raw.trimEnd('.', ',', ')', ']', '"', '\'', '>')
        // Avoid capturing AI share links meant for AI-to-PDF
        if (cleaned.contains("/i/grok/share/", ignoreCase = true)) return null
        if (cleaned.contains("chatgpt.com/share", ignoreCase = true)) return null
        if (cleaned.contains("claude.ai/share", ignoreCase = true)) return null
        return cleaned
    }

    fun detectPlatform(url: String): MediaPlatform {
        val lower = url.lowercase(Locale.US)
        return when {
            lower.contains("youtube.com") || lower.contains("youtu.be") -> MediaPlatform.YOUTUBE
            lower.contains("tiktok.com") -> MediaPlatform.TIKTOK
            lower.contains("facebook.com") || lower.contains("fb.watch") || lower.contains("fb.com") -> MediaPlatform.FACEBOOK
            lower.contains("instagram.com") || lower.contains("instagr.am") ||
                lower.contains("ddinstagram.com") || lower.contains("kkinstagram.com") -> MediaPlatform.INSTAGRAM
            lower.contains("pinterest.") || lower.contains("pin.it") -> MediaPlatform.PINTEREST
            lower.contains("x.com") || lower.contains("twitter.com") ||
                lower.contains("fxtwitter.com") || lower.contains("vxtwitter.com") || lower.contains("fixupx.com") -> MediaPlatform.TWITTER_X
            lower.contains("reddit.com") || lower.contains("redd.it") || lower.contains("v.redd.it") -> MediaPlatform.REDDIT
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

    fun extractFacebookVideoId(url: String): String? =
        fbVideoIdRegex.find(url)?.groupValues?.getOrNull(1)

    fun hasYouTubeSignatureCipher(json: String): Boolean =
        json.contains("signatureCipher", ignoreCase = true) || json.contains("\"cipher\"", ignoreCase = true)

    fun parseYouTubePlayerJson(
        json: String,
        sourceUrl: String,
        clientUserAgent: String? = null,
        clientReferer: String? = null,
        cipherOps: List<YouTubeCipherSolver.CipherOp>? = null,
    ): ResolvedMediaInfo? {
        val root = parseJsonObject(json) ?: return null
        return parseYouTubePlayerObject(root, sourceUrl, clientUserAgent, clientReferer, cipherOps)
    }

    private fun extractGoogleVideoClen(url: String): Long =
        Regex("""[?&]clen=(\d+)""").find(url)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L

    private fun resolveYouTubeFormatUrl(
        fmt: JsonVal.Obj,
        cipherOps: List<YouTubeCipherSolver.CipherOp>?,
    ): String? {
        fmt.str("url")?.takeIf { it.startsWith("http") }?.let { return it }
        val cipherStr = fmt.str("signatureCipher")?.takeIf { it.isNotBlank() }
            ?: fmt.str("cipher")?.takeIf { it.isNotBlank() }
            ?: return null
        val ops = cipherOps ?: return null
        return YouTubeCipherSolver.decipherSignatureCipherUrl(cipherStr, ops)
    }

    private fun parseYouTubePlayerObject(
        root: JsonVal.Obj,
        sourceUrl: String,
        clientUserAgent: String? = null,
        clientReferer: String? = null,
        cipherOps: List<YouTubeCipherSolver.CipherOp>? = null,
    ): ResolvedMediaInfo? {
        val status = root.obj("playabilityStatus")?.str("status").orEmpty()
        if (status.equals("LOGIN_REQUIRED", ignoreCase = true) ||
            status.equals("ERROR", ignoreCase = true) ||
            status.equals("UNPLAYABLE", ignoreCase = true)
        ) {
            return null
        }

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
            val directUrl = resolveYouTubeFormatUrl(fmt, cipherOps) ?: continue
            val mime = fmt.str("mimeType").orEmpty()
            if (!mime.startsWith("video/mp4")) continue
            val height = fmt.num("height")?.toInt() ?: 0
            val qLabel = fmt.str("qualityLabel").orEmpty().ifBlank { if (height > 0) "${height}p" else "MP4" }
            val size = fmt.str("contentLength")?.toLongOrNull() ?: extractGoogleVideoClen(directUrl)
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
                        customUserAgent = clientUserAgent,
                        customReferer = clientReferer,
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
            val directUrl = resolveYouTubeFormatUrl(fmt, cipherOps) ?: continue
            val mime = fmt.str("mimeType").orEmpty()
            if (mime.startsWith("audio/mp4")) {
                val bitrate = fmt.num("bitrate") ?: 0.0
                val size = fmt.str("contentLength")?.toLongOrNull() ?: extractGoogleVideoClen(directUrl)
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
                            customUserAgent = clientUserAgent,
                            customReferer = clientReferer,
                        )
                    )
                }
            }
        }

        // 3. Adaptive H.264 MP4 video streams paired with AAC audio (for 1080p / 720p / 480p muxing)
        if (bestAudioUrl != null) {
            val adaptiveVideos = adaptive.mapNotNull { it as? JsonVal.Obj }
                .mapNotNull { fmt ->
                    val mime = fmt.str("mimeType").orEmpty()
                    if (!mime.startsWith("video/mp4") || !mime.contains("avc1", ignoreCase = true)) return@mapNotNull null
                    val vUrl = resolveYouTubeFormatUrl(fmt, cipherOps) ?: return@mapNotNull null
                    fmt to vUrl
                }
                .sortedByDescending { (fmt, _) -> fmt.num("height") ?: 0.0 }

            for ((fmt, vUrl) in adaptiveVideos) {
                val height = fmt.num("height")?.toInt() ?: continue
                if (height < 240) continue
                val qLabel = fmt.str("qualityLabel").orEmpty().ifBlank { "${height}p" }
                val id = "yt_hd_${height}p"
                if (options.any { it.resolutionLabel == qLabel }) continue
                if (seenIds.add(id)) {
                    val vSize = fmt.str("contentLength")?.toLongOrNull() ?: extractGoogleVideoClen(vUrl)
                    options.add(
                        MediaQualityOption(
                            id = id,
                            label = "MP4 Video · $qLabel",
                            resolutionLabel = qLabel,
                            formatType = MediaFormatType.MP4_VIDEO,
                            extension = "mp4",
                            mimeType = "video/mp4",
                            downloadUrl = vUrl,
                            pairedAudioUrl = bestAudioUrl,
                            sizeBytes = if (vSize > 0) vSize + bestAudioSize else 0L,
                            noWatermark = true,
                            customUserAgent = clientUserAgent,
                            customReferer = clientReferer,
                        )
                    )
                }
            }
        }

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

    fun parseCobaltJson(json: String, sourceUrl: String): ResolvedMediaInfo? {
        val root = parseJsonObject(json) ?: return null
        val status = root.str("status").orEmpty().lowercase(Locale.US)
        if (status == "error") return null
        val platform = detectPlatform(sourceUrl)
        val options = mutableListOf<MediaQualityOption>()

        val directUrl = root.str("url")?.takeIf { it.startsWith("http") }
        val filename = root.str("filename").orEmpty()
        if ((status == "tunnel" || status == "redirect" || status == "stream") && directUrl != null) {
            val isAudio = filename.endsWith(".m4a", true) || filename.endsWith(".mp3", true)
            options.add(
                MediaQualityOption(
                    id = "cobalt_main",
                    label = if (isAudio) "Audio" else "MP4 Video (No Watermark)",
                    resolutionLabel = if (isAudio) "AUDIO" else "HD",
                    formatType = if (isAudio) MediaFormatType.AUDIO else MediaFormatType.MP4_VIDEO,
                    extension = when {
                        filename.endsWith(".mp3", true) -> "mp3"
                        filename.endsWith(".m4a", true) -> "m4a"
                        else -> "mp4"
                    },
                    mimeType = when {
                        filename.endsWith(".mp3", true) -> "audio/mpeg"
                        filename.endsWith(".m4a", true) -> "audio/mp4"
                        else -> "video/mp4"
                    },
                    downloadUrl = directUrl,
                    noWatermark = true,
                )
            )
        } else if (status == "picker") {
            val picker = root.arr("picker")?.list.orEmpty().mapNotNull { it as? JsonVal.Obj }
            picker.forEachIndexed { idx, p ->
                val pUrl = p.str("url")?.takeIf { it.startsWith("http") } ?: return@forEachIndexed
                val pType = p.str("type").orEmpty().lowercase(Locale.US)
                if (pType == "video" || pType.isBlank()) {
                    options.add(
                        MediaQualityOption(
                            id = "cobalt_pick_$idx",
                            label = "MP4 Video ${idx + 1}",
                            resolutionLabel = "HD",
                            formatType = MediaFormatType.MP4_VIDEO,
                            extension = "mp4",
                            mimeType = "video/mp4",
                            downloadUrl = pUrl,
                            noWatermark = true,
                        )
                    )
                }
            }
            val pickerAudio = root.str("audio")?.takeIf { it.startsWith("http") }
            if (pickerAudio != null) {
                options.add(
                    MediaQualityOption(
                        id = "cobalt_audio",
                        label = "Audio",
                        resolutionLabel = "AUDIO",
                        formatType = MediaFormatType.AUDIO,
                        extension = "m4a",
                        mimeType = "audio/mp4",
                        downloadUrl = pickerAudio,
                        noWatermark = true,
                    )
                )
            }
        }

        if (options.isEmpty()) return null
        val cleanTitle = filename.substringBeforeLast(".").replace("_", " ").trim()
            .ifBlank { "${platform.displayName} Video" }
        return ResolvedMediaInfo(
            title = cleanTitle,
            platform = platform,
            sourceUrl = sourceUrl,
            options = options,
        )
    }

    fun parsePipedJson(json: String, sourceUrl: String): ResolvedMediaInfo? {
        val root = parseJsonObject(json) ?: return null
        if (root.str("error") != null) return null
        val title = root.str("title").orEmpty().trim().ifBlank { "YouTube Video" }
        val author = root.str("uploader").orEmpty().trim()
        val duration = root.num("duration")?.toInt() ?: 0
        val thumb = root.str("thumbnailUrl").orEmpty().trim()

        val audioStreams = root.arr("audioStreams")?.list.orEmpty()
            .mapNotNull { it as? JsonVal.Obj }
            .filter { s ->
                val url = s.str("url").orEmpty()
                val mime = s.str("mimeType").orEmpty()
                url.startsWith("http") && (mime.contains("mp4", true) || mime.contains("m4a", true) || s.str("format").equals("M4A", true))
            }
            .sortedByDescending { it.num("bitrate") ?: 0.0 }

        val bestAudio = audioStreams.firstOrNull()
        val bestAudioUrl = bestAudio?.str("url")?.takeIf { it.startsWith("http") }
        val bestAudioSize = bestAudio?.num("contentLength")?.toLong() ?: 0L

        val options = mutableListOf<MediaQualityOption>()
        val seenIds = mutableSetOf<String>()

        val videoStreams = root.arr("videoStreams")?.list.orEmpty()
            .mapNotNull { it as? JsonVal.Obj }
            .filter { s ->
                val url = s.str("url").orEmpty()
                val mime = s.str("mimeType").orEmpty()
                val videoOnly = s.bool("videoOnly") == true
                val codec = s.str("codec").orEmpty()
                url.startsWith("http") && mime.contains("mp4", true) && (!videoOnly || codec.contains("avc", true) || codec.isBlank())
            }
            .sortedByDescending { parseResolutionNumber(it.str("quality").orEmpty()) }

        for (v in videoStreams) {
            val vUrl = v.str("url") ?: continue
            val qLabel = v.str("quality").orEmpty().ifBlank { "MP4" }
            val videoOnly = v.bool("videoOnly") == true
            if (videoOnly && bestAudioUrl == null) continue
            val height = parseResolutionNumber(qLabel)
            if (height in 1..239) continue
            val id = if (videoOnly) "yt_piped_hd_$qLabel" else "yt_piped_prog_$qLabel"
            if (seenIds.add(id) && options.none { it.resolutionLabel == qLabel }) {
                val vSize = v.num("contentLength")?.toLong() ?: 0L
                options.add(
                    MediaQualityOption(
                        id = id,
                        label = "MP4 Video · $qLabel",
                        resolutionLabel = qLabel,
                        formatType = MediaFormatType.MP4_VIDEO,
                        extension = "mp4",
                        mimeType = "video/mp4",
                        downloadUrl = vUrl,
                        pairedAudioUrl = if (videoOnly) bestAudioUrl else null,
                        sizeBytes = if (vSize > 0) vSize + (if (videoOnly) bestAudioSize else 0L) else 0L,
                        noWatermark = true,
                    )
                )
            }
        }

        audioStreams.take(2).forEachIndexed { idx, a ->
            val aUrl = a.str("url") ?: return@forEachIndexed
            val kbps = ((a.num("bitrate") ?: 128000.0) / 1000.0).toInt().coerceAtLeast(64)
            options.add(
                MediaQualityOption(
                    id = "yt_piped_audio_$idx",
                    label = "Audio (M4A) · ${kbps}kbps",
                    resolutionLabel = "${kbps}kbps",
                    formatType = MediaFormatType.AUDIO,
                    extension = "m4a",
                    mimeType = "audio/mp4",
                    downloadUrl = aUrl,
                    sizeBytes = a.num("contentLength")?.toLong() ?: 0L,
                    noWatermark = true,
                )
            )
        }

        if (options.isEmpty()) return null
        return ResolvedMediaInfo(
            title = title,
            author = author,
            platform = MediaPlatform.YOUTUBE,
            sourceUrl = sourceUrl,
            thumbnailUrl = thumb,
            durationSeconds = duration,
            options = options,
        )
    }

    fun parseInvidiousJson(
        json: String,
        sourceUrl: String,
        instanceOrigin: String = "",
        videoId: String = "",
        preferLocalProxy: Boolean = false,
    ): ResolvedMediaInfo? {
        val root = parseJsonObject(json) ?: return null
        if (root.str("error") != null) return null
        val title = root.str("title").orEmpty().trim().ifBlank { "YouTube Video" }
        val author = root.str("author").orEmpty().trim()
        val duration = root.num("lengthSeconds")?.toInt() ?: 0
        val thumb = (root.arr("videoThumbnails")?.list?.firstOrNull() as? JsonVal.Obj)
            ?.str("url").orEmpty()

        fun resolveStreamUrl(obj: JsonVal.Obj): String? {
            val itag = obj.str("itag").orEmpty().trim()
            if (preferLocalProxy && instanceOrigin.isNotBlank() && videoId.isNotBlank() && itag.isNotBlank()) {
                return "${instanceOrigin.trimEnd('/')}/latest_version?id=$videoId&itag=$itag&local=true"
            }
            val raw = obj.str("url").orEmpty().trim()
            if (raw.startsWith("http")) return raw
            if (raw.startsWith("/") && instanceOrigin.isNotBlank()) {
                return "${instanceOrigin.trimEnd('/')}$raw"
            }
            if (instanceOrigin.isNotBlank() && videoId.isNotBlank() && itag.isNotBlank()) {
                return "${instanceOrigin.trimEnd('/')}/latest_version?id=$videoId&itag=$itag&local=true"
            }
            return null
        }

        val options = mutableListOf<MediaQualityOption>()
        val seenIds = mutableSetOf<String>()

        // 1. Progressive MP4 formatStreams
        val formatStreams = root.arr("formatStreams")?.list.orEmpty().mapNotNull { it as? JsonVal.Obj }
        for (fmt in formatStreams) {
            val type = fmt.str("type").orEmpty()
            val container = fmt.str("container").orEmpty()
            if (!type.contains("mp4", true) && !container.equals("mp4", true)) continue
            val u = resolveStreamUrl(fmt) ?: continue
            val qLabel = fmt.str("qualityLabel").orEmpty().ifBlank { fmt.str("quality").orEmpty() }.ifBlank { "MP4" }
            val id = "yt_inv_prog_$qLabel"
            if (seenIds.add(id)) {
                options.add(
                    MediaQualityOption(
                        id = id,
                        label = "MP4 Video · $qLabel",
                        resolutionLabel = qLabel,
                        formatType = MediaFormatType.MP4_VIDEO,
                        extension = "mp4",
                        mimeType = "video/mp4",
                        downloadUrl = u,
                        noWatermark = true,
                    )
                )
            }
        }

        // 2. Adaptive audio & H.264 video
        val adaptive = root.arr("adaptiveFormats")?.list.orEmpty().mapNotNull { it as? JsonVal.Obj }
        val audioList = adaptive.filter { fmt ->
            val type = fmt.str("type").orEmpty()
            type.startsWith("audio/mp4", true) && resolveStreamUrl(fmt) != null
        }.sortedByDescending { it.str("bitrate")?.toDoubleOrNull() ?: it.num("bitrate") ?: 0.0 }

        val bestAudio = audioList.firstOrNull()
        val bestAudioUrl = bestAudio?.let(::resolveStreamUrl)
        val bestAudioSize = bestAudio?.str("clen")?.toLongOrNull() ?: 0L

        if (bestAudioUrl != null) {
            val adaptiveVideos = adaptive.filter { fmt ->
                val type = fmt.str("type").orEmpty()
                type.startsWith("video/mp4", true) &&
                    (type.contains("avc1", true) || fmt.str("encoding").orEmpty().contains("h264", true)) &&
                    resolveStreamUrl(fmt) != null
            }.sortedByDescending { parseResolutionNumber(it.str("qualityLabel").orEmpty()) }

            for (v in adaptiveVideos) {
                val qLabel = v.str("qualityLabel").orEmpty().ifBlank { continue }
                val height = parseResolutionNumber(qLabel)
                if (height < 240) continue
                if (options.any { it.resolutionLabel == qLabel }) continue
                val id = "yt_inv_hd_$qLabel"
                val vUrl = resolveStreamUrl(v) ?: continue
                if (seenIds.add(id)) {
                    val vSize = v.str("clen")?.toLongOrNull() ?: 0L
                    options.add(
                        MediaQualityOption(
                            id = id,
                            label = "MP4 Video · $qLabel",
                            resolutionLabel = qLabel,
                            formatType = MediaFormatType.MP4_VIDEO,
                            extension = "mp4",
                            mimeType = "video/mp4",
                            downloadUrl = vUrl,
                            pairedAudioUrl = bestAudioUrl,
                            sizeBytes = if (vSize > 0) vSize + bestAudioSize else 0L,
                            noWatermark = true,
                        )
                    )
                }
            }
        }

        audioList.take(2).forEachIndexed { idx, a ->
            val aUrl = resolveStreamUrl(a) ?: return@forEachIndexed
            val bitrate = a.str("bitrate")?.toDoubleOrNull() ?: a.num("bitrate") ?: 128000.0
            val kbps = (bitrate / 1000.0).toInt().coerceAtLeast(64)
            options.add(
                MediaQualityOption(
                    id = "yt_inv_audio_$idx",
                    label = "Audio (M4A) · ${kbps}kbps",
                    resolutionLabel = "${kbps}kbps",
                    formatType = MediaFormatType.AUDIO,
                    extension = "m4a",
                    mimeType = "audio/mp4",
                    downloadUrl = aUrl,
                    sizeBytes = a.str("clen")?.toLongOrNull() ?: 0L,
                    noWatermark = true,
                )
            )
        }

        if (options.isEmpty()) return null
        val videos = options.filter { it.formatType == MediaFormatType.MP4_VIDEO }
            .sortedByDescending { parseResolutionNumber(it.resolutionLabel) }
        val audios = options.filter { it.formatType == MediaFormatType.AUDIO }
        return ResolvedMediaInfo(
            title = title,
            author = author,
            platform = MediaPlatform.YOUTUBE,
            sourceUrl = sourceUrl,
            thumbnailUrl = thumb,
            durationSeconds = duration,
            options = videos + audios,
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

        fun refererFor(u: String): String =
            if (u.contains("tikwm.com", ignoreCase = true)) "https://www.tikwm.com/" else "https://www.tiktok.com/"

        val title = data.str("title").orEmpty().trim().ifBlank { "TikTok Video" }
        val author = data.obj("author")?.str("nickname").orEmpty().trim()
        val thumb = absUrl(data.str("cover").orEmpty().ifBlank { data.str("origin_cover") })
        val duration = data.num("duration")?.toInt() ?: 0

        val options = mutableListOf<MediaQualityOption>()
        val hdUrl = absUrl(data.str("hdplay"))
        val sdUrl = absUrl(data.str("play"))
        val musicUrl = absUrl(data.str("music").orEmpty().ifBlank { data.obj("music_info")?.str("play") })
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
                    customReferer = refererFor(hdUrl),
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
                    customReferer = refererFor(sdUrl),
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
                    customReferer = refererFor(musicUrl),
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

    fun parseTikTokRehydrationHtml(html: String, sourceUrl: String): ResolvedMediaInfo? {
        val scriptRegex = Regex(
            """<script[^>]*id=["']__UNIVERSAL_DATA_FOR_REHYDRATION__["'][^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val match = scriptRegex.find(html)
        if (match != null) {
            val rawJson = match.groupValues[1].trim()
            if (rawJson.isNotEmpty()) {
                val root = parseJsonObject(rawJson)
                val defaultScope = root?.obj("__DEFAULT_SCOPE__")
                val itemStruct = defaultScope?.obj("webapp.video-detail")?.obj("itemInfo")?.obj("itemStruct")
                if (itemStruct != null) {
                    val title = itemStruct.str("desc").orEmpty().trim().ifBlank { "TikTok Video" }
                    val author = itemStruct.obj("author")?.str("nickname").orEmpty()
                    val video = itemStruct.obj("video")
                    val thumb = cleanEscapedUrl(video?.str("cover")).orEmpty()
                    val duration = video?.num("duration")?.toInt() ?: 0
                    val options = mutableListOf<MediaQualityOption>()
                    val seen = mutableSetOf<String>()

                    val bitrateInfo = video?.arr("bitrateInfo")?.list.orEmpty()
                        .mapNotNull { it as? JsonVal.Obj }
                        .sortedByDescending { it.num("Bitrate") ?: 0.0 }
                    for ((idx, br) in bitrateInfo.withIndex()) {
                        val playAddr = br.obj("PlayAddr") ?: continue
                        val url = (playAddr.arr("UrlList")?.list?.firstOrNull() as? JsonVal.Str)?.value
                            ?.let(::cleanEscapedUrl) ?: continue
                        if (seen.add(url)) {
                            val quality = br.str("GearName").orEmpty().ifBlank { if (idx == 0) "HD" else "SD" }
                            options.add(
                                MediaQualityOption(
                                    id = "tt_rehyd_$idx",
                                    label = if (idx == 0) "MP4 HD (No Watermark)" else "MP4 $quality (No Watermark)",
                                    resolutionLabel = if (idx == 0) "HD" else "SD",
                                    formatType = MediaFormatType.MP4_VIDEO,
                                    extension = "mp4",
                                    mimeType = "video/mp4",
                                    downloadUrl = url,
                                    noWatermark = true,
                                    customReferer = "https://www.tiktok.com/",
                                )
                            )
                        }
                    }

                    val directPlay = cleanEscapedUrl(video?.str("playAddr"))
                    if (directPlay != null && seen.add(directPlay)) {
                        options.add(
                            MediaQualityOption(
                                id = "tt_rehyd_play",
                                label = "MP4 Video (No Watermark)",
                                resolutionLabel = "MP4",
                                formatType = MediaFormatType.MP4_VIDEO,
                                extension = "mp4",
                                mimeType = "video/mp4",
                                downloadUrl = directPlay,
                                noWatermark = true,
                                customReferer = "https://www.tiktok.com/",
                            )
                        )
                    }

                    val musicUrl = cleanEscapedUrl(itemStruct.obj("music")?.str("playUrl"))
                    if (musicUrl != null && seen.add(musicUrl)) {
                        options.add(
                            MediaQualityOption(
                                id = "tt_rehyd_mp3",
                                label = "Audio · MP3",
                                resolutionLabel = "MP3",
                                formatType = MediaFormatType.AUDIO,
                                extension = "mp3",
                                mimeType = "audio/mpeg",
                                downloadUrl = musicUrl,
                                noWatermark = true,
                                customReferer = "https://www.tiktok.com/",
                            )
                        )
                    }

                    val imagePost = itemStruct.obj("imagePost")?.arr("images")?.list.orEmpty()
                    imagePost.forEachIndexed { idx, imgItem ->
                        val imgUrl = (imgItem as? JsonVal.Obj)?.obj("imageURL")?.arr("urlList")?.list
                            ?.firstOrNull()?.let { (it as? JsonVal.Str)?.value }?.let(::cleanEscapedUrl)
                        if (imgUrl != null && seen.add(imgUrl)) {
                            options.add(
                                MediaQualityOption(
                                    id = "tt_rehyd_img_$idx",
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

                    if (options.isNotEmpty()) {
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
                }
            }
        }
        return parseSocialHtml(html, sourceUrl, MediaPlatform.TIKTOK)
    }

    fun parseFxTwitterJson(json: String, sourceUrl: String): ResolvedMediaInfo? {
        val root = parseJsonObject(json) ?: return null
        val tweet = root.obj("tweet")
        if (tweet == null) {
            // Support api.vxtwitter.com flat JSON response
            val extended = root.arr("media_extended")?.list.orEmpty().mapNotNull { it as? JsonVal.Obj }
            val mediaUrls = root.arr("mediaURLs")?.list.orEmpty().mapNotNull { (it as? JsonVal.Str)?.value }
            if (extended.isEmpty() && mediaUrls.isEmpty()) return null

            val title = root.str("text").orEmpty().trim().take(120).ifBlank { "X Post" }
            val author = root.str("user_name").orEmpty().ifBlank { root.str("user_screen_name").orEmpty() }
            val opts = mutableListOf<MediaQualityOption>()
            val seen = mutableSetOf<String>()
            var vxThumb = ""

            extended.forEachIndexed { idx, m ->
                val url = m.str("url").orEmpty().trim()
                val type = m.str("type").orEmpty().lowercase(Locale.US)
                if (vxThumb.isBlank()) vxThumb = m.str("thumbnail_url").orEmpty()
                if (url.startsWith("http") && seen.add(url)) {
                    val isVideo = type == "video" || type == "gif" || url.contains(".mp4", true)
                    opts.add(
                        MediaQualityOption(
                            id = "vx_media_$idx",
                            label = if (isVideo) "MP4 HD Video" else "Photo ${idx + 1} (Original)",
                            resolutionLabel = if (isVideo) "HD" else "JPG",
                            formatType = if (isVideo) MediaFormatType.MP4_VIDEO else MediaFormatType.IMAGE,
                            extension = if (isVideo) "mp4" else "jpg",
                            mimeType = if (isVideo) "video/mp4" else "image/jpeg",
                            downloadUrl = url,
                            noWatermark = true,
                        )
                    )
                }
            }
            if (opts.isEmpty()) {
                mediaUrls.forEachIndexed { idx, u ->
                    if (u.startsWith("http") && seen.add(u)) {
                        val isVideo = u.contains(".mp4", true)
                        opts.add(
                            MediaQualityOption(
                                id = "vx_url_$idx",
                                label = if (isVideo) "MP4 HD Video" else "Photo ${idx + 1}",
                                resolutionLabel = if (isVideo) "HD" else "JPG",
                                formatType = if (isVideo) MediaFormatType.MP4_VIDEO else MediaFormatType.IMAGE,
                                extension = if (isVideo) "mp4" else "jpg",
                                mimeType = if (isVideo) "video/mp4" else "image/jpeg",
                                downloadUrl = u,
                                noWatermark = true,
                            )
                        )
                    }
                }
            }
            if (opts.isEmpty()) return null
            return ResolvedMediaInfo(
                title = title,
                author = author,
                platform = MediaPlatform.TWITTER_X,
                sourceUrl = sourceUrl,
                thumbnailUrl = vxThumb,
                options = opts,
            )
        }

        val author = tweet.obj("author")?.str("name").orEmpty()
        val title = tweet.str("text").orEmpty().trim().take(120).ifBlank { "X Post" }
        val media = tweet.obj("media") ?: tweet.obj("quote")?.obj("media") ?: return null

        val options = mutableListOf<MediaQualityOption>()
        val seenUrls = mutableSetOf<String>()
        var thumb = ""

        val videos = media.arr("videos")?.list.orEmpty()
        videos.forEachIndexed { idx, vVal ->
            val vObj = vVal as? JsonVal.Obj ?: return@forEachIndexed
            if (thumb.isBlank()) thumb = vObj.str("thumbnail_url").orEmpty()
            // Pick highest-bitrate mp4 variant if available, else default url
            val variants = vObj.arr("variants")?.list.orEmpty()
                .mapNotNull { it as? JsonVal.Obj }
                .filter { it.str("content_type").orEmpty().contains("mp4", true) }
                .sortedByDescending { it.num("bitrate") ?: 0.0 }
            val bestVariantUrl = variants.firstOrNull()?.str("url")
            val url = bestVariantUrl ?: vObj.str("url").orEmpty()
            if (url.startsWith("http") && seenUrls.add(url)) {
                options.add(
                    MediaQualityOption(
                        id = "x_vid_$idx",
                        label = if (videos.size > 1) "MP4 HD Video ${idx + 1}" else "MP4 HD Video",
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
            if (url.startsWith("http") && seenUrls.add(url)) {
                options.add(
                    MediaQualityOption(
                        id = "x_img_$idx",
                        label = "Photo ${idx + 1} (Original)",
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

    fun extractRedditDashMpdUrl(json: String): String? {
        val rootArr = parseJsonArray(json) ?: return null
        val listing = rootArr.list.firstOrNull() as? JsonVal.Obj ?: return null
        val postData = (listing.obj("data")?.arr("children")?.list?.firstOrNull() as? JsonVal.Obj)
            ?.obj("data") ?: return null
        val redditVideo = postData.obj("secure_media")?.obj("reddit_video")
            ?: (postData.arr("crosspost_parent_list")?.list?.firstOrNull() as? JsonVal.Obj)
                ?.obj("secure_media")?.obj("reddit_video")
        return redditVideo?.str("dash_url")?.replace("&amp;", "&")?.takeIf { it.startsWith("http") }
    }

    fun extractRedditAudioCandidatesFromMpd(mpdXml: String, fallbackVideoUrl: String): List<String> {
        val baseDir = fallbackVideoUrl.substringBefore("?").substringBeforeLast("/")
        val audioRegex = Regex("""<BaseURL>([^<]*(?:AUDIO|audio)[^<]*\.mp4)</BaseURL>""", RegexOption.IGNORE_CASE)
        val fromMpd = audioRegex.findAll(mpdXml)
            .mapNotNull { m ->
                val filePart = m.groupValues[1].trim()
                if (filePart.startsWith("http")) filePart else "$baseDir/$filePart"
            }
            .toList()
        return (fromMpd + buildRedditAudioCandidateUrls(fallbackVideoUrl)).distinct()
    }

    fun buildRedditAudioCandidateUrls(fallbackVideoUrl: String): List<String> {
        val baseDir = fallbackVideoUrl.substringBefore("?").substringBeforeLast("/")
        val query = fallbackVideoUrl.substringAfter("?", "").let { if (it.isNotBlank()) "?$it" else "" }
        return listOf(
            "$baseDir/CMAF_AUDIO_128.mp4$query",
            "$baseDir/CMAF_AUDIO_64.mp4$query",
            "$baseDir/CMAF_audio.mp4$query",
            "$baseDir/DASH_AUDIO_128.mp4$query",
            "$baseDir/DASH_AUDIO_64.mp4$query",
            "$baseDir/DASH_audio.mp4$query",
            "$baseDir/audio$query",
        ).distinct()
    }

    fun parseRedditJson(
        json: String,
        sourceUrl: String,
        verifiedAudioUrl: String? = null,
    ): ResolvedMediaInfo? {
        val rootArr = parseJsonArray(json) ?: return null
        val listing = rootArr.list.firstOrNull() as? JsonVal.Obj ?: return null
        val postData = (listing.obj("data")?.arr("children")?.list?.firstOrNull() as? JsonVal.Obj)
            ?.obj("data") ?: return null

        val title = postData.str("title").orEmpty().ifBlank { "Reddit Media" }
        val author = postData.str("subreddit_name_prefixed").orEmpty()
        val thumb = postData.str("thumbnail").orEmpty().takeIf { it.startsWith("http") }.orEmpty()

        val redditVideo = postData.obj("secure_media")?.obj("reddit_video")
            ?: (postData.arr("crosspost_parent_list")?.list?.firstOrNull() as? JsonVal.Obj)
                ?.obj("secure_media")?.obj("reddit_video")

        val options = mutableListOf<MediaQualityOption>()
        val fallbackUrl = redditVideo?.str("fallback_url")?.replace("&amp;", "&").orEmpty()
        val isGif = redditVideo?.bool("is_gif") == true
        if (fallbackUrl.startsWith("http")) {
            val pairedAudio = if (isGif) {
                null
            } else {
                verifiedAudioUrl ?: buildRedditAudioCandidateUrls(fallbackUrl).firstOrNull()
            }
            val height = redditVideo?.num("height")?.toInt() ?: 720
            options.add(
                MediaQualityOption(
                    id = "reddit_mp4",
                    label = if (isGif) "MP4 Video (GIF · ${height}p)" else "MP4 Video · ${height}p",
                    resolutionLabel = "${height}p",
                    formatType = MediaFormatType.MP4_VIDEO,
                    extension = "mp4",
                    mimeType = "video/mp4",
                    downloadUrl = fallbackUrl,
                    pairedAudioUrl = pairedAudio,
                    noWatermark = true,
                    customReferer = "https://www.reddit.com/",
                )
            )
        } else {
            // Check Reddit gallery
            val mediaMeta = postData.obj("media_metadata")?.map.orEmpty()
            val galleryItems = postData.obj("gallery_data")?.arr("items")?.list.orEmpty()
            if (galleryItems.isNotEmpty() && mediaMeta.isNotEmpty()) {
                galleryItems.forEachIndexed { idx, gItem ->
                    val mediaId = (gItem as? JsonVal.Obj)?.str("media_id") ?: return@forEachIndexed
                    val metaObj = mediaMeta[mediaId] as? JsonVal.Obj ?: return@forEachIndexed
                    val imgUrl = metaObj.obj("s")?.str("u")?.replace("&amp;", "&").orEmpty()
                    if (imgUrl.startsWith("http")) {
                        options.add(
                            MediaQualityOption(
                                id = "reddit_gal_$idx",
                                label = "Gallery Image ${idx + 1}",
                                resolutionLabel = "IMG",
                                formatType = MediaFormatType.IMAGE,
                                extension = "jpg",
                                mimeType = "image/jpeg",
                                downloadUrl = imgUrl,
                                noWatermark = true,
                            )
                        )
                    }
                }
            }

            if (options.isEmpty()) {
                val imageUrl = postData.str("url_overridden_by_dest").orEmpty()
                    .ifBlank { postData.str("url").orEmpty() }
                    .replace("&amp;", "&")
                val previewImg = (postData.obj("preview")?.arr("images")?.list?.firstOrNull() as? JsonVal.Obj)
                    ?.obj("source")?.str("url")?.replace("&amp;", "&").orEmpty()
                val bestImg = listOf(imageUrl, previewImg).firstOrNull { u ->
                    u.startsWith("http") && (
                        u.contains(".jpg", true) || u.contains(".jpeg", true) ||
                            u.contains(".png", true) || u.contains(".webp", true) ||
                            u.contains("i.redd.it", true)
                        )
                }
                if (bestImg != null) {
                    val isPng = bestImg.contains(".png", true)
                    options.add(
                        MediaQualityOption(
                            id = "reddit_img",
                            label = "Original Image",
                            resolutionLabel = "IMG",
                            formatType = MediaFormatType.IMAGE,
                            extension = if (isPng) "png" else "jpg",
                            mimeType = if (isPng) "image/png" else "image/jpeg",
                            downloadUrl = bestImg,
                            noWatermark = true,
                        )
                    )
                }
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

    fun extractVimeoConfigUrl(html: String): String? {
        val re = Regex(""""configUrl"\s*:\s*"([^"]+)"|window\.vimeo\.clip_page_config\s*=\s*\{[^}]*"config"\s*:\s*"([^"]+)"""")
        val match = re.find(html) ?: return null
        val raw = match.groupValues.drop(1).firstOrNull { it.isNotBlank() }
        return cleanEscapedUrl(raw)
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
                    customReferer = "https://vimeo.com/",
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

    fun parseInstagramApiJson(json: String, sourceUrl: String): ResolvedMediaInfo? {
        val root = parseJsonObject(json) ?: return null
        val media = root.obj("graphql")?.obj("shortcode_media")
            ?: root.obj("data")?.obj("xdt_shortcode_media")
            ?: (root.arr("items")?.list?.firstOrNull() as? JsonVal.Obj)
            ?: return null

        val caption = media.obj("edge_media_to_caption")?.arr("edges")?.list?.firstOrNull()
            ?.let { (it as? JsonVal.Obj)?.obj("node")?.str("text") }
            ?: media.obj("caption")?.str("text")
            ?: "Instagram Media"
        val thumb = cleanEscapedUrl(media.str("display_url")).orEmpty()
        val options = mutableListOf<MediaQualityOption>()
        val seen = mutableSetOf<String>()

        fun extractNode(node: JsonVal.Obj, idxLabel: String) {
            val vUrl = cleanEscapedUrl(node.str("video_url"))
            if (vUrl != null && seen.add(vUrl)) {
                options.add(
                    MediaQualityOption(
                        id = "ig_api_v_${options.size}",
                        label = if (idxLabel.isNotBlank()) "MP4 Video $idxLabel" else "MP4 HD (No Watermark)",
                        resolutionLabel = "HD",
                        formatType = MediaFormatType.MP4_VIDEO,
                        extension = "mp4",
                        mimeType = "video/mp4",
                        downloadUrl = vUrl,
                        noWatermark = true,
                    )
                )
            }
            val versions = node.arr("video_versions")?.list.orEmpty()
                .mapNotNull { it as? JsonVal.Obj }
                .sortedByDescending { it.num("width") ?: 0.0 }
            val bestVer = cleanEscapedUrl(versions.firstOrNull()?.str("url"))
            if (bestVer != null && seen.add(bestVer)) {
                options.add(
                    MediaQualityOption(
                        id = "ig_api_vv_${options.size}",
                        label = if (idxLabel.isNotBlank()) "MP4 Video $idxLabel" else "MP4 HD (No Watermark)",
                        resolutionLabel = "HD",
                        formatType = MediaFormatType.MP4_VIDEO,
                        extension = "mp4",
                        mimeType = "video/mp4",
                        downloadUrl = bestVer,
                        noWatermark = true,
                    )
                )
            }
        }

        extractNode(media, "")
        media.obj("edge_sidecar_to_children")?.arr("edges")?.list.orEmpty().forEachIndexed { i, edge ->
            (edge as? JsonVal.Obj)?.obj("node")?.let { extractNode(it, "#${i + 1}") }
        }
        media.arr("carousel_media")?.list.orEmpty().forEachIndexed { i, item ->
            (item as? JsonVal.Obj)?.let { extractNode(it, "#${i + 1}") }
        }

        if (options.isEmpty() && thumb.startsWith("http")) {
            options.add(
                MediaQualityOption(
                    id = "ig_api_img",
                    label = "Original Image (HD)",
                    resolutionLabel = "HD",
                    formatType = MediaFormatType.IMAGE,
                    extension = "jpg",
                    mimeType = "image/jpeg",
                    downloadUrl = thumb,
                    noWatermark = true,
                )
            )
        }

        if (options.isEmpty()) return null
        return ResolvedMediaInfo(
            title = caption.take(100),
            platform = MediaPlatform.INSTAGRAM,
            sourceUrl = sourceUrl,
            thumbnailUrl = thumb,
            options = options,
        )
    }

    fun parseSocialHtml(html: String, sourceUrl: String, platform: MediaPlatform): ResolvedMediaInfo? {
        val title = extractOgMeta(html, "og:title")?.ifBlank { null }
            ?: "${platform.displayName} Media"
        val thumb = extractOgMeta(html, "og:image").orEmpty()

        val options = mutableListOf<MediaQualityOption>()
        val seenUrls = mutableSetOf<String>()

        fun addVideo(raw: String?, label: String, res: String, pairedAudio: String? = null) {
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
                        pairedAudioUrl = pairedAudio,
                        noWatermark = true,
                    )
                )
            } else if (pairedAudio != null) {
                val existingIdx = options.indexOfFirst { it.downloadUrl == cleaned && it.pairedAudioUrl == null }
                if (existingIdx >= 0) {
                    val prev = options[existingIdx]
                    options[existingIdx] = prev.copy(label = label, pairedAudioUrl = pairedAudio)
                }
            }
        }

        // Facebook & Instagram & TikTok & Threads & Pinterest patterns
        val normalizedHtml = html
            .replace("""\/""", "/")
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003D", "=", ignoreCase = true)
            .replace("\\u0025", "%", ignoreCase = true)
            .replace("\\u003A", ":", ignoreCase = true)
            .replace("&amp;", "&")
        val hdPatterns = listOf(
            Regex(""""browser_native_hd_url"\s*:\s*"([^"]+)""""),
            Regex(""""playable_url_quality_hd"\s*:\s*"([^"]+)""""),
            Regex(""""hd_src_no_ratelimit"\s*:\s*"([^"]+)""""),
            Regex(""""hd_src"\s*:\s*"([^"]+)""""),
            Regex(""""video_url"\s*:\s*"([^"]+)""""),
            Regex(""""playback_url"\s*:\s*"([^"]+)""""),
            Regex(""""video_versions"\s*:\s*\[\s*\{[^}]*"url"\s*:\s*"([^"]+)""""),
            Regex(""""playAddr"\s*:\s*"([^"]+)""""),
            Regex(""""downloadAddr"\s*:\s*"([^"]+)""""),
            Regex(""""V_(?:1080P|720P|480P|EXP7)"\s*:\s*\{[^}]*"url"\s*:\s*"([^"]+\.mp4[^"]*)""""),
            Regex("""https://v\d*\.pinimg\.com/videos/[^"'\s\\<>]+\.mp4(?:\?[^"'\s\\<>]*)?"""),
            Regex("""https://video\.twimg\.com/[^"'\s\\<>]+\.mp4[^"'\s\\<>]*"""),
            Regex("""<(?:video|source)[^>]+src=["']([^"']+\.mp4[^"']*)["']""", RegexOption.IGNORE_CASE),
            Regex("""/video_redirect/\?src=([^"'&\s<>]+)""", RegexOption.IGNORE_CASE),
        )
        val sdPatterns = listOf(
            Regex(""""browser_native_sd_url"\s*:\s*"([^"]+)""""),
            Regex(""""playable_url"\s*:\s*"([^"]+)""""),
            Regex(""""sd_src_no_ratelimit"\s*:\s*"([^"]+)""""),
            Regex(""""sd_src"\s*:\s*"([^"]+)""""),
        )
        val cdnCatchAllRegex = Regex("""https?://[^"'\s\\<>]+\.(?:cdninstagram\.com|fbcdn\.net)/[^"'\s\\<>]+\.mp4[^"'\s\\<>]*""")

        fun extractDashFromSlice(rawSlice: String) {
            if (platform != MediaPlatform.FACEBOOK) return
            val dashMatches = Regex(""""dash_manifest"\s*:\s*"((?:[^"\\]|\\.)+)"""").findAll(rawSlice)
            for (dashMatch in dashMatches) {
                val manifestXml = unescapeJsonString(dashMatch.groupValues[1])

                val audioUrl = Regex(
                    """<Representation[^>]+mimeType=["']audio/mp4["'][^>]*>.*?<BaseURL>([^<]+)</BaseURL>""",
                    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
                ).find(manifestXml)?.groupValues?.getOrNull(1)?.let(::cleanEscapedUrl)
                    ?: Regex(
                        """<AdaptationSet[^>]*mimeType=["']audio/mp4["'][^>]*>.*?<BaseURL>([^<]+)</BaseURL>""",
                        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
                    ).find(manifestXml)?.groupValues?.getOrNull(1)?.let(::cleanEscapedUrl)

                val repRegex = Regex(
                    """<Representation[^>]+mimeType=["']video/mp4["'][^>]*>.*?<BaseURL>([^<]+)</BaseURL>""",
                    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
                )
                var videoUrl = repRegex.findAll(manifestXml)
                    .mapNotNull { cleanEscapedUrl(it.groupValues[1]) }
                    .firstOrNull()

                if (videoUrl == null) {
                    val videoSetBlock = Regex(
                        """<AdaptationSet[^>]*mimeType=["']video/mp4["'][^>]*>(.*?)</AdaptationSet>""",
                        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
                    ).find(manifestXml)?.groupValues?.getOrNull(1)
                    if (videoSetBlock != null) {
                        val repWithBw = Regex(
                            """<Representation[^>]*bandwidth=["'](\d+)["'][^>]*>.*?<BaseURL>([^<]+)</BaseURL>""",
                            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
                        ).findAll(videoSetBlock)
                            .mapNotNull { m ->
                                val bw = m.groupValues[1].toLongOrNull() ?: 0L
                                val u = cleanEscapedUrl(m.groupValues[2]) ?: return@mapNotNull null
                                bw to u
                            }
                            .sortedByDescending { it.first }
                            .firstOrNull()?.second
                        videoUrl = repWithBw ?: Regex("""<BaseURL>([^<]+)</BaseURL>""", RegexOption.IGNORE_CASE)
                            .find(videoSetBlock)?.groupValues?.getOrNull(1)?.let(::cleanEscapedUrl)
                    }
                }

                if (videoUrl != null) {
                    if (audioUrl != null) seenUrls.add(audioUrl)
                    addVideo(videoUrl, "MP4 HD (Muxed Audio)", "HD", pairedAudio = audioUrl)
                }
            }
        }

        fun extractFromSlice(rawSlice: String, normSlice: String) {
            for (re in hdPatterns) {
                re.findAll(normSlice).forEach { m ->
                    val raw = m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: m.value
                    val maybeDecoded = if (m.value.contains("/video_redirect/", ignoreCase = true)) {
                        runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                    } else raw
                    addVideo(maybeDecoded, "MP4 HD (No Watermark)", "HD")
                }
            }
            for (re in sdPatterns) {
                re.findAll(normSlice).forEach { m ->
                    val raw = m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: m.value
                    addVideo(raw, "MP4 Standard (No Watermark)", "SD")
                }
            }
            extractDashFromSlice(rawSlice)
            cdnCatchAllRegex.findAll(normSlice).forEach { m ->
                addVideo(m.value, "MP4 HD (No Watermark)", "HD")
            }
        }

        // Scope extraction around the requested Facebook video ID or Instagram shortcode first
        // so "More Reels" / suggested sidebar videos on the same HTML page never hijack options[0].
        val targetId = when (platform) {
            MediaPlatform.FACEBOOK -> extractFacebookVideoId(sourceUrl)
            MediaPlatform.INSTAGRAM -> extractInstagramShortcode(sourceUrl)
            else -> null
        }
        if (targetId != null) {
            val escapedId = Regex.escape(targetId)
            val anchorRe = Regex("""(?:"(?:id|video_id|videoId|shortcode|strong_id__)"\s*:\s*"$escapedId"|/$escapedId(?:[/?#"\\]|$))""")
            val siblingBoundaryRe = Regex("""(?:"(?:id|video_id|videoId|shortcode|strong_id__)"\s*:\s*"(?!$escapedId")[A-Za-z0-9_-]{6,}"|</script>)""", RegexOption.IGNORE_CASE)

            fun scanBoundedMatches(sourceHtml: String, isAlreadyNormalized: Boolean) {
                for (m in anchorRe.findAll(sourceHtml)) {
                    val fwdLimit = (m.range.last + 4000).coerceAtMost(sourceHtml.length)
                    val nextSibling = siblingBoundaryRe.find(sourceHtml, m.range.last + 1)
                    val fwdEnd = minOf(fwdLimit, nextSibling?.range?.first ?: fwdLimit)

                    fun sliceAndRun(startIdx: Int, endIdx: Int) {
                        if (endIdx <= startIdx) return
                        val chunk = sourceHtml.substring(startIdx, endIdx)
                        if (isAlreadyNormalized) {
                            val rawStart = startIdx.coerceAtMost(html.length)
                            val rawEnd = endIdx.coerceAtMost(html.length)
                            extractFromSlice(
                                rawSlice = if (rawEnd > rawStart) html.substring(rawStart, rawEnd) else chunk,
                                normSlice = chunk,
                            )
                        } else {
                            val normChunk = chunk
                                .replace("""\/""", "/")
                                .replace("\\u002F", "/", ignoreCase = true)
                                .replace("\\u0026", "&", ignoreCase = true)
                                .replace("\\u003D", "=", ignoreCase = true)
                                .replace("\\u0025", "%", ignoreCase = true)
                                .replace("\\u003A", ":", ignoreCase = true)
                                .replace("&amp;", "&")
                            extractFromSlice(rawSlice = chunk, normSlice = normChunk)
                        }
                    }

                    // 1. Prefer forward fields inside the same video object / script
                    sliceAndRun(m.range.first, fwdEnd)

                    // 2. If nothing followed the ID, check backward inside the same object (never crossing a sibling ID or </script>)
                    if (options.isEmpty()) {
                        val bwdFloor = (m.range.first - 2500).coerceAtLeast(0)
                        val prevBoundary = siblingBoundaryRe.findAll(sourceHtml.substring(bwdFloor, m.range.first))
                            .lastOrNull()?.let { bwdFloor + it.range.last + 1 } ?: bwdFloor
                        sliceAndRun(prevBoundary, fwdEnd)
                    }
                }
            }

            scanBoundedMatches(normalizedHtml, isAlreadyNormalized = true)
            if (platform == MediaPlatform.FACEBOOK && options.isEmpty()) {
                scanBoundedMatches(html, isAlreadyNormalized = false)
            }
        }

        // OpenGraph tags always belong to the requested main post itself
        listOf("og:video:secure_url", "og:video:url", "og:video").forEach { prop ->
            extractOgMeta(html, prop)?.let { addVideo(it, "MP4 Video (No Watermark)", "MP4") }
        }

        // Fallback to full-HTML scan ONLY if no targetId OR document has no unrelated sibling video IDs
        if (options.isEmpty()) {
            val hasSiblingVideoIds = if (targetId != null) {
                val escapedId = Regex.escape(targetId)
                Regex("""(?:"(?:id|video_id|videoId|shortcode|strong_id__)"\s*:\s*"(?!$escapedId")[A-Za-z0-9_-]{6,}")""")
                    .containsMatchIn(normalizedHtml)
            } else {
                false
            }
            if (!hasSiblingVideoIds) {
                extractFromSlice(html, normalizedHtml)
            }
        }

        // Pinterest / Instagram / Threads original image fallback
        if (options.isEmpty() && (platform == MediaPlatform.PINTEREST || platform == MediaPlatform.INSTAGRAM || platform == MediaPlatform.THREADS)) {
            val origPin = Regex("""https://i\.pinimg\.com/(?:originals|736x)/[^"'\s\\<>]+\.(?:jpg|jpeg|png|webp)""", RegexOption.IGNORE_CASE)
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

    fun extractPinterestHlsToMp4Candidates(html: String): List<String> {
        val normalized = html.replace("""\/""", "/").replace("\\u002F", "/", ignoreCase = true)
        val hlsRe = Regex("""https://v\d*\.pinimg\.com/videos/[^"'\s\\<>]+\.m3u8(?:\?[^"'\s\\<>]*)?""")
        val out = mutableListOf<String>()
        for (m in hlsRe.findAll(normalized)) {
            val hls = cleanEscapedUrl(m.value) ?: continue
            val withoutQuery = hls.substringBefore("?")
            val baseMp4 = withoutQuery.replace(Regex("""\.m3u8$""", RegexOption.IGNORE_CASE), ".mp4")
            listOf(
                baseMp4.replace("/iht/hls/", "/mc/720p/").replace("/iht/exphls/", "/mc/expMp4/").replace("/exphls/", "/expMp4/").replace("/hls/", "/720p/"),
                baseMp4.replace("/iht/hls/", "/mc/expMp4/").replace("/iht/exphls/", "/iht/expMp4/").replace("/exphls/", "/mc/expMp4/").replace("/hls/", "/expMp4/"),
                baseMp4.replace("/iht/hls/", "/iht/expMp4/").replace("/iht/exphls/", "/mc/720p/").replace("/exphls/", "/mc/expMp4/").replace("/hls/", "/mc/720p/"),
            ).forEach { cand ->
                if (cand != withoutQuery && !cand.contains(".m3u8", true) && !cand.contains("/exphls/", true)) {
                    out.add(cand)
                }
            }
        }
        return out.distinct()
    }

    fun parseBridgeMediaJson(json: String, sourceUrl: String): ResolvedMediaInfo? {
        val root = parseJsonObject(json) ?: return null
        if (root.str("error") != null || root.bool("empty") == true) return null

        val bridgeUa = root.str("userAgent")?.trim()?.takeIf { it.isNotBlank() }
        val bridgeReferer = root.str("referer")?.trim()?.takeIf { it.isNotBlank() }

        val ytPayload = root.obj("ytPlayerResponse")
        if (ytPayload != null) {
            parseYouTubePlayerObject(ytPayload, sourceUrl, bridgeUa)?.let { return it }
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
            val pairedAudio = obj.str("pairedAudioUrl")?.trim()?.takeIf { it.startsWith("http") }
            val candUa = obj.str("userAgent")?.trim()?.takeIf { it.isNotBlank() } ?: bridgeUa
            val candRef = obj.str("referer")?.trim()?.takeIf { it.isNotBlank() } ?: bridgeReferer
            val isImage = type == "image"
            val isAudio = type == "audio" || label.contains("Audio", ignoreCase = true)
            val isWebm = !isImage && !isAudio && (
                url.contains("mime=video%2Fwebm", true) || url.contains("mime=video/webm", true)
                )
            options.add(
                MediaQualityOption(
                    id = "bridge_$idx",
                    label = label,
                    resolutionLabel = when {
                        isImage -> "IMG"
                        isAudio -> "M4A"
                        isWebm -> "WEBM"
                        label.contains("HD", true) -> "HD"
                        else -> "MP4"
                    },
                    formatType = when {
                        isImage -> MediaFormatType.IMAGE
                        isAudio -> MediaFormatType.AUDIO
                        else -> MediaFormatType.MP4_VIDEO
                    },
                    extension = when {
                        isImage -> "jpg"
                        isAudio -> "m4a"
                        isWebm -> "webm"
                        else -> "mp4"
                    },
                    mimeType = when {
                        isImage -> "image/jpeg"
                        isAudio -> "audio/mp4"
                        isWebm -> "video/webm"
                        else -> "video/mp4"
                    },
                    downloadUrl = url,
                    pairedAudioUrl = pairedAudio,
                    noWatermark = true,
                    customUserAgent = candUa,
                    customReferer = candRef,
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

    private fun unescapeJsonString(raw: String): String {
        return raw
            .replace("\\u003C", "<", ignoreCase = true)
            .replace("\\u003E", ">", ignoreCase = true)
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003D", "=", ignoreCase = true)
            .replace("\\u0022", "\"", ignoreCase = true)
            .replace("\\\"", "\"")
            .replace("\\/", "/")
            .replace("\\n", "\n")
    }

    fun cleanEscapedUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return raw.trim()
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003D", "=", ignoreCase = true)
            .replace("\\u0025", "%", ignoreCase = true)
            .replace("\\u003A", ":", ignoreCase = true)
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
