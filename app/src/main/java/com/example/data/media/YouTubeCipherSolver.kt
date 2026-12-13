package com.example.data.media

import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure-Kotlin YouTube base.js signatureCipher descrambler.
 * Parses the signature transformation sequence (reverse / splice / char-swap)
 * from YouTube's player JS so TVHTML5 / WEB_EMBEDDED_PLAYER / Watch HTML streams resolve cleanly.
 */
object YouTubeCipherSolver {

    sealed interface CipherOp {
        data object Reverse : CipherOp
        data class Splice(val count: Int) : CipherOp
        data class Swap(val index: Int) : CipherOp
    }

    private val cache = ConcurrentHashMap<String, List<CipherOp>>()

    fun getOrParseProgram(jsUrl: String, jsContentProvider: () -> String): List<CipherOp>? {
        cache[jsUrl]?.let { return it }
        val js = jsContentProvider()
        if (js.isBlank()) return null
        val ops = parseCipherOperations(js) ?: return null
        cache[jsUrl] = ops
        return ops
    }

    fun extractPlayerJsUrl(html: String): String? {
        val patterns = listOf(
            Regex(""""jsUrl"\s*:\s*"([^"]*base\.js[^"]*)""""),
            Regex(""""PLAYER_JS_URL"\s*:\s*"([^"]*base\.js[^"]*)""""),
            Regex("""src=["'](/s/player/[^"']*base\.js[^"']*)["']"""),
        )
        for (re in patterns) {
            val raw = re.find(html)?.groupValues?.getOrNull(1)
                ?.replace("""\/""", "/")
                ?.replace("\\u002F", "/", ignoreCase = true)
                ?.trim()
                ?: continue
            if (raw.startsWith("http")) return raw
            if (raw.startsWith("/")) return "https://www.youtube.com$raw"
        }
        return null
    }

    fun parseCipherOperations(playerJs: String): List<CipherOp>? {
        val fnPatterns = listOf(
            Regex("""(?:var\s+|[A-Za-z0-9_$]+\s*\.\s*|[;,\s])?[A-Za-z0-9_$]+\s*=\s*function\(\s*a\s*\)\s*\{\s*a=a\.split\(\s*""\s*\)\s*;(.*?)return\s+a\.join\(\s*""\s*\)\s*;?\s*\}""", RegexOption.DOT_MATCHES_ALL),
            Regex("""function\s+[A-Za-z0-9_$]+\(\s*a\s*\)\s*\{\s*a=a\.split\(\s*""\s*\)\s*;(.*?)return\s+a\.join\(\s*""\s*\)\s*;?\s*\}""", RegexOption.DOT_MATCHES_ALL),
        )
        val body = fnPatterns.firstNotNullOfOrNull { it.find(playerJs)?.groupValues?.getOrNull(1) }
            ?: return null

        val callRe = Regex("""([A-Za-z0-9_$]+)(?:\.([A-Za-z0-9_$]+)|\["([^"]+)"\]|\['([^']+)'\])\(\s*a(?:\s*,\s*(\d+))?\s*\)""")
        val calls = callRe.findAll(body).toList()
        if (calls.isEmpty()) return null

        val helperObjName = calls.first().groupValues[1]
        val escapedHelper = Regex.escape(helperObjName)
        val helperStartMatch = Regex("""(?:var\s+|[,;]\s*)$escapedHelper\s*=\s*\{""").find(playerJs)
            ?: return null
        val braceStart = helperStartMatch.range.last
        var depth = 0
        var inSingle = false
        var inDouble = false
        var escaped = false
        var braceEnd = -1
        for (i in braceStart until playerJs.length) {
            val ch = playerJs[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && (inSingle || inDouble)) {
                escaped = true
                continue
            }
            if (ch == '\'' && !inDouble) {
                inSingle = !inSingle
                continue
            }
            if (ch == '"' && !inSingle) {
                inDouble = !inDouble
                continue
            }
            if (!inSingle && !inDouble) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) {
                        braceEnd = i
                        break
                    }
                }
            }
        }
        if (braceEnd <= braceStart) return null
        val helperBody = playerJs.substring(braceStart + 1, braceEnd)

        val methodKinds = mutableMapOf<String, String>()
        val methodRe = Regex("""([A-Za-z0-9_$]+)\s*:\s*function\s*\([^)]*\)\s*\{([^}]*)\}""")
        for (m in methodRe.findAll(helperBody)) {
            val mName = m.groupValues[1]
            val mBody = m.groupValues[2]
            val kind = when {
                mBody.contains(".reverse(") -> "reverse"
                mBody.contains(".splice(") -> "splice"
                mBody.contains("[0]") && (mBody.contains("%") || mBody.contains("length")) -> "swap"
                else -> continue
            }
            methodKinds[mName] = kind
        }
        if (methodKinds.isEmpty()) return null

        val ops = mutableListOf<CipherOp>()
        for (c in calls) {
            val mName = c.groupValues[2].ifBlank { c.groupValues[3] }.ifBlank { c.groupValues[4] }
            val arg = c.groupValues[5].toIntOrNull() ?: 0
            when (methodKinds[mName]) {
                "reverse" -> ops.add(CipherOp.Reverse)
                "splice" -> ops.add(CipherOp.Splice(arg))
                "swap" -> ops.add(CipherOp.Swap(arg))
            }
        }
        return ops.takeIf { it.isNotEmpty() }
    }

    fun executeOps(signature: String, ops: List<CipherOp>): String {
        val chars = signature.toMutableList()
        for (op in ops) {
            when (op) {
                CipherOp.Reverse -> chars.reverse()
                is CipherOp.Splice -> {
                    val removeCount = op.count.coerceIn(0, chars.size)
                    repeat(removeCount) {
                        if (chars.isNotEmpty()) chars.removeAt(0)
                    }
                }
                is CipherOp.Swap -> {
                    if (chars.isNotEmpty()) {
                        val target = op.index % chars.size
                        val tmp = chars[0]
                        chars[0] = chars[target]
                        chars[target] = tmp
                    }
                }
            }
        }
        return chars.joinToString("")
    }

    fun decipherSignatureCipherUrl(
        signatureCipher: String,
        ops: List<CipherOp>,
    ): String? {
        if (signatureCipher.isBlank()) return null
        val params = LinkedHashMap<String, String>()
        for (pair in signatureCipher.split("&")) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = runCatching { URLDecoder.decode(pair.substring(0, eq), "UTF-8") }.getOrDefault(pair.substring(0, eq))
                val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault(pair.substring(eq + 1))
                params[k] = v
            }
        }
        val baseUrl = params["url"]?.takeIf { it.startsWith("http") } ?: return null
        val encSig = params["s"] ?: return baseUrl
        val sigParamName = params["sp"]?.takeIf { it.isNotBlank() } ?: "signature"
        val decodedSig = executeOps(encSig, ops)
        val sep = if (baseUrl.contains("?")) "&" else "?"
        val encodedSig = java.net.URLEncoder.encode(decodedSig, "UTF-8")
        return "$baseUrl$sep$sigParamName=$encodedSig"
    }
}
