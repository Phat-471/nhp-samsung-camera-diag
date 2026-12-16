package com.cameradiag.samsung.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import java.util.Locale

/**
 * Dual-channel real-time oscilloscope plotting VCM lens focus position (Diopters)
 * and Gyroscope/OIS motion rate (deg/s) so focus hunting or VCM oscillation is immediately visible.
 */
class LiveWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val maxSamples = 64
    private val vcmHistory = ArrayDeque<Float>(maxSamples)
    private val gyroHistory = ArrayDeque<Float>(maxSamples)
    private var maxDioptersRef = 10f

    private val dp = resources.displayMetrics.density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E2E8F0")
        strokeWidth = 1f * dp
        style = Paint.Style.STROKE
    }

    private val vcmPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0284C7")
        strokeWidth = 2.2f * dp
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val gyroPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EA580C")
        strokeWidth = 2.0f * dp
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val legendPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#475569")
        textSize = 10f * resources.displayMetrics.scaledDensity
    }

    private val pathA = Path()
    private val pathB = Path()

    fun setMaxDiopters(diopters: Float) {
        maxDioptersRef = diopters.coerceAtLeast(1.0f)
    }

    fun pushSample(focusDiopters: Float?, gyroDegPerSec: Float) {
        val vcmNorm = ((focusDiopters ?: 0f) / maxDioptersRef).coerceIn(0f, 1f)
        val gyroNorm = (gyroDegPerSec / 35f).coerceIn(0f, 1f)

        if (vcmHistory.size >= maxSamples) vcmHistory.removeFirst()
        if (gyroHistory.size >= maxSamples) gyroHistory.removeFirst()
        vcmHistory.addLast(vcmNorm)
        gyroHistory.addLast(gyroNorm)
        invalidate()
    }

    fun clearSamples() {
        vcmHistory.clear()
        gyroHistory.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padL = 6f * dp
        val padR = 6f * dp
        val padT = 18f * dp
        val padB = 6f * dp
        val chartW = (w - padL - padR).coerceAtLeast(10f)
        val chartH = (h - padT - padB).coerceAtLeast(10f)

        // Subtle horizontal + vertical lab grid
        for (i in 0..3) {
            val y = padT + (chartH * i / 3f)
            canvas.drawLine(padL, y, w - padR, y, gridPaint)
        }
        for (i in 0..5) {
            val x = padL + (chartW * i / 5f)
            canvas.drawLine(x, padT, x, padT + chartH, gridPaint)
        }

        // Top compact legend
        val lastVcmD = (vcmHistory.lastOrNull() ?: 0f) * maxDioptersRef
        val lastGyroD = (gyroHistory.lastOrNull() ?: 0f) * 35f
        legendPaint.color = Color.parseColor("#0284C7")
        canvas.drawText(String.format(Locale.US, "— VCM: %.2f D", lastVcmD), padL, 12f * dp, legendPaint)
        legendPaint.color = Color.parseColor("#EA580C")
        canvas.drawText(String.format(Locale.US, "— Gyro: %.1f°/s", lastGyroD), padL + chartW * 0.48f, 12f * dp, legendPaint)

        drawSeries(canvas, vcmHistory, padL, padT, chartW, chartH, vcmPaint, pathA)
        drawSeries(canvas, gyroHistory, padL, padT, chartW, chartH, gyroPaint, pathB)
    }

    private fun drawSeries(
        canvas: Canvas,
        data: ArrayDeque<Float>,
        padL: Float,
        padT: Float,
        chartW: Float,
        chartH: Float,
        paint: Paint,
        path: Path
    ) {
        if (data.size < 2) return
        path.reset()
        val n = maxSamples - 1
        val startOffset = maxSamples - data.size
        data.forEachIndexed { index, v ->
            val x = padL + ((startOffset + index).toFloat() / n) * chartW
            val y = padT + chartH - (v * chartH * 0.88f) - chartH * 0.06f
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, paint)
    }
}
