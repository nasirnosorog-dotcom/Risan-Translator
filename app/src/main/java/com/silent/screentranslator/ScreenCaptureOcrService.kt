package com.silent.screentranslator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ScreenCaptureOcrService : Service() {

    companion object {
        const val ACTION_START = "com.silent.screentranslator.ACTION_START_OCR"
        const val ACTION_STOP = "com.silent.screentranslator.ACTION_STOP_OCR"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"

        private const val CHANNEL_ID = "silent_ocr_channel"
        private const val NOTIF_ID = 4042
        private const val MAX_CAPTURE_SIDE = 1600
        private const val AUTO_SCAN_INTERVAL_MS = 2000L
        private const val EMPTY_SCAN_INTERVAL_MS = 650L

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var onStatusChanged: ((Boolean) -> Unit)? = null

        @Volatile
        private var ownAppForeground: Boolean = false

        @Volatile
        private var tapScanDueAtMs: Long = 0L

        @Volatile
        private var followUpScanDueAtMs: Long = 0L

        fun notifyUserTap() {
            val now = SystemClock.elapsedRealtime()
            tapScanDueAtMs = now + 220L
            followUpScanDueAtMs = now + 950L
        }

        fun notifyOwnAppForeground(isOwnApp: Boolean) {
            ownAppForeground = isOwnApp
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val translationManager = TranslationManager()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var ocrLoopJob: Job? = null

    private var textRecognizer: TextRecognizer? = null
    private var recognizerLang: String = ""

    private var realScreenWidth: Int = 0
    private var realScreenHeight: Int = 0
    private var captureWidth: Int = 0
    private var captureHeight: Int = 0
    private var captureScale: Float = 1f
    private var screenDensity: Int = 0

    private var lastCleanFrameHash: Long = 0L
    private var lastSourceSignature: String = ""
    private var lastScanCompletedAtMs: Long = 0L
    private var hasDoneInitialScan: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCaptureAndSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_DATA)
                }

                if (resultCode == 0 || data == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                startForegroundWithNotification()
                setupProjection(resultCode, data)
                startOcrLoop()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        updateRunningState(false)
        ocrLoopJob?.cancel()
        serviceScope.cancel()
        releaseProjection()
        textRecognizer?.close()
        translationManager.close()
        ScreenTranslateAccessibilityService.setOverlayHiddenForCapture(false)
        ScreenTranslateAccessibilityService.clearExternalBlocks()
    }

    private fun updateRunningState(running: Boolean) {
        isRunning = running
        Handler(Looper.getMainLooper()).post {
            onStatusChanged?.invoke(running)
        }
    }

    private fun stopCaptureAndSelf() {
        updateRunningState(false)
        ocrLoopJob?.cancel()
        releaseProjection()
        ScreenTranslateAccessibilityService.setOverlayHiddenForCapture(false)
        ScreenTranslateAccessibilityService.clearExternalBlocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startForegroundWithNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Перевод игр и новелл (OCR)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Фоновый захват экрана для перевода текста в играх и визуальных новеллах"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureOcrService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Silent Translator: Режим игр активен")
            .setContentText("Автоперевод текста работает в фоне без самоперевода")
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Остановить", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    private fun setupProjection(resultCode: Int, data: Intent) {
        releaseProjection()

        val (screenW, screenH) = getRealScreenSize()
        realScreenWidth = screenW
        realScreenHeight = screenH
        captureScale = TextFilter.computeCaptureScale(screenW, screenH, MAX_CAPTURE_SIDE)
        captureWidth = (screenW * captureScale).toInt().coerceAtLeast(1)
        captureHeight = (screenH * captureScale).toInt().coerceAtLeast(1)
        screenDensity = resources.displayMetrics.densityDpi

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, data) ?: return
        mediaProjection = projection

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopCaptureAndSelf()
            }
        }, Handler(Looper.getMainLooper()))

        val reader = ImageReader.newInstance(
            captureWidth,
            captureHeight,
            PixelFormat.RGBA_8888,
            3
        )
        imageReader = reader

        virtualDisplay = projection.createVirtualDisplay(
            "SilentOcrDisplay",
            captureWidth,
            captureHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null
        )

        lastCleanFrameHash = 0L
        lastSourceSignature = ""
        hasDoneInitialScan = false
        updateRunningState(true)
    }

    private fun ensureDisplayMatchesScreen(): Boolean {
        val (screenW, screenH) = getRealScreenSize()
        if (screenW <= 0 || screenH <= 0) return false
        if (screenW == realScreenWidth && screenH == realScreenHeight) return false

        // Orientation changed (e.g. Portrait app -> Landscape Visual Novel)
        realScreenWidth = screenW
        realScreenHeight = screenH
        captureScale = TextFilter.computeCaptureScale(screenW, screenH, MAX_CAPTURE_SIDE)
        captureWidth = (screenW * captureScale).toInt().coerceAtLeast(1)
        captureHeight = (screenH * captureScale).toInt().coerceAtLeast(1)

        val oldReader = imageReader
        val newReader = ImageReader.newInstance(
            captureWidth,
            captureHeight,
            PixelFormat.RGBA_8888,
            3
        )
        imageReader = newReader
        try {
            virtualDisplay?.resize(captureWidth, captureHeight, screenDensity)
            virtualDisplay?.surface = newReader.surface
        } catch (_: Exception) {
        }
        try {
            oldReader?.close()
        } catch (_: Exception) {
        }

        lastCleanFrameHash = 0L
        lastSourceSignature = ""
        ScreenTranslateAccessibilityService.clearExternalBlocks()
        return true
    }

    private fun releaseProjection() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
    }

    private fun getRecognizerFor(sourceLang: String): TextRecognizer {
        if (textRecognizer != null && recognizerLang == sourceLang) {
            return textRecognizer!!
        }
        textRecognizer?.close()
        recognizerLang = sourceLang
        val client = when (sourceLang) {
            TranslateLanguage.JAPANESE ->
                TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            TranslateLanguage.CHINESE ->
                TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            TranslateLanguage.KOREAN ->
                TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            else ->
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }
        textRecognizer = client
        return client
    }

    private fun startOcrLoop() {
        ocrLoopJob?.cancel()
        ocrLoopJob = serviceScope.launch {
            while (isActive && isRunning) {
                try {
                    val rotated = ensureDisplayMatchesScreen()
                    if (ownAppForeground) {
                        if (lastSourceSignature.isNotEmpty()) {
                            lastSourceSignature = ""
                            lastCleanFrameHash = 0L
                            ScreenTranslateAccessibilityService.clearExternalBlocks()
                        }
                        delay(300L)
                        continue
                    }

                    val now = SystemClock.elapsedRealtime()
                    val overlayActive = ScreenTranslateAccessibilityService.hasActiveOverlayBlocks()
                    val autoScanEnabled = Prefs.isAutoScanEnabled(this@ScreenCaptureOcrService)

                    val tapDue = tapScanDueAtMs > 0L && now >= tapScanDueAtMs
                    val followUpDue = followUpScanDueAtMs > 0L && now >= followUpScanDueAtMs
                    val periodicDue = when {
                        !hasDoneInitialScan -> true
                        rotated -> true
                        !overlayActive -> (now - lastScanCompletedAtMs) >= EMPTY_SCAN_INTERVAL_MS
                        autoScanEnabled -> (now - lastScanCompletedAtMs) >= AUTO_SCAN_INTERVAL_MS
                        else -> false
                    }

                    if (tapDue) tapScanDueAtMs = 0L
                    if (followUpDue) followUpScanDueAtMs = 0L

                    if (tapDue || followUpDue || periodicDue) {
                        processNextCleanFrame(forceRescan = rotated || tapDue)
                        hasDoneInitialScan = true
                        lastScanCompletedAtMs = SystemClock.elapsedRealtime()
                    }
                } catch (_: Exception) {
                }
                delay(120L)
            }
        }
    }

    private suspend fun processNextCleanFrame(forceRescan: Boolean) {
        val srcLang = Prefs.getSourceLang(this)
        val tgtLang = Prefs.getTargetLang(this)
        translationManager.configure(srcLang, tgtLang)

        val bitmap = acquireGuaranteedCleanBitmap() ?: return
        try {
            val hash = computeQuickFrameHash(bitmap)
            if (!forceRescan && hash == lastCleanFrameHash && lastSourceSignature.isNotEmpty()) {
                return
            }
            lastCleanFrameHash = hash

            val recognizer = getRecognizerFor(srcLang)
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            val visionText = suspendCancellableCoroutine<Text> { cont ->
                recognizer.process(inputImage)
                    .addOnSuccessListener { result ->
                        if (cont.isActive) cont.resume(result)
                    }
                    .addOnFailureListener { e ->
                        if (cont.isActive) cont.resumeWithException(e)
                    }
            }

            val invScale = if (captureScale > 0f) 1f / captureScale else 1f
            val candidates = ArrayList<Pair<Rect, String>>()

            for (block in visionText.textBlocks) {
                val rawRect = block.boundingBox ?: continue
                val cleanText = TextFilter.sanitizeOcrText(block.text)
                val screenRect = Rect(
                    (rawRect.left * invScale).toInt().coerceIn(0, realScreenWidth),
                    (rawRect.top * invScale).toInt().coerceIn(0, realScreenHeight),
                    (rawRect.right * invScale).toInt().coerceIn(0, realScreenWidth),
                    (rawRect.bottom * invScale).toInt().coerceIn(0, realScreenHeight)
                )
                if (screenRect.width() < 32 || screenRect.height() < 16) continue
                if (!translationManager.shouldTranslate(cleanText)) continue
                candidates.add(screenRect to cleanText)
            }

            if (candidates.isEmpty()) {
                if (lastSourceSignature.isNotEmpty()) {
                    lastSourceSignature = ""
                    ScreenTranslateAccessibilityService.clearExternalBlocks()
                }
                return
            }

            val signature = candidates.joinToString("|") {
                "${it.first.left / 16},${it.first.top / 16}:${it.second}"
            }
            if (!forceRescan && signature == lastSourceSignature) {
                return
            }

            val translatedBlocks = ArrayList<TranslatedBlock>(candidates.size)
            for ((rect, rawText) in candidates) {
                val translated = translationManager.translate(rawText)
                if (!translated.isNullOrBlank()) {
                    val expandedRect = Rect(
                        (rect.left - 12).coerceAtLeast(0),
                        (rect.top - 6).coerceAtLeast(0),
                        (rect.right + 22).coerceAtMost(realScreenWidth),
                        (rect.bottom + 10).coerceAtMost(realScreenHeight)
                    )
                    translatedBlocks.add(TranslatedBlock(expandedRect, translated))
                }
            }

            lastSourceSignature = signature
            if (translatedBlocks.isNotEmpty()) {
                ScreenTranslateAccessibilityService.updateExternalBlocks(translatedBlocks)
            } else {
                ScreenTranslateAccessibilityService.clearExternalBlocks()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun acquireGuaranteedCleanBitmap(): Bitmap? {
        val overlayVisible = ScreenTranslateAccessibilityService.hasActiveOverlayBlocks()
        if (!overlayVisible) {
            val bmp = acquireRawBitmap() ?: return null
            if (hasCanaryPixel(bmp)) {
                bmp.recycle()
                return null
            }
            return bmp
        }

        // 1. Drain stale frame BEFORE hiding so we never discard the newly composited clean frame
        drainImageReader()

        // 2. Hide overlay and wait for UI frame commit
        ScreenTranslateAccessibilityService.setOverlayHiddenForCaptureAndWait(true)
        try {
            delay(35L)
            for (attempt in 0 until 8) {
                val bmp = acquireRawBitmap()
                if (bmp != null) {
                    if (!hasCanaryPixel(bmp)) {
                        return bmp
                    }
                    // Stale frame still contains our overlay; discard and wait for next VSYNC
                    bmp.recycle()
                }
                delay(25L)
            }
            return null
        } finally {
            // 3. Immediately restore overlay before OCR/translation runs
            ScreenTranslateAccessibilityService.setOverlayHiddenForCapture(false)
        }
    }

    private fun hasCanaryPixel(bitmap: Bitmap): Boolean {
        if (bitmap.width <= 0 || bitmap.height <= 0) return false
        val (screenCx, screenCy) = ScreenTranslateAccessibilityService.getCanaryScreenPoint()
        val bx = (screenCx * captureScale).toInt().coerceIn(0, bitmap.width - 1)
        val by = (screenCy * captureScale).toInt().coerceIn(0, bitmap.height - 1)

        val minY = (by - 2).coerceAtLeast(0)
        val maxY = (by + 2).coerceAtMost(bitmap.height - 1)
        val minX = (bx - 2).coerceAtLeast(0)
        val maxX = (bx + 2).coerceAtMost(bitmap.width - 1)

        for (y in minY..maxY) {
            for (x in minX..maxX) {
                if (TextFilter.isLikelyCanaryPixel(bitmap.getPixel(x, y))) {
                    return true
                }
            }
        }
        return false
    }

    private fun drainImageReader() {
        val reader = imageReader ?: return
        try {
            reader.acquireLatestImage()?.close()
        } catch (_: Exception) {
        }
    }

    private fun acquireRawBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return null

        return try {
            val planes = image.planes
            val buffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * captureWidth

            val fullBitmap = Bitmap.createBitmap(
                captureWidth + rowPadding / pixelStride,
                captureHeight,
                Bitmap.Config.ARGB_8888
            )
            fullBitmap.copyPixelsFromBuffer(buffer)

            if (rowPadding == 0) {
                fullBitmap
            } else {
                val cropped = Bitmap.createBitmap(fullBitmap, 0, 0, captureWidth, captureHeight)
                fullBitmap.recycle()
                cropped
            }
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
    }

    private fun computeQuickFrameHash(bitmap: Bitmap): Long {
        var hash = 1125899906842597L
        val stepX = (bitmap.width / 24).coerceAtLeast(1)
        val stepY = (bitmap.height / 24).coerceAtLeast(1)
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                hash = 31L * hash + bitmap.getPixel(x, y).toLong()
                x += stepX
            }
            y += stepY
        }
        return hash
    }
}
