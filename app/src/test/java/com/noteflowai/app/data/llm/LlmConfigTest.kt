package com.noteflowai.app.data.llm

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LlmConfigTest {

    @Test
    fun `LlmConfig forModel sets accurate context windows`() {
        val qwenConfig = LlmConfig.forModel(ModelId.Qwen35_08B)
        assertEquals(ModelId.Qwen35_08B, qwenConfig.modelId)
        assertEquals(2048, qwenConfig.contextSize)
        assertEquals(1200, qwenConfig.ragMaxContextTokens)
        assertEquals(4, qwenConfig.nThreads)
        assertEquals(1024, qwenConfig.maxNewTokens)
        assertEquals(2_200, qwenConfig.localRagContextChars)
        assertEquals(4_100, qwenConfig.maxPromptChars)
        assertTrue(qwenConfig.isCompactContext)

        val gemma4Config = LlmConfig.forModel(ModelId.Gemma4_E2B)
        assertEquals(ModelId.Gemma4_E2B, gemma4Config.modelId)
        assertEquals(4096, gemma4Config.contextSize)
        assertEquals(2000, gemma4Config.ragMaxContextTokens)
        assertEquals(4, gemma4Config.nThreads)
        assertEquals(1280, gemma4Config.maxNewTokens)
        assertEquals(10_500, gemma4Config.maxPromptChars)
        assertEquals(7_500, gemma4Config.localRagContextChars)
        assertFalse(gemma4Config.isCompactContext)

        val gemma4E4bConfig = LlmConfig.forModel(ModelId.Gemma4_E4B)
        assertEquals(ModelId.Gemma4_E4B, gemma4E4bConfig.modelId)
        assertEquals(4096, gemma4E4bConfig.contextSize)
        assertEquals(2000, gemma4E4bConfig.ragMaxContextTokens)
        assertEquals(4, gemma4E4bConfig.nThreads)
        assertEquals(1280, gemma4E4bConfig.maxNewTokens)
    }

    @Test
    fun `DeviceRamTier maps 4GB to 16GB+ RAM cleanly`() {
        assertEquals(DeviceRamTier.LOW_4GB, DeviceRamTier.fromTotalRamMb(3800))
        assertEquals(DeviceRamTier.MID_6GB, DeviceRamTier.fromTotalRamMb(5800))
        assertEquals(DeviceRamTier.STANDARD_8GB, DeviceRamTier.fromTotalRamMb(7600))
        assertEquals(DeviceRamTier.HIGH_12GB, DeviceRamTier.fromTotalRamMb(11500))
        assertEquals(DeviceRamTier.ULTRA_16GB, DeviceRamTier.fromTotalRamMb(15500))
        assertEquals(DeviceRamTier.ULTRA_16GB, DeviceRamTier.fromTotalRamMb(23500))
        assertEquals(DeviceRamTier.STANDARD_8GB, DeviceRamTier.fromTotalRamMb(0))
    }

    @Test
    fun `LlmConfig forDevice scales context, RAG budgets, and reranker residency across RAM tiers`() {
        for (tier in DeviceRamTier.entries) {
            val qwen = LlmConfig.forDevice(ModelId.Qwen35_08B, tier)
            assertTrue(qwen.contextSize in listOf(2048, 3072))
            assertTrue(qwen.isCompactContext)
            assertTrue(
                "Qwen (${tier.label}) must reserve >= 1500 chars headroom above localRagContextChars",
                qwen.localRagContextChars + 1_500 <= qwen.maxPromptChars
            )

            val e2b = LlmConfig.forDevice(ModelId.Gemma4_E2B, tier)
            assertTrue("Gemma 4 E2B context must never exceed 4096 compiled limit", e2b.contextSize <= 4096)

            val e4b = LlmConfig.forDevice(ModelId.Gemma4_E4B, tier)
            assertTrue("Gemma 4 E4B context must never exceed 4096 compiled limit", e4b.contextSize <= 4096)
        }

        val low = LlmConfig.forDevice(ModelId.Gemma4_E2B, DeviceRamTier.LOW_4GB)
        val mid = LlmConfig.forDevice(ModelId.Gemma4_E2B, DeviceRamTier.MID_6GB)
        val std = LlmConfig.forDevice(ModelId.Gemma4_E2B, DeviceRamTier.STANDARD_8GB)
        val high = LlmConfig.forDevice(ModelId.Gemma4_E2B, DeviceRamTier.HIGH_12GB)
        val ultra = LlmConfig.forDevice(ModelId.Gemma4_E2B, DeviceRamTier.ULTRA_16GB)

        assertTrue(low.unloadRerankerAfterUse)
        assertTrue(mid.unloadRerankerAfterUse)
        assertFalse(std.unloadRerankerAfterUse)
        assertFalse(high.unloadRerankerAfterUse)
        assertFalse(ultra.unloadRerankerAfterUse)

        assertTrue(low.localRagContextChars < mid.localRagContextChars)
        assertTrue(mid.localRagContextChars < std.localRagContextChars)
        assertTrue(std.localRagContextChars < high.localRagContextChars)
        assertTrue(high.localRagContextChars < ultra.localRagContextChars)

        assertTrue(low.maxRagResults < std.maxRagResults)
        assertTrue(std.maxRagResults < high.maxRagResults)
        assertTrue(high.maxRagResults < ultra.maxRagResults)
    }

    @Test
    fun `AvailableModels getDefaultForTier and compatibility match RAM tiers`() {
        assertEquals(AvailableModels.QWEN_3_5_0_8B, AvailableModels.getDefaultForTier(DeviceRamTier.LOW_4GB))
        assertEquals(AvailableModels.QWEN_3_5_0_8B, AvailableModels.getDefaultForTier(DeviceRamTier.MID_6GB))
        assertEquals(AvailableModels.QWEN_3_5_0_8B, AvailableModels.getDefaultForTier(DeviceRamTier.STANDARD_8GB))
        assertEquals(AvailableModels.QWEN_3_5_0_8B, AvailableModels.getDefaultForTier(DeviceRamTier.HIGH_12GB))
        assertEquals(AvailableModels.GEMMA_4_E4B, AvailableModels.getDefaultForTier(DeviceRamTier.ULTRA_16GB))

        assertTrue(AvailableModels.QWEN_3_5_0_8B.isCompatibleWith(DeviceRamTier.LOW_4GB))
        assertFalse(AvailableModels.GEMMA_4_E2B.isCompatibleWith(DeviceRamTier.LOW_4GB))
        assertFalse(AvailableModels.GEMMA_4_E2B.isCompatibleWith(DeviceRamTier.MID_6GB))
        assertTrue(AvailableModels.GEMMA_4_E2B.isCompatibleWith(DeviceRamTier.STANDARD_8GB))
        assertFalse(AvailableModels.GEMMA_4_E4B.isCompatibleWith(DeviceRamTier.STANDARD_8GB))
        assertTrue(AvailableModels.GEMMA_4_E4B.isCompatibleWith(DeviceRamTier.HIGH_12GB))
        assertTrue(AvailableModels.GEMMA_4_E4B.isCompatibleWith(DeviceRamTier.ULTRA_16GB))

        assertEquals(2470, AvailableModels.GEMMA_4_E2B.approximateSizeMb)
    }

    @Test
    fun `AvailableModels contains Qwen3_5_0_8B, Gemma4_E2B and Gemma4_E4B with valid HuggingFace URLs`() {
        assertEquals(3, AvailableModels.ALL.size)

        val qwen = AvailableModels.get(ModelId.Qwen35_08B)
        assertEquals("NoteFlow Qwen 3.5 0.8B", qwen.name)
        assertFalse(qwen.isOptional)
        assertTrue(qwen.preferCpuBackend)
        assertTrue(qwen.forceDisableThinking)
        assertEquals(754, qwen.approximateSizeMb)
        assertEquals("https://huggingface.co/alya84/noteflow-qwen3.5-0.8b-litertlm/resolve/main/noteflow-qwen3.5-0.8b-rag-v4.litertlm", qwen.hfUrl)
        assertEquals(ModelId.Qwen35_08B, ModelId.fromId("qwen25_05b"))
        assertEquals(qwen, AvailableModels.get(ModelId.Qwen25_05B))

        val gemma4 = AvailableModels.get(ModelId.Gemma4_E2B)
        assertEquals("Gemma 4 E2B", gemma4.name)
        assertFalse(gemma4.isOptional)
        assertFalse(gemma4.preferCpuBackend)
        assertFalse(gemma4.forceDisableThinking)
        assertEquals("https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm", gemma4.hfUrl)

        val gemma4E4b = AvailableModels.get(ModelId.Gemma4_E4B)
        assertEquals("Gemma 4 E4B", gemma4E4b.name)
        assertTrue(gemma4E4b.isOptional)
        assertEquals("https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm", gemma4E4b.hfUrl)
    }

    @Test
    fun `AvailableModels getDefault resolves safely with context`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val defaultModel = AvailableModels.getDefault(context)
        assertNotNull(defaultModel)
        assertTrue(AvailableModels.ALL.contains(defaultModel))
    }
}
