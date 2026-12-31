package com.noteflowai.app.whisper

import android.content.Context
import com.noteflowai.app.data.TranscriptionSegment
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Extracts fixed-length, L2-normalized speaker voiceprint embeddings from mono PCM samples.
 */
interface SpeakerEmbeddingExtractor {
    fun extract(samples: FloatArray, sampleRate: Int): FloatArray?
}

/**
 * Pure-Kotlin acoustic speaker embedding extractor (zero JNI, 100% offline & JVM testable).
 *
 * Computes a 47-dim L2-normalized voiceprint per segment from:
 *  - 13 MFCC means + 13 MFCC stds (c1..c13, dropping c0 energy for volume invariance)
 *  - 13 delta-MFCC means
 *  - 2 pitch/F0 autocorrelation stats (mean, std — weighted 2.2x for speaker separation)
 *  - 6 spectral stats (centroid, 85% rolloff, zero-crossing rate mean & std)
 */
class AcousticSpeakerExtractor : SpeakerEmbeddingExtractor {

    companion object {
        private const val PRE_EMPHASIS = 0.97f
        private const val FRAME_MS = 25
        private const val HOP_MS = 10
        private const val NUM_MEL_FILTERS = 26
        private const val NUM_MFCC = 13
        private const val MIN_VOICED_FRAMES = 15
        private const val PITCH_WEIGHT = 2.2f
        private const val EMBED_DIM = NUM_MFCC * 3 + 2 + 6 // 47
    }

    override fun extract(samples: FloatArray, sampleRate: Int): FloatArray? {
        if (samples.isEmpty() || sampleRate < 4_000) return null

        val frameLen = (sampleRate * FRAME_MS / 1000).coerceAtLeast(64)
        val hopLen = (sampleRate * HOP_MS / 1000).coerceAtLeast(32)
        if (samples.size < frameLen + hopLen * 4) return null

        val nFft = nextPowerOfTwo(frameLen)
        val numBins = nFft / 2 + 1

        // Pre-emphasis filter
        val pre = FloatArray(samples.size)
        pre[0] = samples[0]
        for (i in 1 until samples.size) {
            pre[i] = samples[i] - PRE_EMPHASIS * samples[i - 1]
        }

        // Compute Hann window
        val hann = FloatArray(frameLen) { i ->
            (0.5 - 0.5 * cos(2.0 * PI * i / (frameLen - 1))).toFloat()
        }

        // First pass: frame energies for adaptive VAD floor
        val frameOffsets = mutableListOf<Int>()
        val energies = mutableListOf<Double>()
        var peakEnergy = 0.0
        var pos = 0
        while (pos + frameLen <= pre.size) {
            var e = 0.0
            for (i in 0 until frameLen) {
                val s = pre[pos + i].toDouble()
                e += s * s
            }
            e /= frameLen
            frameOffsets.add(pos)
            energies.add(e)
            if (e > peakEnergy) peakEnergy = e
            pos += hopLen
        }
        val energyFloor = max(1e-5, peakEnergy * 0.08)

        val melFilters = buildMelFilterbank(NUM_MEL_FILTERS, numBins, sampleRate)
        val dctTable = buildDctTable(NUM_MFCC, NUM_MEL_FILTERS)
        val re = DoubleArray(nFft)
        val im = DoubleArray(nFft)
        val power = DoubleArray(numBins)
        val logMel = DoubleArray(NUM_MEL_FILTERS)

        val mfccFrames = mutableListOf<FloatArray>()
        val pitches = mutableListOf<Float>()
        val centroids = mutableListOf<Float>()
        val rolloffs = mutableListOf<Float>()
        val zcrs = mutableListOf<Float>()

        val minLag = (sampleRate / 350).coerceAtLeast(10)
        val maxLag = (sampleRate / 75).coerceAtMost(frameLen - 2)
        val nyquist = sampleRate / 2.0

        for (idx in frameOffsets.indices) {
            if (energies[idx] < energyFloor) continue
            val off = frameOffsets[idx]

            // Zero-crossing rate (raw signal)
            var crossings = 0
            for (i in 1 until frameLen) {
                val prev = samples[off + i - 1]
                val curr = samples[off + i]
                if ((prev >= 0f && curr < 0f) || (prev < 0f && curr >= 0f)) crossings++
            }
            zcrs.add(crossings.toFloat() / frameLen.toFloat())

            // Pitch/F0 via normalized autocorrelation on un-pre-emphasized frame
            estimatePitchNormalized(samples, off, frameLen, minLag, maxLag, sampleRate)?.let {
                pitches.add(it)
            }

            // Windowed FFT
            re.fill(0.0)
            im.fill(0.0)
            for (i in 0 until frameLen) {
                re[i] = (pre[off + i] * hann[i]).toDouble()
            }
            fftRadix2(re, im)

            var totalPow = 0.0
            var weightedFreq = 0.0
            val binHz = sampleRate.toDouble() / nFft
            for (b in 0 until numBins) {
                val p = re[b] * re[b] + im[b] * im[b]
                power[b] = p
                totalPow += p
                weightedFreq += p * (b * binHz)
            }
            if (totalPow <= 1e-12) continue

            centroids.add((weightedFreq / totalPow / nyquist).toFloat().coerceIn(0f, 1f))

            // Spectral rolloff 85%
            val threshold = totalPow * 0.85
            var cum = 0.0
            var rollBin = numBins - 1
            for (b in 0 until numBins) {
                cum += power[b]
                if (cum >= threshold) {
                    rollBin = b
                    break
                }
            }
            rolloffs.add((rollBin.toFloat() / (numBins - 1)).coerceIn(0f, 1f))

            // Log-Mel energies
            for (m in 0 until NUM_MEL_FILTERS) {
                val filter = melFilters[m]
                var melE = 0.0
                for (b in filter.startBin until filter.endBin) {
                    melE += power[b] * filter.weights[b - filter.startBin]
                }
                logMel[m] = ln(max(melE, 1e-10))
            }

            // DCT-II -> MFCC c1..c13 (drop c0)
            val mfcc = FloatArray(NUM_MFCC)
            for (k in 0 until NUM_MFCC) {
                var sum = 0.0
                val row = dctTable[k]
                for (m in 0 until NUM_MEL_FILTERS) {
                    sum += logMel[m] * row[m]
                }
                mfcc[k] = sum.toFloat()
            }
            mfccFrames.add(mfcc)
        }

        if (mfccFrames.size < MIN_VOICED_FRAMES) return null

        val embedding = FloatArray(EMBED_DIM)
        val n = mfccFrames.size
        var cursor = 0

        // MFCC means (13) and stds (13)
        val mfccMean = FloatArray(NUM_MFCC)
        for (f in mfccFrames) {
            for (k in 0 until NUM_MFCC) mfccMean[k] += f[k]
        }
        for (k in 0 until NUM_MFCC) mfccMean[k] /= n
        for (k in 0 until NUM_MFCC) embedding[cursor++] = mfccMean[k]

        for (k in 0 until NUM_MFCC) {
            var varSum = 0.0
            for (f in mfccFrames) {
                val d = (f[k] - mfccMean[k]).toDouble()
                varSum += d * d
            }
            embedding[cursor++] = sqrt(varSum / n).toFloat()
        }

        // Delta-MFCC means (13)
        val deltaMean = FloatArray(NUM_MFCC)
        if (n >= 3) {
            for (t in 1 until n - 1) {
                val prev = mfccFrames[t - 1]
                val next = mfccFrames[t + 1]
                for (k in 0 until NUM_MFCC) {
                    deltaMean[k] += (next[k] - prev[k]) * 0.5f
                }
            }
            val denom = (n - 2).toFloat()
            for (k in 0 until NUM_MFCC) embedding[cursor++] = deltaMean[k] / denom
        } else {
            cursor += NUM_MFCC
        }

        // Pitch stats (mean, std) weighted strongly
        val (pMean, pStd) = meanAndStd(pitches)
        embedding[cursor++] = pMean * PITCH_WEIGHT
        embedding[cursor++] = pStd * PITCH_WEIGHT

        // Spectral centroid, rolloff, ZCR (mean, std)
        val (cMean, cStd) = meanAndStd(centroids)
        val (rMean, rStd) = meanAndStd(rolloffs)
        val (zMean, zStd) = meanAndStd(zcrs)
        embedding[cursor++] = cMean
        embedding[cursor++] = cStd
        embedding[cursor++] = rMean
        embedding[cursor++] = rStd
        embedding[cursor++] = zMean
        embedding[cursor] = zStd

        return l2Normalize(embedding)
    }

    private fun estimatePitchNormalized(
        samples: FloatArray,
        offset: Int,
        frameLen: Int,
        minLag: Int,
        maxLag: Int,
        sampleRate: Int
    ): Float? {
        if (maxLag <= minLag) return null
        var bestLag = -1
        var bestCorr = 0.0
        for (lag in minLag..maxLag) {
            var num = 0.0
            var e0 = 0.0
            var e1 = 0.0
            val count = frameLen - lag
            for (i in 0 until count) {
                val a = samples[offset + i].toDouble()
                val b = samples[offset + i + lag].toDouble()
                num += a * b
                e0 += a * a
                e1 += b * b
            }
            val denom = sqrt(e0 * e1)
            if (denom > 1e-8) {
                val corr = num / denom
                if (corr > bestCorr) {
                    bestCorr = corr
                    bestLag = lag
                }
            }
        }
        if (bestLag <= 0 || bestCorr < 0.35) return null
        val f0Hz = sampleRate.toFloat() / bestLag.toFloat()
        return ((f0Hz - 75f) / (350f - 75f)).coerceIn(0f, 1f)
    }

    private fun meanAndStd(values: List<Float>): Pair<Float, Float> {
        if (values.isEmpty()) return 0f to 0f
        var sum = 0.0
        for (v in values) sum += v
        val mean = (sum / values.size).toFloat()
        var varSum = 0.0
        for (v in values) {
            val d = (v - mean).toDouble()
            varSum += d * d
        }
        return mean to sqrt(varSum / values.size).toFloat()
    }

    private data class MelFilter(val startBin: Int, val endBin: Int, val weights: DoubleArray)

    private fun hzToMel(hz: Double): Double = 2595.0 * ln(1.0 + hz / 700.0) / ln(10.0)
    private fun melToHz(mel: Double): Double = 700.0 * (10.0.pow(mel / 2595.0) - 1.0)

    private fun buildMelFilterbank(numFilters: Int, numBins: Int, sampleRate: Int): Array<MelFilter> {
        val lowMel = hzToMel(80.0)
        val highMel = hzToMel(min(7600.0, sampleRate / 2.0))
        val melPoints = DoubleArray(numFilters + 2) { i ->
            melToHz(lowMel + (highMel - lowMel) * i / (numFilters + 1))
        }
        val nFft = (numBins - 1) * 2
        val binIndices = IntArray(numFilters + 2) { i ->
            ((nFft + 1) * melPoints[i] / sampleRate).toInt().coerceIn(0, numBins - 1)
        }
        return Array(numFilters) { m ->
            val left = binIndices[m]
            val center = max(binIndices[m + 1], left + 1)
            val right = max(binIndices[m + 2], center + 1).coerceAtMost(numBins - 1)
            val len = (right - left + 1).coerceAtLeast(1)
            val weights = DoubleArray(len)
            for (b in left..right) {
                weights[b - left] = when {
                    b < center -> (b - left).toDouble() / max(center - left, 1)
                    b == center -> 1.0
                    else -> (right - b).toDouble() / max(right - center, 1)
                }
            }
            MelFilter(left, right + 1, weights)
        }
    }

    private fun buildDctTable(numMfcc: Int, numMel: Int): Array<DoubleArray> {
        return Array(numMfcc) { k ->
            val freq = k + 1 // drop c0
            DoubleArray(numMel) { m ->
                cos(PI * freq * (m + 0.5) / numMel)
            }
        }
    }

    private fun nextPowerOfTwo(n: Int): Int {
        var v = 1
        while (v < n) v = v shl 1
        return v
    }

    private fun fftRadix2(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val angle = -2.0 * PI / len
            val wLenRe = cos(angle)
            val wLenIm = sin(angle)
            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                val half = len / 2
                for (k in 0 until half) {
                    val uRe = re[i + k]
                    val uIm = im[i + k]
                    val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                    val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                    re[i + k] = uRe + vRe
                    im[i + k] = uIm + vIm
                    re[i + k + half] = uRe - vRe
                    im[i + k + half] = uIm - vIm
                    val nextWRe = wRe * wLenRe - wIm * wLenIm
                    wIm = wRe * wLenIm + wIm * wLenRe
                    wRe = nextWRe
                }
                i += len
            }
            len = len shl 1
        }
    }
}

/**
 * Optional ONNX Runtime speaker embedding extractor (e.g., ECAPA-TDNN / WeSpeaker / TitaNet).
 * Loads `filesDir/models/diarization/speaker_embedding.onnx` when present; transparently falls
 * back to [AcousticSpeakerExtractor] when no optional model is installed or inference fails.
 */
class OnnxSpeakerEmbeddingExtractor(
    context: Context,
    private val fallback: SpeakerEmbeddingExtractor = AcousticSpeakerExtractor()
) : SpeakerEmbeddingExtractor {

    private val modelFile = File(context.filesDir, "models/diarization/speaker_embedding.onnx")

    @Volatile
    private var initAttempted = false

    @Volatile
    private var env: ai.onnxruntime.OrtEnvironment? = null

    @Volatile
    private var session: ai.onnxruntime.OrtSession? = null

    override fun extract(samples: FloatArray, sampleRate: Int): FloatArray? {
        if (!modelFile.exists() || modelFile.length() < 10_000L) {
            return fallback.extract(samples, sampleRate)
        }
        val activeSession = ensureSession() ?: return fallback.extract(samples, sampleRate)
        val activeEnv = env ?: return fallback.extract(samples, sampleRate)
        return try {
            val inputName = activeSession.inputNames.firstOrNull() ?: return fallback.extract(samples, sampleRate)
            val tensor = ai.onnxruntime.OnnxTensor.createTensor(
                activeEnv,
                FloatBuffer.wrap(samples),
                longArrayOf(1L, samples.size.toLong())
            )
            tensor.use {
                activeSession.run(mapOf(inputName to tensor)).use { results ->
                    val raw = results[0].value
                    val vec = when (raw) {
                        is Array<*> -> (raw.firstOrNull() as? FloatArray)
                        is FloatArray -> raw
                        else -> null
                    }
                    if (vec != null && vec.isNotEmpty()) l2Normalize(vec) else fallback.extract(samples, sampleRate)
                }
            }
        } catch (_: Throwable) {
            fallback.extract(samples, sampleRate)
        }
    }

    private fun ensureSession(): ai.onnxruntime.OrtSession? {
        if (initAttempted) return session
        synchronized(this) {
            if (initAttempted) return session
            initAttempted = true
            try {
                val e = ai.onnxruntime.OrtEnvironment.getEnvironment()
                val opts = ai.onnxruntime.OrtSession.SessionOptions()
                env = e
                session = e.createSession(modelFile.absolutePath, opts)
            } catch (_: Throwable) {
                session = null
            }
            return session
        }
    }
}

private fun l2Normalize(vec: FloatArray): FloatArray {
    var sumSq = 0.0
    for (v in vec) sumSq += v.toDouble() * v.toDouble()
    val norm = sqrt(sumSq).toFloat()
    if (norm <= 1e-8f || !norm.isFinite()) return vec
    return FloatArray(vec.size) { vec[it] / norm }
}

private fun cosine(a: FloatArray, b: FloatArray): Float {
    if (a.size != b.size || a.isEmpty()) return 0f
    var dot = 0f
    var nA = 0f
    var nB = 0f
    for (i in a.indices) {
        dot += a[i] * b[i]
        nA += a[i] * a[i]
        nB += b[i] * b[i]
    }
    val denom = sqrt(nA) * sqrt(nB)
    return if (denom > 1e-8f) (dot / denom).coerceIn(-1f, 1f) else 0f
}

object OnDeviceSpeakerDiarizer {

    const val DEFAULT_COSINE_MERGE_THRESHOLD = 0.78f
    const val MAX_SPEAKERS = 6
    private const val MAX_SEGMENT_READ_SEC = 15f

    data class WavHeaderInfo(
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val dataOffset: Long,
        val dataSize: Long
    )

    /**
     * Scans RIFF/WAVE chunks cleanly (handles non-44-byte headers with LIST/JUNK chunks).
     */
    fun parseWavHeader(raf: RandomAccessFile): WavHeaderInfo? {
        val fileLen = raf.length()
        if (fileLen < 44L) return null
        raf.seek(0L)
        val riff = ByteArray(12)
        if (raf.read(riff) != 12) return null
        if (String(riff, 0, 4, Charsets.US_ASCII) != "RIFF") return null
        if (String(riff, 8, 4, Charsets.US_ASCII) != "WAVE") return null

        var sampleRate = 0
        var channels = 0
        var bitsPerSample = 0
        var dataOffset = -1L
        var dataSize = 0L

        val chunkHeader = ByteArray(8)
        var pos = 12L
        while (pos + 8L <= fileLen) {
            raf.seek(pos)
            if (raf.read(chunkHeader) != 8) break
            val id = String(chunkHeader, 0, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(chunkHeader, 4, 4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .int.toLong() and 0xFFFF_FFFFL
            val bodyPos = pos + 8L

            if (id == "fmt " && size >= 16L && bodyPos + 16L <= fileLen) {
                val fmt = ByteArray(16)
                raf.readFully(fmt)
                val bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                val audioFormat = bb.short.toInt() and 0xFFFF
                if (audioFormat != 1) return null // PCM uncompressed only
                channels = bb.short.toInt() and 0xFFFF
                sampleRate = bb.int
                bb.int // byteRate
                bb.short // blockAlign
                bitsPerSample = bb.short.toInt() and 0xFFFF
            } else if (id == "data") {
                dataOffset = bodyPos
                dataSize = min(size, (fileLen - bodyPos).coerceAtLeast(0L))
                break
            }

            // Chunks are word-aligned (padded to even byte boundary)
            val paddedSize = if ((size and 1L) != 0L) size + 1L else size
            pos = bodyPos + paddedSize
        }

        if (sampleRate <= 0 || channels <= 0 || bitsPerSample != 16 || dataOffset < 0L || dataSize <= 0L) {
            return null
        }
        return WavHeaderInfo(sampleRate, channels, bitsPerSample, dataOffset, dataSize)
    }

    /**
     * Stream-reads only the requested [startMs, endMs] PCM slice from disk (never loads full WAV).
     */
    fun readWavSegmentSamples(
        wavFile: File,
        startMs: Long,
        endMs: Long,
        maxSegmentSec: Float = MAX_SEGMENT_READ_SEC
    ): Pair<FloatArray, Int>? {
        if (!wavFile.exists() || endMs <= startMs) return null
        return try {
            RandomAccessFile(wavFile, "r").use { raf ->
                val info = parseWavHeader(raf) ?: return null
                val bytesPerFrame = info.channels * (info.bitsPerSample / 8)
                val totalFrames = info.dataSize / bytesPerFrame
                val startFrame = (startMs.coerceAtLeast(0L) * info.sampleRate / 1000L).coerceIn(0L, totalFrames)
                val clampedEndMs = min(endMs, startMs + (maxSegmentSec * 1000f).toLong())
                val endFrame = (clampedEndMs.coerceAtLeast(startMs) * info.sampleRate / 1000L).coerceIn(startFrame, totalFrames)
                val frameCount = (endFrame - startFrame).toInt()
                if (frameCount <= 0) return null

                val byteCount = frameCount * bytesPerFrame
                val raw = ByteArray(byteCount)
                raf.seek(info.dataOffset + startFrame * bytesPerFrame)
                raf.readFully(raw)

                val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                val mono = FloatArray(frameCount) {
                    var sum = 0f
                    for (ch in 0 until info.channels) {
                        sum += bb.short.toFloat() / 32768f
                    }
                    sum / info.channels
                }
                mono to info.sampleRate
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Average-linkage agglomerative cosine clustering with conservative single-speaker guard
     * and short-segment flicker smoothing.
     */
    fun diarizeEmbeddings(
        segments: List<TranscriptionSegment>,
        embeddings: List<FloatArray?>,
        cosineMergeThreshold: Float = DEFAULT_COSINE_MERGE_THRESHOLD,
        maxSpeakers: Int = MAX_SPEAKERS
    ): List<TranscriptionSegment> {
        if (segments.isEmpty()) return emptyList()
        if (segments.size == 1) return listOf(segments[0].copy(speaker = "Speaker 1"))

        val validIndices = embeddings.indices.filter { embeddings[it] != null }
        if (validIndices.isEmpty()) {
            return segments.map { it.copy(speaker = "Speaker 1") }
        }

        // Initialize one cluster per valid segment
        val clusters = validIndices.map { mutableListOf(it) }.toMutableList()

        fun clusterSimilarity(a: List<Int>, b: List<Int>): Float {
            var sum = 0f
            var count = 0
            for (i in a) {
                val vi = embeddings[i] ?: continue
                for (j in b) {
                    val vj = embeddings[j] ?: continue
                    sum += cosine(vi, vj)
                    count++
                }
            }
            return if (count > 0) sum / count else -1f
        }

        while (clusters.size > 1) {
            var bestI = -1
            var bestJ = -1
            var bestSim = -2f
            for (i in clusters.indices) {
                for (j in i + 1 until clusters.size) {
                    val sim = clusterSimilarity(clusters[i], clusters[j])
                    if (sim > bestSim) {
                        bestSim = sim
                        bestI = i
                        bestJ = j
                    }
                }
            }
            if (bestI < 0 || (clusters.size <= maxSpeakers && bestSim < cosineMergeThreshold)) {
                break
            }
            clusters[bestI].addAll(clusters[bestJ])
            clusters.removeAt(bestJ)
        }

        // Conservative single-speaker guard: avoid splitting solo voice memos on tiny outliers
        if (clusters.size == 2) {
            val totalDur = validIndices.sumOf { (segments[it].endMs - segments[it].startMs).coerceAtLeast(1L) }
            val smallIdx = if (clusters[0].size <= clusters[1].size) 0 else 1
            val smallDur = clusters[smallIdx].sumOf { (segments[it].endMs - segments[it].startMs).coerceAtLeast(1L) }
            val sim = clusterSimilarity(clusters[0], clusters[1])
            if (clusters[smallIdx].size == 1 &&
                smallDur.toFloat() / totalDur.toFloat() < 0.10f &&
                sim >= cosineMergeThreshold - 0.10f
            ) {
                clusters[0].addAll(clusters[1])
                clusters.removeAt(1)
            }
        }

        // Map confident segments to cluster index
        val assignment = IntArray(segments.size) { -1 }
        clusters.forEachIndexed { clusterIdx, members ->
            members.forEach { segIdx -> assignment[segIdx] = clusterIdx }
        }

        // Assign short/quiet (null embedding) segments to temporally nearest confident segment
        for (i in segments.indices) {
            if (assignment[i] >= 0) continue
            val center = (segments[i].startMs + segments[i].endMs) / 2L
            val nearest = validIndices.minByOrNull { j ->
                val jCenter = (segments[j].startMs + segments[j].endMs) / 2L
                abs(jCenter - center)
            } ?: validIndices.first()
            assignment[i] = assignment[nearest]
        }

        // Smooth isolated short flickers sandwiched between identical speakers
        for (i in 1 until segments.size - 1) {
            val dur = segments[i].endMs - segments[i].startMs
            if (dur < 1_200L && assignment[i - 1] == assignment[i + 1] && assignment[i] != assignment[i - 1]) {
                assignment[i] = assignment[i - 1]
            }
        }

        // Relabel in chronological order of first appearance ("Speaker 1", "Speaker 2", ...)
        val clusterToLabel = LinkedHashMap<Int, String>()
        var nextSpeakerNum = 1
        return segments.mapIndexed { idx, seg ->
            val cid = assignment[idx]
            val label = clusterToLabel.getOrPut(cid) { "Speaker ${nextSpeakerNum++}" }
            seg.copy(speaker = label)
        }
    }

    fun diarizeWavFile(
        wavFile: File,
        segments: List<TranscriptionSegment>,
        extractor: SpeakerEmbeddingExtractor = AcousticSpeakerExtractor(),
        isCancelled: () -> Boolean = { false },
        cosineMergeThreshold: Float = DEFAULT_COSINE_MERGE_THRESHOLD,
        maxSpeakers: Int = MAX_SPEAKERS
    ): List<TranscriptionSegment> {
        if (segments.isEmpty() || !wavFile.exists()) return segments
        val embeddings = ArrayList<FloatArray?>(segments.size)
        for (seg in segments) {
            if (isCancelled()) return segments
            val durMs = seg.endMs - seg.startMs
            if (durMs < 400L) {
                embeddings.add(null)
                continue
            }
            val pcm = readWavSegmentSamples(wavFile, seg.startMs, seg.endMs)
            val vec = if (pcm != null) {
                runCatching { extractor.extract(pcm.first, pcm.second) }.getOrNull()
            } else {
                null
            }
            embeddings.add(vec)
        }
        return diarizeEmbeddings(
            segments = segments,
            embeddings = embeddings,
            cosineMergeThreshold = cosineMergeThreshold,
            maxSpeakers = maxSpeakers
        )
    }
}
