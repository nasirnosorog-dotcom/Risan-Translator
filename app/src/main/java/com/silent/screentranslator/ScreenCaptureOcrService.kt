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

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val translationManager = TranslationManager()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var ocrLoopJob: Job? = null

    private var textRecognizer: TextRecognizer? = null
    private var recognizerLang: String = ""

    private var captureWidth: Int = 0
    private var captureHeight: Int = 0
    private var screenDensity: Int = 0

    private var lastFrameHash: Long = 0L
    private var lastTranslatedSignature: String = ""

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
        isRunning = false
        ocrLoopJob?.cancel()
        serviceScope.cancel()
        releaseProjection()
        textRecognizer?.close()
        translationManager.close()
        ScreenTranslateAccessibilityService.clearExternalBlocks()
    }

    private fun stopCaptureAndSelf() {
        isRunning = false
        ocrLoopJob?.cancel()
        releaseProjection()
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
            .setContentText("Автоперевод текста с экрана работает в фоне")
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

    private fun setupProjection(resultCode: Int, data: Intent) {
        releaseProjection()

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        captureWidth = metrics.widthPixels
        captureHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi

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
            2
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

        isRunning = true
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
                    processNextFrame()
                } catch (_: Exception) {
                }
                delay(750L)
            }
        }
    }

    private suspend fun processNextFrame() {
        val srcLang = Prefs.getSourceLang(this)
        val tgtLang = Prefs.getTargetLang(this)
        translationManager.configure(srcLang, tgtLang)

        val bitmap = acquireScreenBitmap() ?: return
        try {
            val hash = computeQuickFrameHash(bitmap)
            if (hash == lastFrameHash) {
                return
            }
            lastFrameHash = hash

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

            val candidates = ArrayList<Pair<Rect, String>>()
            for (block in visionText.textBlocks) {
                val rect = block.boundingBox ?: continue
                val cleanText = block.text.replace("\n", " ").replace(Regex("\\s+"), " ").trim()
                if (rect.width() < 30 || rect.height() < 16) continue
                if (!translationManager.shouldTranslate(cleanText)) continue
                candidates.add(rect to cleanText)
            }

            if (candidates.isEmpty()) {
                if (lastTranslatedSignature.isNotEmpty()) {
                    lastTranslatedSignature = ""
                    ScreenTranslateAccessibilityService.clearExternalBlocks()
                }
                return
            }

            val signature = candidates.joinToString("|") { "${it.first.left},${it.first.top}:${it.second}" }
            if (signature == lastTranslatedSignature) {
                return
            }

            val translatedBlocks = ArrayList<TranslatedBlock>(candidates.size)
            for ((rect, rawText) in candidates) {
                val translated = translationManager.translate(rawText)
                if (!translated.isNullOrBlank()) {
                    // Expand bounding box slightly for comfortable Russian text rendering
                    val expandedRect = Rect(
                        (rect.left - 10).coerceAtLeast(0),
                        (rect.top - 6).coerceAtLeast(0),
                        (rect.right + 14).coerceAtMost(captureWidth),
                        (rect.bottom + 8).coerceAtMost(captureHeight)
                    )
                    translatedBlocks.add(TranslatedBlock(expandedRect, translated))
                }
            }

            lastTranslatedSignature = signature
            ScreenTranslateAccessibilityService.updateExternalBlocks(translatedBlocks)
        } finally {
            bitmap.recycle()
        }
    }

    private fun acquireScreenBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        val image = reader.acquireLatestImage() ?: return null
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
