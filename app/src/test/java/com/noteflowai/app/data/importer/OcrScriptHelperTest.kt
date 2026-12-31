package com.noteflowai.app.data.importer

import org.junit.Assert.assertEquals
import org.junit.Test

class OcrScriptHelperTest {

    @Test
    fun `computeInSampleSize downsamples 48MP photos to power-of-two within maxDim`() {
        // 8000 x 6000 (~48MP) -> 4000x3000 (2) -> 2000x1500 (4)
        assertEquals(4, OcrScriptHelper.computeInSampleSize(8000, 6000, 2048))
        assertEquals(1, OcrScriptHelper.computeInSampleSize(1200, 900, 2048))
        assertEquals(2, OcrScriptHelper.computeInSampleSize(3000, 2000, 2048))
        assertEquals(1, OcrScriptHelper.computeInSampleSize(0, 0, 2048))
    }
}
