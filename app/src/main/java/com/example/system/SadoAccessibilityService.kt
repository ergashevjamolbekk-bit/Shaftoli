package com.example.system

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

private const val TAG = "SadoAccessibilitySvc"

data class UiNodeInfo(
    val id: Int,
    val text: String,
    val contentDesc: String,
    val hint: String,
    val classNameShort: String,
    val viewId: String,
    val bounds: Rect,
    val xMinNorm: Int,
    val yMinNorm: Int,
    val xMaxNorm: Int,
    val yMaxNorm: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val focused: Boolean,
    val checked: Boolean
) {
    val centerXNorm: Int get() = (xMinNorm + xMaxNorm) / 2
    val centerYNorm: Int get() = (yMinNorm + yMaxNorm) / 2

    fun toPromptLine(): String {
        val flags = buildList {
            if (clickable) add("click")
            if (editable) add("edit")
            if (scrollable) add("scroll")
            if (focused) add("focused")
            if (checked) add("checked")
        }.joinToString(",")
        val idPart = if (viewId.isNotBlank()) " id=$viewId" else ""
        val textPart = if (text.isNotBlank()) " text=\"${text.replace("\n", " ").take(60)}\"" else ""
        val descPart = if (contentDesc.isNotBlank() && contentDesc != text) " desc=\"${contentDesc.replace("\n", " ").take(50)}\"" else ""
        val hintPart = if (hint.isNotBlank() && hint != text) " hint=\"${hint.replace("\n", " ").take(40)}\"" else ""
        return "[$id] $classNameShort$idPart [$flags] box=($xMinNorm,$yMinNorm)-($xMaxNorm,$yMaxNorm)$textPart$descPart$hintPart"
    }
}

data class ScreenUiSnapshot(
    val activePackage: String,
    val isKeyboardVisible: Boolean,
    val nodes: List<UiNodeInfo>,
    val keyboardActionsSummary: String
)

class SadoAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var floatingOrbManager: SadoFloatingOrbManager? = null
    private var lastTextScanAtMs = 0L
    private val snapshotNodeCache = ConcurrentHashMap<Int, AccessibilityNodeInfo>()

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
        snapshotNodeCache.clear()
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

    suspend fun dispatchTapNorm(xNorm: Int, yNorm: Int): Boolean {
        val dm = resources.displayMetrics
        val px = (xNorm.coerceIn(2, 998) / 1000f) * dm.widthPixels.toFloat()
        val py = (yNorm.coerceIn(2, 998) / 1000f) * dm.heightPixels.toFloat()
        return dispatchGestureSuspending(px, py, px, py, 55L)
    }

    suspend fun dispatchSwipeNorm(
        startXNorm: Int,
        startYNorm: Int,
        endXNorm: Int,
        endYNorm: Int,
        durationMs: Long = 320L
    ): Boolean {
        val dm = resources.displayMetrics
        val sx = (startXNorm.coerceIn(2, 998) / 1000f) * dm.widthPixels.toFloat()
        val sy = (startYNorm.coerceIn(2, 998) / 1000f) * dm.heightPixels.toFloat()
        val ex = (endXNorm.coerceIn(2, 998) / 1000f) * dm.widthPixels.toFloat()
        val ey = (endYNorm.coerceIn(2, 998) / 1000f) * dm.heightPixels.toFloat()
        return dispatchGestureSuspending(sx, sy, ex, ey, durationMs.coerceIn(80L, 1200L))
    }

    private suspend fun dispatchGestureSuspending(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean {
        val path = Path().apply {
            moveTo(startX, startY)
            if (startX != endX || startY != endY) {
                lineTo(endX, endY)
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return withTimeoutOrNull(2500L) {
            suspendCancellableCoroutine { cont ->
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    mainHandler
                )
                if (!dispatched && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false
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

    fun captureUiSnapshot(maxNodes: Int = 75): ScreenUiSnapshot {
        snapshotNodeCache.clear()
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)
        val outNodes = ArrayList<UiNodeInfo>()
        var keyboardVisible = false
        val imeActionLabels = ArrayList<String>()
        var detectedPkg = _activePackageName.value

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
                    if (win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        keyboardVisible = true
                        win.root?.let { imeRoot ->
                            collectImeActionHints(imeRoot, imeActionLabels, screenW, screenH, 0)
                        }
                        continue
                    }
                    val root = win.root ?: continue
                    val rootPkg = root.packageName?.toString().orEmpty()
                    if (rootPkg == packageName) continue
                    if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION || win.isActive) {
                        if (rootPkg.isNotBlank()) detectedPkg = rootPkg
                        externalRoots.add(root)
                    }
                }
            }
            if (externalRoots.isEmpty()) {
                val activeRoot = rootInActiveWindow
                val rootPkg = activeRoot?.packageName?.toString().orEmpty()
                if (activeRoot != null && rootPkg != packageName) {
                    if (rootPkg.isNotBlank()) detectedPkg = rootPkg
                    externalRoots.add(activeRoot)
                }
            }

            for (root in externalRoots) {
                collectUiNodesRecursive(
                    node = root,
                    out = outNodes,
                    maxNodes = maxNodes,
                    screenW = screenW,
                    screenH = screenH,
                    depth = 0
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "captureUiSnapshot error", t)
        }

        return ScreenUiSnapshot(
            activePackage = detectedPkg,
            isKeyboardVisible = keyboardVisible,
            nodes = outNodes,
            keyboardActionsSummary = imeActionLabels.distinct().take(8).joinToString(", ")
        )
    }

    private fun collectUiNodesRecursive(
        node: AccessibilityNodeInfo?,
        out: MutableList<UiNodeInfo>,
        maxNodes: Int,
        screenW: Int,
        screenH: Int,
        depth: Int
    ) {
        if (node == null || depth > 22 || out.size >= maxNodes) return
        if (!node.isVisibleToUser) return
        val pkg = node.packageName?.toString().orEmpty()
        if (pkg == packageName) return

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val validBounds = rect.width() >= 14 &&
            rect.height() >= 14 &&
            rect.right > 0 &&
            rect.bottom > 0 &&
            rect.left < screenW &&
            rect.top < screenH

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString()?.trim().orEmpty()
        } else {
            ""
        }
        val viewId = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
        val classShort = node.className?.toString()?.substringAfterLast('.')?.trim().orEmpty()
        val isEditable = node.isEditable || classShort.contains("EditText", ignoreCase = true)
        val isMeaningful = validBounds && (
            text.isNotBlank() ||
                desc.isNotBlank() ||
                hint.isNotBlank() ||
                isEditable ||
                node.isClickable ||
                node.isScrollable
            )

        // Skip giant empty root containers with no text/desc/hint/editable unless scrollable
        val isTinyOrReasonable = rect.width() < screenW * 0.96f || rect.height() < screenH * 0.85f
        val shouldInclude = isMeaningful && (
            text.isNotBlank() ||
                desc.isNotBlank() ||
                hint.isNotBlank() ||
                isEditable ||
                viewId.isNotBlank() ||
                (node.isClickable && isTinyOrReasonable)
            )

        if (shouldInclude) {
            val id = out.size
            val clamped = Rect(
                rect.left.coerceIn(0, screenW - 1),
                rect.top.coerceIn(0, screenH - 1),
                rect.right.coerceIn(1, screenW),
                rect.bottom.coerceIn(1, screenH)
            )
            snapshotNodeCache[id] = node
            out.add(
                UiNodeInfo(
                    id = id,
                    text = text,
                    contentDesc = desc,
                    hint = hint,
                    classNameShort = classShort.ifBlank { "View" },
                    viewId = viewId,
                    bounds = clamped,
                    xMinNorm = ((clamped.left * 1000f) / screenW).toInt().coerceIn(0, 1000),
                    yMinNorm = ((clamped.top * 1000f) / screenH).toInt().coerceIn(0, 1000),
                    xMaxNorm = ((clamped.right * 1000f) / screenW).toInt().coerceIn(0, 1000),
                    yMaxNorm = ((clamped.bottom * 1000f) / screenH).toInt().coerceIn(0, 1000),
                    clickable = node.isClickable,
                    editable = isEditable,
                    scrollable = node.isScrollable,
                    focused = node.isFocused,
                    checked = node.isChecked
                )
            )
        }

        for (i in 0 until node.childCount) {
            if (out.size >= maxNodes) break
            collectUiNodesRecursive(node.getChild(i), out, maxNodes, screenW, screenH, depth + 1)
        }
    }

    private fun collectImeActionHints(
        node: AccessibilityNodeInfo?,
        out: MutableList<String>,
        screenW: Int,
        screenH: Int,
        depth: Int
    ) {
        if (node == null || depth > 10 || out.size >= 16) return
        val label = (node.contentDescription?.toString() ?: node.text?.toString()).orEmpty().trim()
        val lower = label.lowercase()
        if (lower in listOf("search", "qidirish", "send", "yuborish", "go", "done", "next", "enter", "поиск", "найти", "отправить", "готово", "ввод")) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val cx = ((rect.centerX() * 1000f) / screenW).toInt().coerceIn(0, 1000)
            val cy = ((rect.centerY() * 1000f) / screenH).toInt().coerceIn(0, 1000)
            out.add("$label@($cx,$cy)")
        }
        for (i in 0 until node.childCount) {
            collectImeActionHints(node.getChild(i), out, screenW, screenH, depth + 1)
        }
    }

    suspend fun clickNodeOrTap(nodeId: Int, fallbackXNorm: Int, fallbackYNorm: Int): Boolean {
        if (nodeId >= 0) {
            val node = snapshotNodeCache[nodeId]
            if (node != null) {
                try {
                    node.refresh()
                } catch (_: Throwable) {
                }
                val rect = Rect()
                node.getBoundsInScreen(rect)
                var current: AccessibilityNodeInfo? = node
                for (step in 0..3) {
                    if (current == null) break
                    if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true
                    }
                    current = current.parent
                }
                if (!rect.isEmpty && rect.width() > 4 && rect.height() > 4) {
                    val dm = resources.displayMetrics
                    val xNorm = ((rect.centerX() * 1000f) / dm.widthPixels.coerceAtLeast(1)).toInt()
                    val yNorm = ((rect.centerY() * 1000f) / dm.heightPixels.coerceAtLeast(1)).toInt()
                    return dispatchTapNorm(xNorm, yNorm)
                }
            }
        }
        return if (fallbackXNorm in 1..999 && fallbackYNorm in 1..999) {
            dispatchTapNorm(fallbackXNorm, fallbackYNorm)
        } else {
            false
        }
    }

    suspend fun typeTextSmart(
        nodeId: Int,
        fallbackXNorm: Int,
        fallbackYNorm: Int,
        textToType: String,
        submitAfterType: Boolean
    ): Boolean {
        var targetNode = resolveEditableNode(nodeId, fallbackXNorm, fallbackYNorm)

        if (targetNode == null && fallbackXNorm in 1..999 && fallbackYNorm in 1..999) {
            dispatchTapNorm(fallbackXNorm, fallbackYNorm)
            delay(320L)
            captureUiSnapshot()
            targetNode = resolveEditableNode(-1, fallbackXNorm, fallbackYNorm)
        }

        if (targetNode == null) return false

        try {
            targetNode.refresh()
            val rect = Rect()
            targetNode.getBoundsInScreen(rect)
            // Focus & open keyboard just like a user tapping the field
            targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (!targetNode.isFocused && !rect.isEmpty) {
                val dm = resources.displayMetrics
                val cx = ((rect.centerX() * 1000f) / dm.widthPixels.coerceAtLeast(1)).toInt()
                val cy = ((rect.centerY() * 1000f) / dm.heightPixels.coerceAtLeast(1)).toInt()
                dispatchTapNorm(cx, cy)
                delay(180L)
                targetNode.refresh()
            } else {
                delay(110L)
            }

            val setArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToType)
            }
            var typed = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
            if (!typed) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("sado_input", textToType))
                targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                typed = targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }

            if (typed && submitAfterType) {
                delay(220L)
                performImeSendOrEnter(targetNode)
            }
            return typed
        } catch (t: Throwable) {
            Log.w(TAG, "typeTextSmart failed", t)
            return false
        }
    }

    suspend fun performImeSendOrEnter(explicitNode: AccessibilityNodeInfo? = null): Boolean {
        val target = explicitNode ?: resolveEditableNode(-1, -1, -1)
        if (target != null) {
            try {
                target.refresh()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    if (target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                        return true
                    }
                }
            } catch (_: Throwable) {
            }
        }
        // Fallback 1: tap Search/Send/Enter button inside IME keyboard window
        try {
            val imeWin = windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            val imeRoot = imeWin?.root
            if (imeRoot != null) {
                val keyNode = findMatchingNode(imeRoot) { n ->
                    val label = (n.contentDescription?.toString() ?: n.text?.toString()).orEmpty().lowercase()
                    label in listOf("search", "qidirish", "send", "yuborish", "go", "done", "enter", "поиск", "найти", "отправить", "готово")
                }
                if (keyNode != null) {
                    val r = Rect()
                    keyNode.getBoundsInScreen(r)
                    if (!r.isEmpty) {
                        val dm = resources.displayMetrics
                        val cx = ((r.centerX() * 1000f) / dm.widthPixels.coerceAtLeast(1)).toInt()
                        val cy = ((r.centerY() * 1000f) / dm.heightPixels.coerceAtLeast(1)).toInt()
                        if (dispatchTapNorm(cx, cy)) return true
                    }
                }
            }
        } catch (_: Throwable) {
        }
        // Fallback 2: tap visible Send/Search button in active app window
        try {
            val appRoot = rootInActiveWindow
            if (appRoot != null && appRoot.packageName?.toString() != packageName) {
                val sendNode = findMatchingNode(appRoot) { n ->
                    val desc = n.contentDescription?.toString().orEmpty().lowercase()
                    val vid = n.viewIdResourceName?.substringAfterLast('/').orEmpty().lowercase()
                    n.isVisibleToUser && (
                        desc == "send" || desc == "yuborish" || desc == "отправить" ||
                            vid == "send" || vid.contains("send_button") || vid.contains("chat_send")
                        )
                }
                if (sendNode != null) {
                    if (sendNode.isClickable && sendNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true
                    }
                    val r = Rect()
                    sendNode.getBoundsInScreen(r)
                    if (!r.isEmpty) {
                        val dm = resources.displayMetrics
                        val cx = ((r.centerX() * 1000f) / dm.widthPixels.coerceAtLeast(1)).toInt()
                        val cy = ((r.centerY() * 1000f) / dm.heightPixels.coerceAtLeast(1)).toInt()
                        return dispatchTapNorm(cx, cy)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return false
    }

    private fun findMatchingNode(
        root: AccessibilityNodeInfo?,
        depth: Int = 0,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (root == null || depth > 18) return null
        if (predicate(root)) return root
        for (i in 0 until root.childCount) {
            val hit = findMatchingNode(root.getChild(i), depth + 1, predicate)
            if (hit != null) return hit
        }
        return null
    }

    private fun resolveEditableNode(nodeId: Int, fallbackXNorm: Int, fallbackYNorm: Int): AccessibilityNodeInfo? {
        if (nodeId >= 0) {
            val candidate = snapshotNodeCache[nodeId]
            if (candidate != null) {
                if (candidate.isEditable || candidate.className?.toString()?.contains("EditText", true) == true) {
                    return candidate
                }
                val childEdit = findMatchingNode(candidate) {
                    it.isEditable || it.className?.toString()?.contains("EditText", true) == true
                }
                if (childEdit != null) return childEdit
            }
        }
        val allCached = snapshotNodeCache.values.filter {
            it.isEditable || it.className?.toString()?.contains("EditText", true) == true
        }
        allCached.firstOrNull { it.isFocused }?.let { return it }
        if (fallbackXNorm in 1..999 && fallbackYNorm in 1..999 && allCached.isNotEmpty()) {
            val dm = resources.displayMetrics
            val targetPxX = (fallbackXNorm / 1000f) * dm.widthPixels
            val targetPxY = (fallbackYNorm / 1000f) * dm.heightPixels
            return allCached.minByOrNull { node ->
                val r = Rect()
                node.getBoundsInScreen(r)
                val dx = r.centerX() - targetPxX
                val dy = r.centerY() - targetPxY
                dx * dx + dy * dy
            }
        }
        if (allCached.isNotEmpty()) return allCached.first()
        val activeRoot = rootInActiveWindow ?: return null
        if (activeRoot.packageName?.toString() == packageName) return null
        return findMatchingNode(activeRoot) {
            it.isVisibleToUser && (it.isEditable || it.className?.toString()?.contains("EditText", true) == true)
        }
    }

    suspend fun captureCleanScreenshot(): Bitmap? {
        val wasHidden = SadoAgentBus.orbTemporarilyHidden.value
        if (!wasHidden) {
            SadoAgentBus.setOrbTemporarilyHidden(true)
            delay(75L)
        }
        return try {
            withTimeoutOrNull(4000L) {
                suspendCancellableCoroutine { cont ->
                    captureExternalScreenshot { bmp ->
                        if (cont.isActive) cont.resume(bmp)
                    }
                }
            }
        } finally {
            if (!wasHidden) {
                SadoAgentBus.setOrbTemporarilyHidden(false)
            }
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
