package com.example.data.parser

import com.example.domain.model.ChatTurn
import com.example.domain.model.ConversationTranscript
import com.example.domain.model.ImageAttachment
import com.example.domain.model.SpeakerRole
import com.squareup.moshi.JsonReader
import okio.Buffer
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
        """https?://(?:www\.)?(?:chatgpt\.com|chat\.openai\.com)/(?:share|s|c)/[A-Za-z0-9\-_]+(?:\?[^\s]*)?""",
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

    fun extractValidShareUrl(rawInput: String): String? {
        val match = shareUrlRegex.find(rawInput.trim()) ?: return null
        return match.value.trimEnd('.', ',', ')', ']', '"', '\'')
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

        if (root.has("error") || root.bool("empty") == true) {
            return null
        }

        // If bridge wrapped official API JSON alongside DOM-resolved images
        val apiPayload = root.obj("apiData")
        if (apiPayload != null) {
            val domImagesByTurn = parseDomImagesByTurn(root.arr("domTurnImages"))
            val parsedApi = parseConversationDataObject(apiPayload, sourceUrl, root.str("title"))
            if (parsedApi != null && parsedApi.turns.isNotEmpty()) {
                if (domImagesByTurn.isEmpty()) return parsedApi
                val mergedTurns = parsedApi.turns.mapIndexed { idx, turn ->
                    if (turn.images.isNotEmpty()) {
                        turn
                    } else {
                        val fallbackImages = domImagesByTurn.getOrNull(idx).orEmpty()
                        if (fallbackImages.isNotEmpty()) turn.copy(images = fallbackImages) else turn
                    }
                }
                return parsedApi.copy(turns = mergedTurns)
            }
        }

        if (root.has("mapping") || root.has("linear_conversation")) {
            return parseConversationDataObject(root, sourceUrl, root.str("title"))
        }

        val rawTitle = root.str("title").orEmpty().trim()
            .removePrefix("ChatGPT - ")
            .removeSuffix(" | ChatGPT")
            .ifBlank { "ChatGPT Conversation" }
        val snapshotLabel = root.str("snapshotLabel")?.trim()?.ifBlank { null }
        val modelSlug = root.str("modelSlug")?.trim()?.ifBlank { null }
        val turnsArray = root.arr("turns")?.list ?: return null

        val turns = mutableListOf<ChatTurn>()
        for (itemVal in turnsArray) {
            val item = itemVal as? JsonVal.Obj ?: continue
            val roleStr = item.str("role").orEmpty().lowercase(Locale.US)
            val role = when (roleStr) {
                "user" -> SpeakerRole.USER
                "assistant" -> SpeakerRole.ASSISTANT
                else -> continue
            }
            val text = item.str("text").orEmpty().trim()
            val timestampEpoch = item.num("createTime")?.takeIf { !it.isNaN() && it > 0 }
            val timestampText = item.str("timestampText")?.trim()?.ifBlank { null }
                ?: timestampEpoch?.let { formatEpochSeconds(it) }

            val images = extractImageList(item.arr("images"), sourceUrl)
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

    private fun parseDomImagesByTurn(arr: JsonVal.Arr?): List<List<ImageAttachment>> {
        if (arr == null) return emptyList()
        return arr.list.map { entry ->
            extractImageList(entry as? JsonVal.Arr, "https://chatgpt.com")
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

    private fun parseConversationDataObject(
        dataObj: JsonVal.Obj,
        sourceUrl: String,
        fallbackTitle: String?,
    ): ConversationTranscript? {
        val title = dataObj.str("title").orEmpty().trim()
            .ifBlank { fallbackTitle ?: "ChatGPT Conversation" }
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
                        if (partType == "image_asset_pointer" || part.has("asset_pointer")) {
                            val rawUrl = part.str("url").orEmpty().ifBlank {
                                part.str("asset_pointer").orEmpty()
                            }
                            val resolved = resolveImageUrl(rawUrl, sourceUrl)
                            if (resolved.startsWith("http://") || resolved.startsWith("https://")) {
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
        if (rawText.isEmpty() && images.isEmpty()) return null

        val createTime = message.num("create_time")?.takeIf { !it.isNaN() && it > 0 }
        val timestampLabel = createTime?.let { formatEpochSeconds(it) }

        return ChatTurn(
            index = index,
            role = role,
            timestampEpochSec = createTime,
            timestampLabel = timestampLabel,
            rawText = rawText,
            blocks = MarkdownBlockParser.parse(rawText),
            images = images,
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

    fun formatEpochSeconds(epochSeconds: Double): String {
        val millis = (epochSeconds * 1000.0).toLong()
        val formatter = SimpleDateFormat("MMM d, yyyy · h:mm a", Locale.US)
        return formatter.format(Date(millis))
    }

    private fun resolveImageUrl(rawUrl: String, pageUrl: String): String {
        if (rawUrl.isBlank()) return ""
        if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://") || rawUrl.startsWith("data:image/")) {
            return rawUrl
        }
        if (rawUrl.startsWith("//")) return "https:$rawUrl"
        if (rawUrl.startsWith("/")) {
            val host = if (pageUrl.contains("chat.openai.com")) "https://chat.openai.com" else "https://chatgpt.com"
            return "$host$rawUrl"
        }
        return rawUrl
    }

    /**
     * Async JavaScript extractor that runs inside WebView and posts directly to
     * window.ThreadPressBridge.postExtraction(jsonString).
     * Tries: (1) __NEXT_DATA__, (2) ChatGPT same-origin backend API (for exact timestamps & full history),
     * and (3) multi-selector DOM extraction.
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

          function collectImages(container) {
            var images = [];
            var seen = {};
            try {
              container.querySelectorAll('img').forEach(function(img) {
                var src = img.currentSrc || img.src || img.getAttribute('src') || '';
                var w = img.naturalWidth || img.width || 0;
                var h = img.naturalHeight || img.height || 0;
                var isTinyIcon = (w > 0 && w <= 32) && (h > 0 && h <= 32);
                if (src && !seen[src] && src.indexOf('data:image/svg') !== 0 && !isTinyIcon) {
                  var alt = (img.getAttribute('alt') || '').trim();
                  if (alt.toLowerCase().indexOf('avatar') === -1 && src.indexOf('gravatar') === -1) {
                    seen[src] = true;
                    images.push({ url: src, alt: alt });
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

          function extractDomTurns() {
            var turns = [];
            var messageNodes = document.querySelectorAll('[data-message-author-role]');
            if (messageNodes && messageNodes.length > 0) {
              messageNodes.forEach(function(node) {
                var role = node.getAttribute('data-message-author-role') || '';
                if (role !== 'user' && role !== 'assistant') return;
                var turnWrapper = node.closest('article') || node.parentElement || node;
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
              var articles = document.querySelectorAll('article[data-testid^="conversation-turn-"], [data-turn], main article');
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

              // 2. Try ChatGPT same-origin backend API for full history & exact create_time timestamps
              var href = window.location.href || '';
              var shareMatch = href.match(/\/share\/([A-Za-z0-9\-_]+)/);
              var convMatch = href.match(/\/c\/([A-Za-z0-9\-_]+)/);

              if (shareMatch) {
                try {
                  var shareResp = await fetch('/backend-api/share/' + shareMatch[1], { credentials: 'include' });
                  if (shareResp.ok) {
                    var shareJson = await shareResp.json();
                    if (shareJson && (shareJson.mapping || shareJson.linear_conversation)) {
                      dispatch({ apiData: shareJson, domTurnImages: domImagesByTurn, title: document.title || '' });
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
                          dispatch({ apiData: convJson, domTurnImages: domImagesByTurn, title: document.title || '' });
                          return;
                        }
                      }
                    }
                  }
                } catch (e) {}
              }

              // 3. Fall back to extracted DOM turns
              if (domTurns.length > 0) {
                var h1 = document.querySelector('h1');
                var pageTitle = (h1 && h1.innerText ? h1.innerText : document.title || '').trim();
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
                dispatch({ error: 'ChatGPT reported this conversation link is unavailable or deleted.' });
                return;
              }

              var roleCount = document.querySelectorAll('[data-message-author-role]').length;
              var articleCount = document.querySelectorAll('article').length;
              dispatch({
                empty: true,
                debug: 'url=' + window.location.pathname + ' roles=' + roleCount + ' articles=' + articleCount
              });
            } catch (err) {
              dispatch({ error: 'Extraction failed: ' + (err && err.message ? err.message : 'Unknown error') });
            }
          })();
        })();
    """
}
