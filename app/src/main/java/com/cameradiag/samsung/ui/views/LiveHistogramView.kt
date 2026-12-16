package com.cameradiag.samsung.ui.views

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Compact 10-bin luminance histogram pill matching the Pro Camera HUD mockup.
 */
class LiveHistogramView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val dp = resources.displayMetrics.density
    private val bins = FloatArray(10)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E6FFFFFF")
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0284C7")
    }
    private val rect = RectF()

    fun updateFromBitmap(bmp: Bitmap) {
        val counts = IntArray(bins.size)
        val w = bmp.width
        val h = bmp.height
        val stepX = (w / 24).coerceAtLeast(4)
        val stepY = (h / 24).coerceAtLeast(4)
        var maxCount = 1
        for (y in 0 until h step stepY) {
            for (x in 0 until w step stepX) {
                val c = bmp.getPixel(x, y)
                val luma = (((c shr 16) and 0xFF) * 30 + ((c shr 8) and 0xFF) * 59 + (c and 0xFF) * 11) / 100
                val idx = ((luma * bins.size) / 256).coerceIn(0, bins.size - 1)
                counts[idx]++
                if (counts[idx] > maxCount) maxCount = counts[idx]
            }
        }
        for (i in bins.indices) {
            bins[i] = (counts[i].toFloat() / maxCount).coerceIn(0.08f, 1f)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, 10f * dp, 10f * dp, bgPaint)

        val padH = 8f * dp
        val padV = 6f * dp
        val usableW = w - padH * 2f
        val usableH = h - padV * 2f
        val barSlot = usableW / bins.size
        val barW = (barSlot * 0.55f).coerceAtLeast(2f * dp)

        for (i in bins.indices) {
            val left = padH + i * barSlot + (barSlot - barW) / 2f
            val bh = usableH * bins[i]
            rect.set(left, h - padV - bh, left + barW, h - padV)
            canvas.drawRoundRect(rect, 2f * dp, 2f * dp, barPaint)
        }
    }
}
