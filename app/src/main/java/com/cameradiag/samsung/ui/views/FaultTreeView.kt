package com.cameradiag.samsung.ui.views

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

enum class FaultNodeSeverity { IDLE, OK, WARN, FAIL }

data class FaultTreeNode(
    val title: String,
    val severity: FaultNodeSeverity,
    val confidencePercent: Int = 0
)

/**
 * 5-node hardware architecture flow diagram visualizing fault localization across:
 * Sensor CMOS -> VCM/OIS Motor -> FPC Cable/Socket -> PMIC/I2C -> Android HAL.
 */
class FaultTreeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val dp = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity

    private var nodes: List<FaultTreeNode> = defaultNodes()

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * dp
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        strokeWidth = 1.8f * dp
        style = Paint.Style.STROKE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 9.5f * sp
        color = Color.parseColor("#111827")
        isFakeBoldText = true
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 8.5f * sp
        color = Color.WHITE
        isFakeBoldText = true
    }

    private val rect = RectF()

    fun setNodes(newNodes: List<FaultTreeNode>) {
        if (newNodes.isNotEmpty()) {
            nodes = newNodes
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val count = nodes.size
        if (count == 0 || width <= 0 || height <= 0) return

        val padH = 4f * dp
        val gap = 10f * dp
        val availW = width - padH * 2f - gap * (count - 1)
        val boxSize = (availW / count).coerceAtMost(54f * dp)
        val totalSpan = boxSize * count + gap * (count - 1)
        val startX = (width - totalSpan) / 2f
        val topY = 14f * dp

        for (i in 0 until count) {
            val node = nodes[i]
            val cx = startX + i * (boxSize + gap) + boxSize / 2f
            val left = cx - boxSize / 2f
            val right = cx + boxSize / 2f
            val bottom = topY + boxSize * 0.85f

            val (fillHex, strokeHex, badgeHex) = when (node.severity) {
                FaultNodeSeverity.OK -> Triple("#DCFCE7", "#15803D", "#15803D")
                FaultNodeSeverity.WARN -> Triple("#FEF3C7", "#B45309", "#D97706")
                FaultNodeSeverity.FAIL -> Triple("#FEE2E2", "#B91C1C", "#DC2626")
                FaultNodeSeverity.IDLE -> Triple("#F1F5F9", "#CBD5E1", "#64748B")
            }

            rect.set(left, topY, right, bottom)
            boxPaint.color = Color.parseColor(fillHex)
            borderPaint.color = Color.parseColor(strokeHex)
            canvas.drawRoundRect(rect, 9f * dp, 9f * dp, boxPaint)
            canvas.drawRoundRect(rect, 9f * dp, 9f * dp, borderPaint)

            // Draw status mark inside box
            val centerBadgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textAlign = Paint.Align.CENTER
                textSize = 13f * sp
                color = Color.parseColor(strokeHex)
                isFakeBoldText = true
            }
            val symbol = when (node.severity) {
                FaultNodeSeverity.OK -> "OK"
                FaultNodeSeverity.WARN -> "!"
                FaultNodeSeverity.FAIL -> if (node.confidencePercent > 0) "${node.confidencePercent}%" else "ERR"
                FaultNodeSeverity.IDLE -> "--"
            }
            canvas.drawText(symbol, cx, topY + (bottom - topY) * 0.62f, centerBadgePaint)

            // Small corner status badge when WARN or FAIL
            if (node.severity == FaultNodeSeverity.FAIL || node.severity == FaultNodeSeverity.WARN) {
                badgeBgPaint.color = Color.parseColor(badgeHex)
                val bx = right - 4f * dp
                val by = topY + 2f * dp
                canvas.drawCircle(bx, by, 7f * dp, badgeBgPaint)
                canvas.drawText(if (node.severity == FaultNodeSeverity.FAIL) "×" else "!", bx, by + 3f * dp, badgeTextPaint)
            }

            // Connector arrow to next node
            if (i < count - 1) {
                val ax0 = right + 2f * dp
                val ax1 = right + gap - 2f * dp
                val ay = topY + (bottom - topY) / 2f
                canvas.drawLine(ax0, ay, ax1, ay, arrowPaint)
                canvas.drawLine(ax1 - 3f * dp, ay - 3f * dp, ax1, ay, arrowPaint)
                canvas.drawLine(ax1 - 3f * dp, ay + 3f * dp, ax1, ay, arrowPaint)
            }

            // Two-line label under node
            val parts = node.title.split("\n")
            val line1Y = bottom + 13f * dp
            canvas.drawText(parts[0], cx, line1Y, labelPaint)
            if (parts.size > 1) {
                canvas.drawText(parts[1], cx, line1Y + 11f * dp, labelPaint)
            }
        }
    }

    companion object {
        fun defaultNodes(): List<FaultTreeNode> = listOf(
            FaultTreeNode("Cảm biến\nCMOS", FaultNodeSeverity.IDLE),
            FaultTreeNode("Motor\nVCM/OIS", FaultNodeSeverity.IDLE),
            FaultTreeNode("Cáp FPC\n/ Socket", FaultNodeSeverity.IDLE),
            FaultTreeNode("Nguồn\nPMIC/I2C", FaultNodeSeverity.IDLE),
            FaultTreeNode("Android\nHAL", FaultNodeSeverity.IDLE)
        )
    }
}
