package com.cameradiag.samsung.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.cameradiag.samsung.model.ZoneSharpnessReport

/**
 * 3x3 calibration matrix highlighting 5 active sharpness zones (4 corners + center)
 * to quickly spot optical lens decentering or tilted OIS modules.
 */
class ZoneSharpnessGridView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val dp = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity

    private var report: ZoneSharpnessReport? = null

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.3f * dp
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 12f * sp
        isFakeBoldText = true
    }
    private val rect = RectF()

    fun setZoneReport(zoneReport: ZoneSharpnessReport?) {
        report = zoneReport
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val gap = 4f * dp
        val cellW = (w - gap * 2f) / 3f
        val cellH = (h - gap * 2f) / 3f

        val rep = report
        for (row in 0..2) {
            for (col in 0..2) {
                val left = col * (cellW + gap)
                val top = row * (cellH + gap)
                rect.set(left, top, left + cellW, top + cellH)

                val score: Int? = when {
                    row == 0 && col == 0 -> rep?.topLeft
                    row == 0 && col == 2 -> rep?.topRight
                    row == 1 && col == 1 -> rep?.center
                    row == 2 && col == 0 -> rep?.bottomLeft
                    row == 2 && col == 2 -> rep?.bottomRight
                    else -> null
                }

                val isActiveCell = (row == 0 && col == 0) || (row == 0 && col == 2) ||
                    (row == 1 && col == 1) || (row == 2 && col == 0) || (row == 2 && col == 2)

                if (!isActiveCell) {
                    fillPaint.color = Color.parseColor("#F1F5F9")
                    strokePaint.color = Color.parseColor("#E2E8F0")
                    canvas.drawRoundRect(rect, 6f * dp, 6f * dp, fillPaint)
                    canvas.drawRoundRect(rect, 6f * dp, 6f * dp, strokePaint)
                } else {
                    val centerScore = rep?.center ?: 0
                    val isWeak = score != null && centerScore >= 18 && score < centerScore * 0.30f
                    val (bgHex, bdHex, txHex) = when {
                        score == null -> Triple("#F8FAFC", "#CBD5E1", "#64748B")
                        isWeak -> Triple("#FEE2E2", "#DC2626", "#B91C1C")
                        score < 8 -> Triple("#FEF3C7", "#D97706", "#B45309")
                        else -> Triple("#DCFCE7", "#16A34A", "#15803D")
                    }
                    fillPaint.color = Color.parseColor(bgHex)
                    strokePaint.color = Color.parseColor(bdHex)
                    canvas.drawRoundRect(rect, 6f * dp, 6f * dp, fillPaint)
                    canvas.drawRoundRect(rect, 6f * dp, 6f * dp, strokePaint)

                    textPaint.color = Color.parseColor(txHex)
                    val label = score?.toString() ?: "--"
                    canvas.drawText(label, left + cellW / 2f, top + cellH / 2f + 4f * dp, textPaint)
                }
            }
        }
    }
}
