package com.example.data.parser

import com.example.domain.model.ContentBlock
import com.example.domain.model.ImageAttachment

object MarkdownBlockParser {

    private val headingRegex = Regex("^(#{1,4})\\s+(.+)$")
    private val orderedListRegex = Regex("^\\d+[.)]\\s+(.+)$")
    private val unorderedListRegex = Regex("^[-*•]\\s+(.+)$")
    private val markdownImageRegex = Regex("!\\[([^\\]]*)]\\((https?://[^)\\s]+|data:image/[^)\\s]+)\\)")
    private val linkRegex = Regex("\\[([^\\]]+)]\\((https?://[^)]+)\\)")
    private val boldRegex = Regex("(\\*\\*|__)(.*?)\\1")
    private val italicRegex = Regex("(?<!\\*)\\*(?!\\*)([^*]+)(?<!\\*)\\*(?!\\*)")
    private val inlineCodeRegex = Regex("`([^`]+)`")

    fun extractMarkdownImages(rawMarkdown: String): List<ImageAttachment> {
        return markdownImageRegex.findAll(rawMarkdown).mapNotNull { match ->
            val url = match.groupValues[2].trim()
            if (url.isBlank()) null
            else ImageAttachment(
                sourceUrl = url,
                altText = match.groupValues[1].trim(),
            )
        }.toList()
    }

    fun parse(rawMarkdown: String): List<ContentBlock> {
        val withoutImageTags = markdownImageRegex.replace(rawMarkdown, "")
        val normalized = withoutImageTags.replace("\r\n", "\n").trim()
        if (normalized.isEmpty()) return emptyList()

        val lines = normalized.split("\n")
        val blocks = mutableListOf<ContentBlock>()
        var i = 0

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()

            if (trimmed.isEmpty()) {
                i++
                continue
            }

            // Fenced code block
            if (trimmed.startsWith("```")) {
                val lang = trimmed.removePrefix("```").trim()
                val codeLines = mutableListOf<String>()
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    codeLines.add(lines[i])
                    i++
                }
                if (i < lines.size) i++
                blocks.add(ContentBlock.CodeBlock(lang, codeLines.joinToString("\n").trimEnd()))
                continue
            }

            // Heading
            val headingMatch = headingRegex.matchEntire(trimmed)
            if (headingMatch != null) {
                val level = headingMatch.groupValues[1].length
                val text = cleanInline(headingMatch.groupValues[2])
                blocks.add(ContentBlock.Heading(level, text))
                i++
                continue
            }

            // Blockquote
            if (trimmed.startsWith(">")) {
                val quoteLines = mutableListOf<String>()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    quoteLines.add(cleanInline(lines[i].trim().removePrefix(">").trim()))
                    i++
                }
                blocks.add(ContentBlock.Quote(quoteLines.joinToString("\n")))
                continue
            }

            // Unordered list
            if (unorderedListRegex.matches(trimmed)) {
                val items = mutableListOf<String>()
                while (i < lines.size) {
                    val itemMatch = unorderedListRegex.matchEntire(lines[i].trim()) ?: break
                    items.add(cleanInline(itemMatch.groupValues[1]))
                    i++
                }
                blocks.add(ContentBlock.BulletList(items, ordered = false))
                continue
            }

            // Ordered list
            if (orderedListRegex.matches(trimmed)) {
                val items = mutableListOf<String>()
                while (i < lines.size) {
                    val itemMatch = orderedListRegex.matchEntire(lines[i].trim()) ?: break
                    items.add(cleanInline(itemMatch.groupValues[1]))
                    i++
                }
                blocks.add(ContentBlock.BulletList(items, ordered = true))
                continue
            }

            // Standard paragraph
            val paraLines = mutableListOf<String>()
            while (i < lines.size) {
                val current = lines[i].trim()
                if (current.isEmpty() ||
                    current.startsWith("```") ||
                    headingRegex.matches(current) ||
                    current.startsWith(">") ||
                    unorderedListRegex.matches(current) ||
                    orderedListRegex.matches(current)
                ) {
                    break
                }
                paraLines.add(cleanInline(current))
                i++
            }
            val joined = paraLines.joinToString(" ").trim()
            if (joined.isNotEmpty()) {
                blocks.add(ContentBlock.Paragraph(joined))
            }
        }

        return blocks
    }

    fun cleanInline(text: String): String {
        var result = text
        result = linkRegex.replace(result) { match ->
            "${match.groupValues[1]} (${match.groupValues[2]})"
        }
        result = boldRegex.replace(result) { match -> match.groupValues[2] }
        result = italicRegex.replace(result) { match -> match.groupValues[1] }
        result = inlineCodeRegex.replace(result) { match -> match.groupValues[1] }
        return result.trim()
    }
}
