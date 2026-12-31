package com.noteflowai.app.data.export

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.StyleSpan
import com.noteflowai.app.data.TranscriptionSegment
import org.apache.poi.xwpf.usermodel.Borders
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.poi.xwpf.usermodel.XWPFParagraph
import org.apache.poi.xwpf.usermodel.XWPFRun
import java.io.File
import java.io.FileOutputStream

/**
 * Executive-grade exporters producing:
 * - Real OOXML `.docx` files via Apache POI (headings, lists, bold runs, pipe tables).
 * - Styled A4 PDFs via [StaticLayout] (full CJK/URL wrapping, no raw markdown syntax, page footers).
 * - Structured Executive Meeting Minutes Markdown from transcripts + segments.
 */
object ExecutiveNoteExporter {

    private val BOLD_SPAN_REGEX = Regex("""\*\*(.+?)\*\*""")
    private val HEADING_REGEX = Regex("""^(#{1,4})\s+(.*)$""")
    private val BULLET_REGEX = Regex("""^[-*]\s+(.*)$""")
    private val NUMBERED_REGEX = Regex("""^(\d+\.)\s+(.*)$""")
    private val TABLE_SEP_REGEX = Regex("""^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)+\|?\s*$""")
    private val HR_REGEX = Regex("""^\s*([-*_]){3,}\s*$""")

    /**
     * Generates a real OOXML `.docx` document with styled headings, bold inline runs,
     * lists, horizontal dividers, and real Word tables parsed from Markdown pipe tables.
     */
    fun buildStyledDocx(title: String, markdownContent: String, outFile: File): File {
        outFile.parentFile?.mkdirs()
        XWPFDocument().use { doc ->
            // Document title
            val titlePara = doc.createParagraph()
            titlePara.spacingAfter = 160
            titlePara.borderBottom = Borders.SINGLE
            titlePara.createRun().apply {
                setText(title)
                isBold = true
                fontSize = 18
                color = "1A1A2E"
            }

            val lines = markdownContent.replace("\r\n", "\n").split("\n")
            var i = 0
            while (i < lines.size) {
                val raw = lines[i]
                val trimmed = raw.trim()

                if (trimmed.isEmpty()) {
                    i++
                    continue
                }

                // Markdown pipe table block
                if (trimmed.startsWith("|") && i + 1 < lines.size && TABLE_SEP_REGEX.matches(lines[i + 1])) {
                    val tableRows = mutableListOf<List<String>>()
                    tableRows.add(splitTableRow(trimmed))
                    i += 2 // skip header + separator
                    while (i < lines.size && lines[i].trim().startsWith("|")) {
                        tableRows.add(splitTableRow(lines[i].trim()))
                        i++
                    }
                    writeDocxTable(doc, tableRows)
                    continue
                }

                if (HR_REGEX.matches(trimmed)) {
                    doc.createParagraph().apply {
                        borderBottom = Borders.SINGLE
                        spacingBefore = 80
                        spacingAfter = 80
                    }
                    i++
                    continue
                }

                val headingMatch = HEADING_REGEX.matchEntire(trimmed)
                if (headingMatch != null) {
                    val level = headingMatch.groupValues[1].length
                    val text = headingMatch.groupValues[2].trim()
                    val para = doc.createParagraph().apply {
                        spacingBefore = if (level == 1) 200 else 140
                        spacingAfter = 60
                    }
                    val size = when (level) {
                        1 -> 16
                        2 -> 14
                        else -> 12
                    }
                    appendFormattedRuns(para, text, baseFontSize = size, forceBold = true, colorHex = "2B2D42")
                    i++
                    continue
                }

                val bulletMatch = BULLET_REGEX.matchEntire(trimmed)
                if (bulletMatch != null) {
                    val para = doc.createParagraph().apply {
                        indentationLeft = 360
                        spacingAfter = 40
                    }
                    para.createRun().apply {
                        setText("• ")
                        isBold = true
                        fontSize = 11
                    }
                    appendFormattedRuns(para, bulletMatch.groupValues[1].trim(), baseFontSize = 11)
                    i++
                    continue
                }

                val numMatch = NUMBERED_REGEX.matchEntire(trimmed)
                if (numMatch != null) {
                    val para = doc.createParagraph().apply {
                        indentationLeft = 360
                        spacingAfter = 40
                    }
                    para.createRun().apply {
                        setText("${numMatch.groupValues[1]} ")
                        isBold = true
                        fontSize = 11
                    }
                    appendFormattedRuns(para, numMatch.groupValues[2].trim(), baseFontSize = 11)
                    i++
                    continue
                }

                val para = doc.createParagraph().apply { spacingAfter = 80 }
                appendFormattedRuns(para, trimmed, baseFontSize = 11)
                i++
            }

            FileOutputStream(outFile).use { fos -> doc.write(fos) }
        }
        return outFile
    }

    private fun writeDocxTable(doc: XWPFDocument, rows: List<List<String>>) {
        if (rows.isEmpty()) return
        val cols = rows.maxOf { it.size }.coerceAtLeast(1)
        val table = doc.createTable(rows.size, cols)
        for (r in rows.indices) {
            val tableRow = table.getRow(r)
            val isHeader = (r == 0)
            for (c in 0 until cols) {
                val cell = tableRow.getCell(c)
                if (isHeader) {
                    cell.color = "ECEFF8"
                }
                val cellPara = cell.paragraphs.firstOrNull() ?: cell.addParagraph()
                cellPara.spacingAfter = 20
                val cellText = rows[r].getOrElse(c) { "" }
                appendFormattedRuns(cellPara, cellText, baseFontSize = 10, forceBold = isHeader)
            }
        }
        doc.createParagraph().spacingAfter = 80
    }

    private fun appendFormattedRuns(
        paragraph: XWPFParagraph,
        text: String,
        baseFontSize: Int = 11,
        forceBold: Boolean = false,
        colorHex: String? = null
    ) {
        var cursor = 0
        for (match in BOLD_SPAN_REGEX.findAll(text)) {
            if (match.range.first > cursor) {
                styleRun(
                    paragraph.createRun(),
                    text.substring(cursor, match.range.first),
                    baseFontSize,
                    forceBold,
                    colorHex
                )
            }
            styleRun(
                paragraph.createRun(),
                match.groupValues[1],
                baseFontSize,
                true,
                colorHex
            )
            cursor = match.range.last + 1
        }
        if (cursor < text.length) {
            styleRun(
                paragraph.createRun(),
                text.substring(cursor),
                baseFontSize,
                forceBold,
                colorHex
            )
        }
    }

    private fun styleRun(run: XWPFRun, text: String, fontSize: Int, bold: Boolean, colorHex: String?) {
        run.setText(text)
        run.fontSize = fontSize
        run.isBold = bold
        if (colorHex != null) run.color = colorHex
    }

    private fun splitTableRow(row: String): List<String> =
        row.trim().removePrefix("|").removeSuffix("|").split("|").map { it.trim() }

    internal sealed interface ExportBlock {
        data class Heading(val level: Int, val text: String) : ExportBlock
        data class Bullet(val text: String) : ExportBlock
        data class Numbered(val prefix: String, val text: String) : ExportBlock
        data class Paragraph(val text: String) : ExportBlock
        data class TableRow(val cells: List<String>) : ExportBlock
        data object Divider : ExportBlock
    }

    internal fun parseBlocks(markdownContent: String): List<ExportBlock> {
        val blocks = mutableListOf<ExportBlock>()
        for (rawLine in markdownContent.replace("\r\n", "\n").split("\n")) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            if (HR_REGEX.matches(trimmed) || TABLE_SEP_REGEX.matches(trimmed)) {
                blocks.add(ExportBlock.Divider)
                continue
            }
            val headingMatch = HEADING_REGEX.matchEntire(trimmed)
            if (headingMatch != null) {
                blocks.add(ExportBlock.Heading(headingMatch.groupValues[1].length, headingMatch.groupValues[2].trim()))
                continue
            }
            val bulletMatch = BULLET_REGEX.matchEntire(trimmed)
            if (bulletMatch != null) {
                blocks.add(ExportBlock.Bullet(bulletMatch.groupValues[1].trim()))
                continue
            }
            val numMatch = NUMBERED_REGEX.matchEntire(trimmed)
            if (numMatch != null) {
                blocks.add(ExportBlock.Numbered(numMatch.groupValues[1], numMatch.groupValues[2].trim()))
                continue
            }
            if (trimmed.startsWith("|")) {
                blocks.add(ExportBlock.TableRow(splitTableRow(trimmed)))
                continue
            }
            blocks.add(ExportBlock.Paragraph(trimmed))
        }
        return blocks
    }

    /**
     * Generates a styled A4 PDF using [StaticLayout] so CJK text, emojis, and long URLs
     * wrap cleanly within margins with markdown symbols stripped and page numbers added.
     */
    fun buildStyledPdf(title: String, markdownContent: String, outFile: File): File {
        outFile.parentFile?.mkdirs()
        val pageWidth = 595
        val pageHeight = 842
        val margin = 48
        val contentWidth = pageWidth - margin * 2
        val bottomLimit = pageHeight - 56f

        val pdf = PdfDocument()
        var pageNum = 1
        var pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create()
        var page = pdf.startPage(pageInfo)
        var canvas = page.canvas
        var y = margin.toFloat()

        val footerPaint = Paint().apply {
            color = Color.GRAY
            textSize = 9f
            isAntiAlias = true
            textAlign = Paint.Align.CENTER
        }
        val dividerPaint = Paint().apply {
            color = Color.LTGRAY
            strokeWidth = 1f
        }

        fun finishPage() {
            canvas.drawText("Page $pageNum", pageWidth / 2f, pageHeight - 28f, footerPaint)
            pdf.finishPage(page)
        }

        fun newPage() {
            finishPage()
            pageNum++
            pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create()
            page = pdf.startPage(pageInfo)
            canvas = page.canvas
            y = margin.toFloat()
        }

        fun drawRichText(
            rawText: String,
            textSize: Float,
            boldAll: Boolean = false,
            color: Int = Color.parseColor("#1A1A2E"),
            indentPx: Int = 0,
            spaceAfter: Float = 6f
        ) {
            val spanned = toStyledSpannable(rawText, boldAll)
            val tp = TextPaint().apply {
                this.textSize = textSize
                this.color = color
                isAntiAlias = true
                typeface = if (boldAll) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            val layoutWidth = (contentWidth - indentPx).coerceAtLeast(100)
            val layout = StaticLayout.Builder
                .obtain(spanned, 0, spanned.length, tp, layoutWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(2f, 1.15f)
                .setIncludePad(false)
                .build()

            if (y + layout.height > bottomLimit && y > margin + 20f) {
                newPage()
            }

            if (layout.height <= (bottomLimit - y)) {
                canvas.save()
                canvas.translate(margin.toFloat() + indentPx, y)
                layout.draw(canvas)
                canvas.restore()
                y += layout.height + spaceAfter
            } else {
                // Multi-page overflow: draw line-by-line across pages.
                for (lineIdx in 0 until layout.lineCount) {
                    val lineH = (layout.getLineBottom(lineIdx) - layout.getLineTop(lineIdx)).toFloat()
                    if (y + lineH > bottomLimit) newPage()
                    val lineStart = layout.getLineStart(lineIdx)
                    val lineEnd = layout.getLineEnd(lineIdx)
                    val slice = spanned.subSequence(lineStart, lineEnd)
                    val single = StaticLayout.Builder
                        .obtain(slice, 0, slice.length, tp, layoutWidth)
                        .setIncludePad(false)
                        .build()
                    canvas.save()
                    canvas.translate(margin.toFloat() + indentPx, y)
                    single.draw(canvas)
                    canvas.restore()
                    y += single.height
                }
                y += spaceAfter
            }
        }

        // Title block
        drawRichText(title, textSize = 18f, boldAll = true, color = Color.parseColor("#111827"), spaceAfter = 8f)
        canvas.drawLine(margin.toFloat(), y, (pageWidth - margin).toFloat(), y, dividerPaint)
        y += 14f

        val lines = markdownContent.replace("\r\n", "\n").split("\n")
        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                y += 6f
                continue
            }
            if (HR_REGEX.matches(trimmed) || TABLE_SEP_REGEX.matches(trimmed)) {
                if (y + 12f > bottomLimit) newPage()
                canvas.drawLine(margin.toFloat(), y + 4f, (pageWidth - margin).toFloat(), y + 4f, dividerPaint)
                y += 10f
                continue
            }
            val headingMatch = HEADING_REGEX.matchEntire(trimmed)
            if (headingMatch != null) {
                val level = headingMatch.groupValues[1].length
                val size = when (level) {
                    1 -> 15f
                    2 -> 13f
                    else -> 11.5f
                }
                y += 4f
                drawRichText(headingMatch.groupValues[2].trim(), textSize = size, boldAll = true, color = Color.parseColor("#1F2937"), spaceAfter = 5f)
                continue
            }
            val bulletMatch = BULLET_REGEX.matchEntire(trimmed)
            if (bulletMatch != null) {
                drawRichText("•  ${bulletMatch.groupValues[1].trim()}", textSize = 10.5f, indentPx = 14, spaceAfter = 3f)
                continue
            }
            val numMatch = NUMBERED_REGEX.matchEntire(trimmed)
            if (numMatch != null) {
                drawRichText("${numMatch.groupValues[1]}  ${numMatch.groupValues[2].trim()}", textSize = 10.5f, indentPx = 14, spaceAfter = 3f)
                continue
            }
            if (trimmed.startsWith("|")) {
                val rowText = splitTableRow(trimmed).joinToString("  |  ")
                drawRichText(rowText, textSize = 9.5f, color = Color.parseColor("#374151"), spaceAfter = 3f)
                continue
            }
            drawRichText(trimmed, textSize = 10.5f, spaceAfter = 6f)
        }

        finishPage()
        FileOutputStream(outFile).use { fos -> pdf.writeTo(fos) }
        pdf.close()
        return outFile
    }

    private fun toStyledSpannable(text: String, boldAll: Boolean): CharSequence {
        val sb = SpannableStringBuilder()
        var cursor = 0
        for (match in BOLD_SPAN_REGEX.findAll(text)) {
            if (match.range.first > cursor) {
                sb.append(text.substring(cursor, match.range.first))
            }
            val start = sb.length
            sb.append(match.groupValues[1])
            sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            cursor = match.range.last + 1
        }
        if (cursor < text.length) {
            sb.append(text.substring(cursor))
        }
        if (boldAll && sb.isNotEmpty()) {
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    /**
     * Builds structured Executive Meeting Minutes Markdown from a transcript and
     * its timestamped/diarized segments.
     */
    fun formatMeetingMinutes(
        recordingFileName: String,
        transcriptText: String,
        segments: List<TranscriptionSegment>,
        generatedDate: String
    ): String {
        val stem = recordingFileName.removeSuffix(".wav")
        val speakers = segments.mapNotNull { it.speaker?.trim()?.takeIf(String::isNotEmpty) }.distinct()
        val summaryPreview = transcriptText.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("**Speaker") }
            .take(3)
            .joinToString(" ")
            .take(400)
            .ifBlank { "Captured audio meeting transcript." }

        val sb = StringBuilder()
        sb.appendLine("# Meeting Minutes — $stem")
        sb.appendLine()
        sb.appendLine("- **Date:** $generatedDate")
        sb.appendLine("- **Source Recording:** $recordingFileName")
        sb.appendLine("- **Participants:** ${if (speakers.isNotEmpty()) speakers.joinToString(", ") else "Not specified"}")
        sb.appendLine()
        sb.appendLine("## Executive Summary")
        sb.appendLine(summaryPreview)
        sb.appendLine()
        sb.appendLine("## Decisions")
        sb.appendLine("- Review and confirm key decisions from the discussion below.")
        sb.appendLine()
        sb.appendLine("## Action Items")
        sb.appendLine("| Action | Owner | Due |")
        sb.appendLine("| :--- | :--- | :--- |")
        sb.appendLine("| Review meeting notes and assign owners | TBD | TBD |")
        sb.appendLine()
        sb.appendLine("## Timestamped Transcript")
        if (segments.isNotEmpty()) {
            for (seg in segments) {
                val totalSec = seg.startMs / 1000L
                val stamp = "[%02d:%02d]".format(totalSec / 60L, totalSec % 60L)
                val prefix = seg.speaker?.let { "**$it** " }.orEmpty()
                sb.appendLine("- $prefix$stamp ${seg.text.trim()}")
            }
        } else {
            sb.appendLine(transcriptText.trim())
        }
        return sb.toString().trim()
    }
}
