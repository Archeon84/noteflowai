package com.noteflowai.app.data.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

class Int8VectorCodecTest {

    private fun floatCosine(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        var na = 0f
        var nb = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val d = sqrt(na) * sqrt(nb)
        return if (d > 0f) dot / d else 0f
    }

    @Test
    fun quantizeDequantize_preserves384dCosineAndShrinks4x() {
        val rng = Random(42)
        val v = FloatArray(384) { (rng.nextFloat() - 0.5f) * 2f }
        val q = Int8VectorCodec.quantize(v)

        assertEquals(384, q.dimensions)
        assertEquals(384, q.bytes.size) // 4x smaller than 1536-byte FloatArray

        val restored = Int8VectorCodec.dequantize(q.bytes, q.scale)
        val sim = floatCosine(v, restored)
        assertTrue("Expected cosine > 0.998, got $sim", sim > 0.998f)
    }

    @Test
    fun dotCosineAndQuantizedCosine_matchFloat32Cosine() {
        val rng = Random(7)
        val a = FloatArray(384) { rng.nextFloat() - 0.5f }
        val b = FloatArray(384) { a[it] * 0.7f + (rng.nextFloat() - 0.5f) * 0.3f }

        val qa = Int8VectorCodec.quantize(a)
        val qb = Int8VectorCodec.quantize(b)
        val expected = floatCosine(a, b)
        val dotScore = Int8VectorCodec.dotCosine(Int8VectorCodec.normalizeUnit(a), qb.bytes, qb.scale)
        val qScore = Int8VectorCodec.quantizedCosine(qa.bytes, qa.scale, qb.bytes, qb.scale)

        assertTrue("dotCosine error too high: expected=$expected actual=$dotScore", abs(expected - dotScore) < 0.01f)
        assertTrue("quantizedCosine error too high: expected=$expected actual=$qScore", abs(expected - qScore) < 0.01f)
    }

    @Test
    fun zeroVector_isSafe() {
        val zero = FloatArray(16)
        val q = Int8VectorCodec.quantize(zero)
        assertEquals(0f, q.norm, 0f)
        assertEquals(0f, Int8VectorCodec.dotCosine(zero, q.bytes, q.scale), 0f)
    }
}
