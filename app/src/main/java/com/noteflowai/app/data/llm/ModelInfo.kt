package com.noteflowai.app.data.llm

import android.app.ActivityManager
import android.content.Context

sealed class ModelId(val id: String) {
    data object Qwen35_08B : ModelId("qwen35_08b")
    data object Gemma4_E2B : ModelId("gemma4_e2b")
    data object Gemma4_E4B : ModelId("gemma4_e4b")
    data object Qwen25_05B : ModelId("qwen25_05b") // legacy alias -> Qwen35_08B
    data object Gemma2_2B : ModelId("gemma2_2b") // legacy alias
    data object Qwen35_2B : ModelId("qwen35_2b") // legacy alias
    data object Phi4Mini_3_8B : ModelId("phi4_mini_3.8b") // legacy alias

    companion object {
        fun fromId(id: String): ModelId = when (id) {
            Qwen35_08B.id, Qwen25_05B.id -> Qwen35_08B
            Gemma4_E4B.id -> Gemma4_E4B
            Gemma4_E2B.id -> Gemma4_E2B
            else -> Gemma4_E2B
        }
    }
}

data class ModelInfo(
    val id: ModelId,
    val name: String,
    val displayName: String,
    val fileName: String,
    val hfRepo: String,
    val hfFile: String,
    val isOptional: Boolean,
    val approximateSizeMb: Int,
    val preferCpuBackend: Boolean = false,
    val forceDisableThinking: Boolean = false,
    val minRamGb: Int = 4,
    val hardwareHint: String = "",
    val supportsVision: Boolean = false,
    val supportsAudio: Boolean = false
) {
    val hfUrl: String
        get() = "https://huggingface.co/$hfRepo/resolve/main/$hfFile"

    fun isCompatibleWith(tier: DeviceRamTier): Boolean = tier.approxRamGb >= minRamGb
}

object AvailableModels {
    val QWEN_3_5_0_8B = ModelInfo(
        id = ModelId.Qwen35_08B,
        name = "NoteFlow Qwen 3.5 0.8B",
        displayName = "NoteFlow Qwen 3.5 0.8B (RAG-Tuned & Fast)",
        fileName = "noteflow-qwen3.5-0.8b-rag-v4.litertlm",
        hfRepo = "alya84/noteflow-qwen3.5-0.8b-litertlm",
        hfFile = "noteflow-qwen3.5-0.8b-rag-v4.litertlm",
        isOptional = false,
        approximateSizeMb = 754,
        // Qwen 3.5 GatedDeltaNet layers overflow to NaN in mobile OpenCL FP16;
        // upstream metadata specifies Text Default Backend = CPU (XNNPACK).
        preferCpuBackend = true,
        // Fine-tuned with enable_thinking=false; leaving thinking null/true routes
        // all output into LiteRT-LM's thought channel and yields 0 Content.Text chars.
        forceDisableThinking = true,
        minRamGb = 4,
        hardwareHint = "CPU · RAG-Tuned · 4 GB+ RAM"
    )

    val GEMMA_4_E2B = ModelInfo(
        id = ModelId.Gemma4_E2B,
        name = "Gemma 4 E2B",
        displayName = "Gemma 4 E2B",
        fileName = "gemma-4-E2B-it.litertlm",
        hfRepo = "litert-community/gemma-4-E2B-it-litert-lm",
        hfFile = "gemma-4-E2B-it.litertlm",
        isOptional = false,
        approximateSizeMb = 2470,
        minRamGb = 8,
        hardwareHint = "GPU · Vision & Audio · 8 GB+ RAM",
        supportsVision = true,
        supportsAudio = true
    )

    val GEMMA_4_E4B = ModelInfo(
        id = ModelId.Gemma4_E4B,
        name = "Gemma 4 E4B",
        displayName = "Gemma 4 E4B",
        fileName = "gemma-4-E4B-it.litertlm",
        hfRepo = "litert-community/gemma-4-E4B-it-litert-lm",
        hfFile = "gemma-4-E4B-it.litertlm",
        isOptional = true,
        approximateSizeMb = 3490,
        minRamGb = 12,
        hardwareHint = "GPU · Vision & Audio · 12 GB+ RAM",
        supportsVision = true,
        supportsAudio = true
    )

    val ALL = listOf(QWEN_3_5_0_8B, GEMMA_4_E2B, GEMMA_4_E4B)

    fun get(modelId: ModelId): ModelInfo =
        ALL.firstOrNull { it.id == modelId }
            ?: if (modelId == ModelId.Qwen25_05B) QWEN_3_5_0_8B else GEMMA_4_E2B

    fun isLowRamDevice(context: Context): Boolean =
        DeviceRamTier.detect(context) == DeviceRamTier.LOW_4GB

    fun getDefaultForTier(tier: DeviceRamTier): ModelInfo = when (tier) {
        DeviceRamTier.LOW_4GB,
        DeviceRamTier.MID_6GB,
        DeviceRamTier.STANDARD_8GB,
        DeviceRamTier.HIGH_12GB -> QWEN_3_5_0_8B
        DeviceRamTier.ULTRA_16GB -> GEMMA_4_E4B
    }

    /**
     * Returns the automatic default model matched to the host device's RAM tier:
     * - 4–12 GB RAM -> NoteFlow Qwen 3.5 0.8B (~754 MB, RAG-tuned)
     * - 16 GB+ RAM -> Gemma 4 E4B (~3.49 GB)
     */
    fun getDefault(context: Context): ModelInfo =
        getDefaultForTier(DeviceRamTier.detect(context))
}
