package com.example.ui

import android.Manifest
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.system.SadoAgentBus
import kotlinx.coroutines.launch

private val ENROLLMENT_PHRASES = listOf(
    "«Sado, bugungi kunimni rejalashtir»",
    "«Sado, Telegramni ochib ber»",
    "«Salom Sado, ekranni tarjima qil»"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceMatchEnrollmentSheet(
    viewModel: SadoViewModel,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val lastMatchPct by SadoAgentBus.lastVoiceMatchPercent.collectAsStateWithLifecycle()

    var isRecording by remember { mutableStateOf(false) }
    var stopFlag by remember { mutableStateOf(false) }
    var currentRms by remember { mutableFloatStateOf(0f) }
    var stepIndex by remember { mutableIntStateOf(0) }
    var statusError by remember { mutableStateOf<String?>(null) }
    val recordedSamples = remember { mutableStateListOf<List<Float>>() }
    var isReRecording by remember { mutableStateOf(!prefs.hasEnrolledVoice) }

    DisposableEffect(Unit) {
        onDispose {
            stopFlag = true
        }
    }

    fun startRecordingPhrase() {
        statusError = null
        stopFlag = false
        isRecording = true
        scope.launch {
            val outcome = viewModel.voiceEngine.recordEnrollmentSample(
                onRms = { rms -> currentRms = rms },
                shouldStop = { stopFlag }
            )
            isRecording = false
            currentRms = 0f
            if (outcome.embedding.size >= 16) {
                recordedSamples.add(outcome.embedding)
                if (recordedSamples.size >= ENROLLMENT_PHRASES.size) {
                    viewModel.saveOwnerVoiceEnrollment(recordedSamples.toList())
                    isReRecording = false
                    Toast.makeText(context, "Ovozingiz muvaffaqiyatli saqlandi!", Toast.LENGTH_SHORT).show()
                } else {
                    stepIndex = recordedSamples.size
                }
            } else {
                statusError = outcome.errorMessage ?: "Ovoz yozilmadi, qayta urinib ko'ring."
            }
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startRecordingPhrase()
        } else {
            statusError = "Ovoz namunasini saqlash uchun mikrofon ruxsati kerak."
        }
    }

    val infiniteTransition = rememberInfiniteTransition(label = "voiceMatchRing")
    val ringRotation by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (isRecording) 1900 else 5000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "voiceMatchRot"
    )

    ModalBottomSheet(
        onDismissRequest = {
            stopFlag = true
            onDismiss()
        },
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Fingerprint,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(10.dp).size(24.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Mening ovozim (Voice Match)",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Gemini kabi faqat sizning ovozingizga javob berish",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (prefs.hasEnrolledVoice && !isReRecording) {
                // Enrolled Overview Card
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.2.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(30.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Ovoz namunangiz saqlangan ✓",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = if (lastMatchPct != null) {
                                    "Oxirgi ovoz mosligi: $lastMatchPct%"
                                } else {
                                    "Sado AI egasining ovozini taniydi"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                // Toggle enforcement
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Column {
                                Text(
                                    text = "Faqat mening ovozimda ishlasin",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = "Boshqalar «${prefs.wakeWord}» desa ham ishga tushmaydi",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Switch(
                            checked = prefs.onlyOwnerVoiceEnabled,
                            onCheckedChange = { viewModel.setOnlyOwnerVoiceEnabled(it) },
                            modifier = Modifier.testTag("only_owner_voice_switch")
                        )
                    }
                }

                // Sensitivity slider
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Tanish qattiqligi", style = MaterialTheme.typography.labelLarge)
                            Text(
                                "${(prefs.ownerVoiceThreshold * 100).toInt()}%",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Slider(
                            value = prefs.ownerVoiceThreshold,
                            onValueChange = { viewModel.setOwnerVoiceThreshold(it) },
                            valueRange = 0.65f..0.88f
                        )
                        Text(
                            text = "Pastroq (70%) — shovqinda qulayroq • Yuqori (84%) — kuchliroq himoya",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            viewModel.clearOwnerVoiceEnrollment()
                            recordedSamples.clear()
                            stepIndex = 0
                            isReRecording = true
                        },
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        ),
                        modifier = Modifier.weight(1f).height(48.dp)
                    ) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("O'chirish")
                    }
                    Button(
                        onClick = {
                            recordedSamples.clear()
                            stepIndex = 0
                            statusError = null
                            isReRecording = true
                        },
                        modifier = Modifier.weight(1.2f).height(48.dp)
                    ) {
                        Icon(Icons.Rounded.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Qayta yozish")
                    }
                }
            } else {
                // 3-step Gemini-style Voiceprint Recording Flow
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ENROLLMENT_PHRASES.indices.forEach { idx ->
                        val done = idx < recordedSamples.size
                        val active = idx == stepIndex
                        Surface(
                            color = when {
                                done -> Color(0xFF10B981)
                                active -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.surfaceVariant
                            },
                            shape = CircleShape,
                            modifier = Modifier.height(8.dp).width(if (active) 32.dp else 18.dp)
                        ) {}
                    }
                }

                Text(
                    text = "${stepIndex + 1}-bosqich / ${ENROLLMENT_PHRASES.size}: Pastdagi jumlani aniq o'qing",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )

                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = ENROLLMENT_PHRASES[stepIndex.coerceIn(0, ENROLLMENT_PHRASES.lastIndex)],
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp)
                    )
                }

                // Animated Voiceprint Ring Button
                Box(
                    modifier = Modifier.size(132.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val radius = size.minDimension * (0.34f + currentRms * 0.12f)
                        rotate(ringRotation, pivot = center) {
                            drawCircle(
                                brush = Brush.sweepGradient(
                                    listOf(
                                        Color(0xFF10B981),
                                        Color(0xFF22D3EE),
                                        Color(0xFF6366F1),
                                        Color(0xFFA855F7),
                                        Color(0xFF10B981)
                                    ),
                                    center = center
                                ),
                                radius = radius,
                                center = center,
                                style = Stroke(width = if (isRecording) 5.dp.toPx() else 3.dp.toPx())
                            )
                        }
                    }

                    Button(
                        onClick = {
                            if (isRecording) {
                                stopFlag = true
                            } else {
                                val granted = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.RECORD_AUDIO
                                ) == PackageManager.PERMISSION_GRANTED
                                if (granted) {
                                    startRecordingPhrase()
                                } else {
                                    micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                        },
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isRecording) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                        ),
                        modifier = Modifier
                            .size(72.dp)
                            .testTag("record_voiceprint_button")
                    ) {
                        Icon(
                            imageVector = if (isRecording) Icons.Rounded.Stop else Icons.Rounded.Mic,
                            contentDescription = if (isRecording) "To'xtatish" else "Yozib olish",
                            modifier = Modifier.size(30.dp)
                        )
                    }
                }

                Text(
                    text = if (isRecording) "Gapiring... yozib olinmoqda" else "Yozish uchun mikrofon tugmasini bosing",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (statusError != null) {
                    Text(
                        text = statusError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                }

                if (prefs.hasEnrolledVoice) {
                    OutlinedButton(
                        onClick = { isReRecording = false },
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    ) {
                        Text("Bekor qilish")
                    }
                }
            }
        }
    }
}
