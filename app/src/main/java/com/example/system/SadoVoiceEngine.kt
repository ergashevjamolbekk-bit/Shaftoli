package com.example.system

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

private const val TAG = "SadoVoiceEngine"

class SadoVoiceEngine(private val context: Context) {

    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var ttsReady = false

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _speechError = MutableStateFlow<String?>(null)
    val speechError: StateFlow<String?> = _speechError.asStateFlow()

    private var onFinalResultCallback: ((String) -> Unit)? = null

    init {
        initTts()
    }

    private fun initTts() {
        try {
            textToSpeech = TextToSpeech(context.applicationContext) { status ->
                try {
                    if (status == TextToSpeech.SUCCESS) {
                        val uzLocale = Locale.forLanguageTag("uz-UZ")
                        val result = textToSpeech?.setLanguage(uzLocale)
                        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                            textToSpeech?.setLanguage(Locale.getDefault())
                        }
                        textToSpeech?.setSpeechRate(1.04f)
                        textToSpeech?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                _isSpeaking.value = true
                                SadoAgentBus.setOrbMode(AgentOrbMode.SPEAKING)
                            }

                            override fun onDone(utteranceId: String?) {
                                _isSpeaking.value = false
                                if (!SadoAgentBus.appMicBusy.value) {
                                    SadoAgentBus.setOrbMode(
                                        if (SadoWakeService.isRunning.value) AgentOrbMode.WAKE_STANDBY else AgentOrbMode.IDLE
                                    )
                                }
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                _isSpeaking.value = false
                                SadoAgentBus.setOrbMode(
                                    if (SadoWakeService.isRunning.value) AgentOrbMode.WAKE_STANDBY else AgentOrbMode.IDLE
                                )
                            }
                        })
                        ttsReady = true
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "TTS configuration error", t)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "TTS initialization error", t)
        }
    }

    fun startListening(onFinalResult: (String) -> Unit) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            _speechError.value = "Qurilmada ovozni tanish xizmati topilmadi. Pastdagi matn maydonidan foydalaning."
            return
        }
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
                            if (SadoWakeService.isRunning.value) AgentOrbMode.WAKE_STANDBY else AgentOrbMode.IDLE
                        )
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
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val best = matches?.firstOrNull()?.trim().orEmpty()
                        if (best.isNotBlank()) {
                            _partialTranscript.value = best
                            SadoAgentBus.setLiveCaption(best)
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
                            SadoAgentBus.setLiveCaption("«$partial»")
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
            _isListening.value = false
            _rmsLevel.value = 0f
            SadoAgentBus.setRmsLevel(0f)
            SadoAgentBus.setAppMicBusy(false)
            SadoAgentBus.setOrbMode(
                if (SadoWakeService.isRunning.value) AgentOrbMode.WAKE_STANDBY else AgentOrbMode.IDLE
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Error stopping recognizer", t)
        }
    }

    fun speak(text: String) {
        if (!ttsReady || text.isBlank()) return
        val cleanText = text
            .replace("*", "")
            .replace("#", "")
            .replace("`", "")
            .take(800)
        try {
            textToSpeech?.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null, "sado_tts_${System.currentTimeMillis()}")
        } catch (t: Throwable) {
            Log.w(TAG, "TTS speak failed", t)
        }
    }

    fun stopSpeaking() {
        try {
            if (ttsReady) {
                textToSpeech?.stop()
            }
        } catch (_: Throwable) {
        }
        _isSpeaking.value = false
        if (!SadoAgentBus.appMicBusy.value) {
            SadoAgentBus.setOrbMode(
                if (SadoWakeService.isRunning.value) AgentOrbMode.WAKE_STANDBY else AgentOrbMode.IDLE
            )
        }
    }

    fun clearError() {
        _speechError.value = null
    }

    fun release() {
        try {
            speechRecognizer?.destroy()
            speechRecognizer = null
            textToSpeech?.stop()
            textToSpeech?.shutdown()
            textToSpeech = null
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing voice engine", e)
        }
    }
}
