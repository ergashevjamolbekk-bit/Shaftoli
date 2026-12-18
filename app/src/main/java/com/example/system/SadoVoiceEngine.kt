package com.example.system

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "SadoVoiceEngine"

class SadoVoiceEngine(private val context: Context) {

    private var speechRecognizer: SpeechRecognizer? = null

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    val isSpeaking: StateFlow<Boolean> = SadoTtsManager.isSpeaking
    val ttsStatusHint: StateFlow<String?> = SadoTtsManager.ttsStatusHint
    val activeLocaleLabel: StateFlow<String> = SadoTtsManager.activeLocaleLabel

    private val _speechError = MutableStateFlow<String?>(null)
    val speechError: StateFlow<String?> = _speechError.asStateFlow()

    private var onFinalResultCallback: ((String) -> Unit)? = null

    init {
        SadoTtsManager.ensureInitialized(context)
    }

    fun startListening(onFinalResult: (String) -> Unit) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            _speechError.value = "Qurilmada ovozni tanish xizmati topilmadi. Pastdagi matn maydonidan foydalaning."
            return
        }
        SadoAgentBus.setVoicePaused(false)
        stopSpeaking()
        onFinalResultCallback = onFinalResult
        _speechError.value = null
        _partialTranscript.value = ""
        SadoAgentBus.setAppMicBusy(true)
        SadoAgentBus.setOrbMode(AgentOrbMode.LISTENING)
        SadoAgentBus.triggerGeminiReveal()

        try {
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        _isListening.value = true
                        SadoAgentBus.setOrbMode(AgentOrbMode.LISTENING)
                    }

                    override fun onBeginningOfSpeech() {
                        _isListening.value = true
                    }

                    override fun onRmsChanged(rmsdB: Float) {
                        val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        _rmsLevel.value = normalized
                        SadoAgentBus.setRmsLevel(normalized)
                    }

                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        _isListening.value = false
                        _rmsLevel.value = 0f
                        SadoAgentBus.setRmsLevel(0f)
                    }

                    override fun onError(error: Int) {
                        _isListening.value = false
                        _rmsLevel.value = 0f
                        SadoAgentBus.setRmsLevel(0f)
                        SadoAgentBus.setAppMicBusy(false)
                        SadoAgentBus.setOrbMode(
                            when {
                                SadoAgentBus.isVoicePaused.value -> AgentOrbMode.PAUSED
                                SadoWakeService.isRunning.value -> AgentOrbMode.WAKE_STANDBY
                                else -> AgentOrbMode.IDLE
                            }
                        )
                        if (error == SpeechRecognizer.ERROR_CLIENT && SadoAgentBus.isVoicePaused.value) {
                            return
                        }
                        _speechError.value = when (error) {
                            SpeechRecognizer.ERROR_AUDIO -> "Mikrofon ovozni yozib ololmadi."
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mikrofon ruxsati berilmagan."
                            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                                "Ovoz tanish uchun internet aloqasi kerak."
                            SpeechRecognizer.ERROR_NO_MATCH -> "Ovoz eshitilmadi, qayta urinib ko'ring."
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Hech qanday nutq aniqlanmadi."
                            else -> "Ovoz tanishda xatolik ($error)."
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        _isListening.value = false
                        _rmsLevel.value = 0f
                        SadoAgentBus.setRmsLevel(0f)
                        SadoAgentBus.setAppMicBusy(false)
                        if (SadoAgentBus.isVoicePaused.value) return
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val best = matches?.firstOrNull()?.trim().orEmpty()
                        if (best.isNotBlank()) {
                            _partialTranscript.value = best
                            SadoAgentBus.showSubtitle(speaker = "Siz", text = best, isUser = true, autoClearMs = 4500L)
                            onFinalResultCallback?.invoke(best)
                        } else {
                            SadoAgentBus.setOrbMode(
                                if (SadoWakeService.isRunning.value) AgentOrbMode.WAKE_STANDBY else AgentOrbMode.IDLE
                            )
                            _speechError.value = "Buyruq aniqlanmadi, qayta gapiring."
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                        if (!partial.isNullOrBlank()) {
                            _partialTranscript.value = partial
                            SadoAgentBus.showSubtitle(speaker = "Siz", text = partial, isUser = true, autoClearMs = 6000L)
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "uz-UZ")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "uz-UZ")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            speechRecognizer?.startListening(intent)
            _isListening.value = true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start speech recognizer", t)
            _isListening.value = false
            SadoAgentBus.setAppMicBusy(false)
            SadoAgentBus.setOrbMode(
                if (SadoWakeService.isRunning.value) AgentOrbMode.WAKE_STANDBY else AgentOrbMode.IDLE
            )
            _speechError.value = t.localizedMessage ?: "Ovoz tanishni boshlashda xatolik."
        }
    }

    fun stopListening() {
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
            _isListening.value = false
            _rmsLevel.value = 0f
            SadoAgentBus.setRmsLevel(0f)
            SadoAgentBus.setAppMicBusy(false)
            SadoAgentBus.setOrbMode(
                when {
                    SadoAgentBus.isVoicePaused.value -> AgentOrbMode.PAUSED
                    SadoWakeService.isRunning.value -> AgentOrbMode.WAKE_STANDBY
                    else -> AgentOrbMode.IDLE
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Error stopping recognizer", t)
        }
    }

    fun speak(text: String) {
        if (text.isBlank()) return
        SadoTtsManager.speak(context, text)
    }

    fun stopSpeaking() {
        SadoTtsManager.stop()
    }

    fun clearError() {
        _speechError.value = null
    }

    fun release() {
        try {
            speechRecognizer?.destroy()
            speechRecognizer = null
            SadoTtsManager.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing voice engine", e)
        }
    }
}
