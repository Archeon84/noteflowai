package com.noteflowai.app.data

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ModelDownloaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testComputeSha256_computesCorrectDigest() {
        val testFile = tempFolder.newFile("test_model.bin")
        testFile.writeText("NoteFlowAI-Model-Verification-Payload")

        // Expected SHA-256 for "NoteFlowAI-Model-Verification-Payload"
        val expectedHash = "29ad1414d26349b511106f2660f0004ec7cca0614d11640600b63fd4ed940ae9"
        val actualHash = ModelDownloader.computeSha256(testFile)

        assertEquals(expectedHash, actualHash)
    }
}
