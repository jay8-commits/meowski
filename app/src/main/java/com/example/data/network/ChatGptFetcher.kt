package com.example.data.network

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import android.webkit.CookieManager
import com.example.data.parser.ChatGptShareParser
import com.example.domain.model.ConversationTranscript
import com.example.domain.model.ImageAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

sealed interface FetchOutcome {
    data class Success(val transcript: ConversationTranscript) : FetchOutcome
    data class NeedsBrowserVerification(val url: String) : FetchOutcome
    data class Error(val message: String) : FetchOutcome
}

class ChatGptFetcher(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun fetchSharePage(url: String): FetchOutcome = withContext(Dispatchers.IO) {
        try {
            val cookieHeader = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
            val requestBuilder = Request.Builder()
                .url(url)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
                )
                .header(
                    "Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                )
                .header("Accept-Language", "en-US,en;q=0.9")
            if (!cookieHeader.isNullOrBlank()) {
                requestBuilder.header("Cookie", cookieHeader)
            }

            client.newCall(requestBuilder.build()).execute().use { response ->
                val html = response.body?.string().orEmpty()
                if (response.code == 403 || response.code == 503 || ChatGptShareParser.isBotChallenge(html)) {
                    return@withContext FetchOutcome.NeedsBrowserVerification(url)
                }
                if (!response.isSuccessful) {
                    if (response.code == 404) {
                        return@withContext FetchOutcome.Error(
                            "This shared conversation link could not be found (404). Make sure the link is still active."
                        )
                    }
                    return@withContext FetchOutcome.NeedsBrowserVerification(url)
                }

                val parsed = ChatGptShareParser.parseHtml(html, url)
                if (parsed != null && parsed.turns.isNotEmpty()) {
                    FetchOutcome.Success(parsed)
                } else {
                    // Page uses client-side hydration; fall back to interactive WebView extractor
                    FetchOutcome.NeedsBrowserVerification(url)
                }
            }
        } catch (e: Exception) {
            FetchOutcome.Error(
                e.message?.let { "Network error: $it" }
                    ?: "Could not reach the shared page. Check your internet connection and try again."
            )
        }
    }

    suspend fun downloadImages(
        transcript: ConversationTranscript,
        onProgress: (completed: Int, total: Int) -> Unit,
    ): ConversationTranscript = withContext(Dispatchers.IO) {
        val total = transcript.turns.sumOf { it.images.size }
        if (total == 0) return@withContext transcript

        val imageCacheDir = File(context.cacheDir, "chat_images").apply {
            if (!exists()) mkdirs()
        }
        val pageReferer = runCatching {
            val uri = java.net.URI(transcript.sourceUrl)
            if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
                "${uri.scheme}://${uri.host}/"
            } else null
        }.getOrNull()

        var completed = 0
        val updatedTurns = transcript.turns.map { turn ->
            if (turn.images.isEmpty()) return@map turn
            val downloaded = turn.images.mapIndexed { idx, attachment ->
                val savedPath = downloadSingleImage(
                    url = attachment.sourceUrl,
                    referer = pageReferer,
                    targetFile = File(imageCacheDir, "turn_${turn.index}_img_${idx}_${System.currentTimeMillis()}.bin"),
                )
                completed++
                onProgress(completed, total)
                if (savedPath != null) attachment.copy(localFilePath = savedPath) else attachment
            }
            turn.copy(images = downloaded)
        }

        transcript.copy(turns = updatedTurns)
    }

    fun clearCachedImages() {
        runCatching {
            File(context.cacheDir, "chat_images").deleteRecursively()
        }
    }

    private fun downloadSingleImage(url: String, referer: String?, targetFile: File): String? {
        return runCatching {
            if (url.startsWith("data:image/")) {
                val base64Part = url.substringAfter("base64,", "")
                if (base64Part.isBlank()) return null
                val bytes = Base64.decode(base64Part, Base64.DEFAULT)
                targetFile.writeBytes(bytes)
                return if (isValidBitmapFile(targetFile)) targetFile.absolutePath else {
                    targetFile.delete()
                    null
                }
            }

            if (executeImageRequest(url, referer, targetFile)) {
                return targetFile.absolutePath
            }
            // Retry without Referer in case third-party web host blocks cross-site referers
            if (!referer.isNullOrBlank() && executeImageRequest(url, null, targetFile)) {
                return targetFile.absolutePath
            }
            null
        }.getOrNull()
    }

    private fun executeImageRequest(url: String, referer: String?, targetFile: File): Boolean {
        val cookieHeader = runCatching { CookieManager.getInstance().getCookie(url) }.getOrNull()
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
            )
        if (!referer.isNullOrBlank()) {
            reqBuilder.header("Referer", referer)
        }
        if (!cookieHeader.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookieHeader)
        }

        client.newCall(reqBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) return false
            val body = response.body ?: return false
            targetFile.outputStream().use { out ->
                body.byteStream().use { input ->
                    input.copyTo(out)
                }
            }
            return if (isValidBitmapFile(targetFile)) {
                true
            } else {
                targetFile.delete()
                false
            }
        }
    }

    private fun isValidBitmapFile(file: File): Boolean {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        return opts.outWidth > 0 && opts.outHeight > 0
    }
}
