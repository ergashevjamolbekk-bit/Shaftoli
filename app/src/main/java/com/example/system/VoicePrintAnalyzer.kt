package com.example.system

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin acoustic speaker embedding extractor (MFCC + Spectral Centroid + Pitch proxy)
 * used for Gemini-style Voice Match enrollment and local speaker verification before wake/command execution.
 */
object VoicePrintAnalyzer {

    private const val SAMPLE_RATE = 16_000
    private const val FRAME_SIZE = 400 // 25ms
    private const val HOP_SIZE = 160   // 10ms
    private const val FFT_SIZE = 512
    private const val NUM_MEL_FILTERS = 20
    private const val NUM_MFCC = 13

    private val hammingWindow = FloatArray(FRAME_SIZE) { n ->
        (0.54 - 0.46 * cos(2.0 * PI * n / (FRAME_SIZE - 1))).toFloat()
    }

    private val melFilters: Array<FloatArray> by lazy { buildMelFilterbank() }

    fun computeEmbedding(samples: ShortArray): List<Float> {
        if (samples.size < FRAME_SIZE * 10) return emptyList()

        // Normalize to -1..1 float with pre-emphasis
        val preEmph = FloatArray(samples.size)
        preEmph[0] = samples[0] / 32768f
        for (i in 1 until samples.size) {
            val cur = samples[i] / 32768f
            val prev = samples[i - 1] / 32768f
            preEmph[i] = cur - 0.97f * prev
        }

        // First pass: measure frame RMS to separate voiced speech from background noise
        val frameOffsets = mutableListOf<Int>()
        val frameRms = mutableListOf<Float>()
        var idx = 0
        while (idx + FRAME_SIZE <= preEmph.size) {
            var sumSq = 0.0
            for (k in 0 until FRAME_SIZE) {
                val s = samples[idx + k] / 32768f
                sumSq += s * s
            }
            frameOffsets.add(idx)
            frameRms.add(sqrt(sumSq / FRAME_SIZE).toFloat())
            idx += HOP_SIZE
        }
        if (frameRms.isEmpty()) return emptyList()

        val sortedRms = frameRms.sorted()
        val noiseFloor = sortedRms[(sortedRms.size * 0.2).toInt().coerceIn(0, sortedRms.lastIndex)]
        val peakRms = sortedRms.last()
        if (peakRms < 0.012f) return emptyList()

        val speechThresh = max(0.012f, max(noiseFloor * 2.2f, peakRms * 0.18f))
        val voicedFeatureRows = mutableListOf<FloatArray>()
        val pitchValues = mutableListOf<Float>()
        val centroidValues = mutableListOf<Float>()

        val real = FloatArray(FFT_SIZE)
        val imag = FloatArray(FFT_SIZE)
        val mag = FloatArray(FFT_SIZE / 2 + 1)

        for (fIdx in frameOffsets.indices) {
            if (frameRms[fIdx] < speechThresh) continue
            val start = frameOffsets[fIdx]

            real.fill(0f)
            imag.fill(0f)
            for (k in 0 until FRAME_SIZE) {
                real[k] = preEmph[start + k] * hammingWindow[k]
            }

            fft(real, imag)

            var magSum = 0.0
            var weightedFreqSum = 0.0
            for (b in 0..FFT_SIZE / 2) {
                val m = sqrt(real[b] * real[b] + imag[b] * imag[b])
                mag[b] = m
                magSum += m
                weightedFreqSum += b.toDouble() * m
            }

            // Normalized spectral centroid
            val centroid = if (magSum > 1e-6) {
                ((weightedFreqSum / magSum) / (FFT_SIZE / 2.0)).toFloat().coerceIn(0f, 1f)
            } else {
                0f
            }
            centroidValues.add(centroid)

            // Log Mel energies
            val logMel = FloatArray(NUM_MEL_FILTERS)
            for (m in 0 until NUM_MEL_FILTERS) {
                var energy = 1e-7
                val filter = melFilters[m]
                for (b in 0..FFT_SIZE / 2) {
                    val p = mag[b].toDouble()
                    energy += p * p * filter[b]
                }
                logMel[m] = ln(energy).toFloat()
            }

            // DCT-II -> c1..c13 (skip c0 to keep volume invariance)
            val mfcc = FloatArray(NUM_MFCC)
            for (c in 1..NUM_MFCC) {
                var sum = 0.0
                for (m in 0 until NUM_MEL_FILTERS) {
                    sum += logMel[m] * cos(PI * c * (m + 0.5) / NUM_MEL_FILTERS)
                }
                mfcc[c - 1] = sum.toFloat()
            }
            voicedFeatureRows.add(mfcc)

            // Autocorrelation pitch estimation on raw signal (lag 44..210 => ~76Hz..363Hz)
            estimateNormalizedPitch(samples, start)?.let { pitchValues.add(it) }
        }

        if (voicedFeatureRows.size < 8) return emptyList()

        // Mean + Std across voiced frames
        val dims = NUM_MFCC * 2 + 2
        val vector = FloatArray(dims)
        val n = voicedFeatureRows.size.toFloat()

        for (c in 0 until NUM_MFCC) {
            var mean = 0f
            for (row in voicedFeatureRows) mean += row[c]
            mean /= n
            var varSum = 0f
            for (row in voicedFeatureRows) {
                val d = row[c] - mean
                varSum += d * d
            }
            val std = sqrt(varSum / n)
            vector[c] = mean
            vector[NUM_MFCC + c] = std * 0.45f
        }

        val meanCentroid = if (centroidValues.isNotEmpty()) centroidValues.average().toFloat() else 0.25f
        val meanPitch = if (pitchValues.isNotEmpty()) pitchValues.average().toFloat() else 0.45f
        vector[NUM_MFCC * 2] = meanCentroid * 6.0f
        vector[NUM_MFCC * 2 + 1] = meanPitch * 7.0f

        return l2Normalize(vector.toList())
    }

    fun mergeEmbeddings(samples: List<List<Float>>): List<Float> {
        val valid = samples.filter { it.size >= 16 }
        if (valid.isEmpty()) return emptyList()
        val dim = valid.first().size
        val avg = FloatArray(dim)
        for (vec in valid) {
            if (vec.size == dim) {
                for (i in 0 until dim) avg[i] += vec[i]
            }
        }
        for (i in 0 until dim) avg[i] /= valid.size.toFloat()
        return l2Normalize(avg.toList())
    }

    fun cosineSimilarity(a: List<Float>, b: List<Float>): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        var dot = 0f
        var normA = 0f
        var normB = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        val denom = sqrt(normA) * sqrt(normB)
        if (denom < 1e-6f) return 0f
        return (dot / denom).coerceIn(0f, 1f)
    }

    private fun estimateNormalizedPitch(samples: ShortArray, start: Int): Float? {
        if (start + FRAME_SIZE > samples.size) return null
        val minLag = 44   // ~363 Hz
        val maxLag = 210  // ~76 Hz
        if (start + maxLag + FRAME_SIZE / 2 >= samples.size) return null

        var zeroLagEnergy = 0.0
        val win = FRAME_SIZE / 2
        for (i in 0 until win) {
            val s = samples[start + i].toDouble()
            zeroLagEnergy += s * s
        }
        if (zeroLagEnergy < 1e5) return null

        var bestLag = -1
        var bestCorr = 0.0
        for (lag in minLag..maxLag step 2) {
            var corr = 0.0
            for (i in 0 until win) {
                corr += samples[start + i].toDouble() * samples[start + i + lag].toDouble()
            }
            val norm = corr / zeroLagEnergy
            if (norm > bestCorr) {
                bestCorr = norm
                bestLag = lag
            }
        }
        if (bestLag < 0 || bestCorr < 0.35) return null
        return ((bestLag - minLag).toFloat() / (maxLag - minLag).toFloat()).coerceIn(0f, 1f)
    }

    private fun l2Normalize(raw: List<Float>): List<Float> {
        var sumSq = 0f
        for (v in raw) sumSq += v * v
        val norm = sqrt(sumSq)
        if (norm < 1e-6f) return emptyList()
        return raw.map { it / norm }
    }

    private fun buildMelFilterbank(): Array<FloatArray> {
        val lowMel = hzToMel(80.0)
        val highMel = hzToMel(SAMPLE_RATE / 2.0)
        val melPoints = DoubleArray(NUM_MEL_FILTERS + 2) { i ->
            lowMel + (highMel - lowMel) * i / (NUM_MEL_FILTERS + 1)
        }
        val binPoints = IntArray(NUM_MEL_FILTERS + 2) { i ->
            val hz = melToHz(melPoints[i])
            ((FFT_SIZE + 1) * hz / SAMPLE_RATE).toInt().coerceIn(0, FFT_SIZE / 2)
        }

        return Array(NUM_MEL_FILTERS) { m ->
            val filter = FloatArray(FFT_SIZE / 2 + 1)
            val left = binPoints[m]
            val center = max(left + 1, binPoints[m + 1])
            val right = max(center + 1, binPoints[m + 2])
            for (k in left until min(center, filter.size)) {
                filter[k] = ((k - left).toFloat() / (center - left).toFloat()).coerceIn(0f, 1f)
            }
            for (k in center until min(right, filter.size)) {
                filter[k] = ((right - k).toFloat() / (right - center).toFloat()).coerceIn(0f, 1f)
            }
            filter
        }
    }

    private fun hzToMel(hz: Double): Double = 2595.0 * log10(1.0 + hz / 700.0)
    private fun melToHz(mel: Double): Double = 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0)

    private fun fft(real: FloatArray, imag: FloatArray) {
        val n = real.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * PI / len
            val wlenR = cos(ang).toFloat()
            val wlenI = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wR = 1f
                var wI = 0f
                val half = len shr 1
                for (k in 0 until half) {
                    val uR = real[i + k]
                    val uI = imag[i + k]
                    val vR = real[i + k + half] * wR - imag[i + k + half] * wI
                    val vI = real[i + k + half] * wI + imag[i + k + half] * wR
                    real[i + k] = uR + vR
                    imag[i + k] = uI + vI
                    real[i + k + half] = uR - vR
                    imag[i + k + half] = uI - vI
                    val nextWR = wR * wlenR - wI * wlenI
                    wI = wR * wlenI + wI * wlenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }
    }

    fun encodePcm16ToWav(samples: ShortArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val dataSize = samples.size * 2
        val totalSize = 44 + dataSize
        val wav = ByteArray(totalSize)

        fun writeInt(offset: Int, value: Int) {
            wav[offset] = (value and 0xFF).toByte()
            wav[offset + 1] = ((value shr 8) and 0xFF).toByte()
            wav[offset + 2] = ((value shr 16) and 0xFF).toByte()
            wav[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }

        fun writeShort(offset: Int, value: Short) {
            wav[offset] = (value.toInt() and 0xFF).toByte()
            wav[offset + 1] = ((value.toInt() shr 8) and 0xFF).toByte()
        }

        // RIFF header
        wav[0] = 'R'.code.toByte(); wav[1] = 'I'.code.toByte()
        wav[2] = 'F'.code.toByte(); wav[3] = 'F'.code.toByte()
        writeInt(4, 36 + dataSize)
        wav[8] = 'W'.code.toByte(); wav[9] = 'A'.code.toByte()
        wav[10] = 'V'.code.toByte(); wav[11] = 'E'.code.toByte()
        wav[12] = 'f'.code.toByte(); wav[13] = 'm'.code.toByte()
        wav[14] = 't'.code.toByte(); wav[15] = ' '.code.toByte()
        writeInt(16, 16)            // PCM chunk size
        writeShort(20, 1)           // PCM format
        writeShort(22, 1)           // Mono
        writeInt(24, sampleRate)
        writeInt(28, sampleRate * 2) // Byte rate
        writeShort(32, 2)           // Block align
        writeShort(34, 16)          // Bits per sample
        wav[36] = 'd'.code.toByte(); wav[37] = 'a'.code.toByte()
        wav[38] = 't'.code.toByte(); wav[39] = 'a'.code.toByte()
        writeInt(40, dataSize)

        var outIdx = 44
        for (s in samples) {
            val v = s.toInt()
            wav[outIdx++] = (v and 0xFF).toByte()
            wav[outIdx++] = ((v shr 8) and 0xFF).toByte()
        }
        return wav
    }
}
