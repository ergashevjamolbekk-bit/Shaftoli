package com.example.ui

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.AudioCommandResult
import com.example.ai.CopilotMode
import com.example.ai.LensTranslationPatch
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
import com.example.system.ParsedDeviceIntent
import com.example.system.SadoAccessibilityService
import com.example.system.SadoAgentBus
import com.example.system.SadoTtsManager
import com.example.system.SadoUiAgentExecutor
import com.example.system.SadoVoiceEngine
import com.example.system.SadoWakeService
import com.example.system.VoicePrintAnalyzer
import com.example.ui.theme.ThemeMode
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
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
    val lensPatches: List<LensTranslationPatch> = emptyList(),
    val showLensOverlayOnImage: Boolean = false,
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

    private val uiAgentExecutor by lazy {
        SadoUiAgentExecutor(
            context = commandExecutor.appContext,
            aiService = aiService,
            commandExecutor = commandExecutor
        )
    }

    @Volatile
    private var keepConversationOpen = false

    init {
        viewModelScope.launch {
            settingsDataStore.preferencesFlow.collect { prefs ->
                SadoAgentBus.setFloatingOrbEnabled(prefs.floatingOrbEnabled)
                SadoAgentBus.setWakeWord(prefs.wakeWord)
                SadoAgentBus.setLiveSubtitlesEnabled(prefs.liveSubtitlesEnabled)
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
        viewModelScope.launch {
            SadoAgentBus.stopActiveVoiceEvents.collect {
                voiceEngine.stopListening()
                voiceEngine.stopSpeaking()
            }
        }
    }

    fun startVoiceCommandListening() {
        keepConversationOpen = true
        SadoAgentBus.setVoicePaused(false)
        voiceEngine.startAudioCommandListening(keepAppMicBusyOnResult = true) { audioResult ->
            handleTranscribedAudioResult(audioResult)
        }
    }

    fun stopVoiceListening() {
        keepConversationOpen = false
        voiceEngine.stopListening()
    }

    fun toggleVoicePause() {
        val nextPaused = !SadoAgentBus.isVoicePaused.value
        if (nextPaused) {
            keepConversationOpen = false
        }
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
            startVoiceCommandListening()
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

    private fun handleTranscribedAudioResult(audioResult: AudioCommandResult) {
        val utterance = audioResult.transcript.trim()
        if (utterance.isBlank()) return

        viewModelScope.launch {
            executeResolvedIntent(
                utterance = utterance,
                preParsedIntent = audioResult.intent,
                fromVoiceConversation = true
            )
        }
    }

    fun submitVoiceOrTextCommand(rawText: String) {
        val utterance = rawText.trim()
        if (utterance.isEmpty()) return

        SadoAgentBus.setVoicePaused(false)
        SadoAgentBus.showSubtitle(speaker = "Siz", text = utterance, isUser = true, autoClearMs = 6000L)

        viewModelScope.launch {
            executeResolvedIntent(
                utterance = utterance,
                preParsedIntent = null,
                fromVoiceConversation = false
            )
        }
    }

    private suspend fun executeResolvedIntent(
        utterance: String,
        preParsedIntent: ParsedDeviceIntent?,
        fromVoiceConversation: Boolean = false
    ) {
        var resolvedActionType = preParsedIntent?.actionType.orEmpty()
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
            val parsed = preParsedIntent ?: aiService.parseUzbekVoiceCommand(utterance)
            resolvedActionType = parsed.actionType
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
                    if (SadoAccessibilityService.isConnected.value) {
                        _voiceState.update {
                            it.copy(
                                isProcessing = false,
                                aiReplyText = "Google Lens uslubidagi ekran tarjima pardasi ishga tushirildi.",
                                actionStatusBadge = "Sado Lens Parda",
                                actionExecuted = true
                            )
                        }
                        SadoAgentBus.requestScreenLensTranslation()
                        repository.logCommand(
                            currentUserId,
                            utterance,
                            "ANALYZE_SCREEN",
                            "Sado Lens ekran pardasi ochildi.",
                            true
                        )
                    } else {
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
                                aiReplyText = "Jonli ekran tarjima pardasi uchun Boshqaruv (Accessibility) xizmatini yoqing yoki skrinshot yuklang.",
                                actionStatusBadge = "Ekran AI",
                                actionExecuted = false,
                                requiresAccessibility = true,
                                pendingTabNavigation = "copilot"
                            )
                        }
                        repository.logCommand(
                            currentUserId,
                            utterance,
                            "ANALYZE_SCREEN",
                            _voiceState.value.aiReplyText,
                            false
                        )
                    }
                }

                "DESCRIBE_SCREEN" -> {
                    val outcome = uiAgentExecutor.describeActiveScreen(parsed.target.ifBlank { utterance })
                    val reply = outcome.statusMessage
                    _voiceState.update {
                        it.copy(
                            isProcessing = false,
                            aiReplyText = reply,
                            actionStatusBadge = "Ekran Ko'rish AI",
                            actionExecuted = outcome.executed,
                            requiresAccessibility = outcome.requiresAccessibility
                        )
                    }
                    SadoAgentBus.showSubtitle("Sado AI", reply, isUser = false, autoClearMs = 7000L)
                    if (preferences.value.ttsEnabled && !SadoAgentBus.isVoicePaused.value) {
                        voiceEngine.speakAndAwait(reply)
                    }
                    repository.logCommand(
                        currentUserId,
                        utterance,
                        "DESCRIBE_SCREEN",
                        reply,
                        outcome.executed
                    )
                }

                "UI_AGENT_TASK" -> {
                    val goal = parsed.messageBody.ifBlank { utterance }
                    _voiceState.update {
                        it.copy(
                            aiReplyText = "Avtonom agent ishga tushdi: $goal",
                            actionStatusBadge = "Android UI Agent",
                            actionExecuted = true
                        )
                    }
                    val outcome = uiAgentExecutor.runAutonomousTask(
                        goal = goal,
                        appHint = parsed.target
                    )
                    val reply = outcome.statusMessage.ifBlank { parsed.uzbekReply }
                    _voiceState.update {
                        it.copy(
                            isProcessing = false,
                            aiReplyText = reply,
                            actionStatusBadge = "Android UI Agent",
                            actionExecuted = outcome.executed,
                            requiresAccessibility = outcome.requiresAccessibility
                        )
                    }
                    SadoAgentBus.showSubtitle("Sado AI", reply, isUser = false, autoClearMs = 6500L)
                    if (preferences.value.ttsEnabled && !SadoAgentBus.isVoicePaused.value) {
                        voiceEngine.speakAndAwait(reply)
                    }
                    repository.logCommand(
                        currentUserId,
                        utterance,
                        "UI_AGENT_TASK",
                        reply,
                        outcome.executed
                    )
                }

                "AI_CHAT" -> {
                    val fastAudioReply = if (preParsedIntent != null) parsed.uzbekReply.trim() else ""
                    val finalReply = if (fastAudioReply.isNotBlank()) {
                        _voiceState.update {
                            it.copy(
                                isProcessing = false,
                                aiReplyText = fastAudioReply,
                                actionStatusBadge = "Sado AI Javob",
                                actionExecuted = true
                            )
                        }
                        fastAudioReply
                    } else {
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
                        val resolved = replyBuilder.toString().ifBlank { parsed.uzbekReply }
                        _voiceState.update {
                            it.copy(isProcessing = false, aiReplyText = resolved)
                        }
                        resolved
                    }
                    SadoAgentBus.showSubtitle("Sado AI", finalReply, isUser = false, autoClearMs = 6500L)
                    if (preferences.value.ttsEnabled && !SadoAgentBus.isVoicePaused.value) {
                        voiceEngine.speakAndAwait(finalReply)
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
                        voiceEngine.speakAndAwait(reply)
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
            val stayInForegroundMic = fromVoiceConversation &&
                keepConversationOpen &&
                !SadoAgentBus.isVoicePaused.value &&
                SadoAgentBus.mainAppInForeground.value &&
                resolvedActionType !in setOf(
                    "OPEN_APP",
                    "CALL_CONTACT",
                    "SEND_MESSAGE",
                    "UI_AGENT_TASK",
                    "CREATE_PLAN",
                    "ANALYZE_SCREEN"
                )
            if (stayInForegroundMic) {
                delay(150L)
                if (keepConversationOpen && !SadoAgentBus.isVoicePaused.value && SadoAgentBus.mainAppInForeground.value) {
                    startVoiceCommandListening()
                } else {
                    if (fromVoiceConversation) SadoAgentBus.setAppMicBusy(false)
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
            } else {
                if (fromVoiceConversation) {
                    SadoAgentBus.setAppMicBusy(false)
                }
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

    fun launchExternalScreenLensFromApp(activity: Activity?) {
        if (!SadoAccessibilityService.isConnected.value) return
        viewModelScope.launch {
            try {
                activity?.moveTaskToBack(true)
            } catch (_: Throwable) {
            }
            delay(520L)
            SadoAgentBus.requestScreenLensTranslation()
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
        _copilotState.update {
            it.copy(
                selectedBitmap = bitmap,
                lensPatches = emptyList(),
                showLensOverlayOnImage = false,
                errorMessage = null
            )
        }
    }

    fun toggleCopilotLensOverlay() {
        _copilotState.update { it.copy(showLensOverlayOnImage = !it.showLensOverlayOnImage) }
    }

    fun runCopilotLensOnBitmap() {
        val bmp = _copilotState.value.selectedBitmap ?: return
        viewModelScope.launch {
            _copilotState.update {
                it.copy(isAnalyzing = true, errorMessage = null, lensPatches = emptyList())
            }
            try {
                val patches = aiService.translateScreenImageWithBoxes(bmp)
                val summary = patches.joinToString("\n") { "${it.originalText} → ${it.uzbekText}" }
                _copilotState.update {
                    it.copy(
                        isAnalyzing = false,
                        lensPatches = patches,
                        showLensOverlayOnImage = patches.isNotEmpty(),
                        streamingResult = if (patches.isNotEmpty()) summary else it.streamingResult,
                        errorMessage = if (patches.isEmpty()) "Rasmda tarjima qilinadigan matn topilmadi." else null
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _copilotState.update {
                    it.copy(
                        isAnalyzing = false,
                        errorMessage = e.localizedMessage ?: "Lens tarjimada xatolik yuz berdi."
                    )
                }
            }
        }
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

    fun saveOwnerVoiceEnrollment(samples: List<List<Float>>) {
        val merged = VoicePrintAnalyzer.mergeEmbeddings(samples)
        if (merged.size < 16) return
        viewModelScope.launch {
            settingsDataStore.saveOwnerVoiceEmbedding(merged, autoEnable = true)
            SadoAgentBus.updateOwnerVoiceConfig(
                onlyOwner = true,
                embedding = merged,
                threshold = preferences.value.ownerVoiceThreshold
            )
        }
    }

    fun clearOwnerVoiceEnrollment() {
        viewModelScope.launch {
            settingsDataStore.clearOwnerVoiceEmbedding()
            SadoAgentBus.updateOwnerVoiceConfig(
                onlyOwner = false,
                embedding = emptyList(),
                threshold = preferences.value.ownerVoiceThreshold
            )
        }
    }

    fun setOnlyOwnerVoiceEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsDataStore.setOnlyOwnerVoiceEnabled(enabled)
        }
    }

    fun setOwnerVoiceThreshold(threshold: Float) {
        viewModelScope.launch {
            settingsDataStore.setOwnerVoiceThreshold(threshold)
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

    fun setGeminiHdVoiceEnabled(enabled: Boolean) {
        SadoTtsManager.updateVoicePreferences(
            profile = preferences.value.aiVoiceProfile,
            localeTag = preferences.value.ttsLocaleTag,
            geminiHdVoice = enabled
        )
        viewModelScope.launch { settingsDataStore.setGeminiHdVoiceEnabled(enabled) }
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
        SadoTtsManager.updateVoicePreferences(
            profile = profile,
            localeTag = preferences.value.ttsLocaleTag,
            geminiHdVoice = preferences.value.geminiHdVoiceEnabled
        )
        viewModelScope.launch { settingsDataStore.setAiVoiceProfile(profile) }
        if (context != null) {
            SadoTtsManager.speakSample(
                context = context,
                profile = profile,
                localeTag = preferences.value.ttsLocaleTag,
                geminiHdVoice = preferences.value.geminiHdVoiceEnabled
            )
        }
    }

    fun setTtsLocaleTag(tag: String, context: Context? = null) {
        SadoTtsManager.updateVoicePreferences(
            profile = preferences.value.aiVoiceProfile,
            localeTag = tag,
            geminiHdVoice = preferences.value.geminiHdVoiceEnabled
        )
        viewModelScope.launch { settingsDataStore.setTtsLocaleTag(tag) }
        if (context != null) {
            SadoTtsManager.speakSample(
                context = context,
                profile = preferences.value.aiVoiceProfile,
                localeTag = tag,
                geminiHdVoice = preferences.value.geminiHdVoiceEnabled
            )
        }
    }

    fun testAiVoice(context: Context) {
        SadoTtsManager.speakSample(
            context = context,
            profile = preferences.value.aiVoiceProfile,
            localeTag = preferences.value.ttsLocaleTag,
            geminiHdVoice = preferences.value.geminiHdVoiceEnabled
        )
    }

    override fun onCleared() {
        voiceEngine.release()
        super.onCleared()
    }
}
