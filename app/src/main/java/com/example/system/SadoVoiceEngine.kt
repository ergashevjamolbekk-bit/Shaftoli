package com.example.system

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.ai.AudioCommandResult
import com.example.ai.SadoAiService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val TAG = "SadoVoiceEngine"

data class EnrollmentCaptureOutcome(
    val embedding: List<Float>,
    val hadSpeech: Boolean,
    val errorMessage: String? = null
)

class SadoVoiceEngine(
    private val context: Context,
    private val aiService: SadoAiService = SadoAiService()
) {
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var captureJob: Job? = null
    @Volatile
    private var stopRequested = false

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _isTranscribing = MutableStateFlow(false)
    val isTranscribing: StateFlow<Boolean> = _isTranscribing.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    val isSpeaking: StateFlow<Boolean> = SadoTtsManager.isSpeaking
    val ttsStatusHint: StateFlow<String?> = SadoTtsManager.ttsStatusHint
    val activeLocaleLabel: StateFlow<String> = SadoTtsManager.activeLocaleLabel

    private val _speechError = MutableStateFlow<String?>(null)
    val speechError: StateFlow<String?> = _speechError.asStateFlow()

    private val _dictationPausedNotice = MutableStateFlow<String?>(null)
    val dictationPausedNotice: StateFlow<String?> = _dictationPausedNotice.asStateFlow()

    init {
        SadoTtsManager.ensureInitialized(context)
    }

    fun startListening(onFinalResult: (String) -> Unit) {
        startAudioCommandListening { audioResult ->
            if (audioResult.transcript.isNotBlank()) {
                onFinalResult(audioResult.transcript)
            }
        }
    }

    fun startAudioCommandListening(
        keepAppMicBusyOnResult: Boolean = false,
        onAudioResult: (AudioCommandResult) -> Unit
    ) {
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            _speechError.value = "Mikrofon ruxsati berilmagan."
            return
        }

        captureJob?.cancel()
        stopRequested = false
        SadoAudioCaptureManager.requestPreemptWake()
        SadoAgentBus.setVoicePaused(false)
        stopSpeaking()
        _speechError.value = null
        _dictationPausedNotice.value = null
        _partialTranscript.value = "Gapiring, tinglayapman..."
        SadoAgentBus.setAppMicBusy(true)
        SadoAgentBus.setOrbMode(AgentOrbMode.LISTENING)
        SadoAgentBus.triggerGeminiReveal()
        _isListening.value = true

        var handedOffToExecutor = false
        captureJob = engineScope.launch {
            try {
                val clip = SadoAudioCaptureManager.captureActiveSpeech(
                    maxDurationMs = 11_000L,
                    silenceAutoStopMs = 400L,
                    noSpeechTimeoutMs = 10_000L,
                    shouldStop = { stopRequested || SadoAgentBus.isVoicePaused.value },
                    onRms = { level ->
                        _rmsLevel.value = level
                        SadoAgentBus.setRmsLevel(level)
                    },
                    onSpeechStarted = {
                        _partialTranscript.value = "Ovoz eshitilmoqda..."
                    }
                )

                _isListening.value = false
                _rmsLevel.value = 0f
                SadoAgentBus.setRmsLevel(0f)

                if (SadoAgentBus.isVoicePaused.value) {
                    _partialTranscript.value = ""
                    return@launch
                }

                if (!clip.hadSpeech) {
                    _partialTranscript.value = ""
                    if (clip.timedOutNoSpeech && !stopRequested) {
                        val wakeName = SadoAgentBus.wakeWord.value
                        val notice = "10 soniya gapirilmadi — diktafon pauzada. «$wakeName» deb chaqiring"
                        _dictationPausedNotice.value = notice
                        _speechError.value = null
                        SadoAgentBus.setAppMicBusy(false)
                        if (!SadoWakeService.isRunning.value) {
                            SadoWakeService.start(context, wakeName)
                        }
                        SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
                        SadoAgentBus.showSubtitle("Sado AI", notice, isUser = false, autoClearMs = 4000L)
                    } else {
                        _speechError.value = "Ovoz eshitilmadi, qayta urinib ko'ring."
                    }
                    return@launch
                }

                // Step 1: Check Voice Match owner embedding if strict mode is enabled
                val (speakerOk, matchPct) = SadoAgentBus.verifySpeakerIfEnforced(clip.pcmSamples)
                if (!speakerOk) {
                    val pctText = matchPct?.let { "$it%" } ?: "past"
                    val msg = "Ovoz mos kelmadi ($pctText) — faqat egasining ovozi qabul qilinadi."
                    _partialTranscript.value = ""
                    _speechError.value = msg
                    SadoAgentBus.showSubtitle("Sado AI", msg, isUser = false, autoClearMs = 3600L)
                    return@launch
                }

                // Step 2: Gemini multimodal Uzbek audio transcription + command classification + immediate reply
                _isTranscribing.value = true
                _partialTranscript.value = "Tahlil qilinmoqda..."
                SadoAgentBus.setOrbMode(AgentOrbMode.PROCESSING)

                val result = aiService.transcribeAndParseVoiceAudio(clip.wavBytes)
                _isTranscribing.value = false

                if (result.transcript.isBlank()) {
                    _partialTranscript.value = ""
                    _speechError.value = "Nutq aniqlanmadi, aniqroq gapirib ko'ring."
                    return@launch
                }

                _partialTranscript.value = result.transcript
                SadoAgentBus.showSubtitle(
                    speaker = "Siz",
                    text = result.transcript,
                    isUser = true,
                    autoClearMs = 5500L
                )
                handedOffToExecutor = keepAppMicBusyOnResult
                onAudioResult(result)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "Audio capture/transcription failed", t)
                _partialTranscript.value = ""
                _speechError.value = t.localizedMessage ?: "Ovozni tahlil qilishda xatolik."
            } finally {
                SadoAudioCaptureManager.clearPreemptWake()
                _isListening.value = false
                _isTranscribing.value = false
                _rmsLevel.value = 0f
                SadoAgentBus.setRmsLevel(0f)
                if (!handedOffToExecutor) {
                    SadoAgentBus.setAppMicBusy(false)
                    if (!_isTranscribing.value && !isSpeaking.value) {
                        SadoAgentBus.setOrbMode(
                            when {
                                SadoAgentBus.isVoicePaused.value -> AgentOrbMode.PAUSED
                                SadoWakeService.isRunning.value -> AgentOrbMode.WAKE_STANDBY
                                else -> AgentOrbMode.IDLE
                            }
                        )
                    }
                }
            }
        }
    }

    suspend fun recordEnrollmentSample(
        onRms: (Float) -> Unit,
        shouldStop: () -> Boolean
    ): EnrollmentCaptureOutcome {
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            return EnrollmentCaptureOutcome(emptyList(), false, "Mikrofon ruxsati berilmagan.")
        }

        stopListening()
        stopSpeaking()
        SadoAudioCaptureManager.requestPreemptWake()
        SadoAgentBus.setAppMicBusy(true)
        return try {
            val clip = SadoAudioCaptureManager.captureActiveSpeech(
                maxDurationMs = 10_500L,
                silenceAutoStopMs = 850L,
                noSpeechTimeoutMs = 10_000L,
                shouldStop = shouldStop,
                onRms = onRms
            )
            if (!clip.hadSpeech) {
                EnrollmentCaptureOutcome(emptyList(), false, "Ovoz eshitilmadi. Jumlani balandroq o'qing.")
            } else {
                val embedding = VoicePrintAnalyzer.computeEmbedding(clip.pcmSamples)
                if (embedding.size < 16) {
                    EnrollmentCaptureOutcome(emptyList(), true, "Namuna qisqa bo'ldi, jumlani to'liq o'qing.")
                } else {
                    EnrollmentCaptureOutcome(embedding = embedding, hadSpeech = true)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            EnrollmentCaptureOutcome(emptyList(), false, t.localizedMessage ?: "Yozib olishda xatolik.")
        } finally {
            SadoAudioCaptureManager.clearPreemptWake()
            SadoAgentBus.setAppMicBusy(false)
            onRms(0f)
        }
    }

    fun stopListening() {
        stopRequested = true
        _isListening.value = false
        _rmsLevel.value = 0f
        SadoAgentBus.setRmsLevel(0f)
        if (!_isTranscribing.value) {
            SadoAgentBus.setAppMicBusy(false)
        }
        SadoAgentBus.setOrbMode(
            when {
                SadoAgentBus.isVoicePaused.value -> AgentOrbMode.PAUSED
                SadoWakeService.isRunning.value -> AgentOrbMode.WAKE_STANDBY
                else -> AgentOrbMode.IDLE
            }
        )
    }

    fun cancelAllCapture() {
        stopRequested = true
        captureJob?.cancel()
        captureJob = null
        _isListening.value = false
        _isTranscribing.value = false
        _rmsLevel.value = 0f
        SadoAgentBus.setRmsLevel(0f)
        SadoAgentBus.setAppMicBusy(false)
    }

    fun speak(text: String) {
        if (text.isBlank()) return
        SadoTtsManager.speak(context, text)
    }

    suspend fun speakAndAwait(text: String) {
        if (text.isBlank()) return
        SadoTtsManager.speakAndAwait(context, text)
    }

    fun stopSpeaking() {
        SadoTtsManager.stop()
    }

    fun clearError() {
        _speechError.value = null
        _dictationPausedNotice.value = null
    }

    fun release() {
        cancelAllCapture()
        SadoTtsManager.stop()
    }
}
