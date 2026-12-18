package com.example.system

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.ai.ScreenTextBlock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "SadoAccessibilitySvc"

class SadoAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var floatingOrbManager: SadoFloatingOrbManager? = null
    private var lastTextScanAtMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
        _isEnabledInSettings.value = true
        mainHandler.post {
            if (instance !== this) return@post
            try {
                floatingOrbManager?.detach()
                floatingOrbManager = SadoFloatingOrbManager(this).also { it.attach() }
            } catch (t: Throwable) {
                Log.e(TAG, "Floating orb failed to attach; keeping Accessibility active", t)
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        try {
            val pkg = event?.packageName?.toString()
            if (pkg.isNullOrBlank() || pkg == packageName || isSystemOverlayNoise(pkg)) {
                return
            }
            _activePackageName.value = pkg
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastTextScanAtMs >= 450L) {
                lastTextScanAtMs = now
                val blocks = extractExternalScreenBlocksInternal()
                if (blocks.isNotEmpty()) {
                    _lastCapturedExternalBlocks.value = blocks
                    _lastCapturedScreenText.value = blocks.joinToString("\n") { it.text }.take(3500)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun isSystemOverlayNoise(pkg: String): Boolean =
        pkg == "com.android.systemui" && _activePackageName.value.isNotBlank()

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        try {
            floatingOrbManager?.detach()
        } catch (_: Throwable) {
        }
        floatingOrbManager = null
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        super.onDestroy()
    }

    fun swipeNextReel(): Boolean {
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels * 0.5f
        val startY = metrics.heightPixels * 0.78f
        val endY = metrics.heightPixels * 0.22f
        return dispatchSwipe(x, startY, x, endY, 280L)
    }

    fun swipePreviousReel(): Boolean {
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels * 0.5f
        val startY = metrics.heightPixels * 0.25f
        val endY = metrics.heightPixels * 0.78f
        return dispatchSwipe(x, startY, x, endY, 280L)
    }

    fun scrollDown(): Boolean {
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels * 0.5f
        return dispatchSwipe(x, metrics.heightPixels * 0.70f, x, metrics.heightPixels * 0.30f, 340L)
    }

    fun scrollUp(): Boolean {
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels * 0.5f
        return dispatchSwipe(x, metrics.heightPixels * 0.30f, x, metrics.heightPixels * 0.70f, 340L)
    }

    private fun dispatchSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun navigateBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun navigateHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun openRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun openQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

    fun lockScreen(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            false
        }
    }

    fun captureCurrentScreenText(): String {
        val blocks = extractExternalScreenBlocksInternal()
        if (blocks.isNotEmpty()) {
            _lastCapturedExternalBlocks.value = blocks
            val joined = blocks.joinToString("\n") { it.text }.take(3500)
            _lastCapturedScreenText.value = joined
            return joined
        }
        return _lastCapturedScreenText.value
    }

    fun captureExternalScreenBlocks(): List<ScreenTextBlock> {
        val fresh = extractExternalScreenBlocksInternal()
        if (fresh.isNotEmpty()) {
            _lastCapturedExternalBlocks.value = fresh
            _lastCapturedScreenText.value = fresh.joinToString("\n") { it.text }.take(3500)
            return fresh
        }
        return _lastCapturedExternalBlocks.value
    }

    fun captureExternalScreenshot(onResult: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult(null)
            return
        }
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        var hwBitmap: Bitmap? = null
                        try {
                            hwBitmap = Bitmap.wrapHardwareBuffer(
                                screenshot.hardwareBuffer,
                                screenshot.colorSpace
                            )
                            val software = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                            if (software == null) {
                                onResult(null)
                            } else {
                                onResult(scaleBitmapForVision(software, 1080))
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "Failed to unwrap screenshot buffer", t)
                            onResult(null)
                        } finally {
                            try {
                                hwBitmap?.recycle()
                            } catch (_: Throwable) {
                            }
                            try {
                                screenshot.hardwareBuffer.close()
                            } catch (_: Throwable) {
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "takeScreenshot failed with errorCode=$errorCode")
                        onResult(null)
                    }
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "takeScreenshot unsupported or threw", t)
            onResult(null)
        }
    }

    private fun scaleBitmapForVision(source: Bitmap, maxDim: Int): Bitmap {
        if (source.width <= maxDim && source.height <= maxDim) return source
        val scale = maxDim.toFloat() / maxOf(source.width, source.height).toFloat()
        val scaled = Bitmap.createScaledBitmap(
            source,
            (source.width * scale).toInt().coerceAtLeast(1),
            (source.height * scale).toInt().coerceAtLeast(1),
            true
        )
        if (scaled !== source) {
            source.recycle()
        }
        return scaled
    }

    private fun extractExternalScreenBlocksInternal(): List<ScreenTextBlock> {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val out = ArrayList<ScreenTextBlock>()
        val seenKeys = HashSet<String>()

        try {
            val externalRoots = ArrayList<AccessibilityNodeInfo>()
            val allWindows = try {
                windows
            } catch (_: Throwable) {
                null
            }
            if (!allWindows.isNullOrEmpty()) {
                for (win in allWindows) {
                    if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                    val root = win.root ?: continue
                    val rootPkg = root.packageName?.toString().orEmpty()
                    if (rootPkg == packageName) continue
                    if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION || win.isActive) {
                        externalRoots.add(root)
                    }
                }
            }
            if (externalRoots.isEmpty()) {
                val activeRoot = rootInActiveWindow
                val rootPkg = activeRoot?.packageName?.toString().orEmpty()
                if (activeRoot != null && rootPkg != packageName) {
                    externalRoots.add(activeRoot)
                }
            }

            for (root in externalRoots) {
                collectBlocksRecursive(
                    node = root,
                    out = out,
                    seenKeys = seenKeys,
                    screenW = screenW,
                    screenH = screenH,
                    depth = 0
                )
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun collectBlocksRecursive(
        node: AccessibilityNodeInfo?,
        out: MutableList<ScreenTextBlock>,
        seenKeys: MutableSet<String>,
        screenW: Int,
        screenH: Int,
        depth: Int
    ) {
        if (node == null || depth > 20 || out.size >= 55) return
        if (!node.isVisibleToUser) return

        val nodePkg = node.packageName?.toString().orEmpty()
        if (nodePkg == packageName) return

        val text = node.text?.toString()?.trim().orEmpty()
        val rect = Rect()
        node.getBoundsInScreen(rect)

        val validBounds = rect.width() >= 20 &&
            rect.height() >= 14 &&
            rect.right > 0 &&
            rect.bottom > 0 &&
            rect.left < screenW &&
            rect.top < screenH

        if (text.length >= 2 && validBounds && !isLikelyPureUiNoise(text)) {
            val clamped = Rect(
                rect.left.coerceIn(0, screenW - 1),
                rect.top.coerceIn(0, screenH - 1),
                rect.right.coerceIn(1, screenW),
                rect.bottom.coerceIn(1, screenH)
            )
            val key = "${text.take(40)}@${clamped.left / 12},${clamped.top / 12}"
            if (seenKeys.add(key)) {
                out.add(ScreenTextBlock(id = out.size, text = text, bounds = clamped))
            }
        }

        for (i in 0 until node.childCount) {
            collectBlocksRecursive(node.getChild(i), out, seenKeys, screenW, screenH, depth + 1)
        }
    }

    private fun isLikelyPureUiNoise(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length <= 1) return true
        // Skip purely punctuation
        return trimmed.all { !it.isLetterOrDigit() }
    }

    companion object {
        @Volatile
        var instance: SadoAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _isEnabledInSettings = MutableStateFlow(false)
        val isEnabledInSettings: StateFlow<Boolean> = _isEnabledInSettings.asStateFlow()

        private val _isDefaultAssistant = MutableStateFlow(false)
        val isDefaultAssistant: StateFlow<Boolean> = _isDefaultAssistant.asStateFlow()

        private val _activePackageName = MutableStateFlow("")
        val activePackageName: StateFlow<String> = _activePackageName.asStateFlow()

        private val _lastCapturedScreenText = MutableStateFlow("")
        val lastCapturedScreenText: StateFlow<String> = _lastCapturedScreenText.asStateFlow()

        private val _lastCapturedExternalBlocks = MutableStateFlow<List<ScreenTextBlock>>(emptyList())
        val lastCapturedExternalBlocks: StateFlow<List<ScreenTextBlock>> = _lastCapturedExternalBlocks.asStateFlow()

        fun refreshSystemStates(context: Context) {
            _isConnected.value = instance != null
            _isEnabledInSettings.value = isEnabledInSystemSettings(context)
            _isDefaultAssistant.value = isDefaultAssistantSelected(context)
        }

        fun isEnabledInSystemSettings(context: Context): Boolean {
            if (instance != null) return true
            val appCtx = context.applicationContext
            val expectedComponent = ComponentName(appCtx, SadoAccessibilityService::class.java)
            val expectedFull = expectedComponent.flattenToString()
            val expectedShort = expectedComponent.flattenToShortString()

            try {
                val am = appCtx.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                val enabledList = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                if (enabledList?.any { info ->
                        val si = info.resolveInfo?.serviceInfo
                        si?.packageName == appCtx.packageName &&
                            si.name == SadoAccessibilityService::class.java.name
                    } == true
                ) {
                    return true
                }
            } catch (_: Exception) {
            }

            return try {
                val enabledServices = Settings.Secure.getString(
                    appCtx.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
                enabledServices.split(':').any { entry ->
                    entry.equals(expectedFull, ignoreCase = true) ||
                        entry.equals(expectedShort, ignoreCase = true) ||
                        entry.contains(SadoAccessibilityService::class.java.simpleName, ignoreCase = true) &&
                        entry.contains(appCtx.packageName, ignoreCase = true)
                }
            } catch (_: Exception) {
                false
            }
        }

        fun isDefaultAssistantSelected(context: Context): Boolean {
            val appCtx = context.applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val rm = appCtx.getSystemService(RoleManager::class.java)
                    if (rm != null && rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
                        return true
                    }
                } catch (_: Exception) {
                }
            }
            return try {
                val assistant = Settings.Secure.getString(appCtx.contentResolver, "assistant").orEmpty()
                val voiceSvc = Settings.Secure.getString(appCtx.contentResolver, "voice_interaction_service").orEmpty()
                assistant.contains(appCtx.packageName, ignoreCase = true) ||
                    voiceSvc.contains(appCtx.packageName, ignoreCase = true)
            } catch (_: Exception) {
                false
            }
        }

        fun openAccessibilitySettingsForSado(context: Context) {
            val componentStr = ComponentName(context, SadoAccessibilityService::class.java).flattenToString()
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                putExtra(":settings:fragment_args_key", componentStr)
                putExtra(
                    ":settings:show_fragment_args",
                    Bundle().apply { putString(":settings:fragment_args_key", componentStr) }
                )
            }
            try {
                context.startActivity(intent)
            } catch (_: Exception) {
                context.startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                )
            }
        }
    }
}
