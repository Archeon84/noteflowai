package com.noteflowai.app.data.llm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.BackendType
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.noteflowai.app.data.AudioConverter
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

sealed interface LocalMediaAttachment {
    val absolutePath: String
    val sha256: String

    data class ImageFile(
        override val absolutePath: String,
        override val sha256: String
    ) : LocalMediaAttachment

    data class AudioFile(
        override val absolutePath: String,
        val durationSeconds: Float,
        override val sha256: String
    ) : LocalMediaAttachment
}

enum class AttachmentRoute {
    NATIVE_VISION,
    NATIVE_AUDIO,
    OCR_FALLBACK,
    WHISPER_FALLBACK,
    DOCUMENT_TEXT,
    NONE
}

enum class ModalityBackendChoice {
    NONE,
    CPU,
    GPU
}

object LocalMultimodalHelper {

    const val MAX_NATIVE_AUDIO_SECONDS = 30f
    const val MAX_LOCAL_IMAGE_DIM_PX = 768
    private const val MEDIA_CACHE_DIR = "litert_media"
    private const val MAX_CACHED_MEDIA_FILES = 20
    private const val WAV_HEADER_BYTES = 44L
    private const val PCM_16K_MONO_16BIT_BYTES_PER_SEC = 32_000f

    fun decideAttachmentRoute(
        isLocalEngine: Boolean,
        modelInfo: ModelInfo,
        attachmentType: String?,
        audioDurationSeconds: Float? = null
    ): AttachmentRoute = when {
        isLocalEngine && attachmentType == "image" && modelInfo.supportsVision ->
            AttachmentRoute.NATIVE_VISION
        isLocalEngine &&
            attachmentType == "audio" &&
            modelInfo.supportsAudio &&
            (audioDurationSeconds == null || audioDurationSeconds <= MAX_NATIVE_AUDIO_SECONDS) ->
            AttachmentRoute.NATIVE_AUDIO
        attachmentType == "image" -> AttachmentRoute.OCR_FALLBACK
        attachmentType == "audio" -> AttachmentRoute.WHISPER_FALLBACK
        attachmentType != null -> AttachmentRoute.DOCUMENT_TEXT
        else -> AttachmentRoute.NONE
    }

    fun resolveModalityBackendChoices(
        useGpuForText: Boolean,
        supportsVision: Boolean,
        supportsAudio: Boolean,
        visionHasGpu: Boolean,
        audioHasCpu: Boolean,
        audioHasGpu: Boolean
    ): Pair<ModalityBackendChoice, ModalityBackendChoice> {
        val visionChoice = when {
            !supportsVision -> ModalityBackendChoice.NONE
            useGpuForText && visionHasGpu -> ModalityBackendChoice.GPU
            else -> ModalityBackendChoice.CPU
        }
        val audioChoice = when {
            !supportsAudio -> ModalityBackendChoice.NONE
            audioHasCpu -> ModalityBackendChoice.CPU
            useGpuForText && audioHasGpu -> ModalityBackendChoice.GPU
            else -> ModalityBackendChoice.CPU
        }
        return visionChoice to audioChoice
    }

    fun resolveModalityBackends(
        useGpuForText: Boolean,
        supportsVision: Boolean,
        supportsAudio: Boolean,
        visionBackends: List<BackendType>,
        audioBackends: List<BackendType>
    ): Pair<Backend?, Backend?> {
        val (visionChoice, audioChoice) = resolveModalityBackendChoices(
            useGpuForText = useGpuForText,
            supportsVision = supportsVision,
            supportsAudio = supportsAudio,
            visionHasGpu = visionBackends.isEmpty() || BackendType.GPU in visionBackends,
            audioHasCpu = audioBackends.isEmpty() || BackendType.CPU in audioBackends,
            audioHasGpu = BackendType.GPU in audioBackends
        )
        val visionBackend = when (visionChoice) {
            ModalityBackendChoice.NONE -> null
            ModalityBackendChoice.GPU -> Backend.GPU()
            ModalityBackendChoice.CPU -> Backend.CPU()
        }
        val audioBackend = when (audioChoice) {
            ModalityBackendChoice.NONE -> null
            ModalityBackendChoice.GPU -> Backend.GPU()
            ModalityBackendChoice.CPU -> Backend.CPU()
        }
        return visionBackend to audioBackend
    }

    fun defaultPromptForAttachment(
        userText: String,
        attachment: LocalMediaAttachment?
    ): String {
        val trimmed = userText.trim()
        if (trimmed.isNotEmpty()) return trimmed
        return when (attachment) {
            is LocalMediaAttachment.ImageFile ->
                "Describe this image clearly and extract any key information or visible text."
            is LocalMediaAttachment.AudioFile ->
                "Listen to this audio clip and summarize what is said along with any key points."
            null -> userText
        }
    }

    fun buildContents(prompt: String, attachment: LocalMediaAttachment?): Contents {
        return when (attachment) {
            is LocalMediaAttachment.ImageFile -> Contents.of(
                listOf(
                    Content.ImageFile(attachment.absolutePath),
                    Content.Text(prompt)
                )
            )
            is LocalMediaAttachment.AudioFile -> Contents.of(
                listOf(
                    Content.AudioFile(attachment.absolutePath),
                    Content.Text(prompt)
                )
            )
            null -> Contents.of(prompt)
        }
    }

    fun prepareLocalImageFile(context: Context, uri: Uri): LocalMediaAttachment.ImageFile? {
        return try {
            val cacheDir = ensureMediaCacheDir(context)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val sampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, MAX_LOCAL_IMAGE_DIM_PX)
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: return null

            val maxDim = maxOf(decoded.width, decoded.height)
            val scaled = if (maxDim > MAX_LOCAL_IMAGE_DIM_PX) {
                val ratio = MAX_LOCAL_IMAGE_DIM_PX.toFloat() / maxDim.toFloat()
                val targetW = (decoded.width * ratio).toInt().coerceAtLeast(1)
                val targetH = (decoded.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }

            val baos = ByteArrayOutputStream()
            val ok = scaled.compress(Bitmap.CompressFormat.JPEG, 85, baos)
            scaled.recycle()
            if (!ok) return null

            val bytes = baos.toByteArray()
            val outFile = File(cacheDir, "img_${System.currentTimeMillis()}.jpg")
            outFile.writeBytes(bytes)
            LocalMediaAttachment.ImageFile(
                absolutePath = outFile.absolutePath,
                sha256 = sha256Hex(bytes)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun prepareLocalAudioFile(context: Context, uri: Uri): LocalMediaAttachment.AudioFile? {
        var tempSrc: File? = null
        var wavFile: File? = null
        return try {
            val cacheDir = ensureMediaCacheDir(context)
            val stamp = System.currentTimeMillis()
            tempSrc = File(cacheDir, "aud_src_$stamp.bin")
            context.contentResolver.openInputStream(uri)?.use { input ->
                tempSrc.outputStream().use { output -> input.copyTo(output) }
            } ?: return null

            wavFile = File(cacheDir, "aud_$stamp.wav")
            val converted = AudioConverter.toWav(tempSrc, wavFile)
            tempSrc.delete()
            tempSrc = null

            if (!converted || !wavFile.exists() || wavFile.length() <= WAV_HEADER_BYTES) {
                wavFile.delete()
                return null
            }

            val durationSec = (wavFile.length() - WAV_HEADER_BYTES).coerceAtLeast(0L) /
                PCM_16K_MONO_16BIT_BYTES_PER_SEC
            if (durationSec > MAX_NATIVE_AUDIO_SECONDS) {
                wavFile.delete()
                return null
            }

            val bytes = wavFile.readBytes()
            LocalMediaAttachment.AudioFile(
                absolutePath = wavFile.absolutePath,
                durationSeconds = durationSec,
                sha256 = sha256Hex(bytes)
            )
        } catch (_: Exception) {
            runCatching { tempSrc?.delete() }
            runCatching { wavFile?.delete() }
            null
        }
    }

    private fun ensureMediaCacheDir(context: Context): File {
        val dir = File(context.cacheDir, MEDIA_CACHE_DIR).also { it.mkdirs() }
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
        if (files.size > MAX_CACHED_MEDIA_FILES) {
            files.drop(MAX_CACHED_MEDIA_FILES).forEach { runCatching { it.delete() } }
        }
        return dir
    }

    private fun computeSampleSize(width: Int, height: Int, maxDim: Int): Int {
        var sample = 1
        var w = width
        var h = height
        while (maxOf(w, h) > maxDim * 2) {
            w /= 2
            h /= 2
            sample *= 2
        }
        return sample
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
