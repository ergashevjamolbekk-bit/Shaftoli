package com.example.system

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.example.core.AiVoiceProfile
import com.example.core.TtsLocaleOption
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.InlineDataPart
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.SpeechConfig
import com.google.firebase.ai.type.SpeechMetadata
import com.google.firebase.ai.type.Voice
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Locale
import kotlin.math.sqrt

private const val TAG = "SadoTtsManager"
private const val GEMINI_TTS_SAMPLE_RATE = 24_000
private const val GEMINI_TTS_MODEL = "gemini-3.1-flash-tts-preview"

object SadoTtsManager {

    private val ttsScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var tts: TextToSpeech? = null
    private var appContext: Context? = null
    private var isInitializing = false
    private var pendingOfflineText: String? = null
    private var activeSpeechJob: Job? = null
    private var activeAudioTrack: AudioTrack? = null
    private val audioTrackLock = Any()

    private val _ttsReady = MutableStateFlow(false)
    val ttsReady: StateFlow<Boolean> = _ttsReady.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _activeLocaleLabel = MutableStateFlow("Gemini HD Ovoz")
    val activeLocaleLabel: StateFlow<String> = _activeLocaleLabel.asStateFlow()

    private val _ttsStatusHint = MutableStateFlow<String?>(null)
    val ttsStatusHint: StateFlow<String?> = _ttsStatusHint.asStateFlow()

    private val _currentProfile = MutableStateFlow(AiVoiceProfile.MAYIN_AYOL)
    val currentProfile: StateFlow<AiVoiceProfile> = _currentProfile.asStateFlow()

    private val _currentLocaleTag = MutableStateFlow(TtsLocaleOption.AUTO.tag)
    val currentLocaleTag: StateFlow<String> = _currentLocaleTag.asStateFlow()

    private val _geminiHdEnabled = MutableStateFlow(true)
    val geminiHdEnabled: StateFlow<Boolean> = _geminiHdEnabled.asStateFlow()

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
                    configureOfflineEngine()
                    _ttsReady.value = true
                    _ttsStatusHint.value = null
                    val queued = pendingOfflineText
                    pendingOfflineText = null
                    if (!queued.isNullOrBlank()) {
                        speakOfflineInternal(ctx, queued)
                    }
                } else {
                    _ttsReady.value = false
                    if (!_geminiHdEnabled.value) {
                        _ttsStatusHint.value = "Qurilmada oflayn TTS xizmati ishga tushmadi (kod $status)."
                    }
                    Log.w(TAG, "Offline TextToSpeech init status=$status")
                }
            }
        } catch (t: Throwable) {
            isInitializing = false
            _ttsReady.value = false
            Log.e(TAG, "Failed to construct TextToSpeech", t)
        }
    }

    private fun configureOfflineEngine() {
        val engine = tts ?: return
        try {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
        } catch (_: Throwable) {
        }

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                _isSpeaking.value = true
                SadoAgentBus.setOrbMode(AgentOrbMode.SPEAKING)
            }

            override fun onDone(utteranceId: String?) {
                _isSpeaking.value = false
                SadoAgentBus.setRmsLevel(0f)
                restoreOrbAfterSpeech()
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                _isSpeaking.value = false
                SadoAgentBus.setRmsLevel(0f)
                restoreOrbAfterSpeech()
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                _isSpeaking.value = false
                SadoAgentBus.setRmsLevel(0f)
                restoreOrbAfterSpeech()
            }
        })

        applyOfflineLocaleAndProfile(engine)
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

    fun updateVoicePreferences(
        profile: AiVoiceProfile,
        localeTag: String,
        geminiHdVoice: Boolean = _geminiHdEnabled.value
    ) {
        _currentProfile.value = profile
        _currentLocaleTag.value = localeTag
        _geminiHdEnabled.value = geminiHdVoice
        if (geminiHdVoice) {
            _activeLocaleLabel.value = "Gemini HD • ${profile.geminiVoiceName}"
            _ttsStatusHint.value = null
        } else {
            tts?.let { if (_ttsReady.value) applyOfflineLocaleAndProfile(it) }
        }
    }

    private fun applyOfflineLocaleAndProfile(engine: TextToSpeech) {
        try {
            val preferredTag = _currentLocaleTag.value
            val candidates = if (preferredTag != TtsLocaleOption.AUTO.tag) {
                listOf(
                    Locale.forLanguageTag(preferredTag),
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

            if (!_geminiHdEnabled.value) {
                _activeLocaleLabel.value = chosenLocale?.displayName ?: "Oflayn TTS"
            }

            // Keep offline pitch/rate near natural bounds to prevent distorted metallic noise
            val profile = _currentProfile.value
            engine.setPitch(profile.pitch.coerceIn(0.88f, 1.08f))
            engine.setSpeechRate(profile.speechRate.coerceIn(0.88f, 1.12f))
        } catch (t: Throwable) {
            Log.w(TAG, "Error configuring offline TTS language/voice", t)
        }
    }

    fun speak(context: Context, text: String, force: Boolean = false) {
        val ctx = context.applicationContext ?: context
        appContext = ctx
        if (text.isBlank()) return
        if (!force && SadoAgentBus.isVoicePaused.value) return

        val cleanText = cleanForSpeech(text)
        if (cleanText.isBlank()) return

        stopCurrentPlaybackOnly()

        if (_geminiHdEnabled.value) {
            _ttsStatusHint.value = null
            activeSpeechJob = ttsScope.launch {
                val spokenViaGemini = speakViaGeminiHdTts(cleanText, force)
                if (!spokenViaGemini && (force || !SadoAgentBus.isVoicePaused.value)) {
                    _ttsStatusHint.value = "HD ovoz xizmati vaqtincha javob bermadi."
                }
            }
        } else {
            speakOfflineInternal(ctx, cleanText)
        }
    }

    suspend fun speakAndAwait(context: Context, text: String, force: Boolean = false) {
        val ctx = context.applicationContext ?: context
        appContext = ctx
        if (text.isBlank()) return
        if (!force && SadoAgentBus.isVoicePaused.value) return

        val cleanText = cleanForSpeech(text)
        if (cleanText.isBlank()) return

        stopCurrentPlaybackOnly()

        if (_geminiHdEnabled.value) {
            _ttsStatusHint.value = null
            val job = ttsScope.launch {
                val spokenViaGemini = speakViaGeminiHdTts(cleanText, force)
                if (!spokenViaGemini && (force || !SadoAgentBus.isVoicePaused.value)) {
                    _ttsStatusHint.value = "HD ovoz xizmati vaqtincha javob bermadi."
                }
            }
            activeSpeechJob = job
            kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                job.join()
            }
        } else {
            speakOfflineInternal(ctx, cleanText)
            var waited = 0L
            while (_isSpeaking.value && waited < 12_000L && (force || !SadoAgentBus.isVoicePaused.value)) {
                kotlinx.coroutines.delay(100L)
                waited += 100L
            }
        }
    }

    fun speakSample(
        context: Context,
        profile: AiVoiceProfile,
        localeTag: String,
        geminiHdVoice: Boolean = _geminiHdEnabled.value
    ) {
        updateVoicePreferences(profile, localeTag, geminiHdVoice)
        val sampleText = when (profile) {
            AiVoiceProfile.MAYIN_AYOL -> "Assalomu alaykum! Men Sado AI. Endi ovozim juda tiniq, mayin va tushunarli."
            AiVoiceProfile.VAZMIN_ERKAK -> "Assalomu alaykum. Men Sado AI, vazmin va tiniq ovozda xizmatdaman."
            AiVoiceProfile.TEZKOR -> "Salom! Men tezkor va tiniq ovozli Sado AI yordamchingizman, buyruq bering."
            AiVoiceProfile.SOKIN -> "Assalomu alaykum. Men Sado AI, dona-dona va muloyim ovozda gapiraman."
        }
        speak(context, sampleText, force = true)
    }

    @OptIn(PublicPreviewAPI::class)
    private suspend fun speakViaGeminiHdTts(cleanText: String, force: Boolean): Boolean {
        val profile = _currentProfile.value
        val localeTag = _currentLocaleTag.value
        val voiceName = profile.geminiVoiceName

        _isSpeaking.value = true
        SadoAgentBus.setOrbMode(AgentOrbMode.SPEAKING)
        _activeLocaleLabel.value = "Gemini HD • $voiceName"

        val explicitLanguage = if (localeTag == TtsLocaleOption.AUTO.tag || localeTag == TtsLocaleOption.UZBEK.tag) {
            null
        } else {
            localeTag
        }

        val speechCfg = if (explicitLanguage != null) {
            SpeechConfig(voice = Voice(voiceName), languageCode = explicitLanguage)
        } else {
            SpeechConfig(voice = Voice(voiceName))
        }

        val config = generationConfig {
            responseModalities = listOf(ResponseModality.AUDIO)
            speechConfig = speechCfg
        }

        val prompt = content {
            text(
                text = cleanText,
                speechMetadata = SpeechMetadata(
                    style = "Fixed speaker voice $voiceName: ${profile.stylePrompt}"
                )
            )
        }

        repeat(2) { attempt ->
            try {
                val success = streamModelAudioToTrack(GEMINI_TTS_MODEL, config, prompt, force)
                if (success) {
                    _isSpeaking.value = false
                    SadoAgentBus.setRmsLevel(0f)
                    restoreOrbAfterSpeech()
                    return true
                }
            } catch (e: CancellationException) {
                _isSpeaking.value = false
                SadoAgentBus.setRmsLevel(0f)
                restoreOrbAfterSpeech()
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Gemini TTS ($GEMINI_TTS_MODEL, attempt=${attempt + 1}) failed: ${t.message}")
            }
        }

        _isSpeaking.value = false
        SadoAgentBus.setRmsLevel(0f)
        restoreOrbAfterSpeech()
        return false
    }

    private suspend fun streamModelAudioToTrack(
        modelName: String,
        config: com.google.firebase.ai.type.GenerationConfig,
        prompt: com.google.firebase.ai.type.Content,
        force: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val model = Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = config
        )
        val minBuf = AudioTrack.getMinBufferSize(
            GEMINI_TTS_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val streamBuf = (minBuf * 4).coerceAtLeast(16_384)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(GEMINI_TTS_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(streamBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        synchronized(audioTrackLock) {
            activeAudioTrack = track
        }

        var receivedBytes = 0L
        var leftoverByte: Byte? = null
        var startedPlaying = false

        try {
            withTimeout(18_000L) {
                model.generateContentStream(prompt).collect { chunk ->
                    if (!isActive || (!force && SadoAgentBus.isVoicePaused.value)) {
                        throw CancellationException("Speech cancelled or paused")
                    }
                    val parts = chunk.candidates.firstOrNull()?.content?.parts.orEmpty()
                    for (part in parts) {
                        if (part is InlineDataPart) {
                            val raw = part.inlineData
                            if (raw.isEmpty()) continue

                            // Prepend any odd byte carried from previous chunk
                            val combined = if (leftoverByte != null) {
                                ByteArray(raw.size + 1).apply {
                                    this[0] = leftoverByte!!
                                    System.arraycopy(raw, 0, this, 1, raw.size)
                                }
                            } else {
                                raw
                            }

                            val usableLen = if (combined.size % 2 == 1) {
                                leftoverByte = combined.last()
                                combined.size - 1
                            } else {
                                leftoverByte = null
                                combined.size
                            }

                            if (usableLen <= 0) continue

                            // Strip accidental RIFF header if unary fallback ever appears
                            var offset = 0
                            if (receivedBytes == 0L && usableLen > 44 &&
                                combined[0] == 'R'.code.toByte() &&
                                combined[1] == 'I'.code.toByte() &&
                                combined[2] == 'F'.code.toByte() &&
                                combined[3] == 'F'.code.toByte()
                            ) {
                                offset = 44
                            }

                            val payloadLen = usableLen - offset
                            if (payloadLen > 0) {
                                if (!startedPlaying) {
                                    track.play()
                                    startedPlaying = true
                                }
                                val rms = computePcm16Rms(combined, offset, payloadLen)
                                SadoAgentBus.setRmsLevel(rms)
                                track.write(combined, offset, payloadLen, AudioTrack.WRITE_BLOCKING)
                                receivedBytes += payloadLen
                            }
                        }
                    }
                }
            }
            // Flush tail silence softly
            if (startedPlaying && receivedBytes > 0L) {
                val tailSilence = ByteArray(1600)
                track.write(tailSilence, 0, tailSilence.size, AudioTrack.WRITE_BLOCKING)
                track.stop()
            }
            receivedBytes > 0L
        } finally {
            synchronized(audioTrackLock) {
                if (activeAudioTrack === track) {
                    activeAudioTrack = null
                }
            }
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                }
                track.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun computePcm16Rms(bytes: ByteArray, offset: Int, length: Int): Float {
        var sumSq = 0.0
        var count = 0
        var i = offset
        val end = offset + length - 1
        while (i < end) {
            val lo = bytes[i].toInt() and 0xFF
            val hi = bytes[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble()
            sumSq += sample * sample
            count++
            i += 8 // subsample every 4th sample for fast RMS estimation
        }
        if (count == 0) return 0f
        val rms = sqrt(sumSq / count) / 9000.0
        return rms.toFloat().coerceIn(0.08f, 1f)
    }

    private fun speakOfflineInternal(context: Context, cleanText: String) {
        if (tts == null || !_ttsReady.value) {
            pendingOfflineText = cleanText
            ensureInitialized(context)
            return
        }
        val engine = tts ?: return
        applyOfflineLocaleAndProfile(engine)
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
                _ttsReady.value = false
                pendingOfflineText = cleanText
                ensureInitialized(context)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Offline TTS speak failed", t)
        }
    }

    private fun cleanForSpeech(rawText: String): String =
        rawText
            .replace("*", "")
            .replace("#", "")
            .replace("`", "")
            .replace("_", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(850)

    private fun stopCurrentPlaybackOnly() {
        pendingOfflineText = null
        activeSpeechJob?.cancel()
        activeSpeechJob = null
        synchronized(audioTrackLock) {
            try {
                activeAudioTrack?.pause()
                activeAudioTrack?.flush()
                activeAudioTrack?.release()
            } catch (_: Throwable) {
            }
            activeAudioTrack = null
        }
        try {
            tts?.stop()
        } catch (_: Throwable) {
        }
        _isSpeaking.value = false
        SadoAgentBus.setRmsLevel(0f)
    }

    fun stop() {
        stopCurrentPlaybackOnly()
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
