package com.example.ui

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.CopilotMode
import com.example.ai.SadoAiService
import com.example.core.AiVoiceProfile
import com.example.core.SadoPreferences
import com.example.core.SettingsDataStore
import com.example.data.CommandLog
import com.example.data.DailyPlanItem
import com.example.data.PlanCategory
import com.example.data.PlanPriority
import com.example.data.SadoFirestoreRepository
import com.example.system.AgentOrbMode
import com.example.system.DeviceCommandExecutor
import com.example.system.SadoAccessibilityService
import com.example.system.SadoAgentBus
import com.example.system.SadoTtsManager
import com.example.system.SadoVoiceEngine
import com.example.system.SadoWakeService
import com.example.ui.theme.ThemeMode
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "SadoViewModel"

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

data class VoiceUiState(
    val lastUserPrompt: String = "",
    val aiReplyText: String = "",
    val actionStatusBadge: String = "",
    val actionExecuted: Boolean = false,
    val requiresAccessibility: Boolean = false,
    val isProcessing: Boolean = false,
    val errorMessage: String? = null,
    val pendingTabNavigation: String? = null
)

data class PlannerUiState(
    val isGenerating: Boolean = false,
    val agentSummary: String = "",
    val errorMessage: String? = null
)

data class CopilotUiState(
    val mode: CopilotMode = CopilotMode.TRANSLATE,
    val inputText: String = "",
    val selectedBitmap: Bitmap? = null,
    val streamingResult: String = "",
    val isAnalyzing: Boolean = false,
    val errorMessage: String? = null
)

class SadoViewModel(
    private val repository: SadoFirestoreRepository,
    private val aiService: SadoAiService,
    val commandExecutor: DeviceCommandExecutor,
    val voiceEngine: SadoVoiceEngine,
    private val settingsDataStore: SettingsDataStore,
    private val currentUserId: String
) : ViewModel() {

    val preferences: StateFlow<SadoPreferences> = settingsDataStore.preferencesFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000L),
            initialValue = SadoPreferences()
        )

    val dailyPlansState: StateFlow<UiState<List<DailyPlanItem>>> =
        repository.observeDailyPlans(currentUserId)
            .map<List<DailyPlanItem>, UiState<List<DailyPlanItem>>> { UiState.Success(it) }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                val rootError = firestoreError ?: error
                Log.w(TAG, "Error observing daily plans", rootError)
                emit(UiState.Error(rootError.localizedMessage ?: "Kunlik rejalarni yuklab bo'lmadi."))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000L),
                initialValue = UiState.Loading
            )

    val commandLogsState: StateFlow<UiState<List<CommandLog>>> =
        repository.observeCommandLogs(currentUserId)
            .map<List<CommandLog>, UiState<List<CommandLog>>> { UiState.Success(it) }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                val rootError = firestoreError ?: error
                Log.w(TAG, "Error observing command logs", rootError)
                emit(UiState.Error(rootError.localizedMessage ?: "Buyruqlar tarixini yuklab bo'lmadi."))
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000L),
                initialValue = UiState.Loading
            )

    private val _voiceState = MutableStateFlow(VoiceUiState())
    val voiceState: StateFlow<VoiceUiState> = _voiceState.asStateFlow()

    private val _plannerState = MutableStateFlow(PlannerUiState())
    val plannerState: StateFlow<PlannerUiState> = _plannerState.asStateFlow()

    private val _copilotState = MutableStateFlow(CopilotUiState())
    val copilotState: StateFlow<CopilotUiState> = _copilotState.asStateFlow()

    init {
        viewModelScope.launch {
            settingsDataStore.preferencesFlow.collect { prefs ->
                SadoAgentBus.setFloatingOrbEnabled(prefs.floatingOrbEnabled)
                SadoAgentBus.setWakeWord(prefs.wakeWord)
                SadoAgentBus.setLiveSubtitlesEnabled(prefs.liveSubtitlesEnabled)
                SadoTtsManager.updateVoicePreferences(prefs.aiVoiceProfile, prefs.ttsLocaleTag)
            }
        }
        viewModelScope.launch {
            SadoAgentBus.stopActiveVoiceEventId.collect { eventId ->
                if (eventId > 0L) {
                    voiceEngine.stopListening()
                    voiceEngine.stopSpeaking()
                }
            }
        }
    }

    fun startVoiceCommandListening() {
        SadoAgentBus.setVoicePaused(false)
        voiceEngine.startListening { spokenText ->
            submitVoiceOrTextCommand(spokenText)
        }
    }

    fun stopVoiceListening() {
        voiceEngine.stopListening()
    }

    fun toggleVoicePause() {
        val nextPaused = !SadoAgentBus.isVoicePaused.value
        SadoAgentBus.setVoicePaused(nextPaused)
        if (nextPaused) {
            voiceEngine.stopListening()
            voiceEngine.stopSpeaking()
            SadoAgentBus.showSubtitle(
                speaker = "Sado AI",
                text = "Pauza — ovozli tinglash va suhbat to'xtatildi",
                isUser = false,
                autoClearMs = 2600L
            )
        } else {
            SadoAgentBus.showSubtitle(
                speaker = "Sado AI",
                text = "Suhbat davom ettirildi",
                isUser = false,
                autoClearMs = 2000L
            )
        }
    }

    fun consumePendingTabNavigation() {
        _voiceState.update { it.copy(pendingTabNavigation = null) }
    }

    fun openScreenTranslationFromOverlay(capturedText: String) {
        _copilotState.update {
            it.copy(
                mode = CopilotMode.TRANSLATE,
                inputText = capturedText.ifBlank { it.inputText },
                errorMessage = null
            )
        }
        _voiceState.update { it.copy(pendingTabNavigation = "copilot") }
        if (capturedText.isNotBlank()) {
            runCopilotAnalysis()
        }
    }

    fun submitVoiceOrTextCommand(rawText: String) {
        val utterance = rawText.trim()
        if (utterance.isEmpty()) return

        SadoAgentBus.setVoicePaused(false)
        SadoAgentBus.showSubtitle(speaker = "Siz", text = utterance, isUser = true, autoClearMs = 6000L)

        viewModelScope.launch {
            SadoAgentBus.setOrbMode(AgentOrbMode.PROCESSING)
            _voiceState.update {
                it.copy(
                    lastUserPrompt = utterance,
                    aiReplyText = "",
                    actionStatusBadge = "",
                    requiresAccessibility = false,
                    isProcessing = true,
                    errorMessage = null
                )
            }
            try {
                val parsed = aiService.parseUzbekVoiceCommand(utterance)
                when (parsed.actionType) {
                    "CREATE_PLAN" -> {
                        val goal = parsed.target.ifBlank { utterance }
                        _voiceState.update {
                            it.copy(
                                isProcessing = false,
                                aiReplyText = "AI Agent siz uchun kunlik reja tuzmoqda...",
                                actionStatusBadge = "Kunlik Reja Agent",
                                actionExecuted = true,
                                pendingTabNavigation = "planner"
                            )
                        }
                        SadoAgentBus.showSubtitle("Sado AI", "Kunlik reja tuzilmoqda...", isUser = false, autoClearMs = 4000L)
                        generateDailyPlanFromAgent(goal)
                        repository.logCommand(
                            currentUserId,
                            utterance,
                            "CREATE_PLAN",
                            "Kunlik reja tuzish ishga tushirildi.",
                            true
                        )
                    }

                    "ANALYZE_SCREEN" -> {
                        val captured = SadoAccessibilityService.instance?.captureCurrentScreenText().orEmpty()
                        _copilotState.update {
                            it.copy(
                                mode = CopilotMode.TRANSLATE,
                                inputText = captured.ifBlank { utterance }
                            )
                        }
                        _voiceState.update {
                            it.copy(
                                isProcessing = false,
                                aiReplyText = if (captured.isNotBlank()) {
                                    "Ekran matni olindi va Ekran AI ga uzatildi."
                                } else {
                                    "Ekran AI bo'limi ochildi. Joriy ekranni o'qish uchun Boshqaruv xizmatini yoqing yoki skrinshot tanlang."
                                },
                                actionStatusBadge = "Ekran AI",
                                actionExecuted = captured.isNotBlank(),
                                requiresAccessibility = captured.isBlank() && SadoAccessibilityService.instance == null,
                                pendingTabNavigation = "copilot"
                            )
                        }
                        if (captured.isNotBlank()) {
                            runCopilotAnalysis()
                        }
                        repository.logCommand(
                            currentUserId,
                            utterance,
                            "ANALYZE_SCREEN",
                            _voiceState.value.aiReplyText,
                            captured.isNotBlank()
                        )
                    }

                    "AI_CHAT" -> {
                        val replyBuilder = StringBuilder()
                        aiService.streamUzbekResponse(utterance).collect { partial ->
                            replyBuilder.clear()
                            replyBuilder.append(partial)
                            _voiceState.update {
                                it.copy(
                                    isProcessing = false,
                                    aiReplyText = partial,
                                    actionStatusBadge = "Sado AI Javob",
                                    actionExecuted = true
                                )
                            }
                            SadoAgentBus.showSubtitle("Sado AI", partial, isUser = false, autoClearMs = 7500L)
                        }
                        val finalReply = replyBuilder.toString().ifBlank { parsed.uzbekReply }
                        _voiceState.update {
                            it.copy(isProcessing = false, aiReplyText = finalReply)
                        }
                        SadoAgentBus.showSubtitle("Sado AI", finalReply, isUser = false, autoClearMs = 6500L)
                        if (preferences.value.ttsEnabled && !SadoAgentBus.isVoicePaused.value) {
                            voiceEngine.speak(finalReply)
                        }
                        repository.logCommand(
                            currentUserId,
                            utterance,
                            "AI_CHAT",
                            finalReply,
                            true
                        )
                    }

                    else -> {
                        val outcome = commandExecutor.execute(parsed)
                        val reply = outcome.statusMessage.ifBlank { parsed.uzbekReply }
                        _voiceState.update {
                            it.copy(
                                isProcessing = false,
                                aiReplyText = reply,
                                actionStatusBadge = parsed.actionType,
                                actionExecuted = outcome.executed,
                                requiresAccessibility = outcome.requiresAccessibility
                            )
                        }
                        SadoAgentBus.showSubtitle("Sado AI", reply, isUser = false, autoClearMs = 5000L)
                        if (preferences.value.ttsEnabled && !SadoAgentBus.isVoicePaused.value) {
                            voiceEngine.speak(reply)
                        }
                        repository.logCommand(
                            currentUserId,
                            utterance,
                            parsed.actionType,
                            reply,
                            outcome.executed
                        )
                    }
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Voice command timed out", e)
                _voiceState.update {
                    it.copy(
                        isProcessing = false,
                        errorMessage = "So'rov vaqti tugadi. Internet aloqasini tekshirib qayta urinib ko'ring."
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Voice command failed", e)
                _voiceState.update {
                    it.copy(
                        isProcessing = false,
                        errorMessage = e.localizedMessage ?: "AI buyruqni qayta ishlay olmadi."
                    )
                }
            } finally {
                if (!voiceEngine.isListening.value && !voiceEngine.isSpeaking.value) {
                    SadoAgentBus.setOrbMode(
                        when {
                            SadoAgentBus.isVoicePaused.value -> AgentOrbMode.PAUSED
                            SadoWakeService.isRunning.value -> AgentOrbMode.WAKE_STANDBY
                            else -> AgentOrbMode.IDLE
                        }
                    )
                }
            }
        }
    }

    fun generateDailyPlanFromAgent(goalPrompt: String) {
        val cleaned = goalPrompt.trim()
        if (cleaned.isEmpty()) return

        viewModelScope.launch {
            _plannerState.update { it.copy(isGenerating = true, errorMessage = null) }
            try {
                val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                val response = aiService.generateDailyPlan(cleaned, currentUserId, today)
                val saveResult = repository.addDailyPlanItems(currentUserId, response.tasks)
                saveResult.fold(
                    onSuccess = {
                        _plannerState.update {
                            it.copy(
                                isGenerating = false,
                                agentSummary = response.agentSummary,
                                errorMessage = null
                            )
                        }
                        SadoAgentBus.showSubtitle("Sado AI", response.agentSummary, isUser = false, autoClearMs = 5500L)
                        if (preferences.value.ttsEnabled && !SadoAgentBus.isVoicePaused.value) {
                            voiceEngine.speak(response.agentSummary)
                        }
                    },
                    onFailure = { err ->
                        _plannerState.update {
                            it.copy(
                                isGenerating = false,
                                errorMessage = err.localizedMessage ?: "Rejani saqlashda xatolik."
                            )
                        }
                    }
                )
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Plan generation timed out", e)
                _plannerState.update {
                    it.copy(isGenerating = false, errorMessage = "Reja tuzish vaqti tugadi.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Plan generation failed", e)
                _plannerState.update {
                    it.copy(
                        isGenerating = false,
                        errorMessage = e.localizedMessage ?: "Kunlik reja tuzib bo'lmadi."
                    )
                }
            }
        }
    }

    fun addManualPlanItem(
        title: String,
        timeSlot: String,
        durationMinutes: Long,
        category: PlanCategory,
        priority: PlanPriority,
        notes: String
    ) {
        viewModelScope.launch {
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val item = DailyPlanItem(
                userId = currentUserId,
                title = title,
                timeSlot = timeSlot,
                durationMinutes = durationMinutes,
                category = category.name,
                priority = priority.name,
                notes = notes,
                completed = false,
                planDate = today
            )
            repository.addDailyPlanItems(currentUserId, listOf(item))
                .onFailure { err ->
                    _plannerState.update {
                        it.copy(errorMessage = err.localizedMessage ?: "Vazifa qo'shilmadi.")
                    }
                }
        }
    }

    fun togglePlanCompletion(item: DailyPlanItem) {
        viewModelScope.launch {
            repository.togglePlanCompletion(currentUserId, item.id, !item.completed)
                .onFailure { err ->
                    _plannerState.update {
                        it.copy(errorMessage = err.localizedMessage ?: "Holat yangilanmadi.")
                    }
                }
        }
    }

    fun deletePlanItem(planId: String) {
        viewModelScope.launch {
            repository.deletePlan(currentUserId, planId)
                .onFailure { err ->
                    _plannerState.update {
                        it.copy(errorMessage = err.localizedMessage ?: "O'chirishda xatolik.")
                    }
                }
        }
    }

    fun deleteCommandLog(logId: String) {
        viewModelScope.launch {
            repository.deleteCommandLog(currentUserId, logId)
        }
    }

    fun updateCopilotMode(mode: CopilotMode) {
        _copilotState.update { it.copy(mode = mode, errorMessage = null) }
    }

    fun updateCopilotText(text: String) {
        _copilotState.update { it.copy(inputText = text, errorMessage = null) }
    }

    fun updateCopilotBitmap(bitmap: Bitmap?) {
        _copilotState.update { it.copy(selectedBitmap = bitmap, errorMessage = null) }
    }

    fun captureLiveScreenTextForCopilot(): Boolean {
        val service = SadoAccessibilityService.instance ?: return false
        val captured = service.captureCurrentScreenText()
        if (captured.isNotBlank()) {
            _copilotState.update { it.copy(inputText = captured, errorMessage = null) }
            return true
        }
        return false
    }

    fun runCopilotAnalysis() {
        val state = _copilotState.value
        if (state.inputText.isBlank() && state.selectedBitmap == null) {
            _copilotState.update {
                it.copy(errorMessage = "Tahlil qilish uchun matn kiriting yoki skrinshot tanlang.")
            }
            return
        }
        viewModelScope.launch {
            _copilotState.update {
                it.copy(isAnalyzing = true, streamingResult = "", errorMessage = null)
            }
            try {
                var finalOutput = ""
                aiService.streamScreenOrMessageAnalysis(
                    mode = state.mode,
                    textInput = state.inputText,
                    screenshotBitmap = state.selectedBitmap
                ).collect { accumulated ->
                    finalOutput = accumulated
                    _copilotState.update {
                        it.copy(isAnalyzing = false, streamingResult = accumulated)
                    }
                    SadoAgentBus.showSubtitle("Sado AI", accumulated.take(200), isUser = false, autoClearMs = 7000L)
                }
                if (preferences.value.ttsEnabled && finalOutput.isNotBlank() && !SadoAgentBus.isVoicePaused.value) {
                    voiceEngine.speak(finalOutput.take(350))
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "Copilot analysis timed out", e)
                _copilotState.update {
                    it.copy(isAnalyzing = false, errorMessage = "Tahlil vaqti tugadi. Qayta urinib ko'ring.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Copilot analysis failed", e)
                _copilotState.update {
                    it.copy(
                        isAnalyzing = false,
                        errorMessage = e.localizedMessage ?: "AI tahlilda xatolik yuz berdi."
                    )
                }
            }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settingsDataStore.setThemeMode(mode) }
    }

    fun setWakeWord(word: String) {
        viewModelScope.launch { settingsDataStore.setWakeWord(word) }
    }

    fun setTtsEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsDataStore.setTtsEnabled(enabled) }
        if (!enabled) voiceEngine.stopSpeaking()
    }

    fun setWakeServiceEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsDataStore.setWakeServiceEnabled(enabled) }
    }

    fun setFloatingOrbEnabled(enabled: Boolean) {
        SadoAgentBus.setFloatingOrbEnabled(enabled)
        viewModelScope.launch { settingsDataStore.setFloatingOrbEnabled(enabled) }
    }

    fun setLiveSubtitlesEnabled(enabled: Boolean) {
        SadoAgentBus.setLiveSubtitlesEnabled(enabled)
        viewModelScope.launch { settingsDataStore.setLiveSubtitlesEnabled(enabled) }
    }

    fun setAiVoiceProfile(profile: AiVoiceProfile, context: Context? = null) {
        SadoTtsManager.updateVoicePreferences(profile, preferences.value.ttsLocaleTag)
        viewModelScope.launch { settingsDataStore.setAiVoiceProfile(profile) }
        if (context != null) {
            SadoTtsManager.speakSample(context, profile, preferences.value.ttsLocaleTag)
        }
    }

    fun setTtsLocaleTag(tag: String, context: Context? = null) {
        SadoTtsManager.updateVoicePreferences(preferences.value.aiVoiceProfile, tag)
        viewModelScope.launch { settingsDataStore.setTtsLocaleTag(tag) }
        if (context != null) {
            SadoTtsManager.speakSample(context, preferences.value.aiVoiceProfile, tag)
        }
    }

    fun testAiVoice(context: Context) {
        SadoTtsManager.speakSample(context, preferences.value.aiVoiceProfile, preferences.value.ttsLocaleTag)
    }

    override fun onCleared() {
        voiceEngine.release()
        super.onCleared()
    }
}
