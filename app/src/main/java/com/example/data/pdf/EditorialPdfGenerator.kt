package com.example.data.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.example.domain.model.ChatTurn
import com.example.domain.model.ContentBlock
import com.example.domain.model.ConversationTranscript
import com.example.domain.model.ImageAttachment
import com.example.domain.model.PdfExportOptions
import com.example.domain.model.SpeakerRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class GeneratedPdfInfo(
    val tempFile: File,
    val pageCount: Int,
)

class EditorialPdfGenerator(private val context: Context) {

    private val marginX = 44f
    private val topMargin = 48f
    private val bottomMargin = 48f

    private val inkColor = Color.rgb(26, 28, 26)
    private val mutedInk = Color.rgb(92, 97, 91)
    private val hairlineColor = Color.rgb(217, 208, 195)
    private val paperCardColor = Color.rgb(245, 240, 231)
    private val codeBgColor = Color.rgb(240, 236, 229)
    private val codeBorderColor = Color.rgb(209, 200, 187)
    private val sageAccent = Color.rgb(29, 77, 62)
    private val sageTint = Color.rgb(225, 240, 234)
    private val terracottaAccent = Color.rgb(184, 86, 56)
    private val terracottaTint = Color.rgb(250, 230, 223)

    private val serifTypeface: Typeface by lazy {
        runCatching { ResourcesCompat.getFont(context, R.font.newsreader) }.getOrNull() ?: Typeface.SERIF
    }
    private val sansTypeface: Typeface by lazy {
        runCatching { ResourcesCompat.getFont(context, R.font.plus_jakarta_sans) }.getOrNull() ?: Typeface.SANS_SERIF
    }
    private val monoTypeface: Typeface by lazy {
        runCatching { ResourcesCompat.getFont(context, R.font.jetbrains_mono) }.getOrNull() ?: Typeface.MONOSPACE
    }

    suspend fun generate(
        transcript: ConversationTranscript,
        options: PdfExportOptions,
        onPageStarted: (Int) -> Unit,
    ): GeneratedPdfInfo = withContext(Dispatchers.IO) {
        val pageWidth = options.pageSize.widthPoints
        val pageHeight = options.pageSize.heightPoints
        val contentWidth = (pageWidth - marginX * 2).toInt()
        val maxContentY = pageHeight - bottomMargin

        val pdfDocument = PdfDocument()
        var currentPageNumber = 0
        var page: PdfDocument.Page? = null
        var canvas: Canvas? = null
        var cursorY = topMargin

        fun finishCurrentPage() {
            val activePage = page ?: return
            val activeCanvas = canvas ?: return
            drawFooter(activeCanvas, pageWidth, pageHeight, currentPageNumber)
            pdfDocument.finishPage(activePage)
            page = null
            canvas = null
        }

        fun startNewPage() {
            finishCurrentPage()
            currentPageNumber++
            onPageStarted(currentPageNumber)
            val pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, currentPageNumber).create()
            val newPage = pdfDocument.startPage(pageInfo)
            page = newPage
            canvas = newPage.canvas
            canvas?.drawColor(Color.WHITE)
            cursorY = topMargin
            if (currentPageNumber > 1) {
                drawRunningHeader(newPage.canvas, transcript.title, pageWidth)
                cursorY += 22f
            }
        }

        fun ensureSpace(requiredHeight: Float) {
            if (canvas == null || cursorY + requiredHeight > maxContentY) {
                startNewPage()
            }
        }

        try {
            startNewPage()

            // Editorial Title Masthead
            cursorY = drawMasthead(
                canvas = canvas!!,
                transcript = transcript,
                options = options,
                contentWidth = contentWidth,
                startY = cursorY,
            )

            // Render each conversation turn
            for (turn in transcript.turns) {
                ensureSpace(64f)
                cursorY = drawTurnHeader(
                    canvas = canvas!!,
                    turn = turn,
                    providerName = transcript.provider.displayName,
                    includeTimestamps = options.includeTimestamps,
                    contentWidth = contentWidth,
                    startY = cursorY,
                )

                val blocks = turn.blocks.ifEmpty {
                    listOf(ContentBlock.Paragraph(turn.rawText))
                }

                for (block in blocks) {
                    cursorY = drawContentBlock(
                        block = block,
                        contentWidth = contentWidth,
                        maxContentY = maxContentY,
                        getCanvas = { canvas!! },
                        getCursorY = { cursorY },
                        ensureSpace = ::ensureSpace,
                        startNewPage = ::startNewPage,
                    )
                }

                if (options.includeImages && turn.images.isNotEmpty()) {
                    for (img in turn.images) {
                        cursorY = drawImageAttachment(
                            attachment = img,
                            contentWidth = contentWidth,
                            maxPageContentHeight = maxContentY - topMargin - 40f,
                            getCanvas = { canvas!! },
                            getCursorY = { cursorY },
                            ensureSpace = ::ensureSpace,
                        )
                    }
                }

                // Divider between turns
                ensureSpace(16f)
                val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = hairlineColor
                    strokeWidth = 0.8f
                }
                cursorY += 4f
                canvas!!.drawLine(marginX, cursorY, pageWidth - marginX, cursorY, dividerPaint)
                cursorY += 14f
            }

            finishCurrentPage()

            val outDir = File(context.cacheDir, "pdf_build").apply { if (!exists()) mkdirs() }
            val outFile = File(outDir, "build_${System.currentTimeMillis()}.pdf")
            outFile.outputStream().use { stream ->
                pdfDocument.writeTo(stream)
            }
            GeneratedPdfInfo(tempFile = outFile, pageCount = currentPageNumber)
        } finally {
            runCatching { finishCurrentPage() }
            runCatching { pdfDocument.close() }
        }
    }

    private fun drawMasthead(
        canvas: Canvas,
        transcript: ConversationTranscript,
        options: PdfExportOptions,
        contentWidth: Int,
        startY: Float,
    ): Float {
        var y = startY
        val kickerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = sageAccent
            textSize = 8.5f
            typeface = Typeface.create(monoTypeface, Typeface.BOLD)
            letterSpacing = 0.08f
        }
        canvas.drawText(
            "GIZMO DOWNLOADER · ${transcript.provider.displayName.uppercase(Locale.US)} CONVERSATION ARCHIVE",
            marginX,
            y + 8f,
            kickerPaint,
        )
        y += 18f

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkColor
            textSize = 20f
            typeface = Typeface.create(serifTypeface, Typeface.BOLD)
        }
        val titleLayout = buildStaticLayout(transcript.title, titlePaint, contentWidth, 1.15f)
        canvas.save()
        canvas.translate(marginX, y)
        titleLayout.draw(canvas)
        canvas.restore()
        y += titleLayout.height + 10f

        // Metadata box
        val exportedAt = SimpleDateFormat("MMM d, yyyy · h:mm a", Locale.US)
            .format(Date(transcript.capturedAtEpochMs))
        val imageCount = transcript.turns.sumOf { it.images.size }
        val metaParts = buildList {
            add("${transcript.turns.size} messages")
            if (options.includeImages && imageCount > 0) add("$imageCount images")
            transcript.modelSlug?.let { add("Model: $it") }
            transcript.snapshotTimestampLabel?.let { add(it) }
            add("Exported $exportedAt")
        }
        val metaText = "${metaParts.joinToString("  •  ")}\nSource: ${transcript.sourceUrl}"

        val metaPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedInk
            textSize = 8.5f
            typeface = sansTypeface
        }
        val metaLayout = buildStaticLayout(metaText, metaPaint, contentWidth - 20, 1.35f)
        val boxHeight = metaLayout.height + 16f

        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = paperCardColor
            style = Paint.Style.FILL
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = hairlineColor
            style = Paint.Style.STROKE
            strokeWidth = 0.9f
        }
        val rect = RectF(marginX, y, marginX + contentWidth, y + boxHeight)
        canvas.drawRoundRect(rect, 6f, 6f, boxPaint)
        canvas.drawRoundRect(rect, 6f, 6f, borderPaint)

        canvas.save()
        canvas.translate(marginX + 10f, y + 8f)
        metaLayout.draw(canvas)
        canvas.restore()

        return y + boxHeight + 18f
    }

    private fun drawTurnHeader(
        canvas: Canvas,
        turn: ChatTurn,
        providerName: String,
        includeTimestamps: Boolean,
        contentWidth: Int,
        startY: Float,
    ): Float {
        val isUser = turn.role == SpeakerRole.USER
        val pillBgColor = if (isUser) terracottaTint else sageTint
        val pillTextColor = if (isUser) terracottaAccent else sageAccent
        val label = if (isUser) {
            turn.role.displayName.uppercase(Locale.US)
        } else {
            providerName.uppercase(Locale.US)
        }

        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pillBgColor
            style = Paint.Style.FILL
        }
        val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pillTextColor
            textSize = 8.5f
            typeface = Typeface.create(sansTypeface, Typeface.BOLD)
            letterSpacing = 0.06f
        }

        val textWidth = labelPaint.measureText(label)
        val pillWidth = textWidth + 14f
        val pillHeight = 16f
        val pillRect = RectF(marginX, startY, marginX + pillWidth, startY + pillHeight)
        canvas.drawRoundRect(pillRect, 4f, 4f, pillPaint)
        canvas.drawText(label, marginX + 7f, startY + 11.5f, labelPaint)

        if (includeTimestamps) {
            val stamp = turn.timestampLabel ?: "Turn #${turn.index}"
            val timePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = mutedInk
                textSize = 8f
                typeface = monoTypeface
            }
            val stampWidth = timePaint.measureText(stamp)
            canvas.drawText(
                stamp,
                marginX + contentWidth - stampWidth,
                startY + 11.5f,
                timePaint,
            )
        }

        return startY + pillHeight + 7f
    }

    private fun drawContentBlock(
        block: ContentBlock,
        contentWidth: Int,
        maxContentY: Float,
        getCanvas: () -> Canvas,
        getCursorY: () -> Float,
        ensureSpace: (Float) -> Unit,
        startNewPage: () -> Unit,
    ): Float {
        return when (block) {
            is ContentBlock.Heading -> {
                val size = when (block.level) {
                    1 -> 13.5f
                    2 -> 12f
                    else -> 11f
                }
                val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = inkColor
                    textSize = size
                    typeface = Typeface.create(sansTypeface, Typeface.BOLD)
                }
                val layout = buildStaticLayout(block.text, paint, contentWidth, 1.25f)
                ensureSpace(layout.height + 10f)
                val y = getCursorY() + 3f
                getCanvas().save()
                getCanvas().translate(marginX, y)
                layout.draw(getCanvas())
                getCanvas().restore()
                y + layout.height + 6f
            }

            is ContentBlock.Paragraph -> {
                val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = inkColor
                    textSize = 10f
                    typeface = sansTypeface
                }
                drawPaginatedTextLayout(
                    text = block.text,
                    paint = paint,
                    width = contentWidth,
                    leftOffset = marginX,
                    lineSpacingMult = 1.38f,
                    bottomSpacing = 7f,
                    maxContentY = maxContentY,
                    getCanvas = getCanvas,
                    getCursorY = getCursorY,
                    startNewPage = startNewPage,
                )
            }

            is ContentBlock.BulletList -> {
                val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = inkColor
                    textSize = 10f
                    typeface = sansTypeface
                }
                var y = getCursorY()
                block.items.forEachIndexed { idx, item ->
                    val prefix = if (block.ordered) "${idx + 1}. " else "•  "
                    val layout = buildStaticLayout("$prefix$item", paint, contentWidth - 12, 1.36f)
                    if (y + layout.height > maxContentY) {
                        startNewPage()
                        y = getCursorY()
                    }
                    getCanvas().save()
                    getCanvas().translate(marginX + 12f, y)
                    layout.draw(getCanvas())
                    getCanvas().restore()
                    y += layout.height + 4f
                }
                y + 4f
            }

            is ContentBlock.Quote -> {
                val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = mutedInk
                    textSize = 9.8f
                    typeface = Typeface.create(sansTypeface, Typeface.ITALIC)
                }
                val layout = buildStaticLayout(block.text, paint, contentWidth - 16, 1.35f)
                ensureSpace(layout.height + 10f)
                val y = getCursorY()
                val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = terracottaAccent
                    strokeWidth = 2.5f
                }
                getCanvas().drawLine(marginX + 4f, y + 2f, marginX + 4f, y + layout.height, barPaint)
                getCanvas().save()
                getCanvas().translate(marginX + 14f, y)
                layout.draw(getCanvas())
                getCanvas().restore()
                y + layout.height + 8f
            }

            is ContentBlock.CodeBlock -> {
                val codePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = inkColor
                    textSize = 8.4f
                    typeface = monoTypeface
                }
                val headerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = mutedInk
                    textSize = 7.5f
                    typeface = Typeface.create(monoTypeface, Typeface.BOLD)
                }
                val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = codeBgColor
                    style = Paint.Style.FILL
                }
                val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = codeBorderColor
                    style = Paint.Style.STROKE
                    strokeWidth = 0.8f
                }

                val codeLines = block.code.split("\n")
                val innerWidth = contentWidth - 20
                var chunkLines = mutableListOf<String>()
                var y = getCursorY()

                fun flushCodeChunk(isFirstChunk: Boolean) {
                    if (chunkLines.isEmpty()) return
                    val chunkText = chunkLines.joinToString("\n")
                    val layout = buildStaticLayout(chunkText, codePaint, innerWidth, 1.3f)
                    val headerHeight = if (isFirstChunk && block.language.isNotBlank()) 14f else 0f
                    val boxHeight = layout.height + headerHeight + 16f
                    val rect = RectF(marginX, y, marginX + contentWidth, y + boxHeight)
                    getCanvas().drawRoundRect(rect, 5f, 5f, bgPaint)
                    getCanvas().drawRoundRect(rect, 5f, 5f, borderPaint)

                    if (headerHeight > 0f) {
                        getCanvas().drawText(
                            block.language.uppercase(Locale.US),
                            marginX + 10f,
                            y + 15f,
                            headerPaint,
                        )
                    }
                    getCanvas().save()
                    getCanvas().translate(marginX + 10f, y + 8f + headerHeight)
                    layout.draw(getCanvas())
                    getCanvas().restore()
                    y += boxHeight + 8f
                    chunkLines = mutableListOf()
                }

                var firstChunk = true
                for (line in codeLines) {
                    val testText = (chunkLines + line).joinToString("\n")
                    val testLayout = buildStaticLayout(testText, codePaint, innerWidth, 1.3f)
                    val headerH = if (firstChunk && block.language.isNotBlank()) 14f else 0f
                    if (y + testLayout.height + headerH + 20f > maxContentY && chunkLines.isNotEmpty()) {
                        flushCodeChunk(firstChunk)
                        firstChunk = false
                        startNewPage()
                        y = getCursorY()
                    }
                    chunkLines.add(line)
                }
                flushCodeChunk(firstChunk)
                y
            }
        }
    }

    private fun drawPaginatedTextLayout(
        text: String,
        paint: TextPaint,
        width: Int,
        leftOffset: Float,
        lineSpacingMult: Float,
        bottomSpacing: Float,
        maxContentY: Float,
        getCanvas: () -> Canvas,
        getCursorY: () -> Float,
        startNewPage: () -> Unit,
    ): Float {
        val fullLayout = buildStaticLayout(text, paint, width, lineSpacingMult)
        var y = getCursorY()
        if (y + fullLayout.height <= maxContentY) {
            getCanvas().save()
            getCanvas().translate(leftOffset, y)
            fullLayout.draw(getCanvas())
            getCanvas().restore()
            return y + fullLayout.height + bottomSpacing
        }

        // Line-by-line pagination so long paragraphs never clip at page bottom
        var startLine = 0
        while (startLine < fullLayout.lineCount) {
            val available = maxContentY - y
            if (available < 24f) {
                startNewPage()
                y = getCursorY()
                continue
            }

            var endLine = startLine
            val startTop = fullLayout.getLineTop(startLine)
            while (endLine < fullLayout.lineCount) {
                val sliceHeight = fullLayout.getLineBottom(endLine) - startTop
                if (sliceHeight > available && endLine > startLine) break
                endLine++
            }
            if (endLine == startLine) endLine = startLine + 1

            val charStart = fullLayout.getLineStart(startLine)
            val charEnd = fullLayout.getLineEnd(endLine - 1)
            val sliceText = text.substring(charStart, charEnd).trimEnd()
            if (sliceText.isNotEmpty()) {
                val sliceLayout = buildStaticLayout(sliceText, paint, width, lineSpacingMult)
                getCanvas().save()
                getCanvas().translate(leftOffset, y)
                sliceLayout.draw(getCanvas())
                getCanvas().restore()
                y += sliceLayout.height
            }

            startLine = endLine
            if (startLine < fullLayout.lineCount) {
                startNewPage()
                y = getCursorY()
            }
        }
        return y + bottomSpacing
    }

    private fun drawImageAttachment(
        attachment: ImageAttachment,
        contentWidth: Int,
        maxPageContentHeight: Float,
        getCanvas: () -> Canvas,
        getCursorY: () -> Float,
        ensureSpace: (Float) -> Unit,
    ): Float {
        val localPath = attachment.localFilePath ?: return getCursorY()
        val bitmap = decodeScaledBitmap(localPath, contentWidth * 2) ?: return getCursorY()
        try {
            val maxImgHeight = (maxPageContentHeight * 0.65f).coerceAtLeast(180f)
            val aspect = bitmap.height.toFloat() / bitmap.width.toFloat().coerceAtLeast(1f)
            var drawWidth = contentWidth.toFloat()
            var drawHeight = drawWidth * aspect
            if (drawHeight > maxImgHeight) {
                drawHeight = maxImgHeight
                drawWidth = drawHeight / aspect
            }

            val captionHeight = if (attachment.altText.isNotBlank()) 16f else 0f
            ensureSpace(drawHeight + captionHeight + 14f)

            val y = getCursorY()
            val left = marginX + (contentWidth - drawWidth) / 2f
            val destRect = RectF(left, y, left + drawWidth, y + drawHeight)

            getCanvas().drawBitmap(bitmap, null, destRect, Paint(Paint.FILTER_BITMAP_FLAG))

            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = hairlineColor
                style = Paint.Style.STROKE
                strokeWidth = 0.9f
            }
            getCanvas().drawRect(destRect, borderPaint)

            var nextY = y + drawHeight + 6f
            if (attachment.altText.isNotBlank()) {
                val capPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = mutedInk
                    textSize = 8f
                    typeface = Typeface.create(sansTypeface, Typeface.ITALIC)
                }
                val capLayout = buildStaticLayout(attachment.altText, capPaint, contentWidth, 1.2f)
                getCanvas().save()
                getCanvas().translate(marginX, nextY)
                capLayout.draw(getCanvas())
                getCanvas().restore()
                nextY += capLayout.height + 6f
            }
            return nextY + 6f
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeScaledBitmap(path: String, targetWidthPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (bounds.outWidth / sampleSize > targetWidthPx * 2) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeFile(path, opts)
    }

    private fun drawRunningHeader(canvas: Canvas, title: String, pageWidth: Int) {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedInk
            textSize = 8f
            typeface = sansTypeface
        }
        val clipped = if (title.length > 64) "${title.take(61)}…" else title
        canvas.drawText(clipped, marginX, topMargin - 12f, paint)
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = hairlineColor
            strokeWidth = 0.6f
        }
        canvas.drawLine(marginX, topMargin - 6f, pageWidth - marginX, topMargin - 6f, linePaint)
    }

    private fun drawFooter(canvas: Canvas, pageWidth: Int, pageHeight: Int, pageNumber: Int) {
        val footerY = pageHeight - 24f
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = hairlineColor
            strokeWidth = 0.6f
        }
        canvas.drawLine(marginX, footerY - 12f, pageWidth - marginX, footerY - 12f, linePaint)

        val leftPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedInk
            textSize = 8f
            typeface = sansTypeface
        }
        canvas.drawText("Gizmo Downloader · Offline PDF Transcript", marginX, footerY, leftPaint)

        val rightPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedInk
            textSize = 8f
            typeface = monoTypeface
        }
        val pageLabel = "Page $pageNumber"
        val w = rightPaint.measureText(pageLabel)
        canvas.drawText(pageLabel, pageWidth - marginX - w, footerY, rightPaint)
    }

    private fun buildStaticLayout(
        text: String,
        paint: TextPaint,
        width: Int,
        spacingMult: Float,
    ): StaticLayout {
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(40))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, spacingMult)
            .setIncludePad(false)
            .build()
    }
}
