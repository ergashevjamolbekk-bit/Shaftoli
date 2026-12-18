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

private const val TAG = "SadoWakeService"
private const val CHANNEL_ID = "sado_wake_channel"
private const val NOTIFICATION_ID = 9001

class SadoWakeService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val aiService by lazy { SadoAiService() }
    private val commandExecutor by lazy { DeviceCommandExecutor(applicationContext) }

    private var wakeLock: PowerManager.WakeLock? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var wakeWord = "sado"
    private var isStopping = false
    private var isCapturingActiveCommand = false
    private var appMicBusy = false
    private var isVoicePaused = false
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
        SadoTtsManager.ensureInitialized(applicationContext)
        observeAgentBus()
    }

    private fun observeAgentBus() {
        serviceScope.launch {
            SadoAgentBus.appMicBusy.collectLatest { busy ->
                appMicBusy = busy
                if (busy) {
                    pauseRecognizer()
                } else if (_isRunning.value && !isStopping && !isCapturingActiveCommand && !isVoicePaused) {
                    scheduleListenCycle(delayMs = 700L)
                }
            }
        }
        serviceScope.launch {
            SadoAgentBus.isVoicePaused.collectLatest { paused ->
                isVoicePaused = paused
                if (paused) {
                    isCapturingActiveCommand = false
                    pauseRecognizer()
                    SadoTtsManager.stop()
                    SadoAgentBus.setOrbMode(AgentOrbMode.PAUSED)
                } else if (_isRunning.value && !isStopping && !appMicBusy && !isCapturingActiveCommand) {
                    SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
                    scheduleListenCycle(delayMs = 500L)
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
        isVoicePaused = SadoAgentBus.isVoicePaused.value
        if (isVoicePaused) {
            SadoAgentBus.setOrbMode(AgentOrbMode.PAUSED)
        } else {
            SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
            if (!appMicBusy && !isCapturingActiveCommand) {
                scheduleListenCycle(delayMs = 450L)
            }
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
        if (isStopping || appMicBusy || isCapturingActiveCommand || isVoicePaused) return
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({ startPassiveListen() }, delayMs)
    }

    private fun startPassiveListen() {
        if (isStopping || appMicBusy || isCapturingActiveCommand || isVoicePaused ||
            SadoTtsManager.isSpeaking.value || !SpeechRecognizer.isRecognitionAvailable(this)
        ) {
            if (!isStopping && !appMicBusy && !isCapturingActiveCommand && !isVoicePaused && SadoTtsManager.isSpeaking.value) {
                scheduleListenCycle(900L)
            }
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
                        if (!appMicBusy && !isCapturingActiveCommand && !isVoicePaused) {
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
                        if (isVoicePaused) {
                            SadoAgentBus.setOrbMode(AgentOrbMode.PAUSED)
                            return
                        }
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
                        if (isVoicePaused) return
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val detected = findWakeMatch(matches)
                        if (detected != null) {
                            onWakeWordDetected(detected)
                        } else {
                            scheduleListenCycle(500L)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        if (isVoicePaused) return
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
        if (isVoicePaused) return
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
        if (isStopping || appMicBusy || isVoicePaused || !SpeechRecognizer.isRecognitionAvailable(this)) return
        isCapturingActiveCommand = true
        pauseRecognizer()
        SadoTtsManager.stop()
        playActivationChime()

        SadoAgentBus.triggerGeminiReveal()
        SadoAgentBus.setOrbMode(AgentOrbMode.LISTENING)
        SadoAgentBus.showSubtitle(speaker = "Sado AI", text = "Eshitaman, gapiring...", isUser = false, autoClearMs = 8_000L)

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
                        if (isVoicePaused) {
                            SadoAgentBus.setOrbMode(AgentOrbMode.PAUSED)
                            return
                        }
                        SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
                        SadoAgentBus.showSubtitle(speaker = "Sado AI", text = "Ovoz eshitilmadi", isUser = false, autoClearMs = 2200L)
                        scheduleListenCycle(700L)
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                        if (!partial.isNullOrBlank()) {
                            SadoAgentBus.showSubtitle(speaker = "Siz", text = partial, isUser = true, autoClearMs = 6000L)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        isCapturingActiveCommand = false
                        SadoAgentBus.setRmsLevel(0f)
                        if (isVoicePaused) return
                        val spoken = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                        if (spoken.isNotBlank()) {
                            SadoAgentBus.showSubtitle(speaker = "Siz", text = spoken, isUser = true, autoClearMs = 4500L)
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
            SadoAgentBus.setOrbMode(if (isVoicePaused) AgentOrbMode.PAUSED else AgentOrbMode.WAKE_STANDBY)
            scheduleListenCycle(1200L)
        }
    }

    private fun executeBackgroundVoiceCommand(utterance: String) {
        if (isVoicePaused) return
        SadoAgentBus.setOrbMode(AgentOrbMode.PROCESSING)
        SadoAgentBus.showSubtitle(speaker = "Siz", text = utterance, isUser = true, autoClearMs = 6000L)

        serviceScope.launch {
            try {
                val parsed = aiService.parseUzbekVoiceCommand(utterance)
                if (isVoicePaused) return@launch
                if (parsed.actionType == "CREATE_PLAN" || parsed.actionType == "ANALYZE_SCREEN") {
                    launchMainAppWithGemini(commandText = utterance)
                    SadoAgentBus.setOrbMode(if (isVoicePaused) AgentOrbMode.PAUSED else AgentOrbMode.WAKE_STANDBY)
                    scheduleListenCycle(3500L)
                    return@launch
                }

                if (parsed.actionType == "AI_CHAT") {
                    val replyBuilder = StringBuilder()
                    aiService.streamUzbekResponse(utterance).collect { partial ->
                        replyBuilder.clear()
                        replyBuilder.append(partial)
                        SadoAgentBus.showSubtitle(speaker = "Sado AI", text = partial, isUser = false, autoClearMs = 8000L)
                    }
                    if (isVoicePaused) return@launch
                    val finalReply = replyBuilder.toString().ifBlank { parsed.uzbekReply }
                    SadoAgentBus.setOrbMode(AgentOrbMode.SPEAKING)
                    SadoAgentBus.showSubtitle(speaker = "Sado AI", text = finalReply, isUser = false, autoClearMs = 6000L)
                    SadoTtsManager.speak(applicationContext, finalReply)
                } else {
                    val outcome = commandExecutor.execute(parsed)
                    val msg = outcome.statusMessage.ifBlank { parsed.uzbekReply }
                    SadoAgentBus.setOrbMode(AgentOrbMode.SPEAKING)
                    SadoAgentBus.showSubtitle(speaker = "Sado AI", text = msg, isUser = false, autoClearMs = 4500L)
                    SadoTtsManager.speak(applicationContext, msg)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Background command execution failed", e)
                SadoAgentBus.showSubtitle(
                    speaker = "Sado AI",
                    text = e.localizedMessage ?: "Xatolik yuz berdi",
                    isUser = false,
                    autoClearMs = 4000L
                )
            } finally {
                // Wait while TTS finishes speaking so passive recognizer doesn't cut off voice audio
                var waitedMs = 0L
                while (SadoTtsManager.isSpeaking.value && waitedMs < 10_000L && !isVoicePaused && !isStopping) {
                    delay(350L)
                    waitedMs += 350L
                }
                delay(700L)
                if (!isCapturingActiveCommand && !appMicBusy && !isVoicePaused) {
                    SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
                    scheduleListenCycle(500L)
                } else if (isVoicePaused) {
                    SadoAgentBus.setOrbMode(AgentOrbMode.PAUSED)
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
        SadoTtsManager.stop()
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        _isRunning.value = false
        SadoAgentBus.setOrbMode(if (SadoAgentBus.isVoicePaused.value) AgentOrbMode.PAUSED else AgentOrbMode.IDLE)
        SadoAgentBus.setRmsLevel(0f)
        SadoAgentBus.clearSubtitle()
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
