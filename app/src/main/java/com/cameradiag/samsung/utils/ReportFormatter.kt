package com.cameradiag.samsung.utils

import android.os.Build
import com.cameradiag.samsung.camera.CrossSwitchStep
import com.cameradiag.samsung.camera.DiagnosticVerdict
import com.cameradiag.samsung.model.CameraDescriptor
import com.cameradiag.samsung.model.CameraTestResult
import com.cameradiag.samsung.model.DeepSuiteReport
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ReportFormatter {

    fun buildFullReport(
        cameras: List<CameraDescriptor>,
        results: Map<String, CameraTestResult>,
        availabilityEvents: List<String>,
        verdict: DiagnosticVerdict? = null,
        crossSteps: List<CrossSwitchStep> = emptyList(),
        deepReport: DeepSuiteReport? = null
    ): String {
        val sb = StringBuilder()
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

        sb.appendLine("=== NHP CAMERADIAG - BÁO CÁO CHẨN ĐOÁN CHUYÊN SÂU ===")
        sb.appendLine("Thời gian: ${dateFormat.format(Date())}")
        sb.appendLine("Thiết bị: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | Build: ${Build.DISPLAY}")
        sb.appendLine()

        if (deepReport != null && deepReport.hypotheses.isNotEmpty()) {
            sb.appendLine("--- XẾP HẠNG NGUYÊN NHÂN LỖI (6 TẦNG) ---")
            deepReport.hypotheses.forEachIndexed { i, h ->
                sb.appendLine("${i + 1}. [${h.confidencePercent}%] ${h.title} (${h.domain.labelVi})")
                sb.appendLine("   Vị trí: ${h.location}")
                sb.appendLine("   Bằng chứng: ${h.evidence}")
                sb.appendLine("   Hướng xử lý: ${h.nextAction}")
            }
            sb.appendLine()
        } else if (verdict != null) {
            sb.appendLine("--- KẾT LUẬN PHẦN CỨNG VS PHẦN MỀM ---")
            sb.appendLine("Phân loại: ${verdict.category.badgeVi}")
            sb.appendLine("Kết luận: ${verdict.headline}")
            sb.appendLine("Vị trí lỗi: ${verdict.faultLocation}")
            sb.appendLine("Giải thích: ${verdict.explanation}")
            sb.appendLine("Khuyến nghị: ${verdict.recommendedAction}")
            sb.appendLine()
        }

        if (deepReport != null) {
            sb.append(formatDeepMatrixBlock(deepReport))
            sb.appendLine()
        }

        if (crossSteps.isNotEmpty()) {
            sb.appendLine("--- TEST ĐẢO CHÉO SAU ↔ TRƯỚC (${crossSteps.size} BƯỚC) ---")
            for (step in crossSteps) {
                val mark = if (step.success) "OK (${step.openMs}ms)" else "FAIL (${step.errorCode})"
                sb.appendLine("• Vòng ${step.cycle} - ${step.label}: $mark")
            }
            sb.appendLine()
        }

        sb.appendLine("--- DANH SÁCH & THÔNG SỐ CAMERA (${cameras.size}) ---")
        for (cam in cameras) {
            val focalStr = cam.equivalentFocalMm?.let { String.format(Locale.US, "%.1fmm eq", it) } ?: "N/A"
            val mpStr = if (cam.nativeWidth > cam.pixelArrayWidth) {
                String.format(Locale.US, "%.0fMP (Bin %.1fMP)", cam.nativeMegapixels, cam.megapixels)
            } else {
                String.format(Locale.US, "%.1fMP", cam.megapixels)
            }
            val pitchStr = (cam.nativePixelPitchUm ?: cam.pixelPitchUm)?.let { String.format(Locale.US, "%.2fµm", it) } ?: "N/A"
            val fovStr = cam.fovDegrees?.let { String.format(Locale.US, "%.0f°", it) } ?: "N/A"
            val availStr = if (cam.isAvailableNow) "Available" else "UNAVAILABLE"
            sb.appendLine("• ${cam.displayLabel} (${cam.subLabel})")
            sb.appendLine("  Sensor: ${cam.nativeWidth}x${cam.nativeHeight} ($mpStr) | Pitch=$pitchStr | Format=${cam.opticalFormatLabel ?: "N/A"} | $focalStr | FOV=$fovStr | Video=${cam.maxVideoSummary}")
            sb.appendLine("  Optics: f/${cam.aperture ?: "?"} | AF=${cam.minFocusDistanceLabel} (${cam.focusCalibration}) | OIS=${cam.hasOis} | ${cam.isoRangeLabel} | ${cam.exposureRangeLabel} | MaxFPS=${cam.maxFps} | HAL=${cam.hardwareLevel} | $availStr")
            if (cam.rawMetadataSummary.isNotBlank()) {
                sb.appendLine("  Raw: ${cam.rawMetadataSummary.replace("\n", " | ")}")
            }
        }
        sb.appendLine()

        sb.appendLine("--- KẾT QUẢ TEST TỪNG CAMERA ---")
        if (results.isEmpty()) {
            sb.appendLine("(Chưa chạy bài test nào)")
        } else {
            for (cam in cameras) {
                val res = results[cam.uniqueKey] ?: continue
                sb.appendLine("[${res.status.labelVi}] ${res.displayLabel} (${cam.subLabel})")
                sb.appendLine("  Tỷ lệ thành công: ${res.successCount}/${res.totalAttempts} | Mở TB: ${res.avgOpenMs}ms | Frame đầu TB: ${res.avgFirstFrameMs}ms")
                if (res.lastErrorCode != null) {
                    sb.appendLine("  Mã lỗi: ${res.lastErrorCode} - ${res.lastErrorTitle}")
                }
            }
        }

        if (availabilityEvents.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("--- NHẬT KÝ HỆ THỐNG (GẦN NHẤT) ---")
            availabilityEvents.takeLast(15).forEach { sb.appendLine("• $it") }
        }

        return sb.toString()
    }

    fun formatDeepMatrixBlock(deep: DeepSuiteReport): String {
        val sb = StringBuilder()
        if (deep.streamProbes.isNotEmpty()) {
            sb.appendLine("[1] Stream Format Probe (YUV / PRIV / JPEG / RAW):")
            for (p in deep.streamProbes) {
                val items = p.probeResults.joinToString(" | ") { r ->
                    val mark = if (r.sessionSucceeded && r.framesReceived > 0) "OK(${r.framesReceived}f)" else "FAIL(${r.errorDetail ?: "?"})"
                    "${r.format.name}=$mark"
                }
                sb.appendLine("  • ID #${p.cameraId}: $items")
            }
        }
        if (deep.zoomSweep.isNotEmpty()) {
            sb.appendLine("[2] Logical Zoom Sweep (Active Physical ID):")
            val zLine = deep.zoomSweep.joinToString(" | ") { z ->
                if (z.success) "${z.requestedZoom}x->#${z.activePhysicalId ?: "?"}" else "${z.requestedZoom}x->FAIL"
            }
            sb.appendLine("  • $zLine")
        }
        if (deep.mipiMetrics.isNotEmpty()) {
            sb.appendLine("[3] MIPI Timing & Frame Jitter:")
            for (m in deep.mipiMetrics) {
                sb.appendLine(
                    String.format(
                        Locale.US,
                        "  • ID #%s: %df | Avg=%.1fms | Jitter=%.1fms | Drops=%d",
                        m.cameraId, m.frameCount, m.avgIntervalMs, m.maxJitterMs, m.droppedFramesEstimate
                    )
                )
            }
        }
        deep.vcmMetrics?.let { v ->
            sb.appendLine("[4] VCM Focus Sweep (#${v.cameraId}): ${v.summary}")
        }
        deep.afStability?.let { af ->
            sb.appendLine("[4b] AF Stability (#${af.cameraId}): ${af.summary}")
        }
        deep.oisShake?.let { ois ->
            sb.appendLine("[4c] OIS ON vs OFF (#${ois.cameraId}): ${ois.summary}")
        }
        deep.oisHall?.let { hall ->
            sb.appendLine("[4c+] OIS Hall vs Gyro (#${hall.cameraId}): ${hall.summary}")
        }
        deep.lensShading?.let { lsm ->
            sb.appendLine("[4d+] Lens Shading 4-CH (#${lsm.cameraId}): ${lsm.summary}")
        }
        deep.zoneSharpness?.let { z ->
            sb.appendLine("[4d] Lưới nét 5 vùng (#${z.cameraId}): TL=${z.topLeft} TR=${z.topRight} C=${z.center} BL=${z.bottomLeft} BR=${z.bottomRight}")
        }
        deep.sensorMap?.let { m ->
            sb.appendLine("[4e] Bản đồ điểm lỗi (${m.mode}): ${m.summary}")
        }
        deep.flashSync?.let { f ->
            sb.appendLine("[4f] Flash Sync (#${f.cameraId}): ${f.summary}")
        }
        deep.powerRailHammer?.let { hm ->
            sb.appendLine("[5a] Power-Rail Hammer 50ms: ${hm.summary}")
        }
        deep.thermalBurst?.let { tb ->
            sb.appendLine("[5] Stress Nhiệt (#${tb.cameraId}): ${tb.burstCaptured}f | FPS ${tb.fpsStart}→${tb.fpsEnd} | ${tb.tempBeforeC ?: "?"}°C→${tb.tempAfterC ?: "?"}°C")
        }
        if (deep.crossPairs.isNotEmpty()) {
            sb.appendLine("[6] Ma trận Đảo Chéo Sau↔Trước:")
            for (c in deep.crossPairs) {
                val status = if (c.failCount == 0) "OK (${c.totalSteps}/${c.totalSteps})" else "FAIL ${c.failCount}/${c.totalSteps} (${c.errorCodes.distinct().joinToString()})"
                sb.appendLine("  • ${c.pairLabel}: $status")
            }
        }
        return sb.toString()
    }
}
