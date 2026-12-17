package com.example.system

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "SadoWakeService"
private const val CHANNEL_ID = "sado_wake_channel"
private const val NOTIFICATION_ID = 9001

class SadoWakeService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wakeWord = "sado"
    private var isStopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SadoAI::WakeWordLock").apply {
            setReferenceCounted(false)
            acquire(60 * 60 * 1000L)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val customWord = intent?.getStringExtra(EXTRA_WAKE_WORD)?.trim()?.lowercase()
        if (!customWord.isNullOrBlank()) {
            wakeWord = customWord
        }

        val notification = buildNotification()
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

        _isRunning.value = true
        scheduleListenCycle(delayMs = 300L)
        return START_STICKY
    }

    private fun scheduleListenCycle(delayMs: Long) {
        if (isStopping) return
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({ startPassiveListen() }, delayMs)
    }

    private fun startPassiveListen() {
        if (isStopping || !SpeechRecognizer.isRecognitionAvailable(this)) return
        try {
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(applicationContext).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        val backoff = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1200L else 600L
                        scheduleListenCycle(backoff)
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val detected = matches.firstOrNull { phrase ->
                            val normalized = phrase.lowercase()
                            normalized.contains(wakeWord) || normalized.contains("salom sado")
                        }
                        if (detected != null) {
                            onWakeWordDetected(detected)
                        } else {
                            scheduleListenCycle(350L)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val detected = matches.firstOrNull { phrase ->
                            val normalized = phrase.lowercase()
                            normalized.contains(wakeWord) || normalized.contains("salom sado")
                        }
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
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 2)
            }
            speechRecognizer?.startListening(recognizerIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Passive wake loop retry", e)
            scheduleListenCycle(1500L)
        }
    }

    private fun onWakeWordDetected(phrase: String) {
        _lastWakeTimestamp.value = System.currentTimeMillis()
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {
        }
        val stripped = phrase
            .replace(wakeWord, "", ignoreCase = true)
            .replace("salom", "", ignoreCase = true)
            .trim()

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_VOICE_COMMAND
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_START_VOICE_LISTENING, stripped.isBlank())
            if (stripped.isNotBlank()) {
                putExtra(MainActivity.EXTRA_WAKE_COMMAND_TEXT, stripped)
            }
        }
        startActivity(launchIntent)
        scheduleListenCycle(4500L)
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
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.wake_notification_title))
            .setContentText("«${wakeWord.replaceFirstChar { it.uppercase() }}» chaqiruv so'zini tinglamoqda")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "To'xtatish", stopIntent)
            .build()
    }

    override fun onDestroy() {
        isStopping = true
        mainHandler.removeCallbacksAndMessages(null)
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        _isRunning.value = false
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
            val intent = Intent(context, SadoWakeService::class.java).apply {
                putExtra(EXTRA_WAKE_WORD, wakeWord)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SadoWakeService::class.java))
        }
    }
}
