package com.example.system

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AgentOrbMode {
    IDLE,
    WAKE_STANDBY,
    LISTENING,
    PROCESSING,
    SPEAKING
}

object SadoAgentBus {
    private val _orbMode = MutableStateFlow(AgentOrbMode.IDLE)
    val orbMode: StateFlow<AgentOrbMode> = _orbMode.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private val _liveCaption = MutableStateFlow("")
    val liveCaption: StateFlow<String> = _liveCaption.asStateFlow()

    private val _floatingOrbEnabled = MutableStateFlow(true)
    val floatingOrbEnabled: StateFlow<Boolean> = _floatingOrbEnabled.asStateFlow()

    private val _appMicBusy = MutableStateFlow(false)
    val appMicBusy: StateFlow<Boolean> = _appMicBusy.asStateFlow()

    private val _geminiRevealEventId = MutableStateFlow(0L)
    val geminiRevealEventId: StateFlow<Long> = _geminiRevealEventId.asStateFlow()

    private val _wakeCommandRequest = MutableStateFlow<Pair<Long, Boolean>?>(null)
    val wakeCommandRequest: StateFlow<Pair<Long, Boolean>?> = _wakeCommandRequest.asStateFlow()

    private val _wakeWord = MutableStateFlow("sado")
    val wakeWord: StateFlow<String> = _wakeWord.asStateFlow()

    fun setOrbMode(mode: AgentOrbMode) {
        _orbMode.value = mode
    }

    fun setRmsLevel(level: Float) {
        _rmsLevel.value = level.coerceIn(0f, 1f)
    }

    fun setLiveCaption(text: String) {
        _liveCaption.value = text
    }

    fun setFloatingOrbEnabled(enabled: Boolean) {
        _floatingOrbEnabled.value = enabled
    }

    fun setWakeWord(word: String) {
        val cleaned = word.trim().lowercase()
        if (cleaned.isNotBlank()) {
            _wakeWord.value = cleaned
        }
    }

    fun setAppMicBusy(busy: Boolean) {
        _appMicBusy.value = busy
    }

    fun triggerGeminiReveal() {
        _geminiRevealEventId.value = System.currentTimeMillis()
    }

    fun requestServiceActiveListen(fromOverlayTap: Boolean) {
        _wakeCommandRequest.value = System.currentTimeMillis() to fromOverlayTap
    }

    fun clearServiceActiveListenRequest() {
        _wakeCommandRequest.value = null
    }
}
