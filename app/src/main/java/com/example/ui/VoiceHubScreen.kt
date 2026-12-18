package com.example.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ClosedCaption
import androidx.compose.material.icons.rounded.ClosedCaptionOff
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.AiVoiceProfile
import com.example.core.TtsLocaleOption
import com.example.data.CommandLog
import com.example.system.SadoAccessibilityService
import com.example.system.SadoAgentBus
import com.example.system.SadoTtsManager
import com.example.system.SadoWakeService
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private tailrec fun Context?.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceHubScreen(
    viewModel: SadoViewModel,
    onNavigateToTab: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val voiceState by viewModel.voiceState.collectAsStateWithLifecycle()
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val isListening by viewModel.voiceEngine.isListening.collectAsStateWithLifecycle()
    val isTranscribing by viewModel.voiceEngine.isTranscribing.collectAsStateWithLifecycle()
    val rmsLevel by viewModel.voiceEngine.rmsLevel.collectAsStateWithLifecycle()
    val partialTranscript by viewModel.voiceEngine.partialTranscript.collectAsStateWithLifecycle()
    val isSpeaking by viewModel.voiceEngine.isSpeaking.collectAsStateWithLifecycle()
    val speechError by viewModel.voiceEngine.speechError.collectAsStateWithLifecycle()
    val dictationPausedNotice by viewModel.voiceEngine.dictationPausedNotice.collectAsStateWithLifecycle()
    val ttsStatusHint by viewModel.voiceEngine.ttsStatusHint.collectAsStateWithLifecycle()
    val isVoicePaused by SadoAgentBus.isVoicePaused.collectAsStateWithLifecycle()
    val isAgentRunning by SadoAgentBus.isAgentRunning.collectAsStateWithLifecycle()
    val wakeRunning by SadoWakeService.isRunning.collectAsStateWithLifecycle()
    val accConnected by SadoAccessibilityService.isConnected.collectAsStateWithLifecycle()
    val accEnabledInSettings by SadoAccessibilityService.isEnabledInSettings.collectAsStateWithLifecycle()
    val logsState by viewModel.commandLogsState.collectAsStateWithLifecycle()

    var typedCommand by remember { mutableStateOf("") }
    var showQuickOrbSheet by remember { mutableStateOf(false) }
    var showVoicePickerInSheet by remember { mutableStateOf(false) }
    var showVoiceMatchSheet by remember { mutableStateOf(false) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            SadoAgentBus.triggerGeminiReveal()
            viewModel.startVoiceCommandListening()
        } else {
            Toast.makeText(context, "Buyruq berish uchun mikrofon ruxsati kerak", Toast.LENGTH_SHORT).show()
        }
    }

    val wakePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micOk = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micOk) {
            SadoWakeService.start(context, prefs.wakeWord)
            viewModel.setWakeServiceEnabled(true)
        } else {
            Toast.makeText(context, "Chaqiruv tinglash uchun mikrofon ruxsati kerak", Toast.LENGTH_SHORT).show()
        }
    }

    val quickCommands = remember {
        listOf(
            "Aka ilovasidan Ergashevni top va unga salom deb yoz",
            "Ekranda nima bor?",
            "Telegramni och",
            "Reelsni o'tkaz",
            "Ovozni pasaytir",
            "Chiroqni yoq",
            "Bugun uchun reja tuz"
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Creative Status Pills Row
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StatusPill(
                    text = when {
                        prefs.onlyOwnerVoiceEnabled && prefs.hasEnrolledVoice -> "Voice Match faol"
                        prefs.hasEnrolledVoice -> "Ovoz saqlangan"
                        else -> "Mening ovozim"
                    },
                    active = prefs.onlyOwnerVoiceEnabled && prefs.hasEnrolledVoice,
                    icon = Icons.Rounded.Fingerprint,
                    onClick = { showVoiceMatchSheet = true }
                )
                StatusPill(
                    text = if (prefs.geminiHdVoiceEnabled) "HD Ovoz ON" else "Oflayn TTS",
                    active = prefs.geminiHdVoiceEnabled,
                    icon = Icons.Rounded.HighQuality,
                    onClick = { viewModel.setGeminiHdVoiceEnabled(!prefs.geminiHdVoiceEnabled) }
                )
                StatusPill(
                    text = if (wakeRunning) "«${prefs.wakeWord}» faol" else "Chaqiruvni yoqish",
                    active = wakeRunning,
                    icon = Icons.Rounded.GraphicEq,
                    onClick = {
                        if (wakeRunning) {
                            SadoWakeService.stop(context)
                            viewModel.setWakeServiceEnabled(false)
                        } else {
                            val needed = mutableListOf<String>()
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                                != PackageManager.PERMISSION_GRANTED
                            ) {
                                needed.add(Manifest.permission.RECORD_AUDIO)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                                != PackageManager.PERMISSION_GRANTED
                            ) {
                                needed.add(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            if (needed.isEmpty()) {
                                SadoWakeService.start(context, prefs.wakeWord)
                                viewModel.setWakeServiceEnabled(true)
                            } else {
                                wakePermLauncher.launch(needed.toTypedArray())
                            }
                        }
                    }
                )
                StatusPill(
                    text = when {
                        accConnected -> "Reels & Lens faol"
                        accEnabledInSettings -> "Qayta ulash kerak"
                        else -> "Accessibility o'chiq"
                    },
                    active = accConnected,
                    icon = Icons.Rounded.AccessibilityNew,
                    onClick = {
                        if (accEnabledInSettings && !accConnected) {
                            Toast.makeText(
                                context,
                                "Yangilanishdan keyin Sado AI ni Maxsus imkoniyatlarda 1 marta o'chirib, qayta yoqing",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        SadoAccessibilityService.openAccessibilitySettingsForSado(context)
                    }
                )
                StatusPill(
                    text = if (prefs.liveSubtitlesEnabled) "Subtitr ON" else "Subtitr OFF",
                    active = prefs.liveSubtitlesEnabled,
                    icon = if (prefs.liveSubtitlesEnabled) Icons.Rounded.ClosedCaption else Icons.Rounded.ClosedCaptionOff,
                    onClick = { viewModel.setLiveSubtitlesEnabled(!prefs.liveSubtitlesEnabled) }
                )
                StatusPill(
                    text = if (prefs.floatingOrbEnabled) "AI shar ON" else "AI shar OFF",
                    active = prefs.floatingOrbEnabled && accConnected,
                    icon = Icons.Rounded.AutoAwesome,
                    onClick = {
                        val next = !prefs.floatingOrbEnabled
                        viewModel.setFloatingOrbEnabled(next)
                        if (next && !accConnected) {
                            Toast.makeText(
                                context,
                                "Shar boshqa ilovalarda ko'rinishi uchun Accessibility xizmatini yoqing",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                )
            }
        }

        // Futuristic Glassmorphic Resonance Stage Card
        item {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                shape = RoundedCornerShape(30.dp),
                border = BorderStroke(
                    width = 1.2.dp,
                    brush = Brush.linearGradient(
                        listOf(
                            Color(0xFF22D3EE).copy(alpha = if (isListening || isTranscribing) 0.72f else 0.34f),
                            Color(0xFF6366F1).copy(alpha = 0.28f),
                            Color(0xFFA855F7).copy(alpha = if (isSpeaking) 0.65f else 0.30f)
                        )
                    )
                ),
                tonalElevation = 4.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 20.dp, horizontal = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    ResonanceOrb(
                        isListening = isListening,
                        isProcessing = voiceState.isProcessing || isTranscribing,
                        isSpeaking = isSpeaking,
                        isPaused = isVoicePaused,
                        rmsLevel = if (isTranscribing) 0.38f else rmsLevel,
                        onClick = {
                            viewModel.voiceEngine.clearError()
                            if (isListening || isSpeaking) {
                                SadoAgentBus.setVoicePaused(true)
                                viewModel.stopVoiceListening()
                                viewModel.voiceEngine.stopSpeaking()
                                SadoAgentBus.showSubtitle(
                                    speaker = "Sado AI",
                                    text = "Pauza — tinglash to'xtatildi",
                                    isUser = false,
                                    autoClearMs = 2200L
                                )
                            } else {
                                SadoAgentBus.setVoicePaused(false)
                                val hasPerm = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.RECORD_AUDIO
                                ) == PackageManager.PERMISSION_GRANTED
                                if (hasPerm) {
                                    SadoAgentBus.triggerGeminiReveal()
                                    viewModel.startVoiceCommandListening()
                                } else {
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                        },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            showVoicePickerInSheet = false
                            showQuickOrbSheet = true
                        }
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Text(
                        text = when {
                            isVoicePaused -> "Pauzada — davom ettirish uchun bosing"
                            isAgentRunning -> "Avtonom Android Agent ekranni boshqarmoqda..."
                            isListening -> "Tinglayapman... Gapiring (10s jimlikda pauza)"
                            isTranscribing -> "O'zbekcha nutq aniqlanmoqda..."
                            voiceState.isProcessing -> "Sado AI bajarilmoqda..."
                            isSpeaking -> "HD ovozda javob berilmoqda (pauza uchun bosing)"
                            dictationPausedNotice != null -> "Diktafon pauzada — «${prefs.wakeWord}» deng"
                            else -> "Gapirish uchun bosing yoki «${prefs.wakeWord}» deng"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = "Bosib turish: Tezkor AI menyu • ${prefs.aiVoiceProfile.titleUz}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )

                    if (partialTranscript.isNotBlank() && (isListening || isTranscribing)) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text(
                                text = "“$partialTranscript”",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                            )
                        }
                    }

                    if (dictationPausedNotice != null && !isListening && !isTranscribing) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))
                        ) {
                            Text(
                                text = dictationPausedNotice.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                            )
                        }
                    }

                    if (speechError != null) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = speechError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center
                        )
                    }

                    if (ttsStatusHint != null) {
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = { SadoTtsManager.openSystemTtsSettings(context) },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.height(48.dp)
                        ) {
                            Text(ttsStatusHint.orEmpty(), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }

        // Active AI Response & Action Card
        item {
            AnimatedVisibility(
                visible = voiceState.lastUserPrompt.isNotBlank() ||
                    voiceState.aiReplyText.isNotBlank() ||
                    voiceState.errorMessage != null
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f),
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (voiceState.lastUserPrompt.isNotBlank()) {
                            Text(
                                text = "Siz: ${voiceState.lastUserPrompt}",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        if (voiceState.actionStatusBadge.isNotBlank()) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = if (voiceState.actionExecuted) Icons.Rounded.CheckCircle else Icons.Rounded.Bolt,
                                    contentDescription = null,
                                    tint = if (voiceState.actionExecuted) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = voiceState.actionStatusBadge,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (voiceState.actionExecuted) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary
                                )
                            }
                        }

                        if (voiceState.aiReplyText.isNotBlank()) {
                            Text(
                                text = voiceState.aiReplyText,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        if (voiceState.errorMessage != null) {
                            Text(
                                text = voiceState.errorMessage.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        if (voiceState.requiresAccessibility) {
                            Button(
                                onClick = {
                                    if (accEnabledInSettings && !accConnected) {
                                        Toast.makeText(
                                            context,
                                            "Maxsus imkoniyatlarda Sado AI ni 1 marta o'chirib, qayta yoqing",
                                            Toast.LENGTH_LONG
                                        ).show()
                                    }
                                    SadoAccessibilityService.openAccessibilitySettingsForSado(context)
                                },
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("enable_accessibility_from_voice")
                            ) {
                                Text(
                                    if (accEnabledInSettings && !accConnected) {
                                        "Maxsus imkoniyatlarda qayta yoqish"
                                    } else {
                                        "Boshqaruv (Accessibility) xizmatini yoqish"
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        // Quick Uzbek Command Chips
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Tezkor ovozli buyruqlar",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    quickCommands.forEach { cmd ->
                        AssistChip(
                            onClick = { viewModel.submitVoiceOrTextCommand(cmd) },
                            label = { Text(cmd) }
                        )
                    }
                }
            }
        }

        // Silent Text Command Input
        item {
            OutlinedTextField(
                value = typedCommand,
                onValueChange = { typedCommand = it },
                placeholder = { Text("Yoki buyruqni yozing (masalan: YouTube och)") },
                singleLine = true,
                shape = RoundedCornerShape(20.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (typedCommand.isNotBlank()) {
                            viewModel.submitVoiceOrTextCommand(typedCommand)
                            typedCommand = ""
                        }
                    }
                ),
                trailingIcon = {
                    IconButton(
                        onClick = {
                            if (typedCommand.isNotBlank()) {
                                viewModel.submitVoiceOrTextCommand(typedCommand)
                                typedCommand = ""
                            }
                        },
                        modifier = Modifier.testTag("send_voice_text_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Send,
                            contentDescription = "Buyruqni yuborish",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("voice_text_input")
            )
        }

        // Recent Command History Header
        item {
            Text(
                text = "Oxirgi buyruqlar tarixi",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        when (val state = logsState) {
            is UiState.Loading -> {
                item {
                    Text(
                        text = "Tarix yuklanmoqda...",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            is UiState.Error -> {
                item {
                    Text(
                        text = state.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
            is UiState.Success -> {
                if (state.data.isEmpty()) {
                    item {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(18.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "Hali buyruqlar yo'q. Yuqoridagi tugmani bosib birinchi ovozli buyrug'ingizni bering.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    }
                } else {
                    itemsIndexed(
                        items = state.data.take(15),
                        key = { idx, log -> log.id.ifBlank { "log_$idx" } }
                    ) { _, log ->
                        CommandLogRow(
                            log = log,
                            onReplay = { viewModel.submitVoiceOrTextCommand(log.utterance) },
                            onDelete = { viewModel.deleteCommandLog(log.id) }
                        )
                    }
                }
            }
        }
    }

    if (showVoiceMatchSheet) {
        VoiceMatchEnrollmentSheet(
            viewModel = viewModel,
            onDismiss = { showVoiceMatchSheet = false }
        )
    }

    if (showQuickOrbSheet) {
        ModalBottomSheet(
            onDismissRequest = { showQuickOrbSheet = false },
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (showVoicePickerInSheet) "Gemini HD Ovoz Studiyasi" else "Sado AI Tezkor Menyu",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )

                if (!showVoicePickerInSheet) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CreativeActionTile(
                            title = "Sozlamalar",
                            subtitle = "Tizim va Voice ID",
                            icon = Icons.Rounded.Settings,
                            accent = Color(0xFF06B6D4),
                            modifier = Modifier.weight(1f),
                            onClick = {
                                showQuickOrbSheet = false
                                onNavigateToTab("controls")
                            }
                        )
                        CreativeActionTile(
                            title = "Lens Parda",
                            subtitle = if (accConnected) "Ekranni joyida tarjima" else "Ekran AI bo'limi",
                            icon = Icons.Rounded.Translate,
                            accent = Color(0xFF6366F1),
                            modifier = Modifier.weight(1f),
                            onClick = {
                                showQuickOrbSheet = false
                                if (accConnected) {
                                    viewModel.launchExternalScreenLensFromApp(context.findHostActivity())
                                } else {
                                    onNavigateToTab("copilot")
                                }
                            }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CreativeActionTile(
                            title = "AI ovozini o'zgartirish",
                            subtitle = prefs.aiVoiceProfile.titleUz,
                            icon = Icons.Rounded.RecordVoiceOver,
                            accent = Color(0xFF10B981),
                            modifier = Modifier.weight(1f),
                            onClick = { showVoicePickerInSheet = true }
                        )
                        CreativeActionTile(
                            title = "Ilovani yopish",
                            subtitle = "Xizmatni to'xtatish",
                            icon = Icons.Rounded.PowerSettingsNew,
                            accent = Color(0xFFF43F5E),
                            modifier = Modifier.weight(1f),
                            onClick = {
                                showQuickOrbSheet = false
                                SadoAgentBus.setVoicePaused(true)
                                SadoTtsManager.stop()
                                SadoWakeService.stop(context)
                                SadoAgentBus.setOrbTemporarilyHidden(true)
                                SadoAgentBus.requestCloseApp()
                            }
                        )
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Jonli subtitrlar", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "Siz va Sado AI gaplarini ekranda ko'rsatish",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = prefs.liveSubtitlesEnabled,
                                onCheckedChange = { viewModel.setLiveSubtitlesEnabled(it) }
                            )
                        }
                    }
                } else {
                    AiVoiceProfile.entries.forEach { profile ->
                        val selected = prefs.aiVoiceProfile == profile
                        val accent = Color(profile.accentHex)
                        Surface(
                            color = if (selected) accent.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(if (selected) 1.6.dp else 1.dp, if (selected) accent else MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { viewModel.setAiVoiceProfile(profile, context) }
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column {
                                    Text(profile.titleUz, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    Text(profile.subtitleUz, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (selected) {
                                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = accent)
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        TtsLocaleOption.entries.forEach { opt ->
                            FilterChip(
                                selected = prefs.ttsLocaleTag == opt.tag,
                                onClick = { viewModel.setTtsLocaleTag(opt.tag, context) },
                                label = { Text(opt.labelUz) }
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = { showVoicePickerInSheet = false },
                            modifier = Modifier.weight(1f).height(48.dp)
                        ) { Text("Orqaga") }
                        Button(
                            onClick = { viewModel.testAiVoice(context) },
                            modifier = Modifier.weight(1f).height(48.dp)
                        ) { Text("Sinab ko'rish") }
                    }
                }
            }
        }
    }
}

@Composable
private fun CreativeActionTile(
    title: String,
    subtitle: String,
    icon: ImageVector,
    accent: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        color = accent.copy(alpha = 0.12f),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.2.dp, accent.copy(alpha = 0.5f)),
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(imageVector = icon, contentDescription = title, tint = accent, modifier = Modifier.size(24.dp))
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ResonanceOrb(
    isListening: Boolean,
    isProcessing: Boolean,
    isSpeaking: Boolean,
    isPaused: Boolean,
    rmsLevel: Float,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val infiniteTransition = rememberInfiniteTransition(label = "orbPulse")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.94f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (isListening) 550 else 1800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )
    val sweepRotation by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (isProcessing || isListening || isSpeaking) 2100 else 5600,
                easing = LinearEasing
            ),
            repeatMode = RepeatMode.Restart
        ),
        label = "orbSweepRotation"
    )

    val primaryColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.secondary
    val activeFactor = when {
        isPaused -> 0.96f
        isListening -> 1f + rmsLevel * 0.32f
        else -> pulse
    }

    val geminiEmerald = Color(0xFF10B981)
    val geminiCyan = Color(0xFF22D3EE)
    val geminiIndigo = Color(0xFF6366F1)
    val geminiViolet = Color(0xFFA855F7)
    val pausedAmber = Color(0xFFF59E0B)

    Box(
        modifier = Modifier
            .size(188.dp)
            .clip(CircleShape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
            .drawWithCache {
                val minDim = size.minDimension
                val center = Offset(size.width / 2f, size.height / 2f)
                val outerRadius = (minDim * 0.5f).coerceAtLeast(1f)

                val pausedAuraBrush = Brush.radialGradient(
                    colors = listOf(
                        pausedAmber.copy(alpha = 0.28f),
                        Color(0xFF334155).copy(alpha = 0.14f),
                        Color.Transparent
                    ),
                    center = center,
                    radius = outerRadius
                )
                val hotAuraBrush = Brush.radialGradient(
                    colors = listOf(
                        geminiCyan.copy(alpha = 0.46f),
                        geminiIndigo.copy(alpha = 0.24f),
                        Color.Transparent
                    ),
                    center = center,
                    radius = outerRadius
                )
                val idleAuraBrush = Brush.radialGradient(
                    colors = listOf(
                        geminiCyan.copy(alpha = 0.24f),
                        geminiIndigo.copy(alpha = 0.09f),
                        Color.Transparent
                    ),
                    center = center,
                    radius = outerRadius
                )
                val sweepBrush = Brush.sweepGradient(
                    colors = listOf(
                        geminiEmerald,
                        geminiCyan,
                        geminiIndigo,
                        geminiViolet,
                        geminiEmerald
                    ),
                    center = center
                )
                val pausedCoreBrush = Brush.linearGradient(
                    colors = listOf(Color(0xFF334155), Color(0xFF1E293B))
                )
                val activeCoreBrush = Brush.linearGradient(
                    colors = listOf(primaryColor, secondaryColor, geminiIndigo)
                )

                val spokeCount = 12
                val ringStrokePx = 3.5.dp.toPx()
                val pausedStrokePx = 3.dp.toPx()
                val waveRingStrokePx = 2.dp.toPx()
                val spokeStrokePx = 2.8.dp.toPx()

                onDrawBehind {
                    if (minDim <= 0f) return@onDrawBehind
                    val baseRadius = minDim * 0.28f * activeFactor

                    drawCircle(
                        brush = when {
                            isPaused -> pausedAuraBrush
                            isListening || isSpeaking -> hotAuraBrush
                            else -> idleAuraBrush
                        },
                        radius = outerRadius,
                        center = center
                    )

                    if (!isPaused) {
                        val innerSpokeRadius = baseRadius * 1.12f
                        for (i in 0 until spokeCount) {
                            val angleRad = ((i * (360f / spokeCount)) + sweepRotation * 0.35f) * (PI / 180.0)
                            val harmonic = sin((i * 1.4f + sweepRotation * 0.06f).toDouble()).toFloat() * 0.5f + 0.5f
                            val voiceBoost = if (isListening || isSpeaking || isProcessing) {
                                8.dp.toPx() + rmsLevel * 22.dp.toPx() * (0.6f + 0.4f * harmonic)
                            } else {
                                4.dp.toPx() + 4.dp.toPx() * harmonic
                            }
                            val outerSpokeRadius = innerSpokeRadius + voiceBoost
                            val cosA = cos(angleRad).toFloat()
                            val sinA = sin(angleRad).toFloat()
                            drawLine(
                                color = if (i % 2 == 0) geminiCyan.copy(alpha = 0.8f) else geminiViolet.copy(alpha = 0.72f),
                                start = Offset(center.x + cosA * innerSpokeRadius, center.y + sinA * innerSpokeRadius),
                                end = Offset(center.x + cosA * outerSpokeRadius, center.y + sinA * outerSpokeRadius),
                                strokeWidth = spokeStrokePx,
                                cap = StrokeCap.Round
                            )
                        }
                    }

                    if (isListening || isSpeaking || isProcessing) {
                        drawCircle(
                            color = geminiCyan.copy(alpha = 0.28f + rmsLevel * 0.45f),
                            radius = baseRadius * (1.35f + rmsLevel * 0.3f),
                            center = center,
                            style = Stroke(width = waveRingStrokePx)
                        )
                    }

                    if (isPaused) {
                        drawCircle(
                            color = pausedAmber.copy(alpha = 0.78f),
                            radius = baseRadius * 1.12f,
                            center = center,
                            style = Stroke(width = pausedStrokePx)
                        )
                    } else {
                        rotate(degrees = sweepRotation, pivot = center) {
                            drawCircle(
                                brush = sweepBrush,
                                radius = baseRadius * 1.12f,
                                center = center,
                                style = Stroke(width = ringStrokePx)
                            )
                        }
                    }

                    drawCircle(
                        brush = if (isPaused) pausedCoreBrush else activeCoreBrush,
                        radius = baseRadius,
                        center = center
                    )
                }
            }
            .testTag("voice_orb_button"),
        contentAlignment = Alignment.Center
    ) {

        Icon(
            imageVector = when {
                isPaused -> Icons.Rounded.Pause
                isListening -> Icons.Rounded.Pause
                isSpeaking -> Icons.AutoMirrored.Rounded.VolumeUp
                isProcessing -> Icons.Rounded.GraphicEq
                else -> Icons.Rounded.Mic
            },
            contentDescription = if (isPaused) "Davom ettirish" else if (isListening || isSpeaking) "Pauza qilish" else "Ovozli buyruq berish",
            tint = if (isPaused) Color(0xFFFDE68A) else MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(38.dp)
        )
    }
}

@Composable
private fun StatusPill(
    text: String,
    active: Boolean,
    icon: ImageVector,
    onClick: (() -> Unit)? = null
) {
    Surface(
        color = if (active) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.78f)
        },
        shape = CircleShape,
        border = BorderStroke(
            width = 1.dp,
            color = if (active) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
            } else {
                MaterialTheme.colorScheme.outline.copy(alpha = 0.28f)
            }
        ),
        modifier = if (onClick != null) {
            Modifier
                .minimumInteractiveComponentSize()
                .clip(CircleShape)
                .clickable(onClick = onClick)
        } else {
            Modifier
        }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun CommandLogRow(
    log: CommandLog,
    onReplay: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.74f),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.22f)),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onReplay)
    ) {
        Row(
            modifier = Modifier.padding(start = 15.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = log.utterance,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = log.assistantReply,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = log.actionType,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "Buyruqni o'chirish",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
