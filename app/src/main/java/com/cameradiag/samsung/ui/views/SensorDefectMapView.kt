package com.cameradiag.samsung.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.cameradiag.samsung.model.DefectPoint

/**
 * 4:3 sensor defect calibration map visualizing coordinates of dead/hot pixels (red)
 * and dust/fungus blotches (amber rings).
 */
class SensorDefectMapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val dp = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity

    private var points: List<DefectPoint> = emptyList()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#273244")
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3B4961")
        strokeWidth = 0.8f * dp
    }
    private val hotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EF4444")
        style = Paint.Style.FILL
    }
    private val dustPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * dp
    }
    private val okTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        textSize = 10f * sp
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    fun setPoints(defectPoints: List<DefectPoint>) {
        points = defectPoints
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, 10f * dp, 10f * dp, bgPaint)

        for (c in 1..3) {
            val x = w * c / 4f
            canvas.drawLine(x, 0f, x, h, gridPaint)
        }
        for (r in 1..2) {
            val y = h * r / 3f
            canvas.drawLine(0f, y, w, y, gridPaint)
        }

        if (points.isEmpty()) {
            canvas.drawText("0 điểm lỗi", w / 2f, h / 2f + 4f * dp, okTextPaint)
            return
        }

        for (pt in points) {
            val px = (pt.xNorm.coerceIn(0.05f, 0.95f)) * w
            val py = (pt.yNorm.coerceIn(0.05f, 0.95f)) * h
            if (pt.isHotOrDead) {
                canvas.drawCircle(px, py, 3.6f * dp, hotPaint)
            } else {
                canvas.drawCircle(px, py, 6.5f * dp, dustPaint)
            }
        }
    }
}
