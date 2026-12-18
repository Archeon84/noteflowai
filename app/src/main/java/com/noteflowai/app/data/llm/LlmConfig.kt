package com.noteflowai.app.data.llm

import android.app.ActivityManager
import android.content.Context

/**
 * Coarse physical-RAM device tiers from 4 GB entry phones to 16 GB+ flagships.
 * Used to right-size KV-cache budgets, RAG context length, thread pools,
 * and cross-encoder memory residency across Android devices.
 */
enum class DeviceRamTier(val label: String, val approxRamGb: Int) {
    LOW_4GB("4 GB", 4),
    MID_6GB("6 GB", 6),
    STANDARD_8GB("8 GB", 8),
    HIGH_12GB("12 GB", 12),
    ULTRA_16GB("16 GB+", 16);

    companion object {
        fun fromTotalRamMb(totalRamMb: Long): DeviceRamTier = when {
            totalRamMb <= 0L -> STANDARD_8GB
            totalRamMb < 5_200L -> LOW_4GB
            totalRamMb < 7_200L -> MID_6GB
            totalRamMb < 10_500L -> STANDARD_8GB
            totalRamMb < 14_500L -> HIGH_12GB
            else -> ULTRA_16GB
        }

        fun totalRamMb(context: Context): Long {
            return try {
                val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val memInfo = ActivityManager.MemoryInfo()
                activityManager?.getMemoryInfo(memInfo)
                memInfo.totalMem / (1024L * 1024L)
            } catch (_: Exception) {
                0L
            }
        }

        fun detect(context: Context): DeviceRamTier = fromTotalRamMb(totalRamMb(context))
    }
}

data class LlmConfig(
    val modelId: ModelId,
    val contextSize: Int = 4096, // Capped at 4096 tokens (compiled KV-cache ceiling of bundled .litertlm models)
    val ragMaxContextTokens: Int = 2000,
    val nThreads: Int = 4,
    val maxNewTokens: Int = 1280,
    val ramTier: DeviceRamTier = DeviceRamTier.STANDARD_8GB,
    val maxPromptChars: Int = 10_000,
    val localRagContextChars: Int = 7_500,
    val maxRagResults: Int = 6,
    val historyTurnLimit: Int = 6,
    val rerankerMaxCandidates: Int = 10,
    val rerankerThreads: Int = 3,
    val unloadRerankerAfterUse: Boolean = false,
    val embedderThreads: Int = 3,
    val offlineLongNoteMaxChars: Int = 4_800,
    val offlineLongNoteWindowChars: Int = 1_500,
    val offlineLongNoteMaxWindows: Int = 3,
) {
    /**
     * Compact 2048/3072-context setups use streamlined RAG directives and replace redundant
     * snippet blocks with focused single-note content so middle-clamping is never triggered.
     */
    val isCompactContext: Boolean
        get() = modelId == ModelId.Qwen35_08B ||
            modelId == ModelId.Qwen25_05B ||
            contextSize <= 2048 ||
            maxPromptChars <= 4_000

    companion object {
        fun forModel(modelId: ModelId): LlmConfig = forDevice(modelId, DeviceRamTier.STANDARD_8GB)

        fun forContext(modelId: ModelId, context: Context): LlmConfig =
            forDevice(modelId, DeviceRamTier.detect(context))

        fun forDevice(modelId: ModelId, tier: DeviceRamTier): LlmConfig {
            val isCompactQwen = modelId == ModelId.Qwen35_08B || modelId == ModelId.Qwen25_05B

            val nThreads = when (tier) {
                DeviceRamTier.LOW_4GB, DeviceRamTier.MID_6GB, DeviceRamTier.STANDARD_8GB -> 4
                DeviceRamTier.HIGH_12GB, DeviceRamTier.ULTRA_16GB -> 6
            }
            val rerankerMaxCandidates = when (tier) {
                DeviceRamTier.LOW_4GB -> 6
                DeviceRamTier.MID_6GB -> 8
                DeviceRamTier.STANDARD_8GB -> 10
                DeviceRamTier.HIGH_12GB -> 12
                DeviceRamTier.ULTRA_16GB -> 15
            }
            val rerankerThreads = when (tier) {
                DeviceRamTier.LOW_4GB, DeviceRamTier.MID_6GB -> 2
                DeviceRamTier.STANDARD_8GB -> 3
                DeviceRamTier.HIGH_12GB, DeviceRamTier.ULTRA_16GB -> 4
            }
            val unloadRerankerAfterUse =
                tier == DeviceRamTier.LOW_4GB || tier == DeviceRamTier.MID_6GB
            val embedderThreads = when (tier) {
                DeviceRamTier.LOW_4GB, DeviceRamTier.MID_6GB -> 2
                DeviceRamTier.STANDARD_8GB -> 3
                DeviceRamTier.HIGH_12GB, DeviceRamTier.ULTRA_16GB -> 4
            }

            return if (isCompactQwen) {
                // Qwen 3.5 0.8B reserves ~1,450+ chars above localRagContextChars for system
                // directives + user query + history so middle-clamping is never triggered.
                val qwenContextSize = when (tier) {
                    DeviceRamTier.HIGH_12GB, DeviceRamTier.ULTRA_16GB -> 3072
                    else -> 2048
                }
                val qwenRagChars = when (tier) {
                    DeviceRamTier.LOW_4GB -> 1_900
                    DeviceRamTier.MID_6GB -> 2_100
                    DeviceRamTier.STANDARD_8GB -> 2_200
                    DeviceRamTier.HIGH_12GB -> 2_800
                    DeviceRamTier.ULTRA_16GB -> 3_200
                }
                val qwenPromptChars = when (tier) {
                    DeviceRamTier.LOW_4GB -> 3_700
                    DeviceRamTier.MID_6GB -> 3_950
                    DeviceRamTier.STANDARD_8GB -> 4_100
                    DeviceRamTier.HIGH_12GB -> 4_800
                    DeviceRamTier.ULTRA_16GB -> 5_200
                }
                LlmConfig(
                    modelId = modelId,
                    contextSize = qwenContextSize,
                    ragMaxContextTokens = when (tier) {
                        DeviceRamTier.LOW_4GB -> 1000
                        DeviceRamTier.HIGH_12GB, DeviceRamTier.ULTRA_16GB -> 1500
                        else -> 1200
                    },
                    nThreads = nThreads,
                    maxNewTokens = if (tier == DeviceRamTier.LOW_4GB) 768 else 1024,
                    ramTier = tier,
                    maxPromptChars = qwenPromptChars,
                    localRagContextChars = qwenRagChars,
                    maxRagResults = if (tier == DeviceRamTier.LOW_4GB) 4 else 5,
                    historyTurnLimit = if (tier == DeviceRamTier.LOW_4GB) 2 else 3,
                    rerankerMaxCandidates = rerankerMaxCandidates,
                    rerankerThreads = rerankerThreads,
                    unloadRerankerAfterUse = unloadRerankerAfterUse,
                    embedderThreads = embedderThreads,
                    offlineLongNoteMaxChars = qwenRagChars,
                    offlineLongNoteWindowChars = if (tier == DeviceRamTier.LOW_4GB) 700 else 750,
                    offlineLongNoteMaxWindows = if (tier == DeviceRamTier.LOW_4GB) 2 else 3,
                )
            } else {
                // Gemma 4 E2B / E4B: GPU-accelerated, scaling context and Hybrid RAG budgets with RAM.
                when (tier) {
                    DeviceRamTier.LOW_4GB -> LlmConfig(
                        modelId = modelId,
                        contextSize = 2048,
                        ragMaxContextTokens = 1000,
                        nThreads = nThreads,
                        maxNewTokens = 768,
                        ramTier = tier,
                        maxPromptChars = 5_000,
                        localRagContextChars = 3_200,
                        maxRagResults = 4,
                        historyTurnLimit = 2,
                        rerankerMaxCandidates = rerankerMaxCandidates,
                        rerankerThreads = rerankerThreads,
                        unloadRerankerAfterUse = unloadRerankerAfterUse,
                        embedderThreads = embedderThreads,
                        offlineLongNoteMaxChars = 2_400,
                        offlineLongNoteWindowChars = 800,
                        offlineLongNoteMaxWindows = 2,
                    )
                    DeviceRamTier.MID_6GB -> LlmConfig(
                        modelId = modelId,
                        contextSize = 3072,
                        ragMaxContextTokens = 1500,
                        nThreads = nThreads,
                        maxNewTokens = 1024,
                        ramTier = tier,
                        maxPromptChars = 8_000,
                        localRagContextChars = 5_500,
                        maxRagResults = 5,
                        historyTurnLimit = 4,
                        rerankerMaxCandidates = rerankerMaxCandidates,
                        rerankerThreads = rerankerThreads,
                        unloadRerankerAfterUse = unloadRerankerAfterUse,
                        embedderThreads = embedderThreads,
                        offlineLongNoteMaxChars = 3_600,
                        offlineLongNoteWindowChars = 1_100,
                        offlineLongNoteMaxWindows = 3,
                    )
                    DeviceRamTier.STANDARD_8GB -> LlmConfig(
                        modelId = modelId,
                        contextSize = 4096,
                        ragMaxContextTokens = 2000,
                        nThreads = nThreads,
                        maxNewTokens = 1280,
                        ramTier = tier,
                        maxPromptChars = 10_500,
                        localRagContextChars = 7_500,
                        maxRagResults = 6,
                        historyTurnLimit = 6,
                        rerankerMaxCandidates = rerankerMaxCandidates,
                        rerankerThreads = rerankerThreads,
                        unloadRerankerAfterUse = unloadRerankerAfterUse,
                        embedderThreads = embedderThreads,
                        offlineLongNoteMaxChars = 4_800,
                        offlineLongNoteWindowChars = 1_500,
                        offlineLongNoteMaxWindows = 3,
                    )
                    DeviceRamTier.HIGH_12GB -> LlmConfig(
                        modelId = modelId,
                        contextSize = 4096,
                        ragMaxContextTokens = 2400,
                        nThreads = nThreads,
                        maxNewTokens = 1536,
                        ramTier = tier,
                        maxPromptChars = 12_000,
                        localRagContextChars = 9_000,
                        maxRagResults = 8,
                        historyTurnLimit = 8,
                        rerankerMaxCandidates = rerankerMaxCandidates,
                        rerankerThreads = rerankerThreads,
                        unloadRerankerAfterUse = unloadRerankerAfterUse,
                        embedderThreads = embedderThreads,
                        offlineLongNoteMaxChars = 6_600,
                        offlineLongNoteWindowChars = 1_600,
                        offlineLongNoteMaxWindows = 4,
                    )
                    DeviceRamTier.ULTRA_16GB -> LlmConfig(
                        modelId = modelId,
                        contextSize = 4096,
                        ragMaxContextTokens = 2800,
                        nThreads = nThreads,
                        maxNewTokens = 1536,
                        ramTier = tier,
                        maxPromptChars = 13_500,
                        localRagContextChars = 10_500,
                        maxRagResults = 10,
                        historyTurnLimit = 10,
                        rerankerMaxCandidates = rerankerMaxCandidates,
                        rerankerThreads = rerankerThreads,
                        unloadRerankerAfterUse = unloadRerankerAfterUse,
                        embedderThreads = embedderThreads,
                        offlineLongNoteMaxChars = 8_500,
                        offlineLongNoteWindowChars = 1_800,
                        offlineLongNoteMaxWindows = 5,
                    )
                }
            }
        }
    }
}
