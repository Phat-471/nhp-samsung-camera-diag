package com.cameradiag.samsung.utils

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.camera2.params.RggbChannelVector
import com.cameradiag.samsung.model.DefectPoint
import com.cameradiag.samsung.model.LensShadingReport
import com.cameradiag.samsung.model.SensorDefectMapReport
import com.cameradiag.samsung.model.ZoneSharpnessReport
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class FrameLabMetrics(
    val deadOrHotPixels: Int,
    val sampledPixels: Int,
    val avgBrightness: Int,
    val maxBrightness: Int,
    val sharpnessScore: Int,
    val rowBandingScore: Float,
    val awbDelta: Float,
    val dominantCast: String,
    val channelCollapse: String? = null
)

object FrameDiagnosticAnalyzer {

    fun analyzeBitmap(bmp: Bitmap): FrameLabMetrics {
        val w = bmp.width
        val h = bmp.height
        val step = max(2, min(w, h) / 120)

        var hotOrDead = 0
        var samples = 0
        var sumLuma = 0L
        var maxLuma = 0
        var sumEdge = 0L
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L

        val rowAvgs = mutableListOf<Float>()

        for (y in step until h - step step step) {
            var rowSum = 0L
            var rowCount = 0
            for (x in step until w - step step step) {
                val c = bmp.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val luma = (r * 30 + g * 59 + b * 11) / 100
                if (luma > maxLuma) maxLuma = luma

                val cR = bmp.getPixel(x + step, y)
                val lumaR = (((cR shr 16) and 0xFF) * 30 + ((cR shr 8) and 0xFF) * 59 + (cR and 0xFF) * 11) / 100
                val cL = bmp.getPixel(x - step, y)
                val lumaL = (((cL shr 16) and 0xFF) * 30 + ((cL shr 8) and 0xFF) * 59 + (cL and 0xFF) * 11) / 100
                val cD = bmp.getPixel(x, y + step)
                val lumaD = (((cD shr 16) and 0xFF) * 30 + ((cD shr 8) and 0xFF) * 59 + (cD and 0xFF) * 11) / 100
                val cU = bmp.getPixel(x, y - step)
                val lumaU = (((cU shr 16) and 0xFF) * 30 + ((cU shr 8) and 0xFF) * 59 + (cU and 0xFF) * 11) / 100

                val neighborAvg = (lumaR + lumaL + lumaD + lumaU) / 4
                if (abs(luma - neighborAvg) > 135 && (luma > 245 || luma < 5)) {
                    hotOrDead++
                }

                sumLuma += luma
                sumEdge += abs(luma - lumaR) + abs(luma - lumaD)
                sumR += r
                sumG += g
                sumB += b
                samples++
                rowSum += luma
                rowCount++
            }
            if (rowCount > 0) {
                rowAvgs.add(rowSum.toFloat() / rowCount)
            }
        }

        if (samples == 0) {
            return FrameLabMetrics(0, 0, 0, 0, 0, 0f, 0f, "N/A")
        }

        val bandingScore = computeRowBandingScore(rowAvgs)

        val meanR = sumR.toFloat() / samples
        val meanG = sumG.toFloat() / samples
        val meanB = sumB.toFloat() / samples
        val maxC = max(meanR, max(meanG, meanB))
        val minC = min(meanR, min(meanG, meanB))
        val awbDelta = if (maxC > 0f) ((maxC - minC) / 255f) * 10f else 0f

        val collapse = when {
            maxC > 25f && meanR < 3f -> "Mất kênh Đỏ (R≈0)"
            maxC > 25f && meanG < 3f -> "Mất kênh Lục (G≈0)"
            maxC > 25f && meanB < 3f -> "Mất kênh Lam (B≈0)"
            else -> null
        }

        val cast = when {
            collapse != null -> collapse
            awbDelta < 1.2f -> "Cân bằng tốt"
            meanR > meanG + 30 && meanB > meanG + 30 -> "Ám tím (nghi lỗi cảm biến/IR)"
            meanR > meanG + 25 && meanR > meanB + 25 -> "Ám đỏ/vàng"
            meanG > meanR + 25 && meanG > meanB + 25 -> "Ám xanh lá"
            meanB > meanR + 25 && meanB > meanG + 25 -> "Ám xanh dương"
            else -> "Bình thường"
        }

        return FrameLabMetrics(
            deadOrHotPixels = hotOrDead,
            sampledPixels = samples,
            avgBrightness = (sumLuma / samples).toInt(),
            maxBrightness = maxLuma,
            sharpnessScore = (sumEdge / samples).toInt(),
            rowBandingScore = bandingScore,
            awbDelta = awbDelta,
            dominantCast = cast,
            channelCollapse = collapse
        )
    }

    /**
     * Computes average row-to-row luma step jitter. High values (>18) indicate
     * horizontal MIPI/readout striping artifacts.
     */
    fun computeRowBandingScore(rowAverages: List<Float>): Float {
        if (rowAverages.size < 3) return 0f
        var diffSum = 0f
        for (i in 1 until rowAverages.size - 1) {
            val localMean = (rowAverages[i - 1] + rowAverages[i + 1]) / 2f
            diffSum += abs(rowAverages[i] - localMean)
        }
        return diffSum / (rowAverages.size - 2)
    }

    fun analyzeJpegBytes(bytes: ByteArray): Pair<Bitmap?, FrameLabMetrics> {
        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            ?: return Pair(null, FrameLabMetrics(0, 0, 0, 0, 0, 0f, 0f, "Lỗi giải mã"))
        return Pair(bmp, analyzeBitmap(bmp))
    }

    fun kelvinToRggbGains(kelvin: Int): RggbChannelVector {
        val k = kelvin.coerceIn(2000, 8000)
        val t = (k - 2000f) / 6000f
        val red = 1.15f + t * 1.15f
        val blue = 2.25f - t * 1.10f
        return RggbChannelVector(red, 1.0f, 1.0f, blue)
    }

    /**
     * Evaluates 5-zone sharpness (center + 4 corners) for optical decentering / tilted OIS detection.
     */
    fun analyzeZoneSharpness(cameraId: String, bmp: Bitmap): ZoneSharpnessReport {
        val w = bmp.width
        val h = bmp.height
        val tl = computeRegionSharpness(bmp, 0, 0, w / 3, h / 3)
        val tr = computeRegionSharpness(bmp, (w * 2) / 3, 0, w, h / 3)
        val center = computeRegionSharpness(bmp, w / 3, h / 3, (w * 2) / 3, (h * 2) / 3)
        val bl = computeRegionSharpness(bmp, 0, (h * 2) / 3, w / 3, h)
        val br = computeRegionSharpness(bmp, (w * 2) / 3, (h * 2) / 3, w, h)
        return evaluateZoneScores(cameraId, tl, tr, center, bl, br)
    }

    fun evaluateZoneScores(
        cameraId: String,
        tl: Int,
        tr: Int,
        center: Int,
        bl: Int,
        br: Int
    ): ZoneSharpnessReport {
        val corners = listOf(
            "Trên-Trái" to tl,
            "Trên-Phải" to tr,
            "Dưới-Trái" to bl,
            "Dưới-Phải" to br
        )
        val worst = corners.minBy { it.second }
        val minCorner = worst.second
        val ratio = if (center > 0) minCorner.toFloat() / center.toFloat() else 1.0f
        // Only flag decentering when center is crisp enough (>= 18) and corner drops drastically (< 30%),
        // avoiding false alarms on smooth walls/sky in casual non-chart room shots.
        val decentered = center >= 18 && ratio < 0.30f
        val summary = if (decentered) {
            String.format(
                Locale.US,
                "Góc %s mờ hơn tâm (%d vs %d) — Hãy kiểm trên trang chữ phẳng",
                worst.first, minCorner, center
            )
        } else {
            String.format(
                Locale.US,
                "Độ nét 5 vùng cân đối (Tâm %d • Thấp nhất %s %d)",
                center, worst.first, minCorner
            )
        }
        return ZoneSharpnessReport(
            cameraId = cameraId,
            topLeft = tl,
            topRight = tr,
            center = center,
            bottomLeft = bl,
            bottomRight = br,
            minCorner = minCorner,
            cornerToCenterRatio = ratio,
            decenteredSuspected = decentered,
            worstCornerName = worst.first,
            summary = summary
        )
    }

    private fun computeRegionSharpness(
        bmp: Bitmap,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int
    ): Int {
        val w = bmp.width
        val h = bmp.height
        val startX = x0.coerceIn(2, w - 3)
        val startY = y0.coerceIn(2, h - 3)
        val endX = x1.coerceIn(startX + 1, w - 2)
        val endY = y1.coerceIn(startY + 1, h - 2)
        val step = max(2, min(endX - startX, endY - startY) / 28)

        var edgeSum = 0L
        var count = 0
        for (y in startY until endY step step) {
            for (x in startX until endX step step) {
                val c = bmp.getPixel(x, y)
                val cR = bmp.getPixel(x + 1, y)
                val cD = bmp.getPixel(x, y + 1)
                val luma = (((c shr 16) and 0xFF) * 30 + ((c shr 8) and 0xFF) * 59 + (c and 0xFF) * 11) / 100
                val lumaR = (((cR shr 16) and 0xFF) * 30 + ((cR shr 8) and 0xFF) * 59 + (cR and 0xFF) * 11) / 100
                val lumaD = (((cD shr 16) and 0xFF) * 30 + ((cD shr 8) and 0xFF) * 59 + (cD and 0xFF) * 11) / 100
                edgeSum += abs(luma - lumaR) + abs(luma - lumaD)
                count++
            }
        }
        return if (count == 0) 0 else (edgeSum / count).toInt()
    }

    /**
     * Scans normalized sensor coordinates for both single hot/dead pixels and larger low-contrast
     * dark dust/fungus blotches (Flat-Field bright wall or Dark-Frame covered lens).
     */
    fun analyzeDefectMap(
        cameraId: String,
        bmp: Bitmap,
        requestedMode: String = "AUTO"
    ): SensorDefectMapReport {
        val w = bmp.width
        val h = bmp.height
        val cols = 12
        val rows = 9
        val tileSums = LongArray(cols * rows)
        val tileCounts = IntArray(cols * rows)
        val tileEdges = LongArray(cols * rows)

        val points = mutableListOf<DefectPoint>()
        var hotDeadCount = 0
        var totalLuma = 0L
        var totalSamples = 0

        val step = max(3, min(w, h) / 110)
        for (y in step until h - step step step) {
            val rowIdx = ((y.toFloat() / h) * rows).toInt().coerceIn(0, rows - 1)
            for (x in step until w - step step step) {
                val colIdx = ((x.toFloat() / w) * cols).toInt().coerceIn(0, cols - 1)
                val c = bmp.getPixel(x, y)
                val luma = (((c shr 16) and 0xFF) * 30 + ((c shr 8) and 0xFF) * 59 + (c and 0xFF) * 11) / 100
                val cR = bmp.getPixel(x + step, y)
                val lumaR = (((cR shr 16) and 0xFF) * 30 + ((cR shr 8) and 0xFF) * 59 + (cR and 0xFF) * 11) / 100
                val cL = bmp.getPixel(x - step, y)
                val lumaL = (((cL shr 16) and 0xFF) * 30 + ((cL shr 8) and 0xFF) * 59 + (cL and 0xFF) * 11) / 100
                val cD = bmp.getPixel(x, y + step)
                val lumaD = (((cD shr 16) and 0xFF) * 30 + ((cD shr 8) and 0xFF) * 59 + (cD and 0xFF) * 11) / 100
                val cU = bmp.getPixel(x, y - step)
                val lumaU = (((cU shr 16) and 0xFF) * 30 + ((cU shr 8) and 0xFF) * 59 + (cU and 0xFF) * 11) / 100

                val neighborAvg = (lumaR + lumaL + lumaD + lumaU) / 4
                if (abs(luma - neighborAvg) > 135 && (luma > 245 || luma < 5)) {
                    hotDeadCount++
                    if (points.size < 18) {
                        points.add(
                            DefectPoint(
                                xNorm = x.toFloat() / w,
                                yNorm = y.toFloat() / h,
                                isHotOrDead = true,
                                label = "Pixel ($x,$y)"
                            )
                        )
                    }
                }

                val idx = rowIdx * cols + colIdx
                tileSums[idx] += luma
                tileCounts[idx]++
                tileEdges[idx] += abs(luma - lumaR) + abs(luma - lumaD)
                totalLuma += luma
                totalSamples++
            }
        }

        val avgLuma = if (totalSamples > 0) (totalLuma / totalSamples).toInt() else 0
        val tileMeans = IntArray(cols * rows) { idx ->
            if (tileCounts[idx] > 0) (tileSums[idx] / tileCounts[idx]).toInt() else avgLuma
        }
        val tileGrads = IntArray(cols * rows) { idx ->
            if (tileCounts[idx] > 0) (tileEdges[idx] / tileCounts[idx]).toInt() else 0
        }
        val avgGrad = if (tileGrads.isNotEmpty()) tileGrads.average().toInt() else 0
        val minTile = tileMeans.minOrNull() ?: 0
        val maxTile = tileMeans.maxOrNull() ?: 0
        val uniformity = if (maxTile > 0) ((minTile.toFloat() / maxTile) * 100f).toInt().coerceIn(0, 100) else 100

        // Only auto-enter FLAT_FIELD dust inspection when the scene is actually bright AND uniform (blank wall/paper).
        // Casual 3D desk/office photos have high edge gradient and low uniformity, so treat them as LIVE_SCENE.
        val effectiveMode = when {
            requestedMode != "AUTO" -> requestedMode
            avgLuma < 18 -> "DARK_FRAME"
            avgLuma > 110 && avgGrad <= 8 && uniformity >= 45 -> "FLAT_FIELD"
            else -> "LIVE_SCENE"
        }

        val dustPoints = if (effectiveMode == "FLAT_FIELD") {
            evaluateTileUniformityAndDust(tileMeans, tileGrads, cols, rows)
        } else {
            emptyList()
        }
        val allPoints = (points + dustPoints).take(24)

        val summary = when {
            hotDeadCount > 0 && dustPoints.isNotEmpty() ->
                "$hotDeadCount điểm chết pixel • ${dustPoints.size} đốm bụi/mốc thấu kính"
            hotDeadCount > 0 ->
                "Phát hiện $hotDeadCount điểm chết/Hot Pixel ($effectiveMode)"
            dustPoints.isNotEmpty() ->
                "Nghi ${dustPoints.size} đốm bụi/mốc kính (độ đều sáng $uniformity%)"
            effectiveMode == "LIVE_SCENE" && requestedMode == "AUTO" ->
                "Không có điểm chết (Cảnh có chi tiết — Soi tường trắng để test bụi/mốc)"
            else ->
                "Cảm biến & kính sạch ($effectiveMode • Độ đều sáng $uniformity%)"
        }

        return SensorDefectMapReport(
            cameraId = cameraId,
            mode = effectiveMode,
            hotDeadCount = hotDeadCount,
            dustSpotCount = dustPoints.size,
            points = allPoints,
            uniformityScore = uniformity,
            summary = summary
        )
    }

    fun evaluateTileUniformityAndDust(
        tileMeans: IntArray,
        tileGrads: IntArray,
        cols: Int,
        rows: Int
    ): List<DefectPoint> {
        if (tileMeans.size != cols * rows || tileGrads.size != cols * rows) return emptyList()
        val found = mutableListOf<DefectPoint>()
        for (r in 1 until rows - 1) {
            for (c in 1 until cols - 1) {
                val centerIdx = r * cols + c
                val valC = tileMeans[centerIdx]
                var neighborSum = 0
                for (dr in -1..1) {
                    for (dc in -1..1) {
                        if (dr == 0 && dc == 0) continue
                        neighborSum += tileMeans[(r + dr) * cols + (c + dc)]
                    }
                }
                val neighborMean = neighborSum / 8
                // A smudge/dust spot lowers local luminance >= 22 levels below clean bright wall neighbors
                if (neighborMean - valC >= 22 && tileGrads[centerIdx] < 16) {
                    found.add(
                        DefectPoint(
                            xNorm = (c + 0.5f) / cols,
                            yNorm = (r + 0.5f) / rows,
                            isHotOrDead = false,
                            label = "Đốm bụi/mốc (${c + 1},${r + 1})"
                        )
                    )
                }
            }
        }
        return found
    }

    /**
     * Evaluates Camera2's 4-channel Lens Shading Map (R, Gr, Gb, B) for IR-cut / lens coating anomalies.
     */
    fun evaluateLensShadingMap(
        cameraId: String,
        gains: FloatArray,
        rows: Int,
        cols: Int
    ): LensShadingReport {
        if (rows < 3 || cols < 3 || gains.size < rows * cols * 4) {
            return LensShadingReport(cameraId, false, 1f, 0f, true, "Không có dữ liệu Lens Shading Map")
        }
        val centerIdx = ((rows / 2) * cols + (cols / 2)) * 4
        val cR = gains[centerIdx]
        val cG = (gains[centerIdx + 1] + gains[centerIdx + 2]) / 2f
        val cB = gains[centerIdx + 3]
        val cAvg = ((cR + cG + cB) / 3f).coerceAtLeast(0.1f)

        val corners = listOf(0, cols - 1, (rows - 1) * cols, rows * cols - 1)
        var maxCornerGain = 0f
        var maxRbTilt = 0f
        for (cell in corners) {
            val base = cell * 4
            val r = gains[base]
            val b = gains[base + 3]
            val g = (gains[base + 1] + gains[base + 2]) / 2f
            val avg = (r + g + b) / 3f
            if (avg > maxCornerGain) maxCornerGain = avg
            val rbTilt = abs(r - b)
            if (rbTilt > maxRbTilt) maxRbTilt = rbTilt
        }

        val ratio = maxCornerGain / cAvg
        val uniform = ratio < 3.6f && maxRbTilt < 1.35f
        val summary = if (uniform) {
            String.format(Locale.US, "Phủ màu 4 kênh chuẩn (Shading %.2fx • R/B lệch %.2f)", ratio, maxRbTilt)
        } else {
            String.format(Locale.US, "Bất thường phủ màu/IR-cut (Shading %.2fx • R/B lệch %.2f)", ratio, maxRbTilt)
        }
        return LensShadingReport(cameraId, true, ratio, maxRbTilt, uniform, summary)
    }

    /**
     * Distinguishes smooth periodic 50Hz/60Hz lighting flicker from sharp MIPI horizontal line jitter.
     */
    fun detectPeriodicFlickerVsMipi(rowAverages: List<Float>): String {
        if (rowAverages.size < 12) return "Không đủ dòng phân tích"
        var signChanges = 0
        var prevDir = 0
        for (i in 1 until rowAverages.size) {
            val d = rowAverages[i] - rowAverages[i - 1]
            val dir = when {
                d > 1.2f -> 1
                d < -1.2f -> -1
                else -> 0
            }
            if (dir != 0 && prevDir != 0 && dir != prevDir) signChanges++
            if (dir != 0) prevDir = dir
        }
        val banding = computeRowBandingScore(rowAverages)
        return when {
            banding > 18f && signChanges > rowAverages.size / 3 -> "Nhiễu sọc ngẫu nhiên (nghi xung nhịp MIPI)"
            banding > 8f && signChanges <= 8 -> "Gợn sóng chu kỳ đều (nhấp nháy đèn 50/60Hz)"
            else -> "Mặt khung hình phẳng, không sọc"
        }
    }
}
