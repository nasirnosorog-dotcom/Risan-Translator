package com.silent.screentranslator

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import kotlin.coroutines.resume

class ScreenTranslateAccessibilityService :
    AccessibilityService(),
    SharedPreferences.OnSharedPreferenceChangeListener {

    companion object {
        @Volatile
        private var instanceRef: WeakReference<ScreenTranslateAccessibilityService>? = null

        @Volatile
        var isConnected: Boolean = false
            private set

        private val mainHandler = Handler(Looper.getMainLooper())

        fun hasActiveOverlayBlocks(): Boolean {
            val svc = instanceRef?.get() ?: return false
            return svc.overlayView?.hasActiveBlocks() == true
        }

        fun getCanaryScreenPoint(): Pair<Int, Int> {
            val svc = instanceRef?.get() ?: return 6 to 6
            return svc.overlayView?.getCanaryScreenPoint() ?: (6 to 6)
        }

        fun setOverlayHiddenForCapture(hidden: Boolean) {
            val svc = instanceRef?.get() ?: return
            mainHandler.post {
                svc.overlayView?.setHiddenForCapture(hidden)
            }
        }

        suspend fun setOverlayHiddenForCaptureAndWait(hidden: Boolean) {
            val svc = instanceRef?.get() ?: return
            withTimeoutOrNull(90L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    mainHandler.post {
                        val view = svc.overlayView
                        if (view == null) {
                            if (cont.isActive) cont.resume(Unit)
                            return@post
                        }
                        view.setHiddenForCapture(hidden)
                        view.postOnAnimation {
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                }
            }
        }

        fun updateExternalBlocks(blocks: List<TranslatedBlock>) {
            val svc = instanceRef?.get() ?: return
            mainHandler.post {
                svc.overlayView?.setBlocks(blocks)
            }
        }

        fun clearExternalBlocks() {
            val svc = instanceRef?.get() ?: return
            mainHandler.post {
                svc.overlayView?.clear()
            }
        }
    }

    private data class RawTextNode(
        val rect: Rect,
        val text: String
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val translationManager = TranslationManager()

    private var windowManager: WindowManager? = null
    private var overlayView: TranslationOverlayView? = null
    private var touchSensorView: View? = null
    private var scanJob: Job? = null

    private var isEnabledPref: Boolean = true
    private var skipEditablePref: Boolean = true

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        isConnected = true
        Prefs.get(this).registerOnSharedPreferenceChangeListener(this)
        reloadPreferences()
        setupOverlayWindow()
        setupTouchSensorWindow()
        scheduleScan(delayMs = 250L)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val pkg = event.packageName?.toString() ?: ""

        // When OCR Game Mode is active, AccessibilityService only notifies OCR of window changes
        if (ScreenCaptureOcrService.isRunning) {
            if (pkg == packageName) {
                overlayView?.clear()
                ScreenCaptureOcrService.notifyOwnAppForeground(true)
            } else {
                ScreenCaptureOcrService.notifyOwnAppForeground(false)
                if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                    ScreenCaptureOcrService.notifyUserTap()
                }
            }
            return
        }

        if (pkg == packageName) {
            overlayView?.clear()
            return
        }

        if (!isEnabledPref) {
            overlayView?.clear()
            return
        }

        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            overlayView?.clear()
        }

        scheduleScan(delayMs = 320L)
    }

    override fun onInterrupt() {
        overlayView?.clear()
    }

    override fun onDestroy() {
        super.onDestroy()
        isConnected = false
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
        Prefs.get(this).unregisterOnSharedPreferenceChangeListener(this)
        scanJob?.cancel()
        serviceScope.cancel()
        translationManager.close()
        removeTouchSensorWindow()
        removeOverlayWindow()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        reloadPreferences()
        if (ScreenCaptureOcrService.isRunning) return

        if (!isEnabledPref) {
            scanJob?.cancel()
            overlayView?.clear()
        } else {
            scheduleScan(delayMs = 200L)
        }
    }

    private fun reloadPreferences() {
        isEnabledPref = Prefs.isEnabled(this)
        skipEditablePref = Prefs.isSkipEditable(this)
        translationManager.configure(
            Prefs.getSourceLang(this),
            Prefs.getTargetLang(this)
        )
        overlayView?.updateStyle(
            dark = Prefs.isDarkOverlay(this),
            opacity = Prefs.getOpacityPercent(this)
        )
    }

    private fun setupOverlayWindow() {
        if (overlayView != null) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val view = TranslationOverlayView(this).apply {
            updateStyle(
                dark = Prefs.isDarkOverlay(this@ScreenTranslateAccessibilityService),
                opacity = Prefs.getOpacityPercent(this@ScreenTranslateAccessibilityService)
            )
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        try {
            wm.addView(view, params)
            overlayView = view
        } catch (_: Exception) {
            overlayView = null
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchSensorWindow() {
        if (touchSensorView != null) return
        val wm = windowManager ?: (getSystemService(WINDOW_SERVICE) as WindowManager)
        windowManager = wm

        val sensor = View(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_OUTSIDE && ScreenCaptureOcrService.isRunning) {
                    ScreenCaptureOcrService.notifyUserTap()
                }
                false
            }
        }

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH

        val params = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }

        try {
            wm.addView(sensor, params)
            touchSensorView = sensor
        } catch (_: Exception) {
            touchSensorView = null
        }
    }

    private fun removeOverlayWindow() {
        val view = overlayView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Exception) {
        }
        overlayView = null
    }

    private fun removeTouchSensorWindow() {
        val view = touchSensorView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Exception) {
        }
        touchSensorView = null
    }

    private fun scheduleScan(delayMs: Long) {
        if (ScreenCaptureOcrService.isRunning) return
        scanJob?.cancel()
        scanJob = serviceScope.launch {
            delay(delayMs)
            if (!isActive || !isEnabledPref || ScreenCaptureOcrService.isRunning) return@launch

            val root = rootInActiveWindow ?: run {
                overlayView?.clear()
                return@launch
            }

            val activePkg = root.packageName?.toString() ?: ""
            if (activePkg == packageName || activePkg == "com.android.systemui") {
                overlayView?.clear()
                return@launch
            }

            val rawNodes = collectTextNodes(root)
            if (rawNodes.isEmpty()) {
                overlayView?.clear()
                return@launch
            }

            val translatedBlocks = withContext(Dispatchers.Default) {
                val results = ArrayList<TranslatedBlock>(rawNodes.size)
                for (item in rawNodes) {
                    if (!isActive) break
                    val translated = translationManager.translate(item.text)
                    if (!translated.isNullOrBlank()) {
                        results.add(TranslatedBlock(item.rect, translated))
                    }
                }
                results
            }

            if (isActive && isEnabledPref && !ScreenCaptureOcrService.isRunning) {
                overlayView?.setBlocks(translatedBlocks)
            }
        }
    }

    private fun collectTextNodes(root: AccessibilityNodeInfo): List<RawTextNode> {
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        val screenH = metrics.heightPixels
        val collected = ArrayList<RawTextNode>(48)

        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 35 || collected.size >= 80) return
            if (!node.isVisibleToUser) return

            val childCount = node.childCount
            val text = node.text?.toString()?.trim()

            if (!text.isNullOrEmpty() && !(skipEditablePref && node.isEditable)) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val validBounds = rect.width() >= 24 &&
                    rect.height() >= 16 &&
                    rect.left < screenW &&
                    rect.right > 0 &&
                    rect.top < screenH &&
                    rect.bottom > 0

                if (validBounds && translationManager.shouldTranslate(text)) {
                    val alreadyCovered = collected.any { existing ->
                        Rect.intersects(existing.rect, rect) &&
                            existing.text == text
                    }
                    if (!alreadyCovered) {
                        collected.add(RawTextNode(rect, text))
                    }
                }
            }

            for (i in 0 until childCount) {
                val child = node.getChild(i) ?: continue
                traverse(child, depth + 1)
            }
        }

        traverse(root, 0)
        return collected
    }
}
