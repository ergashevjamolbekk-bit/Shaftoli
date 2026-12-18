package com.example.system

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val TAG = "SadoAudioCapture"
private const val CAPTURE_SAMPLE_RATE = 16_000

data class CapturedVoiceClip(
    val pcmSamples: ShortArray,
    val wavBytes: ByteArray,
    val durationMs: Long,
    val hadSpeech: Boolean,
    val timedOutNoSpeech: Boolean = false
)

/**
 * Reliable single-owner AudioRecord controller tuned for Xiaomi/HyperOS/Samsung/Pixel:
 * - Prefers standard MediaRecorder.AudioSource.MIC (full mic gain) with optional hardware AGC
 * - Uses adaptive noise-floor + peak-amplitude VAD + post-capture energy fallback
 * - Normalizes soft-spoken PCM before sending to Gemini / Voice Match
 */
object SadoAudioCaptureManager {

    val micMutex = Mutex()

    @Volatile
    private var wakePreemptRequested = false

    fun requestPreemptWake() {
        wakePreemptRequested = true
    }

    fun clearPreemptWake() {
        wakePreemptRequested = false
    }

    private class RecorderSession(
        val recorder: AudioRecord,
        val agc: AutomaticGainControl?,
        val ns: NoiseSuppressor?
    ) {
        fun releaseQuietly() {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            } catch (_: Throwable) {
            }
            try {
                agc?.release()
            } catch (_: Throwable) {
            }
            try {
                ns?.release()
            } catch (_: Throwable) {
            }
            try {
                recorder.release()
            } catch (_: Throwable) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun captureActiveSpeech(
        maxDurationMs: Long = 11_000L,
        silenceAutoStopMs: Long = 400L,
        noSpeechTimeoutMs: Long = 10_000L,
        shouldStop: () -> Boolean = { false },
        onRms: (Float) -> Unit = {},
        onSpeechStarted: () -> Unit = {}
    ): CapturedVoiceClip = micMutex.withLock {
        wakePreemptRequested = false
        withContext(Dispatchers.IO) {
            val session = createRecorderSession()
                ?: throw IllegalStateException("Mikrofon (AudioRecord) ishga tushmadi.")
            val recorder = session.recorder

            val chunkSize = 320 // 20ms @ 16kHz
            val buffer = ShortArray(chunkSize)
            val allSamples = ArrayList<Short>(CAPTURE_SAMPLE_RATE * 5)
            val chunkRmsHistory = ArrayList<Float>(512)

            var startMs = System.currentTimeMillis()
            var chunkIndex = 0
            var noiseBaseline = 0.0045f
            var calibrationSamples = 0
            var speechDetected = false
            var speechStartMs = 0L
            var lastVoiceMs = startMs
            var notifiedSpeechStart = false
            var timedOutNoSpeech = false
            var maxPeakAbs = 0

            try {
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("Mikrofon yozishni boshlay olmadi.")
                }

                startMs = System.currentTimeMillis()
                lastVoiceMs = startMs

                while (currentCoroutineContext().isActive && !shouldStop()) {
                    val read = recorder.read(buffer, 0, chunkSize)
                    if (read <= 0) {
                        val elapsedErr = System.currentTimeMillis() - startMs
                        if (elapsedErr >= noSpeechTimeoutMs) {
                            timedOutNoSpeech = !speechDetected
                            break
                        }
                        continue
                    }

                    val now = System.currentTimeMillis()
                    var sumSq = 0.0
                    var chunkPeak = 0
                    for (i in 0 until read) {
                        val s = buffer[i]
                        allSamples.add(s)
                        val a = abs(s.toInt())
                        if (a > chunkPeak) chunkPeak = a
                        val norm = s / 32768.0
                        sumSq += norm * norm
                    }
                    if (chunkPeak > maxPeakAbs) maxPeakAbs = chunkPeak

                    val rms = sqrt(sumSq / read).toFloat()
                    val peakNorm = chunkPeak / 32768f
                    chunkRmsHistory.add(rms)

                    // Responsive UI wavebars even for soft voices
                    val visualRms = max(rms / 0.085f, peakNorm / 0.35f).coerceIn(0f, 1f)
                    onRms(visualRms)

                    // Skip initial 2 chunks (40ms) hardware pop, then learn quiet ambient floor capped safely
                    if (chunkIndex in 2..6 && !speechDetected) {
                        val clampedSample = rms.coerceAtMost(0.015f)
                        noiseBaseline = ((noiseBaseline * calibrationSamples) + clampedSample) / (calibrationSamples + 1)
                        calibrationSamples++
                    } else if (!speechDetected && rms < noiseBaseline * 1.45f) {
                        noiseBaseline = noiseBaseline * 0.85f + rms.coerceAtMost(0.015f) * 0.15f
                    }
                    chunkIndex++

                    val speechThreshold = max(0.0038f, (noiseBaseline.coerceAtMost(0.014f)) * 1.8f)
                    val peakTrigger = max(0.016f, speechThreshold * 3.4f)
                    if (chunkIndex >= 2 && (rms >= speechThreshold || peakNorm >= peakTrigger)) {
                        if (!speechDetected) {
                            speechDetected = true
                            speechStartMs = now
                            if (!notifiedSpeechStart) {
                                notifiedSpeechStart = true
                                onSpeechStarted()
                            }
                        }
                        lastVoiceMs = now
                    }

                    val elapsed = now - startMs
                    if (elapsed >= maxDurationMs) break
                    if (speechDetected && (now - speechStartMs) >= 260L && (now - lastVoiceMs) >= silenceAutoStopMs) {
                        break
                    }
                    if (!speechDetected && elapsed >= noSpeechTimeoutMs) {
                        timedOutNoSpeech = true
                        break
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                onRms(0f)
                session.releaseQuietly()
            }

            // Fallback energy check: if user spoke quietly without crossing real-time trigger, salvage speech
            if (!speechDetected && !shouldStop() && chunkRmsHistory.size >= 15 && maxPeakAbs >= 350) {
                val sorted = chunkRmsHistory.sorted()
                val p20 = sorted[(sorted.size * 0.2f).toInt().coerceIn(0, sorted.lastIndex)]
                val p90 = sorted[(sorted.size * 0.9f).toInt().coerceIn(0, sorted.lastIndex)]
                if (p90 >= max(0.0028f, p20 * 1.65f)) {
                    speechDetected = true
                    timedOutNoSpeech = false
                }
            }

            val rawPcm = ShortArray(allSamples.size) { idx -> allSamples[idx] }
            val trimmedPcm = if (speechDetected) {
                trimSilenceAroundSpeech(rawPcm, max(0.0035f, noiseBaseline.coerceAtMost(0.012f) * 1.5f))
            } else {
                rawPcm
            }
            val finalPcm = if (speechDetected) normalizeQuietSpeech(trimmedPcm) else trimmedPcm
            val wav = VoicePrintAnalyzer.encodePcm16ToWav(finalPcm, CAPTURE_SAMPLE_RATE)
            val duration = (finalPcm.size * 1000L) / CAPTURE_SAMPLE_RATE
            val hadSpeech = speechDetected && finalPcm.size >= CAPTURE_SAMPLE_RATE / 6
            CapturedVoiceClip(
                pcmSamples = finalPcm,
                wavBytes = wav,
                durationMs = duration,
                hadSpeech = hadSpeech,
                timedOutNoSpeech = !hadSpeech && timedOutNoSpeech
            )
        }
    }

    /**
     * Captures a single ambient speech burst for background wake-word listening.
     * Uses 20ms frames and immediate preemption when foreground speech capture is requested.
     */
    @SuppressLint("MissingPermission")
    suspend fun captureWakeBurst(
        shouldAbort: () -> Boolean,
        onRms: (Float) -> Unit
    ): CapturedVoiceClip? {
        if (wakePreemptRequested || !micMutex.tryLock()) return null
        return try {
            withContext(Dispatchers.IO) {
                val session = createRecorderSession() ?: return@withContext null
                val recorder = session.recorder
                val chunkSize = 320 // 20ms @ 16kHz
                val buffer = ShortArray(chunkSize)

                // Keep ~360ms pre-roll (18 chunks)
                val preRollCapacity = 18 * chunkSize
                val preRoll = ArrayDeque<Short>(preRollCapacity + chunkSize)
                val captured = ArrayList<Short>(CAPTURE_SAMPLE_RATE * 2)

                var noiseFloor = 0.0055f
                var warmupChunks = 0
                var triggered = false
                var triggerTimeMs = 0L
                var lastLoudMs = 0L

                try {
                    recorder.startRecording()
                    if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        return@withContext null
                    }

                    val loopStart = System.currentTimeMillis()
                    while (currentCoroutineContext().isActive && !wakePreemptRequested && !shouldAbort()) {
                        val read = recorder.read(buffer, 0, chunkSize)
                        if (read <= 0) continue

                        val now = System.currentTimeMillis()
                        var sumSq = 0.0
                        var chunkPeak = 0
                        for (i in 0 until read) {
                            val a = abs(buffer[i].toInt())
                            if (a > chunkPeak) chunkPeak = a
                            val norm = buffer[i] / 32768.0
                            sumSq += norm * norm
                        }
                        val rms = sqrt(sumSq / read).toFloat()
                        val peakNorm = chunkPeak / 32768f
                        onRms(max(rms / 0.10f, peakNorm / 0.40f).coerceIn(0f, 0.75f))

                        if (!triggered) {
                            if (warmupChunks < 5) {
                                noiseFloor = ((noiseFloor * warmupChunks) + rms.coerceAtMost(0.016f)) / (warmupChunks + 1)
                                warmupChunks++
                            } else if (rms < noiseFloor * 1.6f) {
                                noiseFloor = noiseFloor * 0.94f + rms.coerceAtMost(0.016f) * 0.06f
                            }

                            for (i in 0 until read) {
                                preRoll.addLast(buffer[i])
                                if (preRoll.size > preRollCapacity) preRoll.removeFirst()
                            }

                            val triggerThresh = max(0.0065f, noiseFloor.coerceAtMost(0.014f) * 1.95f)
                            val peakTrigger = max(0.024f, triggerThresh * 3.4f)
                            if (warmupChunks >= 3 && (rms >= triggerThresh || peakNorm >= peakTrigger)) {
                                triggered = true
                                triggerTimeMs = now
                                lastLoudMs = now
                                captured.addAll(preRoll)
                            } else if (now - loopStart > 10_000L) {
                                return@withContext null
                            }
                        } else {
                            for (i in 0 until read) {
                                captured.add(buffer[i])
                            }
                            if (rms >= max(0.005f, noiseFloor.coerceAtMost(0.014f) * 1.65f)) {
                                lastLoudMs = now
                            }
                            val burstDur = now - triggerTimeMs
                            val silenceDur = now - lastLoudMs
                            if (burstDur >= 1_900L || (burstDur >= 500L && silenceDur >= 260L)) {
                                break
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "Wake capture error: ${t.message}")
                    return@withContext null
                } finally {
                    onRms(0f)
                    session.releaseQuietly()
                }

                if (wakePreemptRequested || !triggered || captured.size < CAPTURE_SAMPLE_RATE / 4) {
                    return@withContext null
                }
                val rawPcm = ShortArray(captured.size) { captured[it] }
                val trimmed = trimSilenceAroundSpeech(rawPcm, max(0.0045f, noiseFloor.coerceAtMost(0.012f) * 1.5f))
                val normalized = normalizeQuietSpeech(trimmed)
                val wav = VoicePrintAnalyzer.encodePcm16ToWav(normalized, CAPTURE_SAMPLE_RATE)
                CapturedVoiceClip(
                    pcmSamples = normalized,
                    wavBytes = wav,
                    durationMs = (normalized.size * 1000L) / CAPTURE_SAMPLE_RATE,
                    hadSpeech = true
                )
            }
        } finally {
            micMutex.unlock()
        }
    }

    private fun trimSilenceAroundSpeech(samples: ShortArray, threshold: Float): ShortArray {
        if (samples.size <= CAPTURE_SAMPLE_RATE / 2) return samples
        val window = 320 // 20ms
        var firstVoiceIdx = -1
        var lastVoiceIdx = -1
        var i = 0
        while (i + window <= samples.size) {
            var sumSq = 0.0
            for (j in i until i + window) {
                val n = samples[j] / 32768.0
                sumSq += n * n
            }
            val rms = sqrt(sumSq / window).toFloat()
            if (rms >= threshold) {
                if (firstVoiceIdx == -1) firstVoiceIdx = i
                lastVoiceIdx = i + window
            }
            i += window
        }
        if (firstVoiceIdx == -1 || lastVoiceIdx <= firstVoiceIdx) return samples
        val padSamples = (CAPTURE_SAMPLE_RATE * 0.11f).toInt() // 110ms compact lead/trail context
        val start = (firstVoiceIdx - padSamples).coerceAtLeast(0)
        val end = (lastVoiceIdx + padSamples).coerceAtMost(samples.size)
        if (end - start < CAPTURE_SAMPLE_RATE / 4) return samples
        return samples.copyOfRange(start, end)
    }

    private fun normalizeQuietSpeech(samples: ShortArray): ShortArray {
        var maxAbs = 0
        for (s in samples) {
            val a = abs(s.toInt())
            if (a > maxAbs) maxAbs = a
        }
        // Only boost legitimately audible yet soft recordings so Gemini & Voice Match hear clearly
        if (maxAbs !in 250..11_000) return samples
        val gain = (16_000f / maxAbs.toFloat()).coerceIn(1f, 8f)
        return ShortArray(samples.size) { idx ->
            (samples[idx] * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    @SuppressLint("MissingPermission")
    private fun createRecorderSession(): RecorderSession? {
        val minBuf = AudioRecord.getMinBufferSize(
            CAPTURE_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        // Standard MIC gives full microphone gain on Xiaomi/HyperOS without aggressive attenuation
        val sources = listOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.DEFAULT
        )
        for (src in sources) {
            try {
                val ar = AudioRecord(
                    src,
                    CAPTURE_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
                if (ar.state == AudioRecord.STATE_INITIALIZED) {
                    val agc = try {
                        if (AutomaticGainControl.isAvailable()) {
                            AutomaticGainControl.create(ar.audioSessionId)?.apply { enabled = true }
                        } else null
                    } catch (_: Throwable) {
                        null
                    }
                    val ns = try {
                        if (NoiseSuppressor.isAvailable()) {
                            NoiseSuppressor.create(ar.audioSessionId)?.apply { enabled = true }
                        } else null
                    } catch (_: Throwable) {
                        null
                    }
                    return RecorderSession(ar, agc, ns)
                }
                ar.release()
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord source=$src init failed: ${t.message}")
            }
        }
        return null
    }
}
