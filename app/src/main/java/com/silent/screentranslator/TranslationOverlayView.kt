package com.silent.screentranslator

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import kotlin.math.max
import kotlin.math.min

data class TranslatedBlock(
    val screenRect: Rect,
    val translatedText: String
)

class TranslationOverlayView(context: Context) : View(context) {

    @Volatile
    private var blocks: List<TranslatedBlock> = emptyList()

    @Volatile
    private var hiddenForCapture: Boolean = false

    private var darkTheme: Boolean = true
    private var opacityPercent: Int = 92

    private val density = resources.displayMetrics.density
    private val cornerRadius = 8f * density
    private val padH = (8f * density).toInt()
    private val padV = (5f * density).toInt()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val canaryPaint = Paint().apply {
        style = Paint.Style.FILL
        color = TextFilter.CANARY_COLOR_ARGB
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        isSubpixelText = true
    }

    private val viewLoc = IntArray(2)
    private val drawRect = RectF()

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        updateStyle(dark = true, opacity = 92)
    }

    fun hasActiveBlocks(): Boolean = blocks.isNotEmpty()

    fun setHiddenForCapture(hidden: Boolean) {
        if (hiddenForCapture != hidden) {
            hiddenForCapture = hidden
            invalidate()
        }
    }

    fun getCanaryScreenPoint(): Pair<Int, Int> {
        getLocationOnScreen(viewLoc)
        return (viewLoc[0] + 6) to (viewLoc[1] + 6)
    }

    fun updateStyle(dark: Boolean, opacity: Int) {
        darkTheme = dark
        opacityPercent = opacity.coerceIn(50, 100)
        val alpha = (opacityPercent * 255) / 100
        if (darkTheme) {
            bgPaint.color = Color.argb(alpha, 14, 17, 23)
            textPaint.color = Color.rgb(245, 247, 250)
        } else {
            bgPaint.color = Color.argb(alpha, 248, 250, 252)
            textPaint.color = Color.rgb(18, 21, 28)
        }
        invalidate()
    }

    fun setBlocks(newBlocks: List<TranslatedBlock>) {
        blocks = newBlocks
        invalidate()
    }

    fun clear() {
        if (blocks.isNotEmpty()) {
            blocks = emptyList()
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw != 0 && oldh != 0 && (w != oldw || h != oldh)) {
            blocks = emptyList()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val currentBlocks = blocks
        if (hiddenForCapture || currentBlocks.isEmpty()) return

        // Tiny 12x12 corner canary marker (under physical rounded corner)
        // Guarantees MediaProjection NEVER runs OCR on a frame containing our overlay.
        canvas.drawRect(0f, 0f, 12f, 12f, canaryPaint)

        getLocationOnScreen(viewLoc)
        val offsetX = viewLoc[0]
        val offsetY = viewLoc[1]
        val maxW = width
        val maxH = height

        for (block in currentBlocks) {
            val left = (block.screenRect.left - offsetX).coerceIn(0, maxW)
            val top = (block.screenRect.top - offsetY).coerceIn(0, maxH)
            val right = (block.screenRect.right - offsetX).coerceIn(left, maxW)
            val bottom = (block.screenRect.bottom - offsetY).coerceIn(top, maxH)

            val boxW = right - left
            val boxH = bottom - top
            if (boxW < 24 || boxH < 14) continue

            val availW = max(boxW - padH * 2, 24)
            val layout = buildBestFitLayout(block.translatedText, availW, boxH)

            val neededH = layout.height + padV * 2
            val finalBottom = min(maxH, max(bottom, top + neededH))
            val finalTop = max(0, min(top, finalBottom - neededH))

            drawRect.set(
                left.toFloat(),
                finalTop.toFloat(),
                right.toFloat(),
                finalBottom.toFloat()
            )
            canvas.drawRoundRect(drawRect, cornerRadius, cornerRadius, bgPaint)

            canvas.save()
            val textTop = finalTop + max(padV, (finalBottom - finalTop - layout.height) / 2)
            canvas.translate((left + padH).toFloat(), textTop.toFloat())
            canvas.clipRect(0, 0, availW, max(1, finalBottom - textTop))
            layout.draw(canvas)
            canvas.restore()
        }
    }

    private fun buildBestFitLayout(text: String, availW: Int, targetBoxH: Int): StaticLayout {
        val maxSp = min(22f, max(13f, (targetBoxH / density) * 0.62f))
        val minSp = 10.5f

        var sp = maxSp
        var bestLayout: StaticLayout? = null

        while (sp >= minSp) {
            textPaint.textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                sp,
                resources.displayMetrics
            )
            val layout = StaticLayout.Builder
                .obtain(text, 0, text.length, textPaint, availW)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.08f)
                .build()

            bestLayout = layout
            if (layout.height + padV * 2 <= targetBoxH + (10 * density)) {
                return layout
            }
            sp -= 1.5f
        }
        return bestLayout!!
    }
}
