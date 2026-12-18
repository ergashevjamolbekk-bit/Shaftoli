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

    @SuppressLint("MissingPermission")
    suspend fun captureActiveSpeech(
        maxDurationMs: Long = 9_000L,
        silenceAutoStopMs: Long = 1_150L,
        noSpeechTimeoutMs: Long = 5_000L,
        shouldStop: () -> Boolean = { false },
        onRms: (Float) -> Unit = {},
        onSpeechStarted: () -> Unit = {}
    ): CapturedVoiceClip = micMutex.withLock {
        withContext(Dispatchers.IO) {
            val recorder = createRecorder()
                ?: throw IllegalStateException("Mikrofon (AudioRecord) ishga tushmadi.")

            val chunkSize = 640 // 40ms @ 16kHz
            val buffer = ShortArray(chunkSize)
            val allSamples = ArrayList<Short>(CAPTURE_SAMPLE_RATE * 5)

            var startMs = System.currentTimeMillis()
            var noiseBaseline = 0.014f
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
                    val visualRms = (rms / 0.16f).coerceIn(0f, 1f)
                    onRms(visualRms)

                    // Calibrate ambient noise during first ~240ms
                    if (!speechDetected && calibrationChunks < 6) {
                        noiseBaseline = ((noiseBaseline * calibrationChunks) + rms) / (calibrationChunks + 1)
                        calibrationChunks++
                    }

                    val speechThreshold = max(0.016f, noiseBaseline * 2.15f)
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
                    if (speechDetected && (now - speechStartMs) >= 480L && (now - lastVoiceMs) >= silenceAutoStopMs) {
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

            val pcm = ShortArray(allSamples.size) { idx -> allSamples[idx] }
            val wav = VoicePrintAnalyzer.encodePcm16ToWav(pcm, CAPTURE_SAMPLE_RATE)
            val duration = (pcm.size * 1000L) / CAPTURE_SAMPLE_RATE
            CapturedVoiceClip(
                pcmSamples = pcm,
                wavBytes = wav,
                durationMs = duration,
                hadSpeech = speechDetected && pcm.size >= CAPTURE_SAMPLE_RATE / 3
            )
        }
    }

    /**
     * Captures a single ambient speech burst for background wake-word listening.
     * Uses a rolling pre-roll ring buffer so the beginning of "Sado" is never clipped.
     */
    @SuppressLint("MissingPermission")
    suspend fun captureWakeBurst(
        shouldAbort: () -> Boolean,
        onRms: (Float) -> Unit
    ): CapturedVoiceClip? {
        if (!micMutex.tryLock()) return null
        return try {
            withContext(Dispatchers.IO) {
                val recorder = createRecorder() ?: return@withContext null
                val chunkSize = 640 // 40ms
                val buffer = ShortArray(chunkSize)

                // Keep ~480ms pre-roll (12 chunks)
                val preRollCapacity = 12 * chunkSize
                val preRoll = ArrayDeque<Short>(preRollCapacity + chunkSize)
                val captured = ArrayList<Short>(CAPTURE_SAMPLE_RATE * 3)

                var noiseFloor = 0.015f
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
                    while (currentCoroutineContext().isActive && !shouldAbort()) {
                        val read = recorder.read(buffer, 0, chunkSize)
                        if (read <= 0) continue

                        val now = System.currentTimeMillis()
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val norm = buffer[i] / 32768.0
                            sumSq += norm * norm
                        }
                        val rms = sqrt(sumSq / read).toFloat()
                        onRms((rms / 0.18f).coerceIn(0f, 0.7f))

                        if (!triggered) {
                            if (warmupChunks < 10) {
                                noiseFloor = ((noiseFloor * warmupChunks) + rms) / (warmupChunks + 1)
                                warmupChunks++
                            } else {
                                // Slowly adapt ambient noise floor
                                noiseFloor = noiseFloor * 0.96f + rms * 0.04f
                            }

                            for (i in 0 until read) {
                                preRoll.addLast(buffer[i])
                                if (preRoll.size > preRollCapacity) preRoll.removeFirst()
                            }

                            val triggerThresh = max(0.024f, noiseFloor * 2.5f)
                            if (warmupChunks >= 6 && rms >= triggerThresh) {
                                triggered = true
                                triggerTimeMs = now
                                lastLoudMs = now
                                captured.addAll(preRoll)
                            } else if (now - loopStart > 12_000L) {
                                // Yield periodically to allow clean checks/sleep
                                return@withContext null
                            }
                        } else {
                            for (i in 0 until read) {
                                captured.add(buffer[i])
                            }
                            if (rms >= max(0.018f, noiseFloor * 1.9f)) {
                                lastLoudMs = now
                            }
                            val burstDur = now - triggerTimeMs
                            val silenceDur = now - lastLoudMs
                            if (burstDur >= 3_200L || (burstDur >= 1_050L && silenceDur >= 620L)) {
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

                if (!triggered || captured.size < CAPTURE_SAMPLE_RATE / 2) return@withContext null
                val pcm = ShortArray(captured.size) { captured[it] }
                val wav = VoicePrintAnalyzer.encodePcm16ToWav(pcm, CAPTURE_SAMPLE_RATE)
                CapturedVoiceClip(
                    pcmSamples = pcm,
                    wavBytes = wav,
                    durationMs = (pcm.size * 1000L) / CAPTURE_SAMPLE_RATE,
                    hadSpeech = true
                )
            }
        } finally {
            micMutex.unlock()
        }
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            CAPTURE_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096) * 2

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
