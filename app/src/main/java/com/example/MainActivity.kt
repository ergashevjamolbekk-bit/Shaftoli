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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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

        // Step 1: Configure Firebase App Check with launch intent before any UI or ViewModels
        configureAppCheck(this, intent)

        // Restore floating orb visibility whenever user explicitly opens the app
        SadoAgentBus.setOrbTemporarilyHidden(false)
        SadoAgentBus.setVoicePaused(false)

        handleAssistIntent(intent)
        enableEdgeToEdge()

        val settingsStore = SettingsDataStore(applicationContext)

        setContent {
            val prefs by settingsStore.preferencesFlow.collectAsStateWithLifecycle(
                initialValue = com.example.core.SadoPreferences(themeMode = ThemeMode.DARK)
            )
            val closeEventId by SadoAgentBus.closeAppEventId.collectAsStateWithLifecycle()

            LaunchedEffect(closeEventId) {
                if (closeEventId > 0L) {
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
    val geminiRevealEventId by SadoAgentBus.geminiRevealEventId.collectAsStateWithLifecycle()
    val isListening by viewModel.voiceEngine.isListening.collectAsStateWithLifecycle()
    val rmsLevel by viewModel.voiceEngine.rmsLevel.collectAsStateWithLifecycle()
    val liveSubtitle by SadoAgentBus.liveSubtitle.collectAsStateWithLifecycle()
    val accConnected by SadoAccessibilityService.isConnected.collectAsStateWithLifecycle()
    val orbTemporarilyHidden by SadoAgentBus.orbTemporarilyHidden.collectAsStateWithLifecycle()

    val revealScale = remember { Animatable(1f) }

    DisposableEffect(lifecycleOwner, context) {
        SadoAccessibilityService.refreshSystemStates(context)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                SadoAccessibilityService.refreshSystemStates(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(geminiRevealEventId) {
        if (geminiRevealEventId > 0L) {
            revealScale.snapTo(0.96f)
            revealScale.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 360, easing = FastOutSlowInEasing)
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

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = when (currentRoute) {
                                "planner" -> "Kunlik Reja AI"
                                "copilot" -> "Ekran va Xabar AI"
                                "controls" -> "Tizim Boshqaruvi"
                                else -> "Sado AI"
                            },
                            style = MaterialTheme.typography.headlineSmall
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                        titleContentColor = MaterialTheme.colorScheme.onBackground
                    )
                )
            },
            bottomBar = {
                if (!useRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface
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
                                label = { Text(tab.label) },
                                modifier = Modifier.testTag("nav_tab_${tab.route}")
                            )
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
                            containerColor = MaterialTheme.colorScheme.surface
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

                // In-app fallback live subtitle HUD when system Accessibility overlay is off
                val showInAppSubtitle = prefs.liveSubtitlesEnabled &&
                    liveSubtitle != null &&
                    !(accConnected && prefs.floatingOrbEnabled && !orbTemporarilyHidden)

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
                            color = Color(0xEC0B1221),
                            shape = RoundedCornerShape(18.dp),
                            border = BorderStroke(1.2.dp, accent.copy(alpha = 0.85f)),
                            shadowElevation = 8.dp,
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
            triggerId = geminiRevealEventId,
            isListening = isListening,
            rmsLevel = rmsLevel
        )
    }
}
