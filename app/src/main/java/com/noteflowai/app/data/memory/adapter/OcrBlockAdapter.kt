package com.noteflowai.app.data.memory.adapter

import com.google.gson.Gson
import com.noteflowai.app.data.memory.model.SourceSegment
import com.noteflowai.app.data.memory.model.SourceType

/**
 * Adapts OCR-extracted (and optionally context-enriched) text into [SourceSegment]s
 * with deterministic document-scoped chunk IDs and explicit modality metadata.
 */
object OcrBlockAdapter {

    private val gson = Gson()

    /**
     * Create a SourceSegment from OCR-extracted text.
     */
    fun adapt(
        sourceId: String,
        text: String,
        language: String? = null,
        imageUri: String? = null
    ): SourceSegment? {
        if (text.isBlank()) return null
        val clean = text.trim()
        val blockId = "ocr_full"
        val meta = mutableMapOf<String, Any?>("modality" to "ocr_image")
        if (!imageUri.isNullOrBlank()) meta["imageUri"] = imageUri

        return SourceSegment(
            id = DocumentChunkAdapter.scopedChunkId("ocr", sourceId, blockId, clean),
            sourceId = sourceId,
            sourceType = SourceType.OCR,
            text = clean,
            normalizedText = clean.lowercase(),
            blockId = blockId,
            language = language,
            isOriginalContent = true,
            metadataJson = gson.toJson(meta)
        )
    }

    /**
     * Create multiple SourceSegments by splitting OCR text into blocks.
     */
    fun adaptByBlock(
        sourceId: String,
        text: String,
        language: String? = null,
        imageUri: String? = null
    ): List<SourceSegment> {
        if (text.isBlank()) return emptyList()

        val blocks = text.split(Regex("\n{2,}"))
            .map { it.trim() }
            .filter { it.isNotBlank() }

        if (blocks.size <= 1) {
            val single = adapt(sourceId, text, language, imageUri)
            return if (single != null) listOf(single) else emptyList()
        }

        return blocks.mapIndexed { index, block ->
            val blockId = "ocr_block_$index"
            val meta = mutableMapOf<String, Any?>(
                "modality" to "ocr_image",
                "blockIndex" to index,
                "imageUri" to imageUri
            )
            SourceSegment(
                id = DocumentChunkAdapter.scopedChunkId("ocr", sourceId, blockId, block),
                sourceId = sourceId,
                sourceType = SourceType.OCR,
                text = block,
                normalizedText = block.lowercase(),
                blockId = blockId,
                language = language,
                isOriginalContent = true,
                metadataJson = gson.toJson(meta)
            )
        }
    }
}
