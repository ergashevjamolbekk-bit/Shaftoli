package com.example.system

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.example.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sin

private const val TAG = "SadoFloatingOrb"

class SadoFloatingOrbManager(private val context: Context) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var orbView: SadoFloatingOrbView? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var captionView: TextView? = null
    private var captionParams: WindowManager.LayoutParams? = null
    private var observerJob: Job? = null

    fun attach() {
        if (observerJob != null) return
        observerJob = scope.launch {
            launch {
                SadoAgentBus.floatingOrbEnabled.collectLatest { enabled ->
                    if (enabled) ensureOrbAttached() else detachViewsOnly()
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
                SadoAgentBus.liveCaption.collectLatest { caption ->
                    updateCaptionOverlay(caption)
                }
            }
        }
    }

    fun detach() {
        observerJob?.cancel()
        observerJob = null
        detachViewsOnly()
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
            var longPressHandled = false

            view.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        downRawX = event.rawX
                        downRawY = event.rawY
                        downTime = SystemClock.uptimeMillis()
                        longPressHandled = false
                        view.animate().scaleX(0.92f).scaleY(0.92f).setDuration(110).start()
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).toInt()
                        val dy = (event.rawY - downRawY).toInt()
                        if (abs(dx) > 10 || abs(dy) > 10) {
                            params.x = (initialX + dx).coerceIn(-dp(10f).toInt(), dm.widthPixels - orbSizePx + dp(10f).toInt())
                            params.y = (initialY + dy).coerceIn(dp(24f).toInt(), dm.heightPixels - orbSizePx - dp(24f).toInt())
                            try {
                                windowManager.updateViewLayout(view, params)
                                syncCaptionPosition()
                            } catch (_: Exception) {
                            }
                        } else if (!longPressHandled && SystemClock.uptimeMillis() - downTime > 580L) {
                            longPressHandled = true
                            openMainAppWithGeminiReveal(startListening = false)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        view.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                        val dx = abs(event.rawX - downRawX)
                        val dy = abs(event.rawY - downRawY)
                        val elapsed = SystemClock.uptimeMillis() - downTime
                        if (event.actionMasked == MotionEvent.ACTION_UP && !longPressHandled && dx < 16f && dy < 16f) {
                            if (elapsed >= 580L) {
                                openMainAppWithGeminiReveal(startListening = false)
                            } else {
                                onOrbTapped()
                            }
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

    private fun onOrbTapped() {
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
                openMainAppWithGeminiReveal(startListening = true)
            }
        } else {
            openMainAppWithGeminiReveal(startListening = true)
        }
    }

    private fun openMainAppWithGeminiReveal(startListening: Boolean) {
        SadoAgentBus.triggerGeminiReveal()
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_ASSIST
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_START_VOICE_LISTENING, startListening)
        }
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open MainActivity from orb", e)
        }
    }

    private fun updateCaptionOverlay(caption: String) {
        if (caption.isBlank() || orbView == null || !SadoAgentBus.floatingOrbEnabled.value) {
            removeCaptionView()
            return
        }
        try {
            val view = captionView ?: TextView(context).apply {
                setTextColor(Color.parseColor("#F8FAFC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(14f).toInt(), dp(9f).toInt(), dp(14f).toInt(), dp(9f).toInt())
                maxWidth = dp(240f).toInt()
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(
                        Color.parseColor("#E60F172A"),
                        Color.parseColor("#E616233B")
                    )
                ).apply {
                    cornerRadius = dp(18f)
                    setStroke(dp(1.2f).toInt(), Color.parseColor("#9906B6D4"))
                }
                elevation = dp(8f)
            }.also { tv ->
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                }
                windowManager.addView(tv, params)
                captionView = tv
                captionParams = params
            }
            view.text = caption
            syncCaptionPosition()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update floating caption", e)
        }
    }

    private fun syncCaptionPosition() {
        val tv = captionView ?: return
        val cParams = captionParams ?: return
        val oParams = orbParams ?: return
        val dm = context.resources.displayMetrics
        val orbSize = dp(86f).toInt()
        val placeLeft = oParams.x > dm.widthPixels * 0.45f
        cParams.x = if (placeLeft) {
            (oParams.x - dp(215f).toInt()).coerceAtLeast(dp(12f).toInt())
        } else {
            (oParams.x + orbSize + dp(6f).toInt()).coerceAtMost(dm.widthPixels - dp(230f).toInt())
        }
        cParams.y = (oParams.y - dp(10f).toInt()).coerceIn(dp(28f).toInt(), dm.heightPixels - dp(96f).toInt())
        try {
            windowManager.updateViewLayout(tv, cParams)
        } catch (_: Exception) {
        }
    }

    private fun removeCaptionView() {
        captionView?.let { tv ->
            try {
                windowManager.removeView(tv)
            } catch (_: Exception) {
            }
        }
        captionView = null
        captionParams = null
    }

    private fun detachViewsOnly() {
        removeCaptionView()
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

private class SadoFloatingOrbView(context: Context) : View(context) {

    private var orbMode = AgentOrbMode.IDLE
    private var targetRms = 0f
    private var smoothedRms = 0f
    private var phase = 0f

    private val auroraColors = intArrayOf(
        Color.parseColor("#10B981"), // Emerald
        Color.parseColor("#06B6D4"), // Cyan
        Color.parseColor("#6366F1"), // Indigo
        Color.parseColor("#A855F7"), // Violet
        Color.parseColor("#10B981")
    )

    private val sweepMatrix = Matrix()
    private var sweepShader: SweepGradient? = null
    private var auraHotShader: RadialGradient? = null
    private var auraIdleShader: RadialGradient? = null
    private var coreHotShader: RadialGradient? = null
    private var coreIdleShader: RadialGradient? = null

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
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val minDim = width.coerceAtMost(height).toFloat()
        if (minDim <= 0f) return

        val idleBreath = 0.5f + 0.5f * sin(phase * 1.5f)
        val isHot = orbMode == AgentOrbMode.LISTENING ||
            orbMode == AgentOrbMode.PROCESSING ||
            orbMode == AgentOrbMode.SPEAKING

        val reactiveBoost = when (orbMode) {
            AgentOrbMode.LISTENING -> 0.14f + smoothedRms * 0.38f
            AgentOrbMode.SPEAKING -> 0.16f + 0.18f * abs(sin(phase * 3f))
            AgentOrbMode.PROCESSING -> 0.14f + 0.12f * idleBreath
            AgentOrbMode.WAKE_STANDBY -> 0.04f + smoothedRms * 0.22f + idleBreath * 0.05f
            AgentOrbMode.IDLE -> idleBreath * 0.04f
        }

        val coreRadius = minDim * (0.27f + reactiveBoost * 0.12f)
        val outerGlowRadius = minDim * (0.46f + reactiveBoost * 0.08f)

        // 1. Soft Gemini-style ambient aura (cached shader)
        glowPaint.shader = if (isHot) auraHotShader else auraIdleShader
        glowPaint.alpha = if (isHot) (185 + (smoothedRms * 70).toInt()).coerceAtMost(255) else 200
        canvas.drawCircle(cx, cy, outerGlowRadius, glowPaint)

        // 2. Voice-reactive shockwave ring
        val waveRadius = coreRadius * (1.22f + smoothedRms * 0.42f + idleBreath * 0.08f)
        ringPaint.shader = null
        ringPaint.color = if (isHot) Color.argb(180, 16, 185, 129) else Color.argb(95, 6, 182, 212)
        ringPaint.strokeWidth = dp(1.8f)
        canvas.drawCircle(cx, cy, waveRadius, ringPaint)

        // 3. Rotating Gemini multi-color sweep halo
        sweepMatrix.setRotate(Math.toDegrees(phase.toDouble()).toFloat() * (if (isHot) 2f else 1f), cx, cy)
        sweepShader?.setLocalMatrix(sweepMatrix)
        ringPaint.shader = sweepShader
        ringPaint.strokeWidth = dp(if (isHot) 3.4f else 2.4f)
        canvas.drawCircle(cx, cy, coreRadius * 1.07f, ringPaint)

        // 4. Inner dark-glass / luminous orb core (cached shader)
        corePaint.shader = if (isHot) coreHotShader else coreIdleShader
        canvas.drawCircle(cx, cy, coreRadius, corePaint)

        // 5. Voice-vibration equalizer bars inside the circular orb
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
                AgentOrbMode.IDLE -> (0.18f + 0.14f * abs(sin(offsetPhase))).coerceIn(0.14f, 0.45f)
            }
            val halfH = coreRadius * 0.50f * amplitude * centerBias
            val bx = startX + i * spacing
            canvas.drawLine(bx, cy - halfH, bx, cy + halfH, waveBarPaint)
        }
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
}
