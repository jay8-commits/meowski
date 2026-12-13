package com.example.data.parser

import com.example.domain.model.AiProvider
import com.example.domain.model.ChatTurn
import com.example.domain.model.ConversationTranscript
import com.example.domain.model.ImageAttachment
import com.example.domain.model.SpeakerRole
import com.squareup.moshi.JsonReader
import okio.Buffer
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ChatGptShareParser {

    private sealed interface JsonVal {
        data class Obj(val map: Map<String, JsonVal>) : JsonVal {
            fun obj(key: String): Obj? = map[key] as? Obj
            fun arr(key: String): Arr? = map[key] as? Arr
            fun str(key: String): String? = (map[key] as? Str)?.value
            fun num(key: String): Double? = (map[key] as? Num)?.value
            fun bool(key: String): Boolean? = (map[key] as? Bool)?.value
            fun has(key: String): Boolean = map.containsKey(key)
        }

        data class Arr(val list: List<JsonVal>) : JsonVal
        data class Str(val value: String) : JsonVal
        data class Num(val value: Double) : JsonVal
        data class Bool(val value: Boolean) : JsonVal
        data object Null : JsonVal
    }

    private val shareUrlRegex = Regex(
        """https?://(?:www\.)?(?:(?:chatgpt\.com|chat\.openai\.com)/(?:share(?:/e)?|s|c)/[A-Za-z0-9\-_]+|claude\.ai/share/[A-Za-z0-9\-_]+|(?:gemini\.google\.com/share|g\.co/gemini/share)/[A-Za-z0-9\-_]+|perplexity\.ai/(?:search|share|thread)/[A-Za-z0-9\-_.~]+|(?:grok\.com/(?:share|c)|x\.com/i/grok/share)/[A-Za-z0-9\-_]+|chat\.deepseek\.com/a/chat/s/[A-Za-z0-9\-_]+|poe\.com/s/[A-Za-z0-9\-_]+|copilot\.microsoft\.com/shares/[A-Za-z0-9\-_]+|chat\.mistral\.ai/chat/[A-Za-z0-9\-_]+|meta\.ai/share/[A-Za-z0-9\-_]+)(?:\?[^\s]*)?""",
        RegexOption.IGNORE_CASE,
    )

    private val nextDataRegex = Regex(
        """<script[^>]*id=["']__NEXT_DATA__["'][^>]*>(.*?)</script>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )

    private val titleTagRegex = Regex(
        """<title[^>]*>(.*?)</title>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )

    private val scriptTagRegex = Regex(
        """<script[^>]*>(.*?)</script>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )

    private val assetIdRegex = Regex("""(file[-_][A-Za-z0-9]+)""")

    fun detectProvider(url: String): AiProvider {
        val lower = url.lowercase(Locale.US)
        return when {
            lower.contains("chatgpt.com") || lower.contains("chat.openai.com") -> AiProvider.CHATGPT
            lower.contains("claude.ai") -> AiProvider.CLAUDE
            lower.contains("gemini.google.com") || lower.contains("g.co/gemini") -> AiProvider.GEMINI
            lower.contains("perplexity.ai") -> AiProvider.PERPLEXITY
            lower.contains("grok.com") || lower.contains("x.com/i/grok") -> AiProvider.GROK
            lower.contains("deepseek.com") -> AiProvider.DEEPSEEK
            lower.contains("poe.com") -> AiProvider.POE
            lower.contains("copilot.microsoft.com") -> AiProvider.COPILOT
            else -> AiProvider.AI_CHAT
        }
    }

    private val bareShareHostRegex = Regex(
        """^(?:www\.)?(?:chatgpt\.com|chat\.openai\.com|claude\.ai|gemini\.google\.com|g\.co/gemini|perplexity\.ai|grok\.com|x\.com/i/grok|chat\.deepseek\.com|poe\.com|copilot\.microsoft\.com|chat\.mistral\.ai|meta\.ai)/""",
        RegexOption.IGNORE_CASE,
    )

    fun extractValidShareUrl(rawInput: String): String? {
        val trimmed = rawInput.trim()
        val match = shareUrlRegex.find(trimmed)
        if (match != null) {
            return match.value.trimEnd('.', ',', ')', ']', '"', '\'')
        }
        val firstToken = trimmed.split(Regex("""\s+""")).firstOrNull().orEmpty()
        if (bareShareHostRegex.containsMatchIn(firstToken)) {
            val normalized = "https://$firstToken"
            val normMatch = shareUrlRegex.find(normalized)
            if (normMatch != null) {
                return normMatch.value.trimEnd('.', ',', ')', ']', '"', '\'')
            }
        }
        return null
    }

    fun isBotChallenge(html: String): Boolean {
        val lower = html.lowercase(Locale.US)
        return (lower.contains("just a moment...") && lower.contains("cloudflare")) ||
            lower.contains("cf-browser-verification") ||
            lower.contains("challenge-platform") ||
            lower.contains("enable javascript and cookies to continue")
    }

    fun parseHtml(html: String, sourceUrl: String): ConversationTranscript? {
        val nextMatch = nextDataRegex.find(html)
        if (nextMatch != null) {
            val jsonText = nextMatch.groupValues[1].trim()
            parseNextDataJson(jsonText, sourceUrl)?.let { return it }
        }

        for (match in scriptTagRegex.findAll(html)) {
            val body = match.groupValues[1]
            if (body.contains("linear_conversation") || body.contains("\"mapping\"")) {
                extractConversationObjectFromScript(body)?.let { obj ->
                    parseConversationDataObject(obj, sourceUrl, extractHtmlTitle(html))?.let {
                        return it
                    }
                }
            }
        }

        return null
    }

    fun parseNextDataJson(jsonString: String, sourceUrl: String): ConversationTranscript? {
        val root = parseJsonObject(jsonString) ?: return null
        val pageProps = root.obj("props")?.obj("pageProps") ?: return null
        val serverResponse = pageProps.obj("serverResponse")
        val dataObj = serverResponse?.obj("data")
            ?: pageProps.obj("sharedConversation")
            ?: pageProps.obj("data")
            ?: return null
        return parseConversationDataObject(dataObj, sourceUrl, null)
    }

    fun parseBridgeJson(jsonString: String, sourceUrl: String): ConversationTranscript? {
        val root = parseJsonObject(jsonString) ?: return null
        val provider = detectProvider(sourceUrl)

        if (root.has("error") || root.bool("empty") == true) {
            return null
        }

        // If bridge wrapped official API JSON alongside DOM-resolved images
        val apiPayload = root.obj("apiData")
        if (apiPayload != null) {
            val domImagesByTurn = parseDomImagesByTurn(root.arr("domTurnImages"), sourceUrl)
            val domAllImages = extractImageList(root.arr("domAllImages"), sourceUrl)
            val parsedApi = parseConversationDataObject(apiPayload, sourceUrl, root.str("title"))
            if (parsedApi != null && parsedApi.turns.isNotEmpty()) {
                val mergedTurns = parsedApi.turns.mapIndexed { idx, turn ->
                    val resolvedExisting = mutableListOf<ImageAttachment>()
                    val unresolvedAssetIds = mutableListOf<String>()

                    for (img in turn.images) {
                        if (img.sourceUrl.startsWith("http://") ||
                            img.sourceUrl.startsWith("https://") ||
                            img.sourceUrl.startsWith("data:image/")
                        ) {
                            resolvedExisting.add(img)
                        } else {
                            val assetId = assetIdRegex.find(img.sourceUrl)?.groupValues?.getOrNull(1)
                            if (assetId != null) unresolvedAssetIds.add(assetId)
                        }
                    }

                    val matchedByAsset = if (unresolvedAssetIds.isNotEmpty()) {
                        val pool = domImagesByTurn.flatten() + domAllImages
                        pool.filter { domImg ->
                            unresolvedAssetIds.any { id -> domImg.sourceUrl.contains(id, ignoreCase = true) }
                        }
                    } else emptyList()

                    val domTurnImgs = domImagesByTurn.getOrNull(idx).orEmpty()
                    val combined = mergeDistinctImages(resolvedExisting, matchedByAsset, domTurnImgs)
                    turn.copy(images = combined)
                }
                return parsedApi.copy(turns = mergedTurns, provider = provider)
            }
        }

        if (root.has("mapping") || root.has("linear_conversation")) {
            return parseConversationDataObject(root, sourceUrl, root.str("title"))
        }

        val rawTitle = cleanProviderTitle(root.str("title").orEmpty(), provider)
        val snapshotLabel = root.str("snapshotLabel")?.trim()?.ifBlank { null }
        val modelSlug = root.str("modelSlug")?.trim()?.ifBlank { null }
        val turnsArray = root.arr("turns")?.list ?: return null

        val turns = mutableListOf<ChatTurn>()
        for (itemVal in turnsArray) {
            val item = itemVal as? JsonVal.Obj ?: continue
            val roleStr = item.str("role").orEmpty().lowercase(Locale.US)
            val role = when (roleStr) {
                "user" -> SpeakerRole.USER
                "assistant", "model", "ai" -> SpeakerRole.ASSISTANT
                else -> continue
            }
            val text = item.str("text").orEmpty().trim()
            val timestampEpoch = item.num("createTime")?.takeIf { !it.isNaN() && it > 0 }
            val timestampText = item.str("timestampText")?.trim()?.ifBlank { null }
                ?: timestampEpoch?.let { formatEpochSeconds(it) }

            val domImages = extractImageList(item.arr("images"), sourceUrl)
            val markdownImages = MarkdownBlockParser.extractMarkdownImages(text)
            val images = mergeDistinctImages(domImages, markdownImages)

            if (text.isEmpty() && images.isEmpty()) continue
            turns.add(
                ChatTurn(
                    index = turns.size + 1,
                    role = role,
                    timestampEpochSec = timestampEpoch,
                    timestampLabel = timestampText,
                    rawText = text,
                    blocks = MarkdownBlockParser.parse(text),
                    images = images,
                )
            )
        }

        if (turns.isEmpty()) return null
        return ConversationTranscript(
            title = rawTitle,
            sourceUrl = sourceUrl,
            provider = provider,
            modelSlug = modelSlug,
            snapshotTimestampLabel = snapshotLabel,
            turns = turns,
        )
    }

    fun extractBridgeError(jsonString: String): String? {
        val root = parseJsonObject(jsonString) ?: return null
        return root.str("error")?.trim()?.ifBlank { null }
    }

    fun extractBridgeDebug(jsonString: String): String? {
        val root = parseJsonObject(jsonString) ?: return null
        return root.str("debug")?.trim()?.ifBlank { null }
    }

    private fun parseDomImagesByTurn(arr: JsonVal.Arr?, sourceUrl: String): List<List<ImageAttachment>> {
        if (arr == null) return emptyList()
        return arr.list.map { entry ->
            extractImageList(entry as? JsonVal.Arr, sourceUrl)
        }
    }

    private fun extractImageList(imgsArr: JsonVal.Arr?, sourceUrl: String): List<ImageAttachment> {
        if (imgsArr == null) return emptyList()
        val images = mutableListOf<ImageAttachment>()
        for (imgVal in imgsArr.list) {
            when (imgVal) {
                is JsonVal.Obj -> {
                    val url = resolveImageUrl(imgVal.str("url").orEmpty().trim(), sourceUrl)
                    if (url.isNotEmpty()) {
                        images.add(
                            ImageAttachment(
                                sourceUrl = url,
                                altText = imgVal.str("alt").orEmpty().trim(),
                            )
                        )
                    }
                }
                is JsonVal.Str -> {
                    val url = resolveImageUrl(imgVal.value.trim(), sourceUrl)
                    if (url.isNotEmpty()) {
                        images.add(ImageAttachment(sourceUrl = url))
                    }
                }
                else -> Unit
            }
        }
        return images
    }

    private fun mergeDistinctImages(vararg lists: List<ImageAttachment>): List<ImageAttachment> {
        val seen = LinkedHashMap<String, ImageAttachment>()
        for (list in lists) {
            for (img in list) {
                if (img.sourceUrl.isBlank()) continue
                val existing = seen[img.sourceUrl]
                if (existing == null || (existing.altText.isBlank() && img.altText.isNotBlank())) {
                    seen[img.sourceUrl] = img
                }
            }
        }
        return seen.values.toList()
    }

    private fun parseConversationDataObject(
        dataObj: JsonVal.Obj,
        sourceUrl: String,
        fallbackTitle: String?,
    ): ConversationTranscript? {
        val provider = detectProvider(sourceUrl)
        val rawTitle = dataObj.str("title").orEmpty().trim()
            .ifBlank { fallbackTitle.orEmpty() }
        val title = cleanProviderTitle(rawTitle, provider)
        val modelSlug = dataObj.str("model_slug").orEmpty().trim()
            .ifBlank { dataObj.str("default_model_slug").orEmpty().trim() }
            .ifBlank { null }

        val createTime = dataObj.num("create_time")?.takeIf { !it.isNaN() && it > 0 }
        val updateTime = dataObj.num("update_time")?.takeIf { !it.isNaN() && it > 0 }
        val snapshotLabel = (updateTime ?: createTime)?.let { "Archived ${formatEpochSeconds(it)}" }

        val turns = mutableListOf<ChatTurn>()
        val linear = dataObj.arr("linear_conversation")?.list
        if (!linear.isNullOrEmpty()) {
            for (nodeVal in linear) {
                val node = nodeVal as? JsonVal.Obj ?: continue
                extractTurnFromNode(node, turns.size + 1, sourceUrl)?.let { turns.add(it) }
            }
        } else {
            val mapping = dataObj.obj("mapping")
            if (mapping != null) {
                val orderedNodes = walkMappingNodes(mapping, dataObj.str("current_node"))
                for (node in orderedNodes) {
                    extractTurnFromNode(node, turns.size + 1, sourceUrl)?.let { turns.add(it) }
                }
            }
        }

        if (turns.isEmpty()) return null
        return ConversationTranscript(
            title = title,
            sourceUrl = sourceUrl,
            provider = provider,
            modelSlug = modelSlug,
            snapshotTimestampLabel = snapshotLabel,
            turns = turns,
        )
    }

    private fun walkMappingNodes(mapping: JsonVal.Obj, currentNodeId: String?): List<JsonVal.Obj> {
        if (!currentNodeId.isNullOrBlank() && mapping.has(currentNodeId)) {
            val chain = mutableListOf<JsonVal.Obj>()
            val visited = mutableSetOf<String>()
            var cursor: String? = currentNodeId
            while (!cursor.isNullOrBlank() && visited.add(cursor)) {
                val node = mapping.obj(cursor) ?: break
                chain.add(node)
                cursor = node.str("parent")?.takeIf { it.isNotBlank() && it != "null" }
            }
            return chain.asReversed()
        }

        val roots = mutableListOf<String>()
        for ((id, nodeVal) in mapping.map) {
            val node = nodeVal as? JsonVal.Obj ?: continue
            val parent = node.str("parent").orEmpty()
            if (parent.isBlank() || parent == "null" || !mapping.has(parent)) {
                roots.add(id)
            }
        }

        val ordered = mutableListOf<JsonVal.Obj>()
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque(roots)
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            if (!visited.add(id)) continue
            val node = mapping.obj(id) ?: continue
            ordered.add(node)
            val children = node.arr("children")?.list.orEmpty()
            for (childVal in children) {
                val childId = (childVal as? JsonVal.Str)?.value
                if (!childId.isNullOrBlank()) queue.addLast(childId)
            }
        }
        return ordered
    }

    private fun extractTurnFromNode(node: JsonVal.Obj, index: Int, sourceUrl: String): ChatTurn? {
        val message = node.obj("message") ?: return null
        val author = message.obj("author") ?: return null
        val roleStr = author.str("role").orEmpty().lowercase(Locale.US)
        val role = when (roleStr) {
            "user" -> SpeakerRole.USER
            "assistant" -> SpeakerRole.ASSISTANT
            else -> return null
        }

        val metadata = message.obj("metadata")
        if (metadata?.bool("is_visually_hidden_from_conversation") == true) {
            return null
        }

        val content = message.obj("content") ?: return null
        val contentType = content.str("content_type").orEmpty()
        if (contentType == "user_editable_context" || contentType == "model_editable_context") {
            return null
        }

        val textParts = mutableListOf<String>()
        val images = mutableListOf<ImageAttachment>()

        val parts = content.arr("parts")?.list
        if (parts != null) {
            for (part in parts) {
                when (part) {
                    is JsonVal.Str -> {
                        val cleaned = part.value.trim()
                        if (cleaned.isNotEmpty()) textParts.add(cleaned)
                    }
                    is JsonVal.Obj -> {
                        val partType = part.str("content_type").orEmpty()
                        val rawUrl = part.str("url").orEmpty()
                            .ifBlank { part.obj("image_url")?.str("url").orEmpty() }
                            .ifBlank { part.str("asset_pointer").orEmpty() }
                        if (partType == "image_asset_pointer" ||
                            partType == "image_url" ||
                            part.has("asset_pointer") ||
                            part.has("image_url")
                        ) {
                            val resolved = resolveImageUrl(rawUrl, sourceUrl)
                            if (resolved.isNotBlank()) {
                                images.add(
                                    ImageAttachment(
                                        sourceUrl = resolved,
                                        altText = part.str("alt").orEmpty().ifBlank { "Chat image" },
                                    )
                                )
                            }
                        } else {
                            val t = part.str("text").orEmpty().trim()
                            if (t.isNotEmpty()) textParts.add(t)
                        }
                    }
                    else -> Unit
                }
            }
        }

        if (textParts.isEmpty()) {
            val fallback = content.str("text").orEmpty().trim()
            if (fallback.isNotEmpty()) textParts.add(fallback)
        }

        val rawText = textParts.joinToString("\n\n").trim()
        val markdownImages = MarkdownBlockParser.extractMarkdownImages(rawText)
        val mergedImages = mergeDistinctImages(images, markdownImages)
        if (rawText.isEmpty() && mergedImages.isEmpty()) return null

        val createTime = message.num("create_time")?.takeIf { !it.isNaN() && it > 0 }
        val timestampLabel = createTime?.let { formatEpochSeconds(it) }

        return ChatTurn(
            index = index,
            role = role,
            timestampEpochSec = createTime,
            timestampLabel = timestampLabel,
            rawText = rawText,
            blocks = MarkdownBlockParser.parse(rawText),
            images = mergedImages,
        )
    }

    private fun extractConversationObjectFromScript(scriptBody: String): JsonVal.Obj? {
        val anchor = scriptBody.indexOf("\"linear_conversation\"").takeIf { it >= 0 }
            ?: scriptBody.indexOf("\"mapping\"").takeIf { it >= 0 }
            ?: return null

        var braceStart = -1
        var depth = 0
        for (i in anchor downTo 0) {
            when (scriptBody[i]) {
                '}' -> depth++
                '{' -> {
                    if (depth == 0) {
                        braceStart = i
                        break
                    } else {
                        depth--
                    }
                }
            }
        }
        if (braceStart < 0) return null

        var inString = false
        var escaped = false
        depth = 0
        for (i in braceStart until scriptBody.length) {
            val ch = scriptBody[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) {
                        val candidate = scriptBody.substring(braceStart, i + 1)
                        return parseJsonObject(candidate)
                    }
                }
            }
        }
        return null
    }

    private fun parseJsonObject(jsonString: String): JsonVal.Obj? {
        return runCatching {
            val reader = JsonReader.of(Buffer().writeUtf8(jsonString)).apply {
                isLenient = true
            }
            readValue(reader) as? JsonVal.Obj
        }.getOrNull()
    }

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

    private fun extractHtmlTitle(html: String): String? {
        val raw = titleTagRegex.find(html)?.groupValues?.getOrNull(1)?.trim() ?: return null
        return raw.removePrefix("ChatGPT - ").removeSuffix(" | ChatGPT").trim().ifBlank { null }
    }

    private fun cleanProviderTitle(raw: String, provider: AiProvider): String {
        val cleaned = raw.trim()
            .removePrefix("ChatGPT - ")
            .removeSuffix(" | ChatGPT")
            .removePrefix("Claude - ")
            .removeSuffix(" - Claude")
            .removeSuffix(" | Claude")
            .removePrefix("Gemini - ")
            .removeSuffix(" - Gemini")
            .removeSuffix(" - Google Gemini")
            .removePrefix("Perplexity - ")
            .removeSuffix(" - Perplexity")
            .removeSuffix(" | Perplexity")
            .removePrefix("Grok - ")
            .removeSuffix(" / Grok")
            .removeSuffix(" - Grok")
            .removePrefix("DeepSeek - ")
            .removeSuffix(" - DeepSeek")
            .removePrefix("Poe - ")
            .removeSuffix(" - Poe")
            .removePrefix("Copilot - ")
            .removeSuffix(" - Microsoft Copilot")
            .trim()
        return cleaned.ifBlank { "${provider.displayName} Conversation" }
    }

    fun formatEpochSeconds(epochSeconds: Double): String {
        val millis = (epochSeconds * 1000.0).toLong()
        val formatter = SimpleDateFormat("MMM d, yyyy · h:mm a", Locale.US)
        return formatter.format(Date(millis))
    }

    private fun resolveImageUrl(rawUrl: String, pageUrl: String): String {
        if (rawUrl.isBlank()) return ""
        if (rawUrl.startsWith("http://") ||
            rawUrl.startsWith("https://") ||
            rawUrl.startsWith("data:image/") ||
            rawUrl.startsWith("sediment://") ||
            rawUrl.startsWith("file-service://")
        ) {
            return rawUrl
        }
        if (rawUrl.startsWith("//")) return "https:$rawUrl"
        if (rawUrl.startsWith("/")) {
            val origin = runCatching {
                val uri = URI(pageUrl)
                if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
                    "${uri.scheme}://${uri.host}"
                } else null
            }.getOrNull() ?: "https://chatgpt.com"
            return "$origin$rawUrl"
        }
        return rawUrl
    }

    /**
     * Async JavaScript extractor that runs inside WebView and posts directly to
     * window.ThreadPressBridge.postExtraction(jsonString).
     * Supports ChatGPT, Claude, Gemini, Perplexity, Grok, DeepSeek, Poe, Copilot, and generic AI pages.
     */
    const val DOM_ASYNC_EXTRACTION_JS: String = """
        (function() {
          if (window.__threadPressRunning) return;
          window.__threadPressRunning = true;

          function dispatch(obj) {
            window.__threadPressRunning = false;
            var payload = JSON.stringify(obj);
            if (window.ThreadPressBridge && typeof window.ThreadPressBridge.postExtraction === 'function') {
              window.ThreadPressBridge.postExtraction(payload);
            }
          }

          function blobImgToDataUrl(img) {
            try {
              var w = img.naturalWidth || img.width || 0;
              var h = img.naturalHeight || img.height || 0;
              if (w <= 0 || h <= 0) return '';
              var canvas = document.createElement('canvas');
              canvas.width = w;
              canvas.height = h;
              var ctx = canvas.getContext('2d');
              if (!ctx) return '';
              ctx.drawImage(img, 0, 0, w, h);
              return canvas.toDataURL('image/png') || '';
            } catch (e) {
              return '';
            }
          }

          function pickSrcFromSrcset(srcset) {
            if (!srcset) return '';
            var parts = srcset.split(',').map(function(s) { return s.trim().split(/\s+/)[0]; }).filter(Boolean);
            return parts.length > 0 ? parts[parts.length - 1] : '';
          }

          function isIgnoredImageUrl(src, alt, w, h) {
            if (!src) return true;
            var lower = src.toLowerCase();
            var lowerAlt = (alt || '').toLowerCase();
            if (lower.indexOf('data:image/svg') === 0) return true;
            if (lower.indexOf('.svg') !== -1 && lower.indexOf('image/') === -1) return true;
            if (lower.indexOf('gravatar') !== -1 || lower.indexOf('s2/favicons') !== -1 || lower.indexOf('favicon') !== -1) return true;
            if (lowerAlt.indexOf('avatar') !== -1 || lowerAlt === 'favicon' || lowerAlt === 'logo') return true;
            if ((w > 0 && w <= 28) && (h > 0 && h <= 28)) return true;
            return false;
          }

          function collectImages(container) {
            var images = [];
            var seen = {};
            if (!container) return images;
            try {
              container.querySelectorAll('img').forEach(function(img) {
                var src = img.currentSrc || img.src || img.getAttribute('src') || img.getAttribute('data-src') || img.getAttribute('data-lazy-src') || '';
                if (!src) {
                  src = pickSrcFromSrcset(img.getAttribute('srcset') || '');
                }
                if (!src && img.parentElement && (img.parentElement.tagName || '').toLowerCase() === 'picture') {
                  var sourceEl = img.parentElement.querySelector('source[srcset]');
                  if (sourceEl) src = pickSrcFromSrcset(sourceEl.getAttribute('srcset') || '');
                }
                var w = img.naturalWidth || img.width || 0;
                var h = img.naturalHeight || img.height || 0;
                if (src && src.indexOf('blob:') === 0) {
                  src = blobImgToDataUrl(img);
                }
                var alt = (img.getAttribute('alt') || '').trim();
                if (!isIgnoredImageUrl(src, alt, w, h) && !seen[src]) {
                  seen[src] = true;
                  images.push({ url: src, alt: alt });
                }
              });

              container.querySelectorAll('[style*="background-image"]').forEach(function(el) {
                var rect = el.getBoundingClientRect ? el.getBoundingClientRect() : { width: 0, height: 0 };
                if (rect.width < 48 || rect.height < 48) return;
                var bg = el.style && el.style.backgroundImage ? el.style.backgroundImage : '';
                var m = bg.match(/url\(["']?(https?:\/\/[^"')]+|data:image\/[^"')]+)["']?\)/i);
                if (m && m[1]) {
                  var bgUrl = m[1];
                  if (!isIgnoredImageUrl(bgUrl, '', rect.width, rect.height) && !seen[bgUrl]) {
                    seen[bgUrl] = true;
                    images.push({ url: bgUrl, alt: '' });
                  }
                }
              });
            } catch (e) {}
            return images;
          }

          function htmlToMarkdown(root) {
            if (!root) return '';
            try {
              var clone = root.cloneNode(true);
              clone.querySelectorAll('button, svg, style, script, .sr-only').forEach(function(el) { el.remove(); });
              function walk(node) {
                if (node.nodeType === 3) return node.nodeValue || '';
                if (node.nodeType !== 1) return '';
                var tag = (node.tagName || '').toLowerCase();
                if (tag === 'img' || tag === 'svg') return '';
                if (tag === 'br') return '\n';
                if (tag === 'pre') {
                  var codeEl = node.querySelector('code') || node;
                  var cls = String(codeEl.className || '');
                  var m = cls.match(/language-([a-zA-Z0-9_+-]+)/);
                  var lang = m ? m[1] : '';
                  var codeText = (codeEl.textContent || '').trim();
                  return '\n\n```' + lang + '\n' + codeText + '\n```\n\n';
                }
                if (tag === 'code') {
                  return '`' + (node.textContent || '') + '`';
                }
                var inner = Array.from(node.childNodes).map(walk).join('');
                if (tag === 'h1') return '\n\n# ' + inner.trim() + '\n\n';
                if (tag === 'h2') return '\n\n## ' + inner.trim() + '\n\n';
                if (tag === 'h3') return '\n\n### ' + inner.trim() + '\n\n';
                if (tag === 'h4') return '\n\n#### ' + inner.trim() + '\n\n';
                if (tag === 'blockquote') {
                  return '\n\n' + inner.trim().split('\n').map(function(l) { return '> ' + l; }).join('\n') + '\n\n';
                }
                if (tag === 'li') {
                  var parentTag = node.parentElement ? (node.parentElement.tagName || '').toLowerCase() : 'ul';
                  if (parentTag === 'ol') {
                    var idx = Array.from(node.parentElement.children).indexOf(node) + 1;
                    return idx + '. ' + inner.trim() + '\n';
                  }
                  return '- ' + inner.trim() + '\n';
                }
                if (tag === 'ul' || tag === 'ol') return '\n' + inner + '\n';
                if (tag === 'p' || tag === 'div' || tag === 'section') return inner.trim() ? inner.trim() + '\n\n' : '';
                if (tag === 'strong' || tag === 'b') return '**' + inner + '**';
                if (tag === 'em' || tag === 'i') return '*' + inner + '*';
                if (tag === 'a') {
                  var href = node.getAttribute('href') || '';
                  return href.indexOf('http') === 0 ? '[' + inner + '](' + href + ')' : inner;
                }
                return inner;
              }
              return walk(clone).replace(/\n{3,}/g, '\n\n').trim();
            } catch (e) {
              return (root.innerText || root.textContent || '').trim();
            }
          }

          function filterTopLevelNodes(nodeList) {
            var arr = Array.from(nodeList || []);
            return arr.filter(function(el) {
              return !arr.some(function(other) { return other !== el && other.contains(el); });
            });
          }

          function extractChatGptDomTurns() {
            var turns = [];
            var messageNodes = document.querySelectorAll('[data-message-author-role]');
            if (messageNodes && messageNodes.length > 0) {
              messageNodes.forEach(function(node) {
                var role = node.getAttribute('data-message-author-role') || '';
                if (role !== 'user' && role !== 'assistant') return;
                var turnWrapper = node.closest('article, [data-testid^="conversation-turn-"], [data-turn]') || node.parentElement || node;
                var timeEl = turnWrapper.querySelector('time');
                var timestampText = timeEl ? (timeEl.getAttribute('datetime') || timeEl.innerText || '').trim() : '';
                var images = collectImages(turnWrapper);
                var text = htmlToMarkdown(node);
                if (text || images.length > 0) {
                  turns.push({ role: role, text: text, timestampText: timestampText, images: images });
                }
              });
            }

            if (turns.length === 0) {
              var articles = document.querySelectorAll('article[data-testid^="conversation-turn-"], [data-turn]');
              articles.forEach(function(article) {
                var role = article.getAttribute('data-turn') || '';
                if (!role) {
                  var roleChild = article.querySelector('[data-message-author-role]');
                  if (roleChild) role = roleChild.getAttribute('data-message-author-role') || '';
                }
                if (!role) {
                  var srHeader = article.querySelector('h5, h6');
                  var srText = srHeader ? (srHeader.textContent || '').toLowerCase() : '';
                  if (srText.indexOf('you said') !== -1) role = 'user';
                  else if (srText.indexOf('chatgpt said') !== -1) role = 'assistant';
                }
                if (role !== 'user' && role !== 'assistant') return;
                var timeEl = article.querySelector('time');
                var timestampText = timeEl ? (timeEl.getAttribute('datetime') || timeEl.innerText || '').trim() : '';
                var images = collectImages(article);
                var text = htmlToMarkdown(article);
                if (text || images.length > 0) {
                  turns.push({ role: role, text: text, timestampText: timestampText, images: images });
                }
              });
            }
            return turns;
          }

          function extractClaudeDomTurns() {
            var turns = [];
            var nodes = filterTopLevelNodes(document.querySelectorAll('[data-testid="user-message"], .font-claude-response, .font-claude-message, [class*="font-user-message"]'));
            nodes.forEach(function(node) {
              var isUser = node.matches('[data-testid="user-message"], [class*="font-user-message"]');
              var role = isUser ? 'user' : 'assistant';
              var wrapper = node.closest('[data-test-render-count], [data-testid*="turn"], article') || node.parentElement || node;
              var timeEl = wrapper.querySelector('time');
              var timestampText = timeEl ? (timeEl.getAttribute('datetime') || timeEl.innerText || '').trim() : '';
              var images = collectImages(wrapper);
              var text = htmlToMarkdown(node);
              if (text || images.length > 0) {
                turns.push({ role: role, text: text, timestampText: timestampText, images: images });
              }
            });
            return turns;
          }

          function extractGeminiDomTurns() {
            var turns = [];
            var nodes = filterTopLevelNodes(document.querySelectorAll('user-query, model-response, .user-query-container, .model-response-container'));
            nodes.forEach(function(node) {
              var tag = (node.tagName || '').toLowerCase();
              var cls = String(node.className || '').toLowerCase();
              var role = (tag === 'user-query' || cls.indexOf('user-query') !== -1) ? 'user' : 'assistant';
              var contentNode = node.querySelector('message-content, .query-text, .response-content, .markdown') || node;
              var images = collectImages(node);
              var text = htmlToMarkdown(contentNode);
              if (text || images.length > 0) {
                turns.push({ role: role, text: text, timestampText: '', images: images });
              }
            });
            return turns;
          }

          function extractPerplexityDomTurns() {
            var turns = [];
            var mainEl = document.querySelector('main') || document.body;
            var prompts = filterTopLevelNodes(mainEl.querySelectorAll('h1, [data-testid*="query"]'));
            var answers = filterTopLevelNodes(mainEl.querySelectorAll('.prose, [id^="markdown-content"]'));
            if (prompts.length > 0 && answers.length > 0) {
              var count = Math.max(prompts.length, answers.length);
              for (var i = 0; i < count; i++) {
                if (prompts[i]) {
                  var pText = htmlToMarkdown(prompts[i]);
                  if (pText) turns.push({ role: 'user', text: pText, timestampText: '', images: [] });
                }
                if (answers[i]) {
                  var ansWrapper = answers[i].closest('[data-testid*="thread"], section, article') || answers[i].parentElement || answers[i];
                  var aText = htmlToMarkdown(answers[i]);
                  var aImgs = collectImages(ansWrapper);
                  if (aText || aImgs.length > 0) turns.push({ role: 'assistant', text: aText, timestampText: '', images: aImgs });
                }
              }
            }
            return turns;
          }

          function extractMultiProviderFallbackTurns(host) {
            var turns = [];
            if (host.indexOf('claude.ai') !== -1) {
              turns = extractClaudeDomTurns();
              if (turns.length > 0) return turns;
            }
            if (host.indexOf('gemini.google.com') !== -1) {
              turns = extractGeminiDomTurns();
              if (turns.length > 0) return turns;
            }
            if (host.indexOf('perplexity.ai') !== -1) {
              turns = extractPerplexityDomTurns();
              if (turns.length > 0) return turns;
            }

            // Explicit role attributes used by Poe, Copilot, Grok, etc.
            var roleNodes = filterTopLevelNodes(document.querySelectorAll('[data-message-author-role], [data-role], [data-content="user-message"], [data-content="ai-message"], [data-testid*="user-message"], [data-testid*="bot-message"], [class*="humanMessage"], [class*="botMessage"]'));
            if (roleNodes.length > 0) {
              roleNodes.forEach(function(node) {
                var attr = (node.getAttribute('data-message-author-role') || node.getAttribute('data-role') || node.getAttribute('data-content') || node.getAttribute('data-testid') || String(node.className || '')).toLowerCase();
                var role = (attr.indexOf('user') !== -1 || attr.indexOf('human') !== -1 || attr.indexOf('query') !== -1) ? 'user' : 'assistant';
                var wrapper = node.closest('[class*="messageRow"], article, section') || node;
                var timeEl = wrapper.querySelector('time');
                var timestampText = timeEl ? (timeEl.getAttribute('datetime') || timeEl.innerText || '').trim() : '';
                var images = collectImages(wrapper);
                var text = htmlToMarkdown(node);
                if (text || images.length > 0) {
                  turns.push({ role: role, text: text, timestampText: timestampText, images: images });
                }
              });
              if (turns.length > 0) return turns;
            }

            // DeepSeek / Grok / generic markdown turn containers
            var mainEl = document.querySelector('main') || document.body;
            var genericBlocks = filterTopLevelNodes(mainEl.querySelectorAll('.ds-markdown, .prose, .markdown, [class*="markdown-body"], [class*="message-content"]'));
            if (genericBlocks.length > 0) {
              var h1 = mainEl.querySelector('h1');
              var h1Text = h1 ? (h1.innerText || '').trim() : '';
              if (h1Text && genericBlocks.length === 1) {
                turns.push({ role: 'user', text: h1Text, timestampText: '', images: [] });
              }
              genericBlocks.forEach(function(block, index) {
                var outer = block.closest('[class*="message"], article, section') || block.parentElement || block;
                var outerCls = (String(outer.className || '') + ' ' + String(block.className || '')).toLowerCase();
                var role = 'assistant';
                if (outerCls.indexOf('user') !== -1 || outerCls.indexOf('human') !== -1 || outerCls.indexOf('prompt') !== -1 || outerCls.indexOf('query') !== -1) {
                  role = 'user';
                } else if (turns.length === 0 && genericBlocks.length > 1 && index % 2 === 0 && outerCls.indexOf('assistant') === -1 && outerCls.indexOf('ds-markdown') === -1) {
                  role = 'user';
                }
                var images = collectImages(outer);
                var text = htmlToMarkdown(block);
                if (text || images.length > 0) {
                  turns.push({ role: role, text: text, timestampText: '', images: images });
                }
              });
            }
            return turns;
          }

          function extractDomTurns() {
            var host = (window.location.hostname || '').toLowerCase();
            var chatGptTurns = extractChatGptDomTurns();
            if (chatGptTurns.length > 0) return chatGptTurns;
            return extractMultiProviderFallbackTurns(host);
          }

          (async function() {
            try {
              // 1. Check __NEXT_DATA__
              if (window.__NEXT_DATA__ && window.__NEXT_DATA__.props && window.__NEXT_DATA__.props.pageProps) {
                var pp = window.__NEXT_DATA__.props.pageProps;
                var data = (pp.serverResponse && pp.serverResponse.data) || pp.sharedConversation || pp.data;
                if (data && (data.mapping || data.linear_conversation)) {
                  dispatch(data);
                  return;
                }
              }

              var domTurns = extractDomTurns();
              var domImagesByTurn = domTurns.map(function(t) { return t.images || []; });
              var domAllImages = collectImages(document.querySelector('main') || document.body);

              // 2. Try ChatGPT same-origin backend API for full history & exact create_time timestamps
              var host = (window.location.hostname || '').toLowerCase();
              var href = window.location.href || '';
              if (host.indexOf('chatgpt.com') !== -1 || host.indexOf('chat.openai.com') !== -1) {
                var shareMatch = href.match(/\/share\/([A-Za-z0-9\-_]+)/);
                var convMatch = href.match(/\/c\/([A-Za-z0-9\-_]+)/);

                if (shareMatch) {
                  try {
                    var shareResp = await fetch('/backend-api/share/' + shareMatch[1], { credentials: 'include' });
                    if (shareResp.ok) {
                      var shareJson = await shareResp.json();
                      if (shareJson && (shareJson.mapping || shareJson.linear_conversation)) {
                        dispatch({
                          apiData: shareJson,
                          domTurnImages: domImagesByTurn,
                          domAllImages: domAllImages,
                          title: document.title || ''
                        });
                        return;
                      }
                    }
                  } catch (e) {}
                }

                if (convMatch) {
                  try {
                    var sessResp = await fetch('/api/auth/session', { credentials: 'include' });
                    if (sessResp.ok) {
                      var sess = await sessResp.json();
                      var token = sess && sess.accessToken;
                      if (token) {
                        var convResp = await fetch('/backend-api/conversation/' + convMatch[1], {
                          credentials: 'include',
                          headers: { 'Authorization': 'Bearer ' + token }
                        });
                        if (convResp.ok) {
                          var convJson = await convResp.json();
                          if (convJson && (convJson.mapping || convJson.linear_conversation)) {
                            dispatch({
                              apiData: convJson,
                              domTurnImages: domImagesByTurn,
                              domAllImages: domAllImages,
                              title: document.title || ''
                            });
                            return;
                          }
                        }
                      }
                    }
                  } catch (e) {}
                }
              }

              // 3. Fall back to extracted DOM turns
              if (domTurns.length > 0) {
                var h1 = document.querySelector('h1');
                var pageTitle = (document.title || (h1 && h1.innerText ? h1.innerText : '')).trim();
                var timeHeader = document.querySelector('header time, main time');
                var snapshotLabel = timeHeader ? (timeHeader.innerText || '').trim() : '';
                dispatch({
                  title: pageTitle,
                  snapshotLabel: snapshotLabel,
                  turns: domTurns
                });
                return;
              }

              var bodyText = (document.body && document.body.innerText ? document.body.innerText : '').toLowerCase();
              if (bodyText.indexOf('unable to load conversation') !== -1 ||
                  bodyText.indexOf('conversation not found') !== -1 ||
                  bodyText.indexOf('this shared link has been deleted') !== -1 ||
                  (bodyText.indexOf('not found') !== -1 && bodyText.length < 400)) {
                dispatch({ error: 'This shared conversation link is unavailable or deleted.' });
                return;
              }

              var roleCount = document.querySelectorAll('[data-message-author-role], user-query, model-response, [data-testid="user-message"]').length;
              var articleCount = document.querySelectorAll('article, .prose, .ds-markdown').length;
              dispatch({
                empty: true,
                debug: 'host=' + host + ' roles=' + roleCount + ' blocks=' + articleCount
              });
            } catch (err) {
              dispatch({ error: 'Extraction failed: ' + (err && err.message ? err.message : 'Unknown error') });
            }
          })();
        })();
    """
}
