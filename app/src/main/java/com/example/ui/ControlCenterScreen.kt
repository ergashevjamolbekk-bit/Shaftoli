package com.example.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.AirplanemodeActive
import androidx.compose.material.icons.rounded.Assistant
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DoNotDisturbOn
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.credentials.CredentialManager
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.system.SadoAccessibilityService
import com.example.system.SadoWakeService
import com.example.ui.theme.ThemeMode
import com.google.firebase.Firebase
import com.google.firebase.auth.auth

@Composable
fun ControlCenterScreen(
    viewModel: SadoViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val credentialManager = remember(context) { CredentialManager.create(context) }

    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val wakeRunning by SadoWakeService.isRunning.collectAsStateWithLifecycle()
    val accConnected by SadoAccessibilityService.isConnected.collectAsStateWithLifecycle()
    val accEnabledInSettings by SadoAccessibilityService.isEnabledInSettings.collectAsStateWithLifecycle()
    val isDefaultAssistant by SadoAccessibilityService.isDefaultAssistant.collectAsStateWithLifecycle()

    var wakeWordInput by remember(prefs.wakeWord) { mutableStateOf(prefs.wakeWord) }
    var volumePercent by remember {
        mutableFloatStateOf(viewModel.commandExecutor.getCurrentMediaVolumePercent().toFloat())
    }
    var flashlightOn by remember { mutableStateOf(false) }
    var contactsGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val wakePermissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            SadoWakeService.start(context, prefs.wakeWord)
            viewModel.setWakeServiceEnabled(true)
        } else {
            Toast.makeText(context, "Chaqiruv tinglash uchun mikrofon ruxsati kerak", Toast.LENGTH_SHORT).show()
        }
    }

    val contactsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        contactsGranted = granted
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Wake-Word & Screen-Off Listening Card
        item {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(22.dp),
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.GraphicEq,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Column {
                                Text(
                                    text = "Ekran o'chiq paytda tinglash",
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = if (wakeRunning) "Faol: «${prefs.wakeWord}» deb chaqiring" else "O'chirilgan",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (wakeRunning) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Switch(
                            checked = wakeRunning,
                            onCheckedChange = { enable ->
                                if (enable) {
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
                                        wakePermissionsLauncher.launch(needed.toTypedArray())
                                    }
                                } else {
                                    SadoWakeService.stop(context)
                                    viewModel.setWakeServiceEnabled(false)
                                }
                            },
                            modifier = Modifier.testTag("wake_service_switch")
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = wakeWordInput,
                            onValueChange = { wakeWordInput = it },
                            label = { Text("Chaqiruv nomi") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                viewModel.setWakeWord(wakeWordInput)
                                if (wakeRunning) {
                                    SadoWakeService.start(context, wakeWordInput)
                                }
                                Toast.makeText(context, "Chaqiruv nomi saqlandi", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.height(52.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Text("Saqlash")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary
                            )
                            Column {
                                Text(
                                    text = "Suzuvchi AI agent shari",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = if (accConnected) {
                                        "Ovozga qarab tebranuvchi dumaloq shar boshqa ilovalar ustida ko'rinadi"
                                    } else {
                                        "Ko'rinishi uchun pastdagi Reels & Ekran xizmatini yoqing"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Switch(
                            checked = prefs.floatingOrbEnabled,
                            onCheckedChange = { enabled ->
                                viewModel.setFloatingOrbEnabled(enabled)
                            },
                            modifier = Modifier.testTag("floating_orb_switch")
                        )
                    }
                }
            }
        }

        // System Integrations (Accessibility, Default Assistant, Contacts)
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.78f),
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Tizim integratsiyasi",
                        style = MaterialTheme.typography.titleMedium
                    )

                    OutlinedButton(
                        onClick = {
                            if (accEnabledInSettings && !accConnected) {
                                Toast.makeText(
                                    context,
                                    "Yangilanishdan keyin Maxsus imkoniyatlarda Sado AI ni 1 marta o'chirib, qayta yoqing",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            SadoAccessibilityService.openAccessibilitySettingsForSado(context)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("accessibility_settings_button"),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AccessibilityNew,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            when {
                                accConnected -> "Reels & Ekran xizmati: Faol ✓"
                                accEnabledInSettings -> "Reels & Ekran: Qayta ulash kerak ↻"
                                else -> "Reels o'tkazish va Ekran xizmatini yoqish"
                            }
                        )
                    }

                    if (accEnabledInSettings && !accConnected) {
                        Text(
                            text = "Maxsus imkoniyatlarda ruxsat yoqilgan, lekin APK yangilangani uchun Android tizimi xizmatni hali qayta bog'lamadi. Yuqoridagi tugma orqali Sado AI ni bir marta o'chirib, qayta yoqing.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            val intent = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                            }
                            context.startActivity(intent)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("default_assistant_button"),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Assistant,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            if (isDefaultAssistant) "Standart Yordamchi: Tanlangan ✓"
                            else "Standart Yordamchi (Gemini kabi chaqirish)"
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Contacts,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            if (contactsGranted) "Kontaktlar ruxsati berilgan ✓"
                            else "Qo'ng'iroq uchun Kontaktlar ruxsati"
                        )
                    }
                }
            }
        }

        // Live Device Quick Controls
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.78f),
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Tezkor telefon boshqaruvi",
                        style = MaterialTheme.typography.titleMedium
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Media ovozi", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "${volumePercent.toInt()}%",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Slider(
                        value = volumePercent,
                        onValueChange = {
                            volumePercent = it
                            viewModel.commandExecutor.setVolumePercent(it.toInt())
                        },
                        valueRange = 0f..100f
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        QuickControlButton(
                            label = if (flashlightOn) "Chiroq ON" else "Chiroq",
                            icon = Icons.Rounded.FlashlightOn,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val next = !flashlightOn
                                val outcome = viewModel.commandExecutor.setFlashlight(next)
                                if (outcome.executed) flashlightOn = next
                                Toast.makeText(context, outcome.statusMessage, Toast.LENGTH_SHORT).show()
                            }
                        )
                        QuickControlButton(
                            label = "Samalyot",
                            icon = Icons.Rounded.AirplanemodeActive,
                            modifier = Modifier.weight(1f),
                            onClick = { viewModel.commandExecutor.openAirplaneSettings() }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        QuickControlButton(
                            label = "Wi-Fi",
                            icon = Icons.Rounded.Wifi,
                            modifier = Modifier.weight(1f),
                            onClick = { viewModel.commandExecutor.openWifiPanel() }
                        )
                        QuickControlButton(
                            label = "Bluetooth",
                            icon = Icons.Rounded.Bluetooth,
                            modifier = Modifier.weight(1f),
                            onClick = { viewModel.commandExecutor.openBluetoothSettings() }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        QuickControlButton(
                            label = "Yorug'lik",
                            icon = Icons.Rounded.Brightness6,
                            modifier = Modifier.weight(1f),
                            onClick = { viewModel.commandExecutor.openDisplaySettings() }
                        )
                        QuickControlButton(
                            label = "Bezovta qilma",
                            icon = Icons.Rounded.DoNotDisturbOn,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val outcome = viewModel.commandExecutor.setDoNotDisturb(true)
                                Toast.makeText(context, outcome.statusMessage, Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                }
            }
        }

        // Theme & Account
        item {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.78f),
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DarkMode,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text("Ko'rinish rejimi", style = MaterialTheme.typography.titleMedium)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            ThemeMode.DARK to "Qorong'i",
                            ThemeMode.LIGHT to "Yorug'",
                            ThemeMode.SYSTEM to "Tizim"
                        ).forEach { (mode, label) ->
                            FilterChip(
                                selected = prefs.themeMode == mode,
                                onClick = { viewModel.setThemeMode(mode) },
                                label = { Text(label) }
                            )
                        }
                    }

                    val userEmail = Firebase.auth.currentUser?.email ?: "Google hisobi"
                    Text(
                        text = "Ulangan hisob: $userEmail",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Button(
                        onClick = {
                            SadoWakeService.stop(context)
                            signOutUser(credentialManager, scope)
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("sign_out_button"),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Logout,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Hisobdan chiqish", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickControlButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(48.dp),
        shape = RoundedCornerShape(14.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(label, maxLines = 1)
    }
}
