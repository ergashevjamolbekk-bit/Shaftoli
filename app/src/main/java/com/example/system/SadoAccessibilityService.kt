package com.example.system

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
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
            if (!pkg.isNullOrBlank() && pkg != packageName) {
                _activePackageName.value = pkg
            }
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastTextScanAtMs >= 450L) {
                lastTextScanAtMs = now
                val captured = extractVisibleTextSafely()
                if (captured.isNotBlank()) {
                    _lastCapturedScreenText.value = captured
                }
            }
        } catch (_: Throwable) {
        }
    }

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
        val text = extractVisibleTextSafely()
        if (text.isNotBlank()) {
            _lastCapturedScreenText.value = text
        }
        return text.ifBlank { _lastCapturedScreenText.value }
    }

    private fun extractVisibleTextSafely(): String {
        return try {
            val root = rootInActiveWindow ?: return ""
            val lines = LinkedHashSet<String>()
            collectNodeText(root, lines, depth = 0)
            lines.joinToString("\n").take(3500)
        } catch (_: Throwable) {
            ""
        }
    }

    private fun collectNodeText(
        node: AccessibilityNodeInfo?,
        out: MutableSet<String>,
        depth: Int
    ) {
        if (node == null || depth > 18 || out.size > 80) return
        val text = node.text?.toString()?.trim()
        if (!text.isNullOrBlank() && text.length > 1) {
            out.add(text)
        }
        val desc = node.contentDescription?.toString()?.trim()
        if (!desc.isNullOrBlank() && desc.length > 1 && desc != text) {
            out.add(desc)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            collectNodeText(child, out, depth + 1)
        }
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
