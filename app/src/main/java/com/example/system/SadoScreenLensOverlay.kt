package com.example.system

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.example.ai.LensTranslationPatch
import com.example.ai.SadoAiService
import com.example.ai.ScreenTextBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min

private const val TAG = "SadoScreenLens"

/**
 * Google Lens-style full-screen translation curtain rendered directly over external apps
 * via Accessibility Overlay, covering foreign text blocks in-place with natural Uzbek text.
 */
class SadoScreenLensOverlay(
    private val context: Context,
    private val scope: CoroutineScope,
    private val aiService: SadoAiService = SadoAiService()
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootOverlay: FrameLayout? = null
    private var patchesLayer: FrameLayout? = null
    private var scanBeamView: LensScanCurtainCanvasView? = null
    private var statusBadge: TextView? = null
    private var toggleOriginalBtn: TextView? = null
    private var activeJob: Job? = null

    private var showingUzbekPatches = true
    private var fullTranslatedSummary = ""

    fun startScreenLensTranslation(
        onPrepareHideOrb: (Boolean) -> Unit
    ) {
        if (rootOverlay != null || activeJob?.isActive == true) {
            dismiss()
            return
        }

        val service = (context as? SadoAccessibilityService) ?: SadoAccessibilityService.instance
        if (service == null) {
            Toast.makeText(
                context,
                "Ekran tarjimasi uchun Maxsus imkoniyatlar xizmatini yoqing",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        activeJob = scope.launch {
            var capturedBitmap: Bitmap? = null
            try {
                // 1. Temporarily hide orb/subtitles so capture sees 100% pure target app screen
                onPrepareHideOrb(true)
                delay(200L)

                val blocks = withContext(Dispatchers.Default) {
                    service.captureExternalScreenBlocks()
                }
                capturedBitmap = withTimeoutOrNull(1_500L) {
                    suspendTakeScreenshot(service)
                }

                // 2. Restore orb and show luminous Lens scanning curtain
                onPrepareHideOrb(false)

                if (blocks.isEmpty() && capturedBitmap == null) {
                    Toast.makeText(
                        context,
                        "Ekranda o'qiladigan matn topilmadi",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@launch
                }

                showCurtainShell()
                updateStatus("✦ Sado Lens • Ekran tahlil qilinmoqda...")

                val dm = context.resources.displayMetrics
                val screenW = dm.widthPixels
                val screenH = dm.heightPixels

                val resolvedPatches: List<ResolvedLensBox> = if (blocks.size >= 3) {
                    val translatedMap = aiService.translateScreenBlocks(blocks)
                    blocks.mapNotNull { block ->
                        val uzbek = translatedMap[block.id]?.trim()
                        if (uzbek.isNullOrBlank()) return@mapNotNull null
                        val (bgCol, txtCol) = sampleBlockColors(
                            bitmap = capturedBitmap,
                            rect = block.bounds,
                            screenW = screenW,
                            screenH = screenH
                        )
                        ResolvedLensBox(
                            rect = block.bounds,
                            originalText = block.text,
                            uzbekText = uzbek,
                            bgColor = bgCol,
                            textColor = txtCol
                        )
                    }
                } else if (capturedBitmap != null) {
                    val visionPatches = aiService.translateScreenImageWithBoxes(capturedBitmap)
                    visionPatches.map { patch ->
                        patchToResolvedBox(patch, screenW, screenH)
                    }
                } else {
                    emptyList()
                }

                scanBeamView?.stopScan()
                scanBeamView?.visibility = View.GONE

                if (resolvedPatches.isEmpty()) {
                    dismiss()
                    Toast.makeText(
                        context,
                        "Tarjima qilinadigan yozuv topilmadi",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@launch
                }

                fullTranslatedSummary = resolvedPatches.joinToString("\n") { it.uzbekText }
                renderTranslatedPatches(resolvedPatches)
                updateStatus("✦ Sado Lens • ${resolvedPatches.size} ta matn o'zbekchaga o'girildi")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "Screen Lens translation failed", t)
                onPrepareHideOrb(false)
                dismiss()
                Toast.makeText(
                    context,
                    "Ekran tarjimasida xatolik: ${t.localizedMessage ?: "qayta urining"}",
                    Toast.LENGTH_SHORT
                ).show()
            } finally {
                try {
                    capturedBitmap?.recycle()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private suspend fun suspendTakeScreenshot(service: SadoAccessibilityService): Bitmap? =
        suspendCancellableCoroutine { cont ->
            service.captureExternalScreenshot { bmp ->
                if (cont.isActive) {
                    cont.resume(bmp)
                } else {
                    try {
                        bmp?.recycle()
                    } catch (_: Throwable) {
                    }
                }
            }
        }

    private fun showCurtainShell() {
        dismissViewsOnly()
        showingUzbekPatches = true
        fullTranslatedSummary = ""

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.argb(108, 6, 10, 22))
            alpha = 0f
            isFocusableInTouchMode = true
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismiss()
                    true
                } else {
                    false
                }
            }
        }

        val patches = FrameLayout(context)
        root.addView(
            patches,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val scanCanvas = LensScanCurtainCanvasView(context)
        root.addView(
            scanCanvas,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Top glowing status pill
        val topBadge = TextView(context).apply {
            text = "✦ Sado Lens"
            setTextColor(Color.parseColor("#E0F2FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(16f).toInt(), dp(8f).toInt(), dp(16f).toInt(), dp(8f).toInt())
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#EB0B1325"), Color.parseColor("#EB13213D"))
            ).apply {
                cornerRadius = dp(20f)
                setStroke(dp(1.2f).toInt(), Color.parseColor("#9922D3EE"))
            }
            elevation = dp(10f)
        }
        val topLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(42f).toInt()
        }
        root.addView(topBadge, topLp)

        // Bottom Google Lens-style control dock
        val dock = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f).toInt(), dp(8f).toInt(), dp(10f).toInt(), dp(8f).toInt())
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#F50A1224"), Color.parseColor("#F5111E38"))
            ).apply {
                cornerRadius = dp(26f)
                setStroke(dp(1.4f).toInt(), Color.parseColor("#8822D3EE"))
            }
            elevation = dp(16f)
        }

        val toggleBtn = createDockButton(
            label = "Asl / O'zb",
            accent = Color.parseColor("#38BDF8")
        ) {
            showingUzbekPatches = !showingUzbekPatches
            patchesLayer?.visibility = if (showingUzbekPatches) View.VISIBLE else View.INVISIBLE
            rootOverlay?.setBackgroundColor(
                if (showingUzbekPatches) Color.argb(92, 5, 9, 20) else Color.argb(24, 5, 9, 20)
            )
            updateToggleButtonLabel()
        }

        val speakBtn = createDockButton(
            label = "O'qish",
            accent = Color.parseColor("#10B981")
        ) {
            if (fullTranslatedSummary.isNotBlank()) {
                SadoTtsManager.speak(context, fullTranslatedSummary.take(650), force = true)
            }
        }

        val copyBtn = createDockButton(
            label = "Nusxa",
            accent = Color.parseColor("#A855F7")
        ) {
            if (fullTranslatedSummary.isNotBlank()) {
                val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newPlainText("Sado Lens Tarjima", fullTranslatedSummary))
                Toast.makeText(context, "Tarjima nusxalandi", Toast.LENGTH_SHORT).show()
            }
        }

        val closeBtn = createDockButton(
            label = "✕ Yopish",
            accent = Color.parseColor("#F43F5E")
        ) {
            dismiss()
        }

        listOf(toggleBtn, speakBtn, copyBtn, closeBtn).forEachIndexed { idx, btn ->
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (idx > 0) leftMargin = dp(6f).toInt()
            }
            dock.addView(btn, lp)
        }

        val dockLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(42f).toInt()
        }
        root.addView(dock, dockLp)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        windowManager.addView(root, params)
        root.requestFocus()
        rootOverlay = root
        patchesLayer = patches
        scanBeamView = scanCanvas
        statusBadge = topBadge
        toggleOriginalBtn = toggleBtn
        updateToggleButtonLabel()
        root.animate().alpha(1f).setDuration(200L).start()
    }

    private fun updateToggleButtonLabel() {
        toggleOriginalBtn?.text = if (showingUzbekPatches) "Asl ekran" else "O'zbekcha"
    }

    private fun createDockButton(
        label: String,
        accent: Int,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(12f).toInt(), dp(9f).toInt(), dp(12f).toInt(), dp(9f).toInt())
        background = GradientDrawable().apply {
            cornerRadius = dp(18f)
            setColor(Color.argb(56, Color.red(accent), Color.green(accent), Color.blue(accent)))
            setStroke(dp(1f).toInt(), accent)
        }
        setOnClickListener { onClick() }
    }

    private fun renderTranslatedPatches(boxes: List<ResolvedLensBox>) {
        val layer = patchesLayer ?: return
        layer.removeAllViews()
        rootOverlay?.setBackgroundColor(Color.argb(92, 5, 9, 20))

        val dm = context.resources.displayMetrics
        val padPx = dp(4f).toInt()
        val maxW = dm.widthPixels

        for (box in boxes) {
            val left = (box.rect.left - padPx).coerceIn(4, maxW - 40)
            val top = (box.rect.top - padPx / 2).coerceIn(4, dm.heightPixels - 40)
            val targetW = (box.rect.width() + padPx * 2).coerceIn(dp(44f).toInt(), maxW - left - 6)
            val targetH = (box.rect.height() + padPx).coerceAtLeast(dp(24f).toInt())

            val lineHeightSp = ((box.rect.height() / dm.scaledDensity) * 0.56f).coerceIn(10.5f, 17f)

            val tv = TextView(context).apply {
                text = box.uzbekText
                setTextColor(box.textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, lineHeightSp)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(dp(7f).toInt(), dp(2f).toInt(), dp(7f).toInt(), dp(2f).toInt())
                ellipsize = TextUtils.TruncateAt.END
                maxLines = max(1, (targetH / dp(16f).toInt()).coerceIn(1, 5))
                background = GradientDrawable().apply {
                    cornerRadius = dp(8f)
                    setColor(box.bgColor)
                    setStroke(dp(0.9f).toInt(), Color.argb(125, 34, 211, 238))
                }
                alpha = 0f
                setOnClickListener {
                    val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cb.setPrimaryClip(ClipData.newPlainText("Sado Tarjima", box.uzbekText))
                    Toast.makeText(context, "“${box.uzbekText.take(40)}” nusxalandi", Toast.LENGTH_SHORT).show()
                }
            }

            val lp = FrameLayout.LayoutParams(
                targetW,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = left
                topMargin = top
            }
            tv.minHeight = targetH
            layer.addView(tv, lp)
            tv.animate().alpha(1f).setDuration(240L).start()
        }
    }

    private fun patchToResolvedBox(
        patch: LensTranslationPatch,
        screenW: Int,
        screenH: Int
    ): ResolvedLensBox {
        val rect = Rect(
            (patch.leftRatio * screenW).toInt().coerceIn(0, screenW - 20),
            (patch.topRatio * screenH).toInt().coerceIn(0, screenH - 20),
            (patch.rightRatio * screenW).toInt().coerceIn(20, screenW),
            (patch.bottomRatio * screenH).toInt().coerceIn(20, screenH)
        )
        val parsedBg = try {
            Color.parseColor(patch.bgHex)
        } catch (_: Throwable) {
            Color.parseColor("#0B1324")
        }
        val opaqueBg = Color.argb(242, Color.red(parsedBg), Color.green(parsedBg), Color.blue(parsedBg))
        val parsedTxt = try {
            Color.parseColor(patch.textHex)
        } catch (_: Throwable) {
            Color.WHITE
        }
        return ResolvedLensBox(
            rect = rect,
            originalText = patch.originalText,
            uzbekText = patch.uzbekText,
            bgColor = opaqueBg,
            textColor = parsedTxt
        )
    }

    private fun sampleBlockColors(
        bitmap: Bitmap?,
        rect: Rect,
        screenW: Int,
        screenH: Int
    ): Pair<Int, Int> {
        if (bitmap == null || bitmap.width <= 4 || bitmap.height <= 4) {
            return Color.argb(238, 12, 20, 38) to Color.parseColor("#F8FAFC")
        }
        return try {
            val scaleX = bitmap.width.toFloat() / screenW.toFloat().coerceAtLeast(1f)
            val scaleY = bitmap.height.toFloat() / screenH.toFloat().coerceAtLeast(1f)
            val bx1 = (rect.left * scaleX).toInt().coerceIn(0, bitmap.width - 1)
            val bx2 = (rect.right * scaleX).toInt().coerceIn(bx1, bitmap.width - 1)
            val by1 = (rect.top * scaleY).toInt().coerceIn(0, bitmap.height - 1)
            val by2 = (rect.bottom * scaleY).toInt().coerceIn(by1, bitmap.height - 1)
            val midX = (bx1 + bx2) / 2
            val midY = (by1 + by2) / 2

            val samples = listOf(
                bitmap.getPixel(bx1, by1),
                bitmap.getPixel(bx2, by1),
                bitmap.getPixel(bx1, by2),
                bitmap.getPixel(bx2, by2),
                bitmap.getPixel(midX, by1),
                bitmap.getPixel(bx1, midY)
            )
            val avgR = samples.map { Color.red(it) }.average().toInt().coerceIn(0, 255)
            val avgG = samples.map { Color.green(it) }.average().toInt().coerceIn(0, 255)
            val avgB = samples.map { Color.blue(it) }.average().toInt().coerceIn(0, 255)
            val bgColor = Color.argb(244, avgR, avgG, avgB)
            val luminance = (0.299 * avgR + 0.587 * avgG + 0.114 * avgB) / 255.0
            val textColor = if (luminance > 0.56) {
                Color.parseColor("#0F172A")
            } else {
                Color.parseColor("#F8FAFC")
            }
            bgColor to textColor
        } catch (_: Throwable) {
            Color.argb(238, 12, 20, 38) to Color.parseColor("#F8FAFC")
        }
    }

    private fun updateStatus(text: String) {
        statusBadge?.text = text
    }

    fun dismiss() {
        activeJob?.cancel()
        activeJob = null
        dismissViewsOnly()
    }

    private fun dismissViewsOnly() {
        scanBeamView?.stopScan()
        rootOverlay?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        rootOverlay = null
        patchesLayer = null
        scanBeamView = null
        statusBadge = null
        toggleOriginalBtn = null
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)
}

private data class ResolvedLensBox(
    val rect: Rect,
    val originalText: String,
    val uzbekText: String,
    val bgColor: Int,
    val textColor: Int
)

private class LensScanCurtainCanvasView(context: Context) : View(context) {

    private var scanFraction = 0f
    private val beamPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 2.8f, resources.displayMetrics)
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 3.2f, resources.displayMetrics)
        color = Color.parseColor("#22D3EE")
    }

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1650L
        repeatMode = ValueAnimator.REVERSE
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            scanFraction = it.animatedValue as Float
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animator.isStarted) animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    fun stopScan() {
        animator.cancel()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val margin = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 22f, resources.displayMetrics)
        val bracket = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 28f, resources.displayMetrics)

        // Luminous Google Lens corner brackets
        canvas.drawLine(margin, margin, margin + bracket, margin, cornerPaint)
        canvas.drawLine(margin, margin, margin, margin + bracket, cornerPaint)

        canvas.drawLine(w - margin - bracket, margin, w - margin, margin, cornerPaint)
        canvas.drawLine(w - margin, margin, w - margin, margin + bracket, cornerPaint)

        canvas.drawLine(margin, h - margin, margin + bracket, h - margin, cornerPaint)
        canvas.drawLine(margin, h - margin - bracket, margin, h - margin, cornerPaint)

        canvas.drawLine(w - margin - bracket, h - margin, w - margin, h - margin, cornerPaint)
        canvas.drawLine(w - margin, h - margin - bracket, w - margin, h - margin, cornerPaint)

        // Sweeping aurora beam
        val y = margin + scanFraction * (h - margin * 2f)
        val trailH = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 88f, resources.displayMetrics)
        beamPaint.shader = LinearGradient(
            0f, max(0f, y - trailH), 0f, min(h, y + trailH),
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb(95, 34, 211, 238),
                Color.argb(120, 168, 85, 247),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(RectF(0f, y - trailH, w, y + trailH), beamPaint)

        linePaint.shader = LinearGradient(
            0f, y, w, y,
            intArrayOf(
                Color.parseColor("#10B981"),
                Color.parseColor("#22D3EE"),
                Color.parseColor("#6366F1"),
                Color.parseColor("#A855F7")
            ),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawLine(margin, y, w - margin, y, linePaint)
    }
}
