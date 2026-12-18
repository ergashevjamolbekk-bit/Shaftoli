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
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.ai.SadoAiService
import com.example.core.SettingsDataStore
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val TAG = "SadoWakeService"
private const val CHANNEL_ID = "sado_wake_channel"
private const val NOTIFICATION_ID = 9001

class SadoWakeService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val aiService by lazy { SadoAiService() }
    private val commandExecutor by lazy { DeviceCommandExecutor(applicationContext) }
    private val uiAgentExecutor by lazy {
        SadoUiAgentExecutor(applicationContext, aiService, commandExecutor)
    }
    private val settingsDataStore by lazy { SettingsDataStore(applicationContext) }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLoopJob: Job? = null
    private var activeCaptureJob: Job? = null

    private var wakeWord = "sado"
    private var isStopping = false
    private var isCapturingActiveCommand = false
    private var appMicBusy = false
    private var isVoicePaused = false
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
        observeSettingsAndBus()
    }

    private fun observeSettingsAndBus() {
        serviceScope.launch {
            settingsDataStore.preferencesFlow.collectLatest { prefs ->
                wakeWord = prefs.wakeWord
                SadoAgentBus.updateOwnerVoiceConfig(
                    onlyOwner = prefs.onlyOwnerVoiceEnabled,
                    embedding = prefs.ownerVoiceEmbedding,
                    threshold = prefs.ownerVoiceThreshold
                )
                SadoTtsManager.updateVoicePreferences(
                    profile = prefs.aiVoiceProfile,
                    localeTag = prefs.ttsLocaleTag,
                    geminiHdVoice = prefs.geminiHdVoiceEnabled
                )
            }
        }
        serviceScope.launch {
            SadoAgentBus.appMicBusy.collectLatest { busy ->
                appMicBusy = busy
                if (busy) {
                    wakeLoopJob?.cancel()
                    wakeLoopJob = null
                } else if (_isRunning.value && !isStopping && !isCapturingActiveCommand && !isVoicePaused) {
                    ensureWakeLoopRunning()
                }
            }
        }
        serviceScope.launch {
            SadoAgentBus.isVoicePaused.collectLatest { paused ->
                isVoicePaused = paused
                if (paused) {
                    isCapturingActiveCommand = false
                    activeCaptureJob?.cancel()
                    wakeLoopJob?.cancel()
                    wakeLoopJob = null
                    SadoTtsManager.stop()
                    SadoAgentBus.setOrbMode(AgentOrbMode.PAUSED)
                } else if (_isRunning.value && !isStopping && !appMicBusy && !isCapturingActiveCommand) {
                    SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
                    ensureWakeLoopRunning()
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
                ensureWakeLoopRunning()
            }
        }
        return START_NOT_STICKY
    }

    private fun ensureWakeLoopRunning() {
        if (isStopping || appMicBusy || isCapturingActiveCommand || isVoicePaused) return
        if (wakeLoopJob?.isActive == true) return

        wakeLoopJob = serviceScope.launch {
            while (isActive && !isStopping && !isVoicePaused) {
                if (appMicBusy || isCapturingActiveCommand || SadoTtsManager.isSpeaking.value || SadoAgentBus.isAgentRunning.value) {
                    delay(350L)
                    continue
                }

                SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)

                val clip = SadoAudioCaptureManager.captureWakeBurst(
                    shouldAbort = {
                        isStopping || appMicBusy || isCapturingActiveCommand || isVoicePaused || SadoTtsManager.isSpeaking.value
                    },
                    onRms = { level ->
                        if (!appMicBusy && !isCapturingActiveCommand && !isVoicePaused) {
                            SadoAgentBus.setRmsLevel(level)
                        }
                    }
                )

                if (clip == null || !clip.hadSpeech) {
                    delay(180L)
                    continue
                }

                if (isVoicePaused || appMicBusy || isCapturingActiveCommand) {
                    continue
                }

                // Local on-device Voice Match check BEFORE any network call!
                val (speakerOk, matchPct) = SadoAgentBus.verifySpeakerIfEnforced(clip.pcmSamples)
                if (!speakerOk) {
                    Log.d(TAG, "Wake burst rejected by Voice Match (${matchPct ?: 0}%)")
                    delay(250L)
                    continue
                }

                try {
                    val detection = aiService.detectWakeAndCommandInAudio(clip.wavBytes, wakeWord)
                    if (detection.wakeDetected && !isVoicePaused) {
                        onWakeDetectedFromAudio(
                            transcript = detection.transcript,
                            commandText = detection.commandText,
                            directIntent = detection.directIntent
                        )
                        delay(500L)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "Wake audio detection error: ${t.message}")
                    delay(1_200L)
                }
            }
        }
    }

    private fun onWakeDetectedFromAudio(
        transcript: String,
        commandText: String,
        directIntent: ParsedDeviceIntent? = null
    ) {
        if (isVoicePaused) return
        val now = System.currentTimeMillis()
        if (now < wakeTriggerCooldownUntil) return
        wakeTriggerCooldownUntil = now + 1_600L
        _lastWakeTimestamp.value = now

        playActivationChime()
        SadoAgentBus.triggerGeminiReveal()

        if (transcript.isNotBlank()) {
            SadoAgentBus.showSubtitle("Siz", transcript, isUser = true, autoClearMs = 4800L)
        }

        if (commandText.length >= 3) {
            executeBackgroundVoiceCommand(commandText, directIntent)
        } else if (SadoAgentBus.mainAppInForeground.value) {
            launchMainAppWithGemini(commandText = null)
        } else {
            startActiveCommandCapture(playChime = false)
        }
    }

    private fun startActiveCommandCapture(playChime: Boolean = true) {
        if (isStopping || appMicBusy || isVoicePaused) return
        activeCaptureJob?.cancel()
        SadoAudioCaptureManager.requestPreemptWake()
        wakeLoopJob?.cancel()
        wakeLoopJob = null

        isCapturingActiveCommand = true
        SadoTtsManager.stop()
        if (playChime) {
            playActivationChime()
        }

        SadoAgentBus.triggerGeminiReveal()

        activeCaptureJob = serviceScope.launch {
            try {
                // Let short activation chime finish cleanly before opening mic
                delay(if (playChime) 95L else 40L)
                var firstTurn = true

                while (isActive && !isStopping && !isVoicePaused && !appMicBusy) {
                    SadoAgentBus.setOrbMode(AgentOrbMode.LISTENING)
                    SadoAgentBus.showSubtitle(
                        "Sado AI",
                        if (firstTurn) "Eshitaman, gapiring..." else "Davom eting, tinglayapman...",
                        isUser = false,
                        autoClearMs = 9500L
                    )
                    firstTurn = false

                    val clip = SadoAudioCaptureManager.captureActiveSpeech(
                        maxDurationMs = 11_000L,
                        silenceAutoStopMs = 400L,
                        noSpeechTimeoutMs = 10_000L,
                        shouldStop = { isStopping || isVoicePaused || appMicBusy },
                        onRms = { level -> SadoAgentBus.setRmsLevel(level) }
                    )

                    SadoAgentBus.setRmsLevel(0f)
                    if (isStopping || isVoicePaused || appMicBusy) break

                    if (!clip.hadSpeech) {
                        val msg = if (clip.timedOutNoSpeech) {
                            "10 soniya gapirilmadi — diktafon pauzada. «$wakeWord» deb chaqiring"
                        } else {
                            "Ovoz eshitilmadi"
                        }
                        SadoAgentBus.showSubtitle("Sado AI", msg, isUser = false, autoClearMs = 3400L)
                        break
                    }

                    val (speakerOk, matchPct) = SadoAgentBus.verifySpeakerIfEnforced(clip.pcmSamples)
                    if (!speakerOk) {
                        SadoAgentBus.showSubtitle(
                            "Sado AI",
                            "Ovoz mos kelmadi (${matchPct ?: 0}%) — rad etildi",
                            isUser = false,
                            autoClearMs = 2600L
                        )
                        delay(180L)
                        continue
                    }

                    SadoAgentBus.setOrbMode(AgentOrbMode.PROCESSING)
                    val result = aiService.transcribeAndParseVoiceAudio(clip.wavBytes)
                    if (result.transcript.isBlank()) {
                        SadoAgentBus.showSubtitle("Sado AI", "Tushunarsiz bo'ldi, qaytadan ayting...", isUser = false, autoClearMs = 2200L)
                        delay(160L)
                        continue
                    }

                    SadoAgentBus.showSubtitle("Siz", result.transcript, isUser = true, autoClearMs = 5200L)
                    val keepActiveLoop = executeBackgroundParsedIntent(result.transcript, result.intent)
                    if (!keepActiveLoop) break
                    delay(180L)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "Active command capture failed", t)
                SadoAgentBus.showSubtitle("Sado AI", t.localizedMessage ?: "Xatolik", isUser = false, autoClearMs = 3000L)
            } finally {
                SadoAudioCaptureManager.clearPreemptWake()
                isCapturingActiveCommand = false
                SadoAgentBus.setRmsLevel(0f)
                delay(160L)
                if (!isStopping && !appMicBusy && !isVoicePaused) {
                    SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
                    ensureWakeLoopRunning()
                } else if (isVoicePaused) {
                    SadoAgentBus.setOrbMode(AgentOrbMode.PAUSED)
                }
            }
        }
    }

    private fun executeBackgroundVoiceCommand(
        utterance: String,
        preParsedIntent: ParsedDeviceIntent? = null
    ) {
        if (isVoicePaused) return
        activeCaptureJob?.cancel()
        SadoAudioCaptureManager.requestPreemptWake()
        wakeLoopJob?.cancel()
        wakeLoopJob = null
        isCapturingActiveCommand = true

        SadoAgentBus.setOrbMode(AgentOrbMode.PROCESSING)
        SadoAgentBus.showSubtitle("Siz", utterance, isUser = true, autoClearMs = 6000L)

        activeCaptureJob = serviceScope.launch {
            var keepFollowUp = false
            try {
                val parsed = preParsedIntent ?: aiService.parseUzbekVoiceCommand(utterance)
                if (!isVoicePaused) {
                    keepFollowUp = executeBackgroundParsedIntent(utterance, parsed)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "Background command execution failed", t)
                SadoAgentBus.showSubtitle("Sado AI", t.localizedMessage ?: "Xatolik yuz berdi", isUser = false, autoClearMs = 4000L)
            } finally {
                SadoAudioCaptureManager.clearPreemptWake()
                isCapturingActiveCommand = false
                SadoAgentBus.setRmsLevel(0f)
                if (keepFollowUp && !isStopping && !appMicBusy && !isVoicePaused && !SadoAgentBus.mainAppInForeground.value) {
                    delay(180L)
                    startActiveCommandCapture(playChime = false)
                } else if (!isStopping && !appMicBusy && !isVoicePaused) {
                    SadoAgentBus.setOrbMode(AgentOrbMode.WAKE_STANDBY)
                    ensureWakeLoopRunning()
                } else if (isVoicePaused) {
                    SadoAgentBus.setOrbMode(AgentOrbMode.PAUSED)
                }
            }
        }
    }

    /**
     * Returns true if active follow-up voice listening should continue immediately after this command.
     */
    private suspend fun executeBackgroundParsedIntent(utterance: String, parsed: ParsedDeviceIntent): Boolean {
        if (isVoicePaused) return false
        if (parsed.actionType == "ANALYZE_SCREEN" && SadoAccessibilityService.isConnected.value) {
            SadoAgentBus.requestScreenLensTranslation()
            return false
        }
        if (parsed.actionType == "DESCRIBE_SCREEN") {
            val outcome = uiAgentExecutor.describeActiveScreen(parsed.target.ifBlank { utterance })
            val msg = outcome.statusMessage
            SadoAgentBus.setOrbMode(AgentOrbMode.SPEAKING)
            SadoAgentBus.showSubtitle("Sado AI", msg, isUser = false, autoClearMs = 7000L)
            SadoTtsManager.speakAndAwait(applicationContext, msg)
            return true
        }
        if (parsed.actionType == "UI_AGENT_TASK") {
            val outcome = uiAgentExecutor.runAutonomousTask(
                goal = parsed.messageBody.ifBlank { utterance },
                appHint = parsed.target
            )
            val msg = outcome.statusMessage.ifBlank { parsed.uzbekReply }
            SadoAgentBus.setOrbMode(AgentOrbMode.SPEAKING)
            SadoAgentBus.showSubtitle("Sado AI", msg, isUser = false, autoClearMs = 6000L)
            SadoTtsManager.speakAndAwait(applicationContext, msg)
            return true
        }
        if (parsed.actionType == "CREATE_PLAN" || parsed.actionType == "ANALYZE_SCREEN") {
            launchMainAppWithGemini(commandText = utterance)
            return false
        }

        if (parsed.actionType == "AI_CHAT") {
            val finalReply = if (parsed.uzbekReply.isNotBlank()) {
                parsed.uzbekReply.trim()
            } else {
                val replyBuilder = StringBuilder()
                aiService.streamUzbekResponse(utterance).collect { partial ->
                    replyBuilder.clear()
                    replyBuilder.append(partial)
                    SadoAgentBus.showSubtitle("Sado AI", partial, isUser = false, autoClearMs = 8000L)
                }
                replyBuilder.toString().ifBlank { "Tushundim." }
            }
            if (isVoicePaused) return false
            SadoAgentBus.setOrbMode(AgentOrbMode.SPEAKING)
            SadoAgentBus.showSubtitle("Sado AI", finalReply, isUser = false, autoClearMs = 6500L)
            SadoTtsManager.speakAndAwait(applicationContext, finalReply)
            return true
        } else {
            val outcome = commandExecutor.execute(parsed)
            val msg = outcome.statusMessage.ifBlank { parsed.uzbekReply }
            SadoAgentBus.setOrbMode(AgentOrbMode.SPEAKING)
            SadoAgentBus.showSubtitle("Sado AI", msg, isUser = false, autoClearMs = 4500L)
            SadoTtsManager.speakAndAwait(applicationContext, msg)
            return true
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
    }

    private fun playActivationChime() {
        try {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 48)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 75)
            serviceScope.launch {
                delay(180L)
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
            .setContentText("«${wakeWord.replaceFirstChar { it.uppercase() }}» chaqiruvini orqa fonda tinglamoqda")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "To'xtatish", stopIntent)
            .build()
    }

    override fun onDestroy() {
        isStopping = true
        wakeLoopJob?.cancel()
        activeCaptureJob?.cancel()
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
