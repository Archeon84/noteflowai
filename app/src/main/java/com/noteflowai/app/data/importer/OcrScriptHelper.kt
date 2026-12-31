package com.noteflowai.app.data.importer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import java.io.File

/**
 * Shared multi-script ML Kit OCR and memory-safe bitmap downsampling helper
 * used by [ImageOcrImporter] and [PdfImporter].
 */
object OcrScriptHelper {

    internal fun computeInSampleSize(width: Int, height: Int, maxDim: Int): Int {
        if (width <= 0 || height <= 0 || maxDim <= 0) return 1
        var inSampleSize = 1
        var halfW = width
        var halfH = height
        while (halfW > maxDim || halfH > maxDim) {
            halfW /= 2
            halfH /= 2
            inSampleSize *= 2
        }
        return inSampleSize.coerceAtLeast(1)
    }

    fun decodeDownsampledBitmap(file: File, maxDimension: Int = 2048): Bitmap? {
        if (!file.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDimension)
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    fun decodeDownsampledBitmap(context: Context, uri: Uri, maxDimension: Int = 2048): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDimension)
        }
        return context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, opts)
        }
    }

    private fun createRecognizerFor(lang: String?): TextRecognizer {
        return when (lang?.lowercase()?.trim()) {
            "chinese", "zh", "zh-cn", "zh-tw", "mandarin" ->
                TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            "japanese", "ja" ->
                TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            "korean", "ko" ->
                TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            else ->
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }
    }

    /**
     * Recognizes text across CJK and Latin scripts.
     * In auto mode (`preferredLanguage == null`), tries the bundled Chinese recognizer
     * first (which recognizes both CJK ideographs and Latin characters in ML Kit),
     * falling back to Latin default if unavailable or empty.
     */
    suspend fun recognizeMultiScript(bitmap: Bitmap, preferredLanguage: String? = null): String {
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        if (!preferredLanguage.isNullOrBlank()) {
            val recognizer = createRecognizerFor(preferredLanguage)
            return try {
                recognizer.process(inputImage).await().text.trim()
            } finally {
                runCatching { recognizer.close() }
            }
        }

        // Auto mode: Chinese recognizer handles CJK + Latin seamlessly; fall back to Latin.
        val cjkText = runCatching {
            val cjkRecognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            try {
                cjkRecognizer.process(inputImage).await().text.trim()
            } finally {
                runCatching { cjkRecognizer.close() }
            }
        }.getOrNull().orEmpty()

        if (cjkText.isNotBlank()) return cjkText

        val latinRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            latinRecognizer.process(inputImage).await().text.trim()
        } finally {
            runCatching { latinRecognizer.close() }
        }
    }
}
