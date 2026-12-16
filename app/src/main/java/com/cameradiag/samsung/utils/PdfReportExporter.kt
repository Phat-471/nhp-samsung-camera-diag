package com.cameradiag.samsung.utils

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Generates an A4 clinical camera diagnostic PDF report from the full formatted text
 * using Android's native PdfDocument API (zero external dependencies).
 */
object PdfReportExporter {

    fun exportTextToPdf(context: Context, reportBody: String): File {
        val dir = File(context.cacheDir, "reports").apply { mkdirs() }
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeModel = Build.MODEL.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val outFile = File(dir, "NHP_CameraDiag_${safeModel}_$ts.pdf")

        val doc = PdfDocument()
        val pageW = 595
        val pageH = 842
        val marginL = 36f
        val marginT = 44f
        val maxY = pageH - 42f

        val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0369A1")
            textSize = 15f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#475569")
            textSize = 9.5f
        }
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CBD5E1")
            strokeWidth = 1f
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#111827")
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
        }

        val wrappedLines = wrapLines(reportBody, maxChars = 76)
        var pageNum = 1
        var page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNum).create())
        var canvas = page.canvas

        canvas.drawText("NHP CameraDiag Pro — Báo cáo Chẩn đoán Camera", marginL, marginT, headerPaint)
        canvas.drawText("${Build.MANUFACTURER} ${Build.MODEL} • Android ${Build.VERSION.RELEASE} • ${SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date())}", marginL, marginT + 16f, subPaint)
        canvas.drawLine(marginL, marginT + 24f, pageW - marginL, marginT + 24f, linePaint)

        var y = marginT + 42f
        val lineStep = 13.5f

        for (line in wrappedLines) {
            if (y > maxY) {
                doc.finishPage(page)
                pageNum++
                page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNum).create())
                canvas = page.canvas
                canvas.drawText("NHP CameraDiag Pro — Trang $pageNum", marginL, marginT, subPaint)
                y = marginT + 20f
            }
            canvas.drawText(line, marginL, y, bodyPaint)
            y += lineStep
        }

        doc.finishPage(page)
        FileOutputStream(outFile).use { fos ->
            doc.writeTo(fos)
        }
        doc.close()
        return outFile
    }

    private fun wrapLines(text: String, maxChars: Int): List<String> {
        val out = mutableListOf<String>()
        for (raw in text.lines()) {
            if (raw.length <= maxChars) {
                out.add(raw)
                continue
            }
            var idx = 0
            while (idx < raw.length) {
                val end = (idx + maxChars).coerceAtMost(raw.length)
                out.add(raw.substring(idx, end))
                idx = end
            }
        }
        return out
    }
}
