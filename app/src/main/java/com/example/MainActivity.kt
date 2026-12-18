package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.ai.SadoAiService
import com.example.core.SettingsDataStore
import com.example.core.configureAppCheck
import com.example.data.SadoFirestoreRepository
import com.example.system.DeviceCommandExecutor
import com.example.system.SadoAccessibilityService
import com.example.system.SadoAgentBus
import com.example.system.SadoVoiceEngine
import com.example.system.SadoWakeService
import com.example.ui.AuthScreen
import com.example.ui.ControlCenterScreen
import com.example.ui.GeminiOpeningAuraOverlay
import com.example.ui.PlannerScreen
import com.example.ui.SadoViewModel
import com.example.ui.ScreenCopilotScreen
import com.example.ui.VoiceHubScreen
import com.example.ui.theme.SadoAiTheme
import com.example.ui.theme.ThemeMode
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

private data class NavTab(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
)

private val SADO_TABS = listOf(
    NavTab("voice", "Ovoz", Icons.Rounded.GraphicEq, Icons.Outlined.GraphicEq),
    NavTab("planner", "Reja", Icons.Rounded.CalendarToday, Icons.Outlined.CalendarToday),
    NavTab("copilot", "Ekran AI", Icons.Rounded.Translate, Icons.Outlined.Translate),
    NavTab("controls", "Boshqaruv", Icons.Rounded.Tune, Icons.Outlined.Tune)
)

internal fun FirebaseAuth.authStateFlow(): Flow<FirebaseUser?> = callbackFlow {
    val listener = FirebaseAuth.AuthStateListener { auth ->
        trySend(auth.currentUser)
    }
    addAuthStateListener(listener)
    awaitClose { removeAuthStateListener(listener) }
}

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_START_VOICE_LISTENING = "extra_start_voice_listening"
        const val EXTRA_WAKE_COMMAND_TEXT = "extra_wake_command_text"
        const val EXTRA_NAV_TARGET = "extra_nav_target"
        const val EXTRA_TRANSLATE_SCREEN_TEXT = "extra_translate_screen_text"
        const val EXTRA_OPEN_VOICE_STUDIO = "extra_open_voice_studio"
    }

    private var pendingVoiceTrigger by mutableStateOf(false)
    private var pendingWakeCommand by mutableStateOf<String?>(null)
    private var pendingNavTarget by mutableStateOf<String?>(null)
    private var pendingTranslateText by mutableStateOf<String?>(null)
    private var pendingOpenVoiceStudio by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        configureAppCheck(this, intent)

        SadoAgentBus.setOrbTemporarilyHidden(false)
        SadoAgentBus.setVoicePaused(false)
        SadoAgentBus.setMainAppInForeground(true)

        handleAssistIntent(intent)
        enableEdgeToEdge()

        val settingsStore = SettingsDataStore(applicationContext)

        setContent {
            val prefs by settingsStore.preferencesFlow.collectAsStateWithLifecycle(
                initialValue = com.example.core.SadoPreferences(themeMode = ThemeMode.DARK)
            )

            LaunchedEffect(Unit) {
                SadoAgentBus.closeAppEvents.collect {
                    finishAndRemoveTask()
                }
            }

            SadoAiTheme(themeMode = prefs.themeMode) {
                AppNavigation(
                    pendingVoiceTrigger = pendingVoiceTrigger,
                    pendingWakeCommand = pendingWakeCommand,
                    pendingNavTarget = pendingNavTarget,
                    pendingTranslateText = pendingTranslateText,
                    pendingOpenVoiceStudio = pendingOpenVoiceStudio,
                    onConsumeVoiceTrigger = { pendingVoiceTrigger = false },
                    onConsumeWakeCommand = { pendingWakeCommand = null },
                    onConsumeNavTarget = { pendingNavTarget = null },
                    onConsumeTranslateText = { pendingTranslateText = null },
                    onConsumeOpenVoiceStudio = { pendingOpenVoiceStudio = false }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        SadoAgentBus.setOrbTemporarilyHidden(false)
        SadoAgentBus.setVoicePaused(false)
        SadoAgentBus.setMainAppInForeground(true)
        handleAssistIntent(intent)
    }

    private fun handleAssistIntent(intent: Intent?) {
        if (intent == null) return
        val navTarget = intent.getStringExtra(EXTRA_NAV_TARGET)
        val translateText = intent.getStringExtra(EXTRA_TRANSLATE_SCREEN_TEXT)
        val openVoiceStudio = intent.getBooleanExtra(EXTRA_OPEN_VOICE_STUDIO, false)
        if (!navTarget.isNullOrBlank()) {
            pendingNavTarget = navTarget
        }
        if (!translateText.isNullOrBlank()) {
            pendingTranslateText = translateText
        }
        if (openVoiceStudio) {
            pendingOpenVoiceStudio = true
        }

        val isAssist = intent.action == Intent.ACTION_ASSIST ||
            intent.action == Intent.ACTION_VOICE_COMMAND ||
            intent.getBooleanExtra(EXTRA_START_VOICE_LISTENING, false) ||
            !intent.getStringExtra(EXTRA_WAKE_COMMAND_TEXT).isNullOrBlank()

        if (isAssist) {
            SadoAgentBus.triggerGeminiReveal()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(true)
                setTurnScreenOn(true)
            }
            val cmd = intent.getStringExtra(EXTRA_WAKE_COMMAND_TEXT)
            if (!cmd.isNullOrBlank()) {
                pendingWakeCommand = cmd
            } else if (intent.getBooleanExtra(EXTRA_START_VOICE_LISTENING, false)) {
                pendingVoiceTrigger = true
            }
        }
    }
}

@Composable
private fun AppNavigation(
    pendingVoiceTrigger: Boolean,
    pendingWakeCommand: String?,
    pendingNavTarget: String?,
    pendingTranslateText: String?,
    pendingOpenVoiceStudio: Boolean,
    onConsumeVoiceTrigger: () -> Unit,
    onConsumeWakeCommand: () -> Unit,
    onConsumeNavTarget: () -> Unit,
    onConsumeTranslateText: () -> Unit,
    onConsumeOpenVoiceStudio: () -> Unit,
    auth: FirebaseAuth = Firebase.auth
) {
    val currentUser by auth.authStateFlow().collectAsStateWithLifecycle(initialValue = auth.currentUser)
    val user = currentUser

    if (user == null) {
        AuthScreen(onAuthSuccess = {})
    } else {
        val uid = user.uid
        key(uid) {
            val sadoViewModel: SadoViewModel = viewModel(
                key = uid,
                factory = viewModelFactory {
                    initializer {
                        val app = checkNotNull(this[APPLICATION_KEY]) {
                            "APPLICATION_KEY missing from CreationExtras"
                        }
                        val databaseId = app.getString(R.string.firestore_database_id)
                        val db = FirebaseFirestore.getInstance(databaseId)
                        SadoViewModel(
                            repository = SadoFirestoreRepository(db),
                            aiService = SadoAiService(),
                            commandExecutor = DeviceCommandExecutor(app),
                            voiceEngine = SadoVoiceEngine(app),
                            settingsDataStore = SettingsDataStore(app),
                            currentUserId = uid
                        )
                    }
                }
            )
            SadoMainShell(
                viewModel = sadoViewModel,
                pendingVoiceTrigger = pendingVoiceTrigger,
                pendingWakeCommand = pendingWakeCommand,
                pendingNavTarget = pendingNavTarget,
                pendingTranslateText = pendingTranslateText,
                pendingOpenVoiceStudio = pendingOpenVoiceStudio,
                onConsumeVoiceTrigger = onConsumeVoiceTrigger,
                onConsumeWakeCommand = onConsumeWakeCommand,
                onConsumeNavTarget = onConsumeNavTarget,
                onConsumeTranslateText = onConsumeTranslateText,
                onConsumeOpenVoiceStudio = onConsumeOpenVoiceStudio
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SadoMainShell(
    viewModel: SadoViewModel,
    pendingVoiceTrigger: Boolean,
    pendingWakeCommand: String?,
    pendingNavTarget: String?,
    pendingTranslateText: String?,
    pendingOpenVoiceStudio: Boolean,
    onConsumeVoiceTrigger: () -> Unit,
    onConsumeWakeCommand: () -> Unit,
    onConsumeNavTarget: () -> Unit,
    onConsumeTranslateText: () -> Unit,
    onConsumeOpenVoiceStudio: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: "voice"
    val voiceState by viewModel.voiceState.collectAsStateWithLifecycle()
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    var geminiRevealTriggerId by remember { mutableLongStateOf(0L) }
    val isListening by viewModel.voiceEngine.isListening.collectAsStateWithLifecycle()
    val isTranscribing by viewModel.voiceEngine.isTranscribing.collectAsStateWithLifecycle()
    val rmsLevel by viewModel.voiceEngine.rmsLevel.collectAsStateWithLifecycle()
    val liveSubtitle by SadoAgentBus.liveSubtitle.collectAsStateWithLifecycle()
    val accConnected by SadoAccessibilityService.isConnected.collectAsStateWithLifecycle()
    val orbTemporarilyHidden by SadoAgentBus.orbTemporarilyHidden.collectAsStateWithLifecycle()
    val mainAppInForeground by SadoAgentBus.mainAppInForeground.collectAsStateWithLifecycle()

    val isDarkSurface = when (prefs.themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }

    val revealScale = remember { Animatable(1f) }

    DisposableEffect(lifecycleOwner, context) {
        SadoAccessibilityService.refreshSystemStates(context)
        SadoAgentBus.setMainAppInForeground(
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        )
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    SadoAgentBus.setMainAppInForeground(true)
                    SadoAgentBus.setOrbTemporarilyHidden(false)
                    SadoAccessibilityService.refreshSystemStates(context)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    SadoAgentBus.setMainAppInForeground(false)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            SadoAgentBus.setMainAppInForeground(false)
        }
    }

    LaunchedEffect(Unit) {
        SadoAgentBus.geminiRevealEvents.collect { triggerTs ->
            geminiRevealTriggerId = triggerTs
            revealScale.snapTo(0.97f)
            revealScale.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing)
            )
        }
    }

    LaunchedEffect(prefs.wakeServiceEnabled, prefs.wakeWord) {
        if (
            prefs.wakeServiceEnabled &&
            !SadoWakeService.isRunning.value &&
            !SadoAgentBus.isVoicePaused.value &&
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        ) {
            val hasMic = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (hasMic) {
                SadoWakeService.start(context, prefs.wakeWord)
            }
        }
    }

    LaunchedEffect(pendingVoiceTrigger) {
        if (pendingVoiceTrigger) {
            SadoAgentBus.triggerGeminiReveal()
            navController.navigate("voice") { launchSingleTop = true }
            viewModel.startVoiceCommandListening()
            onConsumeVoiceTrigger()
        }
    }

    LaunchedEffect(pendingWakeCommand) {
        if (!pendingWakeCommand.isNullOrBlank()) {
            SadoAgentBus.triggerGeminiReveal()
            navController.navigate("voice") { launchSingleTop = true }
            viewModel.submitVoiceOrTextCommand(pendingWakeCommand)
            onConsumeWakeCommand()
        }
    }

    LaunchedEffect(pendingNavTarget, pendingTranslateText) {
        val translate = pendingTranslateText
        val target = pendingNavTarget
        if (!translate.isNullOrBlank()) {
            viewModel.openScreenTranslationFromOverlay(translate)
            navController.navigate("copilot") { launchSingleTop = true }
            onConsumeTranslateText()
            onConsumeNavTarget()
        } else if (!target.isNullOrBlank()) {
            navController.navigate(target) { launchSingleTop = true }
            onConsumeNavTarget()
        }
    }

    LaunchedEffect(pendingOpenVoiceStudio) {
        if (pendingOpenVoiceStudio) {
            navController.navigate("controls") { launchSingleTop = true }
            onConsumeOpenVoiceStudio()
        }
    }

    LaunchedEffect(voiceState.pendingTabNavigation) {
        val target = voiceState.pendingTabNavigation
        if (!target.isNullOrBlank()) {
            navController.navigate(target) { launchSingleTop = true }
            viewModel.consumePendingTabNavigation()
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                scaleX = revealScale.value
                scaleY = revealScale.value
            }
    ) {
        val useRail = maxWidth >= 600.dp

        // Subtle cosmic ambient aura mesh behind entire Scaffold (cached gradients)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val w = size.width
                    val h = size.height
                    val bgColor = if (isDarkSurface) Color(0xFF050814) else Color(0xFFF1F6FC)
                    val cyanCenter = Offset(w * 0.18f, h * 0.12f)
                    val cyanRadius = (w * 0.72f).coerceAtLeast(1f)
                    val cyanBrush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xFF06B6D4).copy(alpha = if (isDarkSurface) 0.14f else 0.08f),
                            Color.Transparent
                        ),
                        center = cyanCenter,
                        radius = cyanRadius
                    )
                    val indigoCenter = Offset(w * 0.88f, h * 0.28f)
                    val indigoRadius = (w * 0.65f).coerceAtLeast(1f)
                    val indigoBrush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xFF6366F1).copy(alpha = if (isDarkSurface) 0.14f else 0.07f),
                            Color.Transparent
                        ),
                        center = indigoCenter,
                        radius = indigoRadius
                    )
                    onDrawBehind {
                        drawRect(color = bgColor)
                        drawCircle(brush = cyanBrush, radius = cyanRadius, center = cyanCenter)
                        drawCircle(brush = indigoBrush, radius = indigoRadius, center = indigoCenter)
                    }
                }
        )

        Scaffold(
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopAppBar(
                    title = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                                shape = CircleShape,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(6.dp).size(16.dp)
                                )
                            }
                            Column {
                                Text(
                                    text = when (currentRoute) {
                                        "planner" -> "Kunlik Reja AI"
                                        "copilot" -> "Sado Lens & Ekran AI"
                                        "controls" -> "Ovoz va Boshqaruv"
                                        else -> "Sado AI"
                                    },
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = if (prefs.geminiHdVoiceEnabled) {
                                        "Gemini HD • ${prefs.aiVoiceProfile.geminiVoiceName}"
                                    } else {
                                        "Oflayn Ovoz • Tizim TTS"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    },
                    actions = {
                        if (prefs.onlyOwnerVoiceEnabled && prefs.hasEnrolledVoice) {
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.85f),
                                shape = CircleShape,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f)),
                                modifier = Modifier.padding(end = 12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Shield,
                                        contentDescription = "Voice Match faol",
                                        tint = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Text(
                                        text = "Voice ID",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                }
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        titleContentColor = MaterialTheme.colorScheme.onBackground
                    )
                )
            },
            bottomBar = {
                if (!useRail) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.outline.copy(alpha = 0.32f)
                        ),
                        tonalElevation = 4.dp
                    ) {
                        NavigationBar(
                            containerColor = Color.Transparent
                        ) {
                            SADO_TABS.forEach { tab ->
                                val selected = currentRoute == tab.route
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = {
                                        navController.navigate(tab.route) {
                                            popUpTo("voice") { saveState = true }
                                            launchSingleTop = true
                                            restoreState = true
                                        }
                                    },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = tab.label
                                        )
                                    },
                                    label = { Text(tab.label, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.primary,
                                        selectedTextColor = MaterialTheme.colorScheme.primary,
                                        indicatorColor = MaterialTheme.colorScheme.primaryContainer
                                    ),
                                    modifier = Modifier.testTag("nav_tab_${tab.route}")
                                )
                            }
                        }
                    }
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                Row(modifier = Modifier.fillMaxSize()) {
                    if (useRail) {
                        NavigationRail(
                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)
                        ) {
                            SADO_TABS.forEach { tab ->
                                val selected = currentRoute == tab.route
                                NavigationRailItem(
                                    selected = selected,
                                    onClick = {
                                        navController.navigate(tab.route) {
                                            popUpTo("voice") { saveState = true }
                                            launchSingleTop = true
                                            restoreState = true
                                        }
                                    },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = tab.label
                                        )
                                    },
                                    label = { Text(tab.label) },
                                    modifier = Modifier.testTag("rail_tab_${tab.route}")
                                )
                            }
                        }
                    }

                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        NavHost(
                            navController = navController,
                            startDestination = "voice",
                            modifier = Modifier
                                .widthIn(max = 720.dp)
                                .fillMaxSize()
                        ) {
                            composable("voice") {
                                VoiceHubScreen(
                                    viewModel = viewModel,
                                    onNavigateToTab = { route ->
                                        navController.navigate(route) { launchSingleTop = true }
                                    }
                                )
                            }
                            composable("planner") { PlannerScreen(viewModel = viewModel) }
                            composable("copilot") { ScreenCopilotScreen(viewModel = viewModel) }
                            composable("controls") { ControlCenterScreen(viewModel = viewModel) }
                        }
                    }
                }

                // In-app live subtitle HUD when MainActivity is visible OR system Accessibility overlay is off
                val showInAppSubtitle = prefs.liveSubtitlesEnabled &&
                    liveSubtitle != null &&
                    (mainAppInForeground || !(accConnected && prefs.floatingOrbEnabled && !orbTemporarilyHidden))

                AnimatedVisibility(
                    visible = showInAppSubtitle,
                    enter = fadeIn() + slideInVertically { it / 2 },
                    exit = fadeOut() + slideOutVertically { it / 2 },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    val sub = liveSubtitle
                    if (sub != null) {
                        val accent = if (sub.isUser) Color(0xFF06B6D4) else Color(0xFF10B981)
                        Surface(
                            color = Color(0xEE0B1221),
                            shape = RoundedCornerShape(20.dp),
                            border = BorderStroke(1.2.dp, accent.copy(alpha = 0.85f)),
                            shadowElevation = 10.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                            ) {
                                Text(
                                    text = if (sub.isUser) "● Siz" else "✦ Sado AI",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = accent
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = sub.text,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = Color(0xFFF8FAFC),
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }

        GeminiOpeningAuraOverlay(
            triggerId = geminiRevealTriggerId,
            isListening = isListening || isTranscribing,
            rmsLevel = if (isTranscribing) 0.42f else rmsLevel
        )
    }
}
