package com.example.system

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.example.core.AiVoiceProfile
import com.example.core.TtsLocaleOption
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

private const val TAG = "SadoTtsManager"

object SadoTtsManager {

    private var tts: TextToSpeech? = null
    private var appContext: Context? = null
    private var isInitializing = false
    private var pendingText: String? = null
    private var pendingForceSpeak = false

    private val _ttsReady = MutableStateFlow(false)
    val ttsReady: StateFlow<Boolean> = _ttsReady.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _activeLocaleLabel = MutableStateFlow("")
    val activeLocaleLabel: StateFlow<String> = _activeLocaleLabel.asStateFlow()

    private val _ttsStatusHint = MutableStateFlow<String?>(null)
    val ttsStatusHint: StateFlow<String?> = _ttsStatusHint.asStateFlow()

    private val _currentProfile = MutableStateFlow(AiVoiceProfile.MAYIN_AYOL)
    val currentProfile: StateFlow<AiVoiceProfile> = _currentProfile.asStateFlow()

    private val _currentLocaleTag = MutableStateFlow(TtsLocaleOption.AUTO.tag)
    val currentLocaleTag: StateFlow<String> = _currentLocaleTag.asStateFlow()

    @Synchronized
    fun ensureInitialized(context: Context) {
        val ctx = context.applicationContext ?: context
        appContext = ctx
        if (tts != null && _ttsReady.value) return
        if (isInitializing) return

        isInitializing = true
        try {
            tts?.shutdown()
        } catch (_: Throwable) {
        }
        try {
            tts = TextToSpeech(ctx) { status ->
                isInitializing = false
                if (status == TextToSpeech.SUCCESS) {
                    configureEngine()
                    _ttsReady.value = true
                    _ttsStatusHint.value = null
                    val queued = pendingText
                    val forced = pendingForceSpeak
                    pendingText = null
                    pendingForceSpeak = false
                    if (!queued.isNullOrBlank()) {
                        speakInternal(ctx, queued, force = forced)
                    }
                } else {
                    _ttsReady.value = false
                    _ttsStatusHint.value = "Qurilmada ovozli o'qish (TTS) xizmati ishga tushmadi (kod $status)."
                    Log.w(TAG, "TextToSpeech init failed with status=$status")
                }
            }
        } catch (t: Throwable) {
            isInitializing = false
            _ttsReady.value = false
            _ttsStatusHint.value = "Ovoz dvigatelini ishga tushirishda xatolik."
            Log.e(TAG, "Failed to construct TextToSpeech", t)
        }
    }

    private fun configureEngine() {
        val engine = tts ?: return
        try {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to set TTS audio attributes", t)
        }

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                _isSpeaking.value = true
                SadoAgentBus.setOrbMode(AgentOrbMode.SPEAKING)
            }

            override fun onDone(utteranceId: String?) {
                _isSpeaking.value = false
                restoreOrbAfterSpeech()
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                _isSpeaking.value = false
                restoreOrbAfterSpeech()
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                _isSpeaking.value = false
                restoreOrbAfterSpeech()
            }
        })

        applyLocaleAndProfile(engine)
    }

    private fun restoreOrbAfterSpeech() {
        if (SadoAgentBus.isVoicePaused.value) {
            SadoAgentBus.setOrbMode(AgentOrbMode.PAUSED)
        } else if (!SadoAgentBus.appMicBusy.value) {
            SadoAgentBus.setOrbMode(
                if (SadoWakeService.isRunning.value) AgentOrbMode.WAKE_STANDBY else AgentOrbMode.IDLE
            )
        }
    }

    fun updateVoicePreferences(profile: AiVoiceProfile, localeTag: String) {
        _currentProfile.value = profile
        _currentLocaleTag.value = localeTag
        tts?.let {
            if (_ttsReady.value) {
                applyLocaleAndProfile(it)
            }
        }
    }

    private fun applyLocaleAndProfile(engine: TextToSpeech) {
        try {
            val preferredTag = _currentLocaleTag.value
            val candidates = if (preferredTag != TtsLocaleOption.AUTO.tag) {
                listOf(
                    Locale.forLanguageTag(preferredTag),
                    Locale.forLanguageTag("uz-UZ"),
                    Locale.forLanguageTag("tr-TR"),
                    Locale.forLanguageTag("ru-RU"),
                    Locale.US,
                    Locale.getDefault()
                )
            } else {
                listOf(
                    Locale.forLanguageTag("uz-UZ"),
                    Locale.forLanguageTag("tr-TR"),
                    Locale.forLanguageTag("ru-RU"),
                    Locale.US,
                    Locale.getDefault()
                )
            }

            var chosenLocale: Locale? = null
            for (loc in candidates) {
                val avail = try {
                    engine.isLanguageAvailable(loc)
                } catch (_: Throwable) {
                    TextToSpeech.LANG_NOT_SUPPORTED
                }
                if (avail >= TextToSpeech.LANG_AVAILABLE) {
                    val res = engine.setLanguage(loc)
                    if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
                        chosenLocale = loc
                        break
                    }
                }
            }

            if (chosenLocale == null) {
                val fallbackVoice = try {
                    engine.voices?.firstOrNull { !it.isNetworkConnectionRequired } ?: engine.voices?.firstOrNull()
                } catch (_: Throwable) {
                    null
                }
                if (fallbackVoice != null) {
                    engine.voice = fallbackVoice
                    chosenLocale = fallbackVoice.locale
                }
            }

            _activeLocaleLabel.value = chosenLocale?.displayName ?: "Standart"

            val profile = _currentProfile.value
            engine.setPitch(profile.pitch)
            engine.setSpeechRate(profile.speechRate)
        } catch (t: Throwable) {
            Log.w(TAG, "Error configuring TTS language/voice", t)
        }
    }

    fun speak(context: Context, text: String, force: Boolean = false) {
        val ctx = context.applicationContext ?: context
        if (text.isBlank()) return
        if (!force && SadoAgentBus.isVoicePaused.value) return
        speakInternal(ctx, text, force)
    }

    fun speakSample(context: Context, profile: AiVoiceProfile, localeTag: String) {
        _currentProfile.value = profile
        _currentLocaleTag.value = localeTag
        tts?.let {
            if (_ttsReady.value) applyLocaleAndProfile(it)
        }
        val sampleText = when (profile) {
            AiVoiceProfile.MAYIN_AYOL -> "Salom! Men Sado AI. Endi shu mayin ovozda yordam beraman."
            AiVoiceProfile.VAZMIN_ERKAK -> "Assalomu alaykum. Men Sado AI, vazmin ovoz bilan xizmatdaman."
            AiVoiceProfile.TEZKOR -> "Salom! Men tezkor Sado AI yordamchiman, buyruq bering."
            AiVoiceProfile.SOKIN -> "Salom. Men Sado AI, sekin va tushunarli ovozda gapiraman."
        }
        speak(context, sampleText, force = true)
    }

    private fun speakInternal(context: Context, rawText: String, force: Boolean) {
        val cleanText = rawText
            .replace("*", "")
            .replace("#", "")
            .replace("`", "")
            .replace("_", " ")
            .trim()
            .take(800)
        if (cleanText.isBlank()) return

        if (tts == null || !_ttsReady.value) {
            pendingText = cleanText
            pendingForceSpeak = force
            ensureInitialized(context)
            return
        }

        val engine = tts ?: return
        applyLocaleAndProfile(engine)
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        try {
            val result = engine.speak(
                cleanText,
                TextToSpeech.QUEUE_FLUSH,
                params,
                "sado_tts_${System.currentTimeMillis()}"
            )
            if (result == TextToSpeech.ERROR) {
                Log.w(TAG, "TTS speak returned ERROR; re-initializing engine")
                _ttsReady.value = false
                pendingText = cleanText
                pendingForceSpeak = force
                ensureInitialized(context)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "TTS speak failed", t)
        }
    }

    fun stop() {
        pendingText = null
        try {
            tts?.stop()
        } catch (_: Throwable) {
        }
        _isSpeaking.value = false
        restoreOrbAfterSpeech()
    }

    fun openSystemTtsSettings(context: Context) {
        try {
            val intent = Intent("com.android.settings.TTS_SETTINGS").apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
        } catch (_: Throwable) {
            try {
                context.startActivity(
                    Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                )
            } catch (_: Throwable) {
            }
        }
    }
}
