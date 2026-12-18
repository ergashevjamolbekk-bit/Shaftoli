package com.example.system

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.sqrt

private const val TAG = "SadoAudioCapture"
private const val CAPTURE_SAMPLE_RATE = 16_000

data class CapturedVoiceClip(
    val pcmSamples: ShortArray,
    val wavBytes: ByteArray,
    val durationMs: Long,
    val hadSpeech: Boolean
)

/**
 * Reliable single-owner AudioRecord controller that works across Xiaomi/HyperOS/Samsung/Pixel
 * without relying on device SpeechRecognizer language packs.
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

    @SuppressLint("MissingPermission")
    suspend fun captureActiveSpeech(
        maxDurationMs: Long = 8_500L,
        silenceAutoStopMs: Long = 500L,
        noSpeechTimeoutMs: Long = 4_400L,
        shouldStop: () -> Boolean = { false },
        onRms: (Float) -> Unit = {},
        onSpeechStarted: () -> Unit = {}
    ): CapturedVoiceClip = micMutex.withLock {
        wakePreemptRequested = false
        withContext(Dispatchers.IO) {
            val recorder = createRecorder()
                ?: throw IllegalStateException("Mikrofon (AudioRecord) ishga tushmadi.")

            val chunkSize = 320 // 20ms @ 16kHz for 2x faster VAD cutoff & 50fps wave animation
            val buffer = ShortArray(chunkSize)
            val allSamples = ArrayList<Short>(CAPTURE_SAMPLE_RATE * 4)

            var startMs = System.currentTimeMillis()
            var noiseBaseline = 0.011f
            var calibrationChunks = 0
            var speechDetected = false
            var speechStartMs = 0L
            var lastVoiceMs = startMs
            var notifiedSpeechStart = false

            try {
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("Mikrofon yozishni boshlay olmadi.")
                }

                startMs = System.currentTimeMillis()
                lastVoiceMs = startMs

                while (currentCoroutineContext().isActive && !shouldStop()) {
                    val read = recorder.read(buffer, 0, chunkSize)
                    if (read <= 0) continue

                    val now = System.currentTimeMillis()
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        allSamples.add(buffer[i])
                        val norm = buffer[i] / 32768.0
                        sumSq += norm * norm
                    }
                    val rms = sqrt(sumSq / read).toFloat()
                    val visualRms = (rms / 0.14f).coerceIn(0f, 1f)
                    onRms(visualRms)

                    // Calibrate ambient noise during first ~80ms (4 chunks)
                    if (!speechDetected && calibrationChunks < 4) {
                        noiseBaseline = ((noiseBaseline * calibrationChunks) + rms) / (calibrationChunks + 1)
                        calibrationChunks++
                    }

                    val speechThreshold = max(0.013f, noiseBaseline * 1.95f)
                    if (rms >= speechThreshold) {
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
                    if (speechDetected && (now - speechStartMs) >= 280L && (now - lastVoiceMs) >= silenceAutoStopMs) {
                        break
                    }
                    if (!speechDetected && elapsed >= noSpeechTimeoutMs) {
                        break
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                onRms(0f)
                try {
                    if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop()
                    }
                } catch (_: Throwable) {
                }
                try {
                    recorder.release()
                } catch (_: Throwable) {
                }
            }

            val rawPcm = ShortArray(allSamples.size) { idx -> allSamples[idx] }
            val trimmedPcm = if (speechDetected) {
                trimSilenceAroundSpeech(rawPcm, max(0.011f, noiseBaseline * 1.6f))
            } else {
                rawPcm
            }
            val wav = VoicePrintAnalyzer.encodePcm16ToWav(trimmedPcm, CAPTURE_SAMPLE_RATE)
            val duration = (trimmedPcm.size * 1000L) / CAPTURE_SAMPLE_RATE
            CapturedVoiceClip(
                pcmSamples = trimmedPcm,
                wavBytes = wav,
                durationMs = duration,
                hadSpeech = speechDetected && trimmedPcm.size >= CAPTURE_SAMPLE_RATE / 4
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
                val recorder = createRecorder() ?: return@withContext null
                val chunkSize = 320 // 20ms @ 16kHz
                val buffer = ShortArray(chunkSize)

                // Keep ~360ms pre-roll (18 chunks)
                val preRollCapacity = 18 * chunkSize
                val preRoll = ArrayDeque<Short>(preRollCapacity + chunkSize)
                val captured = ArrayList<Short>(CAPTURE_SAMPLE_RATE * 2)

                var noiseFloor = 0.012f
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
                        for (i in 0 until read) {
                            val norm = buffer[i] / 32768.0
                            sumSq += norm * norm
                        }
                        val rms = sqrt(sumSq / read).toFloat()
                        onRms((rms / 0.16f).coerceIn(0f, 0.7f))

                        if (!triggered) {
                            if (warmupChunks < 6) {
                                noiseFloor = ((noiseFloor * warmupChunks) + rms) / (warmupChunks + 1)
                                warmupChunks++
                            } else {
                                noiseFloor = noiseFloor * 0.96f + rms * 0.04f
                            }

                            for (i in 0 until read) {
                                preRoll.addLast(buffer[i])
                                if (preRoll.size > preRollCapacity) preRoll.removeFirst()
                            }

                            val triggerThresh = max(0.017f, noiseFloor * 2.15f)
                            if (warmupChunks >= 4 && rms >= triggerThresh) {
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
                            if (rms >= max(0.014f, noiseFloor * 1.75f)) {
                                lastLoudMs = now
                            }
                            val burstDur = now - triggerTimeMs
                            val silenceDur = now - lastLoudMs
                            if (burstDur >= 2_500L || (burstDur >= 750L && silenceDur >= 380L)) {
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
                    try {
                        if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            recorder.stop()
                        }
                    } catch (_: Throwable) {
                    }
                    try {
                        recorder.release()
                    } catch (_: Throwable) {
                    }
                }

                if (wakePreemptRequested || !triggered || captured.size < CAPTURE_SAMPLE_RATE / 3) {
                    return@withContext null
                }
                val rawPcm = ShortArray(captured.size) { captured[it] }
                val trimmed = trimSilenceAroundSpeech(rawPcm, max(0.012f, noiseFloor * 1.6f))
                val wav = VoicePrintAnalyzer.encodePcm16ToWav(trimmed, CAPTURE_SAMPLE_RATE)
                CapturedVoiceClip(
                    pcmSamples = trimmed,
                    wavBytes = wav,
                    durationMs = (trimmed.size * 1000L) / CAPTURE_SAMPLE_RATE,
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
        val padSamples = (CAPTURE_SAMPLE_RATE * 0.14f).toInt() // 140ms lead/trail context
        val start = (firstVoiceIdx - padSamples).coerceAtLeast(0)
        val end = (lastVoiceIdx + padSamples).coerceAtMost(samples.size)
        if (end - start < CAPTURE_SAMPLE_RATE / 4) return samples
        return samples.copyOfRange(start, end)
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            CAPTURE_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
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
                    return ar
                }
                ar.release()
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord source=$src init failed: ${t.message}")
            }
        }
        return null
    }
}
