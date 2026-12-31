package com.noteflowai.app.data.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalMultimodalHelperTest {

    @Test
    fun decideAttachmentRoute_routesGemma4NativelyAndQwenToFallback() {
        assertEquals(
            AttachmentRoute.NATIVE_VISION,
            LocalMultimodalHelper.decideAttachmentRoute(true, AvailableModels.GEMMA_4_E2B, "image")
        )
        assertEquals(
            AttachmentRoute.NATIVE_VISION,
            LocalMultimodalHelper.decideAttachmentRoute(true, AvailableModels.GEMMA_4_E4B, "image")
        )
        assertEquals(
            AttachmentRoute.NATIVE_AUDIO,
            LocalMultimodalHelper.decideAttachmentRoute(true, AvailableModels.GEMMA_4_E2B, "audio", audioDurationSeconds = 12f)
        )
        assertEquals(
            AttachmentRoute.WHISPER_FALLBACK,
            LocalMultimodalHelper.decideAttachmentRoute(true, AvailableModels.GEMMA_4_E2B, "audio", audioDurationSeconds = 45f)
        )
        assertEquals(
            AttachmentRoute.OCR_FALLBACK,
            LocalMultimodalHelper.decideAttachmentRoute(true, AvailableModels.QWEN_3_5_0_8B, "image")
        )
        assertEquals(
            AttachmentRoute.WHISPER_FALLBACK,
            LocalMultimodalHelper.decideAttachmentRoute(true, AvailableModels.QWEN_3_5_0_8B, "audio", audioDurationSeconds = 5f)
        )
        assertEquals(
            AttachmentRoute.OCR_FALLBACK,
            LocalMultimodalHelper.decideAttachmentRoute(false, AvailableModels.GEMMA_4_E4B, "image")
        )
        assertEquals(
            AttachmentRoute.DOCUMENT_TEXT,
            LocalMultimodalHelper.decideAttachmentRoute(true, AvailableModels.GEMMA_4_E4B, "document")
        )
        assertEquals(
            AttachmentRoute.NONE,
            LocalMultimodalHelper.decideAttachmentRoute(true, AvailableModels.GEMMA_4_E4B, null)
        )
    }

    @Test
    fun resolveModalityBackends_handlesTextOnlyGpuAndCpuFallback() {
        val (noneVision, noneAudio) = LocalMultimodalHelper.resolveModalityBackendChoices(
            useGpuForText = true,
            supportsVision = false,
            supportsAudio = false,
            visionHasGpu = true,
            audioHasCpu = true,
            audioHasGpu = false
        )
        assertEquals(ModalityBackendChoice.NONE, noneVision)
        assertEquals(ModalityBackendChoice.NONE, noneAudio)

        val (gpuStageVision, gpuStageAudio) = LocalMultimodalHelper.resolveModalityBackendChoices(
            useGpuForText = true,
            supportsVision = true,
            supportsAudio = true,
            visionHasGpu = true,
            audioHasCpu = true,
            audioHasGpu = true
        )
        assertEquals(ModalityBackendChoice.GPU, gpuStageVision)
        assertEquals(ModalityBackendChoice.CPU, gpuStageAudio)

        val (cpuStageVision, cpuStageAudio) = LocalMultimodalHelper.resolveModalityBackendChoices(
            useGpuForText = false,
            supportsVision = true,
            supportsAudio = true,
            visionHasGpu = true,
            audioHasCpu = true,
            audioHasGpu = false
        )
        assertEquals(ModalityBackendChoice.CPU, cpuStageVision)
        assertEquals(ModalityBackendChoice.CPU, cpuStageAudio)
    }

    @Test
    fun defaultPromptForAttachment_fillsBlankPromptsAndPreservesUserText() {
        val image = LocalMediaAttachment.ImageFile("/tmp/a.jpg", "abc")
        val audio = LocalMediaAttachment.AudioFile("/tmp/a.wav", 8f, "def")

        assertTrue(LocalMultimodalHelper.defaultPromptForAttachment("   ", image).contains("image", ignoreCase = true))
        assertTrue(LocalMultimodalHelper.defaultPromptForAttachment("", audio).contains("audio", ignoreCase = true))
        assertEquals("What is the total on this receipt?", LocalMultimodalHelper.defaultPromptForAttachment("What is the total on this receipt?", image))
    }
}
