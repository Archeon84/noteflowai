package com.noteflowai.app.data.importer

import android.content.Context
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.InputStream

/**
 * Hybrid PDF importer with per-page text extraction + automatic OCR fallback for
 * scanned/image-only pages (adapted from RAG-Anything's hybrid document decomposition)
 * and SHA-256 parse caching via [MediaParseCache].
 */
class PdfImporter(
    private val context: Context,
    private val parseCache: MediaParseCache? = null
) : ContentImporter {

    companion object {
        private const val MIN_PAGE_TEXT_CHARS = 24
        private const val MAX_OCR_FALLBACK_PAGES = 20
        private const val OCR_RENDER_DPI = 150f
    }

    init {
        try {
            PDFBoxResourceLoader.init(context)
        } catch (_: Exception) {}
    }

    private fun openStream(input: ImportInput): InputStream? {
        return when {
            input.file != null -> input.file.inputStream()
            input.uri != null -> context.contentResolver.openInputStream(input.uri)
            else -> null
        }
    }

    override suspend fun inspect(input: ImportInput): ImportInspection = withContext(Dispatchers.IO) {
        val stream = openStream(input) ?: return@withContext ImportInspection(isSupported = false, formatLabel = "PDF")
        try {
            stream.use { s ->
                val doc = if (input.password.isNullOrBlank()) PDDocument.load(s) else PDDocument.load(s, input.password)
                doc.use { d ->
                    val pages = d.numberOfPages
                    val isEncrypted = d.isEncrypted
                    ImportInspection(
                        isSupported = true,
                        isPasswordProtected = isEncrypted,
                        formatLabel = "PDF",
                        pageCount = pages,
                        estimatedBytes = input.file?.length() ?: 0L
                    )
                }
            }
        } catch (e: InvalidPasswordException) {
            ImportInspection(
                isSupported = true,
                isPasswordProtected = true,
                formatLabel = "PDF"
            )
        } catch (e: Exception) {
            ImportInspection(
                isSupported = false,
                formatLabel = "PDF"
            )
        }
    }

    override suspend fun import(input: ImportInput): ImportResult = withContext(Dispatchers.IO) {
        val sha256 = if (input.password.isNullOrBlank()) MediaParseCache.computeSha256(context, input) else null
        if (sha256 != null) {
            parseCache?.get(sha256, "pdf")?.let { cached ->
                return@withContext ImportResult.Success(
                    text = cached.text,
                    title = input.title ?: cached.title,
                    format = cached.format,
                    wordCount = cached.wordCount,
                    charCount = cached.charCount
                )
            }
        }

        val stream = openStream(input)
            ?: return@withContext ImportResult.Failure(ImportError.MalformedContent, "Cannot open PDF stream")

        try {
            val text = stream.use { s ->
                val doc = if (input.password.isNullOrBlank()) PDDocument.load(s) else PDDocument.load(s, input.password)
                doc.use { d -> extractHybridPdfText(d) }
            }

            if (text.isBlank()) {
                return@withContext ImportResult.Failure(
                    error = ImportError.EmptyContent,
                    rawMessage = "PDF contains no extractable text. It may contain scanned images.",
                    fallbackAction = FallbackAction.RUN_OCR
                )
            }

            val title = input.title ?: input.file?.name ?: "PDF Document"
            val wordCount = text.split(Regex("\\s+")).filter { it.isNotBlank() }.size

            val success = ImportResult.Success(
                text = text.trim(),
                title = title,
                format = "PDF",
                wordCount = wordCount,
                charCount = text.length
            )
            if (sha256 != null) {
                parseCache?.put(sha256, "pdf", success)
            }
            success
        } catch (e: InvalidPasswordException) {
            ImportResult.Failure(
                error = ImportError.PasswordProtected,
                rawMessage = "PDF is password protected",
                fallbackAction = FallbackAction.ENTER_PASSWORD
            )
        } catch (e: Exception) {
            ImportResult.Failure(
                error = ImportError.MalformedContent,
                rawMessage = e.message ?: "Failed to extract PDF text",
                fallbackAction = FallbackAction.RUN_OCR
            )
        }
    }

    /**
     * Extract text page-by-page. Pages with selectable text use [PDFTextStripper];
     * blank/scanned pages automatically fall back to rendered ML Kit OCR so hybrid PDFs
     * (text + embedded scanned pages/charts) never silently lose visual pages.
     */
    private suspend fun extractHybridPdfText(document: PDDocument): String {
        val totalPages = document.numberOfPages
        if (totalPages <= 0) return ""
        val stripper = PDFTextStripper()
        val pageOutputs = mutableListOf<String>()
        var renderer: PDFRenderer? = null
        var recognizer: com.google.mlkit.vision.text.TextRecognizer? = null
        var ocrPagesAttempted = 0

        try {
            for (pageNum in 1..totalPages) {
                stripper.startPage = pageNum
                stripper.endPage = pageNum
                val pageText = stripper.getText(document).trim()
                if (pageText.length >= MIN_PAGE_TEXT_CHARS) {
                    pageOutputs.add("--- Page $pageNum ---\n$pageText")
                    continue
                }

                // Hybrid per-page OCR fallback for scanned/image-only pages
                var finalPageText = pageText
                if (ocrPagesAttempted < MAX_OCR_FALLBACK_PAGES) {
                    ocrPagesAttempted++
                    val ocrText = runCatching {
                        val r = renderer ?: PDFRenderer(document).also { renderer = it }
                        val rec = recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                            .also { recognizer = it }
                        val bmp = r.renderImageWithDPI(pageNum - 1, OCR_RENDER_DPI)
                        try {
                            val visionText = rec.process(InputImage.fromBitmap(bmp, 0)).await()
                            visionText.text.trim()
                        } finally {
                            runCatching { bmp.recycle() }
                        }
                    }.getOrNull().orEmpty()
                    if (ocrText.length > finalPageText.length) {
                        finalPageText = ocrText
                    }
                }
                if (finalPageText.isNotBlank()) {
                    pageOutputs.add("--- Page $pageNum ---\n$finalPageText")
                }
            }
        } finally {
            runCatching { recognizer?.close() }
        }

        return pageOutputs.joinToString("\n\n").trim()
    }
}
