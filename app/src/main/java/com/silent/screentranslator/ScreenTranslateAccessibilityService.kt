package com.silent.screentranslator

import android.accessibilityservice.AccessibilityService
import android.content.SharedPreferences
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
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
import kotlinx.coroutines.withContext

class ScreenTranslateAccessibilityService :
    AccessibilityService(),
    SharedPreferences.OnSharedPreferenceChangeListener {

    private data class RawTextNode(
        val rect: Rect,
        val text: String
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val translationManager = TranslationManager()

    private var windowManager: WindowManager? = null
    private var overlayView: TranslationOverlayView? = null
    private var scanJob: Job? = null

    private var isEnabledPref: Boolean = true
    private var skipEditablePref: Boolean = true

    override fun onServiceConnected() {
        super.onServiceConnected()
        Prefs.get(this).registerOnSharedPreferenceChangeListener(this)
        reloadPreferences()
        setupOverlayWindow()
        scheduleScan(delayMs = 250L)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val pkg = event.packageName?.toString() ?: ""
        if (pkg == packageName) {
            // Never draw overlay on top of our own settings UI
            overlayView?.clear()
            return
        }

        if (!isEnabledPref) {
            overlayView?.clear()
            return
        }

        // Clear immediately during fast scrolls so text doesn't lag behind old positions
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
        Prefs.get(this).unregisterOnSharedPreferenceChangeListener(this)
        scanJob?.cancel()
        serviceScope.cancel()
        translationManager.close()
        removeOverlayWindow()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        reloadPreferences()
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

    private fun removeOverlayWindow() {
        val view = overlayView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Exception) {
        }
        overlayView = null
    }

    private fun scheduleScan(delayMs: Long) {
        scanJob?.cancel()
        scanJob = serviceScope.launch {
            delay(delayMs)
            if (!isActive || !isEnabledPref) return@launch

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

            if (isActive && isEnabledPref) {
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

            // Prefer leaf nodes or nodes whose text isn't duplicated by children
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
