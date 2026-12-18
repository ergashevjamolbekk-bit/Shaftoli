package com.example.system

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.core.AiVoiceProfile
import com.example.core.SettingsDataStore
import com.example.core.TtsLocaleOption
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private const val TAG = "SadoFloatingOrb"

class SadoFloatingOrbManager(private val context: Context) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val settingsDataStore = SettingsDataStore(context.applicationContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var orbView: SadoFloatingOrbView? = null
    private var orbParams: WindowManager.LayoutParams? = null

    private var subtitleContainer: LinearLayout? = null
    private var subtitleSpeakerView: TextView? = null
    private var subtitleTextView: TextView? = null
    private var subtitleParams: WindowManager.LayoutParams? = null

    private var orbitMenuContainer: FrameLayout? = null
    private var voiceStudioContainer: FrameLayout? = null
    private val screenLensOverlay by lazy { SadoScreenLensOverlay(context, scope) }

    private var observerJob: Job? = null
    private var currentPrefs = com.example.core.SadoPreferences()

    fun attach() {
        if (observerJob != null) return
        SadoTtsManager.ensureInitialized(context.applicationContext)
        observerJob = scope.launch {
            launch {
                settingsDataStore.preferencesFlow.collectLatest { prefs ->
                    currentPrefs = prefs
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
            launch {
                combine(
                    SadoAgentBus.floatingOrbEnabled,
                    SadoAgentBus.orbTemporarilyHidden,
                    SadoAgentBus.mainAppInForeground
                ) { enabled, hidden, inMainApp -> enabled && !hidden && !inMainApp }.collectLatest { visible ->
                    if (visible) {
                        ensureOrbAttached()
                    } else {
                        detachViewsOnly(dismissLens = !SadoAgentBus.floatingOrbEnabled.value)
                    }
                }
            }
            launch {
                SadoAgentBus.orbMode.collectLatest { mode ->
                    orbView?.setOrbMode(mode)
                }
            }
            launch {
                SadoAgentBus.rmsLevel.collectLatest { rms ->
                    orbView?.setTargetRms(rms)
                }
            }
            launch {
                SadoAgentBus.screenLensTranslateEvents.collectLatest {
                    launchScreenLensOverlay()
                }
            }
            launch {
                combine(
                    SadoAgentBus.liveSubtitle,
                    SadoAgentBus.liveSubtitlesEnabled,
                    SadoAgentBus.orbTemporarilyHidden
                ) { subtitle, enabled, hidden ->
                    if (enabled && !hidden) subtitle else null
                }.collectLatest { subtitle ->
                    updateSubtitleOverlay(subtitle)
                }
            }
        }
    }

    private fun launchScreenLensOverlay() {
        dismissOrbitMenu()
        dismissVoiceStudio()
        screenLensOverlay.startScreenLensTranslation { hide ->
            SadoAgentBus.setOrbTemporarilyHidden(hide)
        }
    }

    fun detach() {
        mainHandler.removeCallbacksAndMessages(null)
        observerJob?.cancel()
        observerJob = null
        detachViewsOnly(dismissLens = true)
        scope.cancel()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureOrbAttached() {
        if (orbView != null) return
        try {
            val dm = context.resources.displayMetrics
            val orbSizePx = dp(86f).toInt()
            val params = WindowManager.LayoutParams(
                orbSizePx,
                orbSizePx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = dm.widthPixels - orbSizePx - dp(10f).toInt()
                y = (dm.heightPixels * 0.56f).toInt()
            }

            val view = SadoFloatingOrbView(context).apply {
                contentDescription = "Sado AI ovozli agent tugmasi"
            }

            var initialX = 0
            var initialY = 0
            var downRawX = 0f
            var downRawY = 0f
            var downTime = 0L
            var longPressTriggered = false
            var isDragging = false

            val longPressRunnable = Runnable {
                if (!isDragging && !longPressTriggered) {
                    longPressTriggered = true
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    view.animate().scaleX(1.08f).scaleY(1.08f).setDuration(130).start()
                    showOrbitMenu()
                }
            }

            view.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        downRawX = event.rawX
                        downRawY = event.rawY
                        downTime = SystemClock.uptimeMillis()
                        longPressTriggered = false
                        isDragging = false
                        mainHandler.removeCallbacks(longPressRunnable)
                        mainHandler.postDelayed(longPressRunnable, 420L)
                        view.animate().scaleX(0.91f).scaleY(0.91f).setDuration(110).start()
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).toInt()
                        val dy = (event.rawY - downRawY).toInt()
                        if (abs(dx) > 14 || abs(dy) > 14) {
                            isDragging = true
                            mainHandler.removeCallbacks(longPressRunnable)
                            if (orbitMenuContainer != null) {
                                dismissOrbitMenu()
                            }
                            params.x = (initialX + dx).coerceIn(
                                -dp(10f).toInt(),
                                dm.widthPixels - orbSizePx + dp(10f).toInt()
                            )
                            params.y = (initialY + dy).coerceIn(
                                dp(24f).toInt(),
                                dm.heightPixels - orbSizePx - dp(24f).toInt()
                            )
                            try {
                                windowManager.updateViewLayout(view, params)
                            } catch (_: Exception) {
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        mainHandler.removeCallbacks(longPressRunnable)
                        view.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                        val dx = abs(event.rawX - downRawX)
                        val dy = abs(event.rawY - downRawY)
                        if (event.actionMasked == MotionEvent.ACTION_UP && !longPressTriggered && !isDragging && dx < 16f && dy < 16f) {
                            onOrbTappedTogglePause()
                        }
                        true
                    }
                    else -> false
                }
            }

            windowManager.addView(view, params)
            orbView = view
            orbParams = params
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach floating AI orb overlay", e)
        }
    }

    private fun onOrbTappedTogglePause() {
        if (orbitMenuContainer != null) {
            dismissOrbitMenu()
            return
        }
        val mode = SadoAgentBus.orbMode.value
        val currentlyPaused = SadoAgentBus.isVoicePaused.value || mode == AgentOrbMode.PAUSED

        if (currentlyPaused) {
            SadoAgentBus.setVoicePaused(false)
            startOrResumeVoiceCapture()
        } else if (
            mode == AgentOrbMode.LISTENING ||
            mode == AgentOrbMode.SPEAKING ||
            mode == AgentOrbMode.PROCESSING ||
            mode == AgentOrbMode.WAKE_STANDBY ||
            SadoAgentBus.appMicBusy.value ||
            SadoAgentBus.isAgentRunning.value ||
            SadoTtsManager.isSpeaking.value
        ) {
            SadoAgentBus.setVoicePaused(true)
            SadoAgentBus.showSubtitle(
                speaker = "Sado AI",
                text = "Pauza — ovozli suhbat va tinglash to'xtatildi",
                isUser = false,
                autoClearMs = 2400L
            )
        } else {
            SadoAgentBus.setVoicePaused(false)
            startOrResumeVoiceCapture()
        }
    }

    private fun startOrResumeVoiceCapture() {
        SadoAgentBus.triggerGeminiReveal()
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            try {
                if (!SadoWakeService.isRunning.value) {
                    SadoWakeService.start(context, SadoAgentBus.wakeWord.value)
                }
                SadoAgentBus.requestServiceActiveListen(fromOverlayTap = true)
            } catch (e: Exception) {
                Log.w(TAG, "Falling back to MainActivity voice capture from orb", e)
                openMainApp(startListening = true)
            }
        } else {
            openMainApp(startListening = true)
        }
    }

    private fun showOrbitMenu() {
        if (orbitMenuContainer != null) return
        dismissVoiceStudio()
        val oParams = orbParams ?: return
        val dm = context.resources.displayMetrics
        val orbSize = dp(86f)
        val orbCenterX = (oParams.x + orbSize / 2f).coerceIn(dp(44f), dm.widthPixels - dp(44f))
        val orbCenterY = (oParams.y + orbSize / 2f).coerceIn(dp(90f), dm.heightPixels - dp(120f))

        try {
            val root = FrameLayout(context).apply {
                setBackgroundColor(Color.argb(138, 4, 8, 22))
                alpha = 0f
                setOnClickListener { dismissOrbitMenu() }
            }

            val orbitRadius = dp(126f)
            val isOnRightHalf = orbCenterX > dm.widthPixels * 0.5f
            // Fan arc toward open screen side
            val anglesDeg = if (isOnRightHalf) {
                listOf(122f, 160f, 200f, 238f)
            } else {
                listOf(-58f, -20f, 20f, 58f)
            }

            data class OrbitAction(
                val title: String,
                val iconRes: Int,
                val colorHex: Int,
                val onClick: () -> Unit
            )

            val actions = listOf(
                OrbitAction(
                    title = "Sozlamalar",
                    iconRes = R.drawable.ic_orb_settings,
                    colorHex = Color.parseColor("#06B6D4"),
                    onClick = {
                        dismissOrbitMenu()
                        openMainApp(navTarget = "controls")
                    }
                ),
                OrbitAction(
                    title = "Ekranni tarjima",
                    iconRes = R.drawable.ic_orb_translate,
                    colorHex = Color.parseColor("#6366F1"),
                    onClick = {
                        dismissOrbitMenu()
                        launchScreenLensOverlay()
                    }
                ),
                OrbitAction(
                    title = "AI ovozi",
                    iconRes = R.drawable.ic_orb_voice,
                    colorHex = Color.parseColor("#10B981"),
                    onClick = {
                        dismissOrbitMenu()
                        showVoiceStudioOverlay()
                    }
                ),
                OrbitAction(
                    title = "Ilovani yopish",
                    iconRes = R.drawable.ic_orb_power,
                    colorHex = Color.parseColor("#F43F5E"),
                    onClick = {
                        dismissOrbitMenu()
                        closeEntireApp()
                    }
                )
            )

            val podW = dp(96f)
            val podH = dp(82f)
            val nodeCenters = mutableListOf<Pair<Float, Float>>()

            actions.forEachIndexed { idx, _ ->
                val rad = anglesDeg[idx] * (PI / 180.0)
                val rawCx = orbCenterX + (cos(rad) * orbitRadius).toFloat()
                val rawCy = orbCenterY + (sin(rad) * orbitRadius).toFloat()
                val cx = rawCx.coerceIn(podW * 0.56f, dm.widthPixels - podW * 0.56f)
                val cy = rawCy.coerceIn(dp(64f), dm.heightPixels - dp(72f))
                nodeCenters.add(cx to cy)
            }

            // Luminous custom Canvas backdrop connecting orb to each satellite node
            val backdropCanvas = OrbitBackdropCanvasView(
                context = context,
                anchorX = orbCenterX,
                anchorY = orbCenterY,
                nodes = nodeCenters,
                nodeColors = actions.map { it.colorHex }
            )
            root.addView(
                backdropCanvas,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )

            // Central mini badge reminding user they can dismiss or toggle pause
            val centerHint = TextView(context).apply {
                text = if (SadoAgentBus.isVoicePaused.value) "Pauzada" else "Sado AI"
                setTextColor(Color.parseColor("#E2E8F0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(10f).toInt(), dp(4f).toInt(), dp(10f).toInt(), dp(4f).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = dp(12f)
                    setColor(Color.parseColor("#D90F172A"))
                    setStroke(dp(1f).toInt(), Color.parseColor("#8806B6D4"))
                }
            }
            val hintLp = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = (orbCenterX - dp(32f)).toInt().coerceIn(8, dm.widthPixels - dp(80f).toInt())
                topMargin = (orbCenterY + dp(46f)).toInt().coerceAtMost(dm.heightPixels - dp(40f).toInt())
            }
            root.addView(centerHint, hintLp)

            // Add 4 animated glassmorphic satellite pods
            actions.forEachIndexed { idx, action ->
                val (cx, cy) = nodeCenters[idx]
                val pod = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    isClickable = true
                    isFocusable = true
                    alpha = 0f
                    scaleX = 0.35f
                    scaleY = 0.35f
                    translationX = (orbCenterX - cx) * 0.55f
                    translationY = (orbCenterY - cy) * 0.55f
                    setOnClickListener { action.onClick() }
                }

                val circleSize = dp(52f).toInt()
                val iconCircle = FrameLayout(context).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(
                            Color.argb(235, 15, 23, 42),
                            Color.argb(220, 22, 34, 62)
                        )
                    ).apply {
                        shape = GradientDrawable.OVAL
                        setStroke(dp(2f).toInt(), action.colorHex)
                    }
                    elevation = dp(10f)
                }
                val iconView = ImageView(context).apply {
                    setImageResource(action.iconRes)
                    setColorFilter(Color.WHITE)
                    contentDescription = action.title
                }
                val iconLp = FrameLayout.LayoutParams(dp(24f).toInt(), dp(24f).toInt()).apply {
                    gravity = Gravity.CENTER
                }
                iconCircle.addView(iconView, iconLp)
                pod.addView(iconCircle, LinearLayout.LayoutParams(circleSize, circleSize))

                val labelView = TextView(context).apply {
                    text = action.title
                    setTextColor(Color.parseColor("#F8FAFC"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 1
                    setPadding(dp(9f).toInt(), dp(3f).toInt(), dp(9f).toInt(), dp(3f).toInt())
                    background = GradientDrawable().apply {
                        cornerRadius = dp(10f)
                        setColor(Color.parseColor("#E60B1221"))
                        setStroke(dp(1f).toInt(), Color.argb(140, Color.red(action.colorHex), Color.green(action.colorHex), Color.blue(action.colorHex)))
                    }
                }
                val labelLp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(5f).toInt()
                }
                pod.addView(labelView, labelLp)

                val podLp = FrameLayout.LayoutParams(podW.toInt(), podH.toInt()).apply {
                    leftMargin = (cx - podW / 2f).toInt()
                    topMargin = (cy - dp(26f)).toInt()
                }
                root.addView(pod, podLp)

                pod.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationX(0f)
                    .translationY(0f)
                    .setStartDelay(idx * 45L)
                    .setDuration(260L)
                    .setInterpolator(OvershootInterpolator(1.25f))
                    .start()
            }

            val menuParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )

            windowManager.addView(root, menuParams)
            orbitMenuContainer = root
            root.animate().alpha(1f).setDuration(180L).start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to display orbit menu", e)
        }
    }

    private fun dismissOrbitMenu() {
        orbitMenuContainer?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        orbitMenuContainer = null
    }

    private fun showVoiceStudioOverlay() {
        if (voiceStudioContainer != null) return
        try {
            val scrim = FrameLayout(context).apply {
                setBackgroundColor(Color.argb(150, 4, 8, 22))
                alpha = 0f
                setOnClickListener { dismissVoiceStudio() }
            }

            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20f).toInt(), dp(18f).toInt(), dp(20f).toInt(), dp(18f).toInt())
                isClickable = true
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.parseColor("#F50B1324"), Color.parseColor("#F5111C33"))
                ).apply {
                    cornerRadius = dp(24f)
                    setStroke(dp(1.5f).toInt(), Color.parseColor("#8806B6D4"))
                }
                elevation = dp(18f)
            }

            val titleTv = TextView(context).apply {
                text = "Gemini HD Ovoz Studiyasi"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTypeface(typeface, Typeface.BOLD)
            }
            val subTv = TextView(context).apply {
                text = "Tiniq tabiiy o'zbek ovozini tanlang — darhol sinab gapiradi"
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            }
            card.addView(titleTv)
            card.addView(subTv, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4f).toInt(); bottomMargin = dp(12f).toInt() })

            val profileButtons = mutableListOf<Pair<AiVoiceProfile, TextView>>()
            val localeButtons = mutableListOf<Pair<TtsLocaleOption, TextView>>()

            fun refreshStudioSelection() {
                profileButtons.forEach { (profile, btn) ->
                    val selected = currentPrefs.aiVoiceProfile == profile
                    val accent = profile.accentHex.toInt()
                    btn.background = GradientDrawable().apply {
                        cornerRadius = dp(14f)
                        setColor(if (selected) Color.argb(65, Color.red(accent), Color.green(accent), Color.blue(accent)) else Color.parseColor("#182238"))
                        setStroke(dp(if (selected) 2f else 1f).toInt(), if (selected) accent else Color.parseColor("#334155"))
                    }
                    btn.setTextColor(if (selected) Color.WHITE else Color.parseColor("#CBD5E1"))
                }
                localeButtons.forEach { (loc, btn) ->
                    val selected = currentPrefs.ttsLocaleTag == loc.tag
                    btn.background = GradientDrawable().apply {
                        cornerRadius = dp(12f)
                        setColor(if (selected) Color.parseColor("#164E63") else Color.parseColor("#182238"))
                        setStroke(dp(1f).toInt(), if (selected) Color.parseColor("#06B6D4") else Color.parseColor("#334155"))
                    }
                    btn.setTextColor(if (selected) Color.WHITE else Color.parseColor("#CBD5E1"))
                }
            }

            AiVoiceProfile.entries.forEach { profile ->
                val btn = TextView(context).apply {
                    text = "${profile.titleUz}  •  ${profile.subtitleUz}"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt(), dp(12f).toInt())
                    setOnClickListener {
                        currentPrefs = currentPrefs.copy(aiVoiceProfile = profile)
                        scope.launch { settingsDataStore.setAiVoiceProfile(profile) }
                        refreshStudioSelection()
                        SadoTtsManager.speakSample(
                            context = context,
                            profile = profile,
                            localeTag = currentPrefs.ttsLocaleTag,
                            geminiHdVoice = currentPrefs.geminiHdVoiceEnabled
                        )
                    }
                }
                profileButtons.add(profile to btn)
                card.addView(
                    btn,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8f).toInt() }
                )
            }

            val locHeader = TextView(context).apply {
                text = "Ovoz dvigateli tili:"
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }
            card.addView(locHeader, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6f).toInt(); bottomMargin = dp(6f).toInt() })

            val localeRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            TtsLocaleOption.entries.take(4).forEachIndexed { idx, opt ->
                val chip = TextView(context).apply {
                    text = when (opt) {
                        TtsLocaleOption.AUTO -> "Avto"
                        TtsLocaleOption.UZBEK -> "O'zbek"
                        TtsLocaleOption.TURKISH -> "Turk"
                        TtsLocaleOption.RUSSIAN -> "Rus"
                        TtsLocaleOption.ENGLISH -> "Eng"
                    }
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(dp(10f).toInt(), dp(9f).toInt(), dp(10f).toInt(), dp(9f).toInt())
                    setOnClickListener {
                        currentPrefs = currentPrefs.copy(ttsLocaleTag = opt.tag)
                        scope.launch { settingsDataStore.setTtsLocaleTag(opt.tag) }
                        refreshStudioSelection()
                        SadoTtsManager.speakSample(
                            context = context,
                            profile = currentPrefs.aiVoiceProfile,
                            localeTag = opt.tag,
                            geminiHdVoice = currentPrefs.geminiHdVoiceEnabled
                        )
                    }
                }
                localeButtons.add(opt to chip)
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < 3) rightMargin = dp(6f).toInt()
                }
                localeRow.addView(chip, lp)
            }
            card.addView(localeRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12f).toInt() })

            // Subtitle Quick Toggle inside Studio
            val subtitleBtn = TextView(context).apply {
                fun updateLabel() {
                    val on = currentPrefs.liveSubtitlesEnabled
                    text = if (on) "Ekrandagi jonli subtitrlar: YOQILGAN ✓" else "Ekrandagi jonli subtitrlar: O'CHIRILGAN"
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12f)
                        setColor(if (on) Color.parseColor("#064E3B") else Color.parseColor("#1E293B"))
                        setStroke(dp(1f).toInt(), if (on) Color.parseColor("#10B981") else Color.parseColor("#475569"))
                    }
                    setTextColor(Color.WHITE)
                }
                updateLabel()
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(12f).toInt(), dp(10f).toInt(), dp(12f).toInt(), dp(10f).toInt())
                setOnClickListener {
                    val next = !currentPrefs.liveSubtitlesEnabled
                    currentPrefs = currentPrefs.copy(liveSubtitlesEnabled = next)
                    SadoAgentBus.setLiveSubtitlesEnabled(next)
                    scope.launch { settingsDataStore.setLiveSubtitlesEnabled(next) }
                    updateLabel()
                }
            }
            card.addView(subtitleBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12f).toInt() })

            // Bottom Actions: Test Voice + Close
            val actionRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val sysTtsBtn = TextView(context).apply {
                text = "Tizim TTS"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#38BDF8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(12f).toInt(), dp(11f).toInt(), dp(12f).toInt(), dp(11f).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = dp(12f)
                    setColor(Color.parseColor("#0F172A"))
                    setStroke(dp(1f).toInt(), Color.parseColor("#38BDF8"))
                }
                setOnClickListener {
                    dismissVoiceStudio()
                    SadoTtsManager.openSystemTtsSettings(context)
                }
            }
            val closeBtn = TextView(context).apply {
                text = "Tayyor ✓"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#04121F"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(14f).toInt(), dp(11f).toInt(), dp(14f).toInt(), dp(11f).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = dp(12f)
                    setColor(Color.parseColor("#06B6D4"))
                }
                setOnClickListener { dismissVoiceStudio() }
            }
            actionRow.addView(sysTtsBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8f).toInt()
            })
            actionRow.addView(closeBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f))
            card.addView(actionRow)

            refreshStudioSelection()

            val dm = context.resources.displayMetrics
            val cardWidth = (dm.widthPixels - dp(36f).toInt()).coerceAtMost(dp(380f).toInt())
            val cardLp = FrameLayout.LayoutParams(cardWidth, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER
            }
            scrim.addView(card, cardLp)

            val studioParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            windowManager.addView(scrim, studioParams)
            voiceStudioContainer = scrim
            scrim.animate().alpha(1f).setDuration(200L).start()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show Voice Studio overlay", e)
            openMainApp(openVoiceStudio = true)
        }
    }

    private fun dismissVoiceStudio() {
        voiceStudioContainer?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        voiceStudioContainer = null
    }

    private fun closeEntireApp() {
        SadoAgentBus.setVoicePaused(true)
        SadoTtsManager.stop()
        SadoWakeService.stop(context)
        SadoAgentBus.setOrbTemporarilyHidden(true)
        SadoAgentBus.clearSubtitle()
        SadoAgentBus.requestCloseApp()
    }

    private fun openMainApp(
        startListening: Boolean = false,
        navTarget: String? = null,
        translateText: String? = null,
        openVoiceStudio: Boolean = false
    ) {
        SadoAgentBus.triggerGeminiReveal()
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_ASSIST
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_START_VOICE_LISTENING, startListening)
            if (!navTarget.isNullOrBlank()) {
                putExtra(MainActivity.EXTRA_NAV_TARGET, navTarget)
            }
            if (!translateText.isNullOrBlank()) {
                putExtra(MainActivity.EXTRA_TRANSLATE_SCREEN_TEXT, translateText)
            }
            if (openVoiceStudio) {
                putExtra(MainActivity.EXTRA_OPEN_VOICE_STUDIO, true)
            }
        }
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open MainActivity from orb", e)
        }
    }

    private fun updateSubtitleOverlay(subtitle: LiveSubtitle?) {
        if (subtitle == null || subtitle.text.isBlank() || orbView == null || !SadoAgentBus.floatingOrbEnabled.value) {
            removeSubtitleView()
            return
        }
        try {
            if (subtitleContainer == null) {
                val container = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16f).toInt(), dp(10f).toInt(), dp(16f).toInt(), dp(11f).toInt())
                    elevation = dp(12f)
                }
                val speakerTv = TextView(context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTypeface(typeface, Typeface.BOLD)
                }
                val textTv = TextView(context).apply {
                    setTextColor(Color.parseColor("#F8FAFC"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                }
                container.addView(speakerTv)
                container.addView(textTv, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2f).toInt() })

                val dm = context.resources.displayMetrics
                val maxW = (dm.widthPixels - dp(36f).toInt()).coerceAtMost(dp(420f).toInt())
                val params = WindowManager.LayoutParams(
                    maxW,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    y = dp(84f).toInt()
                }
                windowManager.addView(container, params)
                subtitleContainer = container
                subtitleSpeakerView = speakerTv
                subtitleTextView = textTv
                subtitleParams = params
            }

            val accent = if (subtitle.isUser) Color.parseColor("#06B6D4") else Color.parseColor("#10B981")
            subtitleContainer?.background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    Color.parseColor("#EB0A1122"),
                    Color.parseColor("#EB131D35")
                )
            ).apply {
                cornerRadius = dp(20f)
                setStroke(dp(1.4f).toInt(), accent)
            }
            subtitleSpeakerView?.apply {
                text = if (subtitle.isUser) "● Siz" else "✦ Sado AI"
                setTextColor(accent)
            }
            subtitleTextView?.text = subtitle.text
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update live subtitle overlay", e)
        }
    }

    private fun removeSubtitleView() {
        subtitleContainer?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        subtitleContainer = null
        subtitleSpeakerView = null
        subtitleTextView = null
        subtitleParams = null
    }

    private fun detachViewsOnly(dismissLens: Boolean = false) {
        if (dismissLens) {
            screenLensOverlay.dismiss()
        }
        dismissOrbitMenu()
        dismissVoiceStudio()
        removeSubtitleView()
        orbView?.let { view ->
            view.stopAnimator()
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        orbView = null
        orbParams = null
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)
}

private class OrbitBackdropCanvasView(
    context: Context,
    private val anchorX: Float,
    private val anchorY: Float,
    private val nodes: List<Pair<Float, Float>>,
    private val nodeColors: List<Int>
) : View(context) {

    private val spokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1.8f, resources.displayMetrics)
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 2.2f, resources.displayMetrics)
    }
    private val anchorRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 2.5f, resources.displayMetrics)
        color = Color.argb(175, 6, 182, 212)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val anchorRadius = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 44f, resources.displayMetrics)
        canvas.drawCircle(anchorX, anchorY, anchorRadius, anchorRingPaint)

        nodes.forEachIndexed { idx, (nx, ny) ->
            val col = nodeColors[idx]
            spokePaint.shader = LinearGradient(
                anchorX, anchorY, nx, ny,
                Color.argb(160, 6, 182, 212),
                Color.argb(210, Color.red(col), Color.green(col), Color.blue(col)),
                Shader.TileMode.CLAMP
            )
            canvas.drawLine(anchorX, anchorY, nx, ny, spokePaint)
        }

        if (nodes.size >= 2) {
            val arcRect = RectF(
                anchorX - TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 126f, resources.displayMetrics),
                anchorY - TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 126f, resources.displayMetrics),
                anchorX + TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 126f, resources.displayMetrics),
                anchorY + TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 126f, resources.displayMetrics)
            )
            arcPaint.shader = LinearGradient(
                arcRect.left, arcRect.top, arcRect.right, arcRect.bottom,
                intArrayOf(
                    Color.argb(95, 16, 185, 129),
                    Color.argb(120, 6, 182, 212),
                    Color.argb(120, 99, 102, 241),
                    Color.argb(95, 244, 63, 94)
                ),
                null,
                Shader.TileMode.CLAMP
            )
            val isLeftArc = nodes.first().first < anchorX
            canvas.drawArc(arcRect, if (isLeftArc) 118f else -62f, 124f, false, arcPaint)
        }
    }
}

private class SadoFloatingOrbView(context: Context) : View(context) {

    private var orbMode = AgentOrbMode.IDLE
    private var targetRms = 0f
    private var smoothedRms = 0f
    private var phase = 0f

    private val auroraColors = intArrayOf(
        Color.parseColor("#10B981"),
        Color.parseColor("#06B6D4"),
        Color.parseColor("#6366F1"),
        Color.parseColor("#A855F7"),
        Color.parseColor("#10B981")
    )

    private val sweepMatrix = Matrix()
    private var sweepShader: SweepGradient? = null
    private var auraHotShader: RadialGradient? = null
    private var auraIdleShader: RadialGradient? = null
    private var auraPausedShader: RadialGradient? = null
    private var coreHotShader: RadialGradient? = null
    private var coreIdleShader: RadialGradient? = null
    private var corePausedShader: RadialGradient? = null

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val waveBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val pauseBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FDE68A")
    }

    private val animator = ValueAnimator.ofFloat(0f, (Math.PI * 2.0).toFloat()).apply {
        duration = 2400L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { anim ->
            phase = anim.animatedValue as Float
            val smoothing = if (targetRms > smoothedRms) 0.35f else 0.14f
            smoothedRms += (targetRms - smoothedRms) * smoothing
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animator.isStarted) {
            animator.start()
        }
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    fun setOrbMode(mode: AgentOrbMode) {
        orbMode = mode
        invalidate()
    }

    fun setTargetRms(rms: Float) {
        targetRms = rms.coerceIn(0f, 1f)
    }

    fun stopAnimator() {
        animator.cancel()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val minDim = w.coerceAtMost(h).toFloat()
        if (minDim <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        sweepShader = SweepGradient(cx, cy, auroraColors, null)

        val auraRadius = minDim * 0.49f
        auraHotShader = RadialGradient(
            cx, cy, auraRadius,
            intArrayOf(
                Color.argb(190, 6, 182, 212),
                Color.argb(95, 168, 85, 247),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.25f, 0.7f, 1f),
            Shader.TileMode.CLAMP
        )
        auraIdleShader = RadialGradient(
            cx, cy, auraRadius,
            intArrayOf(
                Color.argb(85, 6, 182, 212),
                Color.argb(42, 168, 85, 247),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.25f, 0.7f, 1f),
            Shader.TileMode.CLAMP
        )
        auraPausedShader = RadialGradient(
            cx, cy, auraRadius,
            intArrayOf(
                Color.argb(90, 245, 158, 11),
                Color.argb(30, 100, 116, 139),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.25f, 0.7f, 1f),
            Shader.TileMode.CLAMP
        )

        val baseCore = minDim * 0.30f
        coreHotShader = RadialGradient(
            cx - baseCore * 0.25f,
            cy - baseCore * 0.25f,
            baseCore * 1.3f,
            intArrayOf(Color.parseColor("#06B6D4"), Color.parseColor("#4F46E5"), Color.parseColor("#0B1220")),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        coreIdleShader = RadialGradient(
            cx - baseCore * 0.25f,
            cy - baseCore * 0.25f,
            baseCore * 1.3f,
            intArrayOf(Color.parseColor("#0F2942"), Color.parseColor("#0A1324")),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
        corePausedShader = RadialGradient(
            cx - baseCore * 0.25f,
            cy - baseCore * 0.25f,
            baseCore * 1.3f,
            intArrayOf(Color.parseColor("#292524"), Color.parseColor("#0F172A")),
            floatArrayOf(0f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val minDim = width.coerceAtMost(height).toFloat()
        if (minDim <= 0f) return

        val idleBreath = 0.5f + 0.5f * sin(phase * 1.5f)
        val isPaused = orbMode == AgentOrbMode.PAUSED
        val isHot = orbMode == AgentOrbMode.LISTENING ||
            orbMode == AgentOrbMode.PROCESSING ||
            orbMode == AgentOrbMode.SPEAKING

        val reactiveBoost = when (orbMode) {
            AgentOrbMode.LISTENING -> 0.14f + smoothedRms * 0.38f
            AgentOrbMode.SPEAKING -> 0.16f + 0.18f * abs(sin(phase * 3f))
            AgentOrbMode.PROCESSING -> 0.14f + 0.12f * idleBreath
            AgentOrbMode.WAKE_STANDBY -> 0.04f + smoothedRms * 0.22f + idleBreath * 0.05f
            AgentOrbMode.PAUSED -> 0f
            AgentOrbMode.IDLE -> idleBreath * 0.04f
        }

        val coreRadius = minDim * (0.27f + reactiveBoost * 0.12f)
        val outerGlowRadius = minDim * (0.46f + reactiveBoost * 0.08f)

        glowPaint.shader = when {
            isPaused -> auraPausedShader
            isHot -> auraHotShader
            else -> auraIdleShader
        }
        glowPaint.alpha = when {
            isPaused -> 180
            isHot -> (185 + (smoothedRms * 70).toInt()).coerceAtMost(255)
            else -> 200
        }
        canvas.drawCircle(cx, cy, outerGlowRadius, glowPaint)

        if (!isPaused) {
            val waveRadius = coreRadius * (1.22f + smoothedRms * 0.42f + idleBreath * 0.08f)
            ringPaint.shader = null
            ringPaint.color = if (isHot) Color.argb(180, 16, 185, 129) else Color.argb(95, 6, 182, 212)
            ringPaint.strokeWidth = dp(1.8f)
            canvas.drawCircle(cx, cy, waveRadius, ringPaint)

            sweepMatrix.setRotate(Math.toDegrees(phase.toDouble()).toFloat() * (if (isHot) 2f else 1f), cx, cy)
            sweepShader?.setLocalMatrix(sweepMatrix)
            ringPaint.shader = sweepShader
            ringPaint.strokeWidth = dp(if (isHot) 3.4f else 2.4f)
            canvas.drawCircle(cx, cy, coreRadius * 1.07f, ringPaint)
        } else {
            ringPaint.shader = null
            ringPaint.color = Color.argb(180, 245, 158, 11)
            ringPaint.strokeWidth = dp(2.4f)
            canvas.drawCircle(cx, cy, coreRadius * 1.08f, ringPaint)
        }

        corePaint.shader = when {
            isPaused -> corePausedShader
            isHot -> coreHotShader
            else -> coreIdleShader
        }
        canvas.drawCircle(cx, cy, coreRadius, corePaint)

        if (isPaused) {
            val barW = dp(4.2f)
            val barH = coreRadius * 0.68f
            val gap = dp(5f)
            val corner = dp(2f)
            canvas.drawRoundRect(
                cx - gap / 2f - barW,
                cy - barH / 2f,
                cx - gap / 2f,
                cy + barH / 2f,
                corner, corner, pauseBarPaint
            )
            canvas.drawRoundRect(
                cx + gap / 2f,
                cy - barH / 2f,
                cx + gap / 2f + barW,
                cy + barH / 2f,
                corner, corner, pauseBarPaint
            )
        } else {
            val barCount = 5
            val spacing = coreRadius * 0.26f
            val startX = cx - spacing * (barCount - 1) / 2f
            waveBarPaint.strokeWidth = dp(2.3f)
            for (i in 0 until barCount) {
                val offsetPhase = phase * (if (isHot) 5f else 2f) + i * 0.9f
                val centerBias = 1f - abs(i - 2) * 0.18f
                val amplitude = when (orbMode) {
                    AgentOrbMode.LISTENING -> (0.22f + smoothedRms * 0.85f * abs(sin(offsetPhase))).coerceIn(0.18f, 1f)
                    AgentOrbMode.SPEAKING -> (0.25f + 0.65f * abs(sin(offsetPhase))).coerceIn(0.2f, 1f)
                    AgentOrbMode.PROCESSING -> (0.25f + 0.55f * abs(sin(phase * 4f + i))).coerceIn(0.2f, 0.9f)
                    AgentOrbMode.WAKE_STANDBY -> (0.18f + smoothedRms * 0.55f + 0.15f * abs(sin(offsetPhase))).coerceIn(0.15f, 0.85f)
                    AgentOrbMode.IDLE, AgentOrbMode.PAUSED -> (0.18f + 0.14f * abs(sin(offsetPhase))).coerceIn(0.14f, 0.45f)
                }
                val halfH = coreRadius * 0.50f * amplitude * centerBias
                val bx = startX + i * spacing
                canvas.drawLine(bx, cy - halfH, bx, cy + halfH, waveBarPaint)
            }
        }
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
}
