package com.noteflowai.app.data.search

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Symmetric per-vector Int8 quantizer for embedding storage and fast cosine scoring.
 *
 * Compresses 384d Float32 vectors (1,536 bytes) to 384 bytes + 4-byte scale (~4x smaller)
 * with typical cosine similarity error < 0.002.
 */
object Int8VectorCodec {

    data class QuantizedVector(
        val bytes: ByteArray,
        val scale: Float,
        val norm: Float,
        val dimensions: Int
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is QuantizedVector) return false
            return scale == other.scale &&
                norm == other.norm &&
                dimensions == other.dimensions &&
                bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int {
            var result = bytes.contentHashCode()
            result = 31 * result + scale.hashCode()
            result = 31 * result + norm.hashCode()
            result = 31 * result + dimensions
            return result
        }
    }

    fun normalizeUnit(vector: FloatArray): FloatArray {
        if (vector.isEmpty()) return FloatArray(0)
        var sumSq = 0.0
        for (v in vector) {
            sumSq += v.toDouble() * v.toDouble()
        }
        val norm = sqrt(sumSq).toFloat()
        if (norm <= 0f || !norm.isFinite()) return FloatArray(vector.size)
        return FloatArray(vector.size) { vector[it] / norm }
    }

    fun quantize(vector: FloatArray): QuantizedVector {
        if (vector.isEmpty()) {
            return QuantizedVector(ByteArray(0), scale = 1f, norm = 0f, dimensions = 0)
        }
        var sumSq = 0.0
        for (v in vector) {
            sumSq += v.toDouble() * v.toDouble()
        }
        val norm = sqrt(sumSq).toFloat()
        if (norm <= 0f || !norm.isFinite()) {
            return QuantizedVector(ByteArray(vector.size), scale = 1f, norm = 0f, dimensions = vector.size)
        }

        val unit = FloatArray(vector.size)
        var maxAbs = 0f
        for (i in vector.indices) {
            val u = vector[i] / norm
            unit[i] = u
            val a = abs(u)
            if (a > maxAbs) maxAbs = a
        }

        val scale = if (maxAbs > 0f) maxAbs / 127f else 1f
        val invScale = 1f / scale
        val bytes = ByteArray(vector.size) { i ->
            (unit[i] * invScale).roundToInt().coerceIn(-127, 127).toByte()
        }
        return QuantizedVector(
            bytes = bytes,
            scale = scale,
            norm = norm,
            dimensions = vector.size
        )
    }

    fun dequantize(bytes: ByteArray, scale: Float): FloatArray {
        if (bytes.isEmpty()) return FloatArray(0)
        return FloatArray(bytes.size) { bytes[it] * scale }
    }

    /**
     * Cosine similarity between an L2-normalized [queryUnit] and a quantized unit vector.
     * Performs zero heap allocations per candidate.
     */
    fun dotCosine(queryUnit: FloatArray, qBytes: ByteArray, qScale: Float): Float {
        if (queryUnit.isEmpty() || queryUnit.size != qBytes.size) return 0f
        var dot = 0f
        for (i in queryUnit.indices) {
            dot += queryUnit[i] * qBytes[i]
        }
        return (dot * qScale).coerceIn(-1f, 1f)
    }

    /**
     * Integer-accumulated cosine similarity between two quantized unit vectors.
     */
    fun quantizedCosine(
        aBytes: ByteArray,
        aScale: Float,
        bBytes: ByteArray,
        bScale: Float
    ): Float {
        if (aBytes.isEmpty() || aBytes.size != bBytes.size) return 0f
        var acc = 0
        for (i in aBytes.indices) {
            acc += aBytes[i].toInt() * bBytes[i].toInt()
        }
        return (acc * aScale * bScale).coerceIn(-1f, 1f)
    }
}
