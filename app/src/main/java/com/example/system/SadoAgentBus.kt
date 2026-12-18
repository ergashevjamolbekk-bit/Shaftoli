package com.example.system

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class AgentOrbMode {
    IDLE,
    WAKE_STANDBY,
    LISTENING,
    PROCESSING,
    SPEAKING,
    PAUSED
}

data class LiveSubtitle(
    val speaker: String,
    val text: String,
    val isUser: Boolean,
    val timestampMs: Long = System.currentTimeMillis()
)

object SadoAgentBus {
    private val busScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var subtitleClearJob: Job? = null

    private val _orbMode = MutableStateFlow(AgentOrbMode.IDLE)
    val orbMode: StateFlow<AgentOrbMode> = _orbMode.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private val _liveSubtitle = MutableStateFlow<LiveSubtitle?>(null)
    val liveSubtitle: StateFlow<LiveSubtitle?> = _liveSubtitle.asStateFlow()

    private val _liveSubtitlesEnabled = MutableStateFlow(true)
    val liveSubtitlesEnabled: StateFlow<Boolean> = _liveSubtitlesEnabled.asStateFlow()

    private val _floatingOrbEnabled = MutableStateFlow(true)
    val floatingOrbEnabled: StateFlow<Boolean> = _floatingOrbEnabled.asStateFlow()

    private val _orbTemporarilyHidden = MutableStateFlow(false)
    val orbTemporarilyHidden: StateFlow<Boolean> = _orbTemporarilyHidden.asStateFlow()

    private val _isVoicePaused = MutableStateFlow(false)
    val isVoicePaused: StateFlow<Boolean> = _isVoicePaused.asStateFlow()

    private val _appMicBusy = MutableStateFlow(false)
    val appMicBusy: StateFlow<Boolean> = _appMicBusy.asStateFlow()

    private val _geminiRevealEventId = MutableStateFlow(0L)
    val geminiRevealEventId: StateFlow<Long> = _geminiRevealEventId.asStateFlow()

    private val _stopActiveVoiceEventId = MutableStateFlow(0L)
    val stopActiveVoiceEventId: StateFlow<Long> = _stopActiveVoiceEventId.asStateFlow()

    private val _closeAppEventId = MutableStateFlow(0L)
    val closeAppEventId: StateFlow<Long> = _closeAppEventId.asStateFlow()

    private val _openVoiceStudioEventId = MutableStateFlow(0L)
    val openVoiceStudioEventId: StateFlow<Long> = _openVoiceStudioEventId.asStateFlow()

    private val _screenLensTranslateEventId = MutableStateFlow(0L)
    val screenLensTranslateEventId: StateFlow<Long> = _screenLensTranslateEventId.asStateFlow()

    private val _wakeCommandRequest = MutableStateFlow<Pair<Long, Boolean>?>(null)
    val wakeCommandRequest: StateFlow<Pair<Long, Boolean>?> = _wakeCommandRequest.asStateFlow()

    private val _wakeWord = MutableStateFlow("sado")
    val wakeWord: StateFlow<String> = _wakeWord.asStateFlow()

    // Owner Voice Match shared state (synced from SettingsDataStore)
    private val _onlyOwnerVoiceEnabled = MutableStateFlow(false)
    val onlyOwnerVoiceEnabled: StateFlow<Boolean> = _onlyOwnerVoiceEnabled.asStateFlow()

    private val _ownerVoiceEmbedding = MutableStateFlow<List<Float>>(emptyList())
    val ownerVoiceEmbedding: StateFlow<List<Float>> = _ownerVoiceEmbedding.asStateFlow()

    private val _ownerVoiceThreshold = MutableStateFlow(0.78f)
    val ownerVoiceThreshold: StateFlow<Float> = _ownerVoiceThreshold.asStateFlow()

    private val _lastVoiceMatchPercent = MutableStateFlow<Int?>(null)
    val lastVoiceMatchPercent: StateFlow<Int?> = _lastVoiceMatchPercent.asStateFlow()

    fun setOrbMode(mode: AgentOrbMode) {
        _orbMode.value = mode
    }

    fun setRmsLevel(level: Float) {
        _rmsLevel.value = level.coerceIn(0f, 1f)
    }

    fun showSubtitle(
        speaker: String,
        text: String,
        isUser: Boolean,
        autoClearMs: Long = 5200L
    ) {
        if (!_liveSubtitlesEnabled.value) return
        val cleaned = text.trim()
        if (cleaned.isBlank()) return
        subtitleClearJob?.cancel()
        _liveSubtitle.value = LiveSubtitle(
            speaker = speaker,
            text = cleaned,
            isUser = isUser
        )
        if (autoClearMs > 0L) {
            subtitleClearJob = busScope.launch {
                delay(autoClearMs)
                _liveSubtitle.value = null
            }
        }
    }

    fun clearSubtitle() {
        subtitleClearJob?.cancel()
        _liveSubtitle.value = null
    }

    fun setLiveSubtitlesEnabled(enabled: Boolean) {
        _liveSubtitlesEnabled.value = enabled
        if (!enabled) {
            clearSubtitle()
        }
    }

    fun setFloatingOrbEnabled(enabled: Boolean) {
        _floatingOrbEnabled.value = enabled
    }

    fun setOrbTemporarilyHidden(hidden: Boolean) {
        _orbTemporarilyHidden.value = hidden
    }

    fun setVoicePaused(paused: Boolean) {
        _isVoicePaused.value = paused
        if (paused) {
            _rmsLevel.value = 0f
            _orbMode.value = AgentOrbMode.PAUSED
            _stopActiveVoiceEventId.value = System.currentTimeMillis()
            SadoTtsManager.stop()
        } else {
            _orbMode.value = if (SadoWakeService.isRunning.value) {
                AgentOrbMode.WAKE_STANDBY
            } else {
                AgentOrbMode.IDLE
            }
        }
    }

    fun setWakeWord(word: String) {
        val cleaned = word.trim().lowercase()
        if (cleaned.isNotBlank()) {
            _wakeWord.value = cleaned
        }
    }

    fun updateOwnerVoiceConfig(
        onlyOwner: Boolean,
        embedding: List<Float>,
        threshold: Float
    ) {
        _onlyOwnerVoiceEnabled.value = onlyOwner && embedding.size >= 16
        _ownerVoiceEmbedding.value = embedding
        _ownerVoiceThreshold.value = threshold.coerceIn(0.62f, 0.90f)
    }

    fun verifySpeakerIfEnforced(samples: ShortArray): Pair<Boolean, Int?> {
        val ownerVec = _ownerVoiceEmbedding.value
        if (!_onlyOwnerVoiceEnabled.value || ownerVec.size < 16) {
            return true to null
        }
        val candidateVec = VoicePrintAnalyzer.computeEmbedding(samples)
        if (candidateVec.isEmpty()) {
            return false to 0
        }
        val similarity = VoicePrintAnalyzer.cosineSimilarity(ownerVec, candidateVec)
        val pct = (similarity * 100f).toInt().coerceIn(0, 100)
        _lastVoiceMatchPercent.value = pct
        return (similarity >= _ownerVoiceThreshold.value) to pct
    }

    fun setAppMicBusy(busy: Boolean) {
        _appMicBusy.value = busy
    }

    fun triggerGeminiReveal() {
        _geminiRevealEventId.value = System.currentTimeMillis()
    }

    fun requestStopActiveVoice() {
        _stopActiveVoiceEventId.value = System.currentTimeMillis()
    }

    fun requestOpenVoiceStudio() {
        _openVoiceStudioEventId.value = System.currentTimeMillis()
    }

    fun requestScreenLensTranslation() {
        _screenLensTranslateEventId.value = System.currentTimeMillis()
    }

    fun requestCloseApp() {
        _closeAppEventId.value = System.currentTimeMillis()
    }

    fun requestServiceActiveListen(fromOverlayTap: Boolean) {
        _isVoicePaused.value = false
        _wakeCommandRequest.value = System.currentTimeMillis() to fromOverlayTap
    }

    fun clearServiceActiveListenRequest() {
        _wakeCommandRequest.value = null
    }
}
