package com.example.system

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.ai.SadoAiService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale

private const val TAG = "SadoWakeService"
private const val CHANNEL_ID = "sado_wake_channel"
private const val NOTIFICATION_ID = 9001

class SadoWakeService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val aiService by lazy { SadoAiService() }
    private val commandExecutor by lazy { DeviceCommandExecutor(applicationContext) }

    private var wakeLock: PowerManager.WakeLock? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private var wakeWord = "sado"
    private var isStopping = false
    private var isCapturingActiveCommand = false
    private var appMicBusy = false
    private var captionClearJob: Job? = null
    private var wakeTriggerCooldownUntil = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SadoAI::WakeWordLock").apply {
            setReferenceCounted(false)
            acquire(60 * 60 * 1000L)
        }
        initTts()
        observeAgentBus()
    }

    private fun initTts() {
        try {
            tts = TextToSpeech(applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val uz = Locale.forLanguageTag("uz-UZ")
                    val res = tts?.setLanguage(uz)
                    if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts?.setLanguage(Locale.getDefault())
                    }
                    tts?.setSpeechRate(1.05f)
                    ttsReady = true
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Background TTS init failed", e)
        }
    }

    private fun observeAgentBus() {
        serviceScope.launch {
            SadoAgentBus.appMicBusy.collectLatest { busy ->
                appMicBusy = busy
                if (busy) {
                    pauseRecognizer()
                } else if (_isRunning.value && !isStopping && !isCapturingActiveCommand) {
                    scheduleListenCycle(delayMs = 700L)
                }
            }
        }
        serviceScope.launch {
            SadoAgentBus.wakeCommandRequest.collectLatest { req ->
                if (req != null && !isStopping) {
                    SadoAgentBus.clearServiceActiveListenRequest()
                    startActiveCommandCapture()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            Log.w(TAG, "RECORD_AUDIO permission missing; stopping SadoWakeService safely")
            stopSelf()
            return START_NOT_STICKY
        }

        val customWord = intent.getStringExtra(EXTRA_WAKE_WORD)?.trim()?.lowercase()
        if (!customWord.isNullOrBlank()) {
            wakeWord = customWord
        }

        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed for SadoWakeService", t)
            stopSelf()
            return START_NOT_STICKY
        }

        _isRunning.value = true
        SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
        if (!appMicBusy && !isCapturingActiveCommand) {
            scheduleListenCycle(delayMs = 450L)
        }
        return START_NOT_STICKY
    }

    private fun pauseRecognizer() {
        mainHandler.removeCallbacksAndMessages(null)
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
    }

    private fun scheduleListenCycle(delayMs: Long) {
        if (isStopping || appMicBusy || isCapturingActiveCommand) return
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({ startPassiveListen() }, delayMs)
    }

    private fun startPassiveListen() {
        if (isStopping || appMicBusy || isCapturingActiveCommand || !SpeechRecognizer.isRecognitionAvailable(this)) {
            return
        }
        try {
            speechRecognizer?.destroy()
            SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
            SadoAgentBus.setRmsLevel(0f)

            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(applicationContext).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}

                    override fun onRmsChanged(rmsdB: Float) {
                        if (!appMicBusy && !isCapturingActiveCommand) {
                            val normalized = ((rmsdB + 2f) / 14f).coerceIn(0f, 0.7f)
                            SadoAgentBus.setRmsLevel(normalized)
                        }
                    }

                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        SadoAgentBus.setRmsLevel(0f)
                    }

                    override fun onError(error: Int) {
                        SadoAgentBus.setRmsLevel(0f)
                        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                            Log.w(TAG, "SpeechRecognizer lacks mic permission in background; stopping wake loop")
                            stopSelf()
                            return
                        }
                        val backoff = when (error) {
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 2200L
                            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 700L
                            else -> 1600L
                        }
                        scheduleListenCycle(backoff)
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val detected = findWakeMatch(matches)
                        if (detected != null) {
                            onWakeWordDetected(detected)
                        } else {
                            scheduleListenCycle(500L)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val detected = findWakeMatch(matches)
                        if (detected != null) {
                            onWakeWordDetected(detected)
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "uz-UZ")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "uz-UZ")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            speechRecognizer?.startListening(recognizerIntent)
        } catch (t: Throwable) {
            Log.w(TAG, "Passive wake loop retry", t)
            scheduleListenCycle(2000L)
        }
    }

    private fun findWakeMatch(matches: List<String>): String? {
        return matches.firstOrNull { phrase ->
            val normalized = phrase.lowercase()
                .replace("o‘", "o'")
                .replace("oʻ", "o'")
            normalized.contains(wakeWord) ||
                normalized.contains("salom $wakeWord") ||
                normalized.contains("hey $wakeWord") ||
                normalized.contains("sado") ||
                normalized.contains("sado ai")
        }
    }

    private fun onWakeWordDetected(phrase: String) {
        val now = System.currentTimeMillis()
        if (now < wakeTriggerCooldownUntil) return
        wakeTriggerCooldownUntil = now + 2200L
        _lastWakeTimestamp.value = now

        pauseRecognizer()
        playActivationChime()
        SadoAgentBus.triggerGeminiReveal()

        val stripped = phrase
            .replace(wakeWord, "", ignoreCase = true)
            .replace("salom", "", ignoreCase = true)
            .replace("hey", "", ignoreCase = true)
            .replace("sado", "", ignoreCase = true)
            .replace("ai", "", ignoreCase = true)
            .trim()

        if (stripped.length >= 4) {
            executeBackgroundVoiceCommand(stripped)
        } else if (SadoAccessibilityService.isConnected.value && SadoAgentBus.floatingOrbEnabled.value) {
            startActiveCommandCapture()
        } else {
            launchMainAppWithGemini(commandText = null)
        }
    }

    private fun startActiveCommandCapture() {
        if (isStopping || appMicBusy || !SpeechRecognizer.isRecognitionAvailable(this)) return
        isCapturingActiveCommand = true
        pauseRecognizer()
        playActivationChime()

        SadoAgentBus.triggerGeminiReveal()
        SadoAgentBus.setOrbMode(AgentOrbMode.LISTENING)
        showTemporaryCaption("Eshitaman, gapiring...", autoClearMs = 10_000L)

        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(applicationContext).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        SadoAgentBus.setOrbMode(AgentOrbMode.LISTENING)
                    }

                    override fun onBeginningOfSpeech() {}

                    override fun onRmsChanged(rmsdB: Float) {
                        val normalized = ((rmsdB + 2f) / 11f).coerceIn(0f, 1f)
                        SadoAgentBus.setRmsLevel(normalized)
                    }

                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        SadoAgentBus.setRmsLevel(0f)
                    }

                    override fun onError(error: Int) {
                        isCapturingActiveCommand = false
                        SadoAgentBus.setRmsLevel(0f)
                        SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
                        showTemporaryCaption("Ovoz eshitilmadi", autoClearMs = 2200L)
                        scheduleListenCycle(700L)
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                        if (!partial.isNullOrBlank()) {
                            showTemporaryCaption("«$partial»", autoClearMs = 8000L)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        isCapturingActiveCommand = false
                        SadoAgentBus.setRmsLevel(0f)
                        val spoken = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        if (spoken.isNotBlank()) {
                            executeBackgroundVoiceCommand(spoken)
                        } else {
                            SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
                            scheduleListenCycle(500L)
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "uz-UZ")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "uz-UZ")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            speechRecognizer?.startListening(recognizerIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed active command capture", e)
            isCapturingActiveCommand = false
            SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
            scheduleListenCycle(1200L)
        }
    }

    private fun executeBackgroundVoiceCommand(utterance: String) {
        SadoAgentBus.setOrbMode(AgentOrbMode.PROCESSING)
        showTemporaryCaption("«$utterance»...", autoClearMs = 8000L)

        serviceScope.launch {
            try {
                val parsed = aiService.parseUzbekVoiceCommand(utterance)
                if (parsed.actionType == "CREATE_PLAN" || parsed.actionType == "ANALYZE_SCREEN") {
                    launchMainAppWithGemini(commandText = utterance)
                    SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
                    scheduleListenCycle(3500L)
                    return@launch
                }

                if (parsed.actionType == "AI_CHAT") {
                    val replyBuilder = StringBuilder()
                    aiService.streamUzbekResponse(utterance).collect { partial ->
                        replyBuilder.clear()
                        replyBuilder.append(partial)
                        showTemporaryCaption(partial.take(110), autoClearMs = 8000L)
                    }
                    val finalReply = replyBuilder.toString().ifBlank { parsed.uzbekReply }
                    SadoAgentBus.setOrbMode(AgentOrbMode.SPEAKING)
                    showTemporaryCaption(finalReply.take(140), autoClearMs = 5500L)
                    speakShort(finalReply)
                } else {
                    val outcome = commandExecutor.execute(parsed)
                    val msg = outcome.statusMessage.ifBlank { parsed.uzbekReply }
                    SadoAgentBus.setOrbMode(AgentOrbMode.SPEAKING)
                    showTemporaryCaption(msg, autoClearMs = 3800L)
                    speakShort(msg)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Background command execution failed", e)
                showTemporaryCaption(e.localizedMessage ?: "Xatolik yuz berdi", autoClearMs = 3500L)
            } finally {
                delay(1800L)
                if (!isCapturingActiveCommand && !appMicBusy) {
                    SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
                    scheduleListenCycle(600L)
                }
            }
        }
    }

    private fun launchMainAppWithGemini(commandText: String?) {
        SadoAgentBus.triggerGeminiReveal()
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_VOICE_COMMAND
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_START_VOICE_LISTENING, commandText.isNullOrBlank())
            if (!commandText.isNullOrBlank()) {
                putExtra(MainActivity.EXTRA_WAKE_COMMAND_TEXT, commandText)
            }
        }
        try {
            startActivity(launchIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch MainActivity from background", e)
        }
        scheduleListenCycle(4000L)
    }

    private fun showTemporaryCaption(text: String, autoClearMs: Long) {
        captionClearJob?.cancel()
        SadoAgentBus.setLiveCaption(text)
        captionClearJob = serviceScope.launch {
            delay(autoClearMs)
            SadoAgentBus.setLiveCaption("")
        }
    }

    private fun speakShort(text: String) {
        if (!ttsReady || text.isBlank()) return
        val clean = text.replace("*", "").replace("#", "").replace("`", "").take(320)
        try {
            tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "sado_bg_${System.currentTimeMillis()}")
        } catch (_: Exception) {
        }
    }

    private fun playActivationChime() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 55)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 130)
            serviceScope.launch {
                delay(240L)
                try {
                    tone.release()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.wake_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            101,
            Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_START_VOICE_LISTENING, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, SadoWakeService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sado_mic_status)
            .setContentTitle(getString(R.string.wake_notification_title))
            .setContentText("«${wakeWord.replaceFirstChar { it.uppercase() }}» chaqiruv so'zini orqa fonda tinglamoqda")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "To'xtatish", stopIntent)
            .build()
    }

    override fun onDestroy() {
        isStopping = true
        captionClearJob?.cancel()
        pauseRecognizer()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        _isRunning.value = false
        SadoAgentBus.setOrbMode(AgentOrbMode.IDLE)
        SadoAgentBus.setRmsLevel(0f)
        SadoAgentBus.setLiveCaption("")
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.example.system.STOP_WAKE_SERVICE"
        const val EXTRA_WAKE_WORD = "extra_wake_word"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _lastWakeTimestamp = MutableStateFlow(0L)
        val lastWakeTimestamp: StateFlow<Long> = _lastWakeTimestamp.asStateFlow()

        fun start(context: Context, wakeWord: String) {
            try {
                val intent = Intent(context, SadoWakeService::class.java).apply {
                    putExtra(EXTRA_WAKE_WORD, wakeWord)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Unable to start SadoWakeService", t)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, SadoWakeService::class.java))
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to stop SadoWakeService", t)
            }
        }
    }
}
