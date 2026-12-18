package com.noteflowai.app.data.importer

import android.content.Context
import android.graphics.BitmapFactory
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

class ImageOcrImporter(
    private val context: Context,
    private val parseCache: MediaParseCache? = null
) : ContentImporter {

    companion object {
        /**
         * Combine raw OCR text with optional surrounding note context and VLM caption
         * (RAG-Anything context-aware multimodal enrichment) into one searchable block.
         */
        fun buildEnrichedOcrText(
            ocrText: String,
            surroundingContext: String? = null,
            visualCaption: String? = null
        ): String {
            val parts = mutableListOf<String>()
            val cleanCaption = visualCaption?.trim()?.takeIf { it.isNotEmpty() }
            val cleanCtx = surroundingContext?.trim()?.takeIf { it.isNotEmpty() }
            val cleanOcr = ocrText.trim()

            if (cleanCaption != null) {
                parts.add("Visual Summary: $cleanCaption")
            }
            if (cleanCtx != null) {
                parts.add("Context: ${cleanCtx.take(240)}")
            }
            if (cleanOcr.isNotEmpty()) {
                parts.add(cleanOcr)
            }
            return parts.joinToString("\n\n")
        }
    }

    override suspend fun inspect(input: ImportInput): ImportInspection = withContext(Dispatchers.IO) {
        ImportInspection(
            isSupported = true,
            formatLabel = "OCR",
            estimatedBytes = input.file?.length() ?: 0L
        )
    }

    override suspend fun import(input: ImportInput): ImportResult = withContext(Dispatchers.IO) {
        try {
            val sha256 = MediaParseCache.computeSha256(context, input)
            val baseOcrText = if (sha256 != null) {
                parseCache?.get(sha256, "ocr")?.text
            } else null

            val extractedOcr = baseOcrText ?: run {
                val bitmap = when {
                    input.file != null -> BitmapFactory.decodeFile(input.file.absolutePath)
                    input.uri != null -> context.contentResolver.openInputStream(input.uri)?.use {
                        BitmapFactory.decodeStream(it)
                    }
                    else -> null
                } ?: return@withContext ImportResult.Failure(ImportError.MalformedContent, "Cannot decode image file")

                val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                try {
                    val image = InputImage.fromBitmap(bitmap, 0)
                    val visionText = recognizer.process(image).await()
                    visionText.text.trim()
                } finally {
                    runCatching { recognizer.close() }
                    runCatching { bitmap.recycle() }
                }
            }

            val caption = if (input.visualCaptioner != null) {
                runCatching { input.visualCaptioner.invoke(extractedOcr, input.surroundingContext) }.getOrNull()
            } else null

            val enrichedText = buildEnrichedOcrText(
                ocrText = extractedOcr,
                surroundingContext = input.surroundingContext,
                visualCaption = caption
            )

            if (enrichedText.isBlank()) {
                return@withContext ImportResult.Failure(
                    error = ImportError.EmptyContent,
                    rawMessage = "No text detected in image",
                    fallbackAction = FallbackAction.CHOOSE_ANOTHER_FILE
                )
            }

            val title = input.title ?: input.file?.name ?: "Scanned Image Note"
            val wordCount = enrichedText.split(Regex("\\s+")).filter { it.isNotBlank() }.size

            val result = ImportResult.Success(
                text = enrichedText,
                title = title,
                format = "OCR",
                wordCount = wordCount,
                charCount = enrichedText.length
            )
            if (sha256 != null && baseOcrText == null && extractedOcr.isNotBlank()) {
                parseCache?.put(
                    sha256,
                    "ocr",
                    result.copy(text = extractedOcr, charCount = extractedOcr.length)
                )
            }
            result
        } catch (e: Exception) {
            ImportResult.Failure(
                error = ImportError.MalformedContent,
                rawMessage = e.message ?: "OCR recognition failed",
                fallbackAction = FallbackAction.CHOOSE_ANOTHER_FILE
            )
        }
    }
}
