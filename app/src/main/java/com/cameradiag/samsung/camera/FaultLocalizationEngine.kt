package com.cameradiag.samsung.camera

import com.cameradiag.samsung.model.CameraDescriptor
import com.cameradiag.samsung.model.CameraTestResult
import com.cameradiag.samsung.model.DeepSuiteReport
import com.cameradiag.samsung.model.FaultDomain
import com.cameradiag.samsung.model.HardwareCheckItem
import com.cameradiag.samsung.model.RankedFaultHypothesis
import com.cameradiag.samsung.model.TestStatus
import com.cameradiag.samsung.ui.views.FaultNodeSeverity
import com.cameradiag.samsung.ui.views.FaultTreeNode
import com.cameradiag.samsung.ui.views.FaultTreeView

object FaultLocalizationEngine {

    fun rankHypotheses(
        cameras: List<CameraDescriptor>,
        sweepResults: Map<String, CameraTestResult>,
        labChecks: Map<String, List<HardwareCheckItem>>,
        crossSteps: List<CrossSwitchStep>,
        deepReport: DeepSuiteReport?
    ): List<RankedFaultHypothesis> {
        val hypotheses = mutableListOf<RankedFaultHypothesis>()

        val failedSweeps = sweepResults.values.filter {
            it.status == TestStatus.FAIL || it.status == TestStatus.WARNING
        }
        val allErrCodes = (failedSweeps.mapNotNull { it.lastErrorCode } +
            crossSteps.filter { !it.success }.mapNotNull { it.errorCode })

        // 1. Software conflict check
        val swCodes = allErrCodes.filter {
            it.contains("IN_USE") || it.contains("DISABLED") || it.contains("SECURITY")
        }
        if (swCodes.isNotEmpty() && swCodes.size == allErrCodes.size) {
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.SOFTWARE_CONFLICT,
                    confidencePercent = 94,
                    title = "Xung đột tiến trình phần mềm nền",
                    location = "Dịch vụ Camera Android / App chạy nền",
                    evidence = "Toàn bộ lỗi ghi nhận thuộc nhóm chiếm dụng: ${swCodes.distinct().joinToString()}",
                    nextAction = "Tắt Mở khóa khuôn mặt (SmartFace), đóng app nền hoặc khởi động lại vào Safe Mode."
                )
            )
        }

        // 2. Cross-Pair isolation matrix (e.g. 1x <-> Front fails while 0.6x <-> Front passes!)
        val pairs = deepReport?.crossPairs.orEmpty()
        val failingPairs = pairs.filter { it.failCount > 0 }
        val passingPairs = pairs.filter { it.failCount == 0 }
        if (failingPairs.isNotEmpty()) {
            val pairDesc = failingPairs.joinToString(", ") { "${it.pairLabel} (${it.failCount}/${it.totalSteps} lỗi: ${it.errorCodes.distinct().joinToString()})" }
            val conf = if (passingPairs.isNotEmpty()) 90 else 86
            val loc = if (passingPairs.isNotEmpty()) {
                "Nhánh nguồn/bus khi bật cặp: ${failingPairs.joinToString(", ") { it.pairLabel }} (trong khi ${passingPairs.joinToString(", ") { it.pairLabel }} bình thường)"
            } else {
                "Mạch nguồn chung / Bus điều khiển I2C giữa Cụm Sau ↔ Trước"
            }
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.MAINBOARD_POWER_OR_BUS,
                    confidencePercent = conf,
                    title = "Xung đột nguồn PMIC / Bus chung khi đổi Sau ↔ Trước",
                    location = loc,
                    evidence = pairDesc,
                    nextAction = "Tháo cách ly từng mắt cam trên main (test gắn riêng từng mắt) và đo áp nguồn cấp camera tại socket."
                )
            )
        } else if (crossSteps.any { !it.success }) {
            val backF = crossSteps.count { !it.isFront && !it.success }
            val frontF = crossSteps.count { it.isFront && !it.success }
            if (backF > 0 && frontF > 0) {
                hypotheses.add(
                    RankedFaultHypothesis(
                        domain = FaultDomain.MAINBOARD_POWER_OR_BUS,
                        confidencePercent = 85,
                        title = "Lỗi chuyển mạch nguồn Sau ↔ Trước",
                        location = "Mạch cấp nguồn / Bus I2C chung Sau ($backF lỗi) & Trước ($frontF lỗi)",
                        evidence = "Test đảo chéo ghi nhận lỗi cả 2 chiều khi chuyển đổi liên tiếp.",
                        nextAction = "Kiểm tra socket trước/sau sau tháo lắp và nguồn Camera PMIC trên main."
                    )
                )
            }
        }

        // 3. Multi-format Stream Probe analysis (distinguish HAL format reject vs dead cluster)
        val probes = deepReport?.streamProbes.orEmpty()
        val completelyDeadProbes = probes.filter { !it.anySucceeded }
        val partialProbes = probes.filter { it.anySucceeded && it.probeResults.any { r -> r.supportedByMap && !r.sessionSucceeded } }

        if (completelyDeadProbes.isNotEmpty()) {
            val deadIds = completelyDeadProbes.joinToString(", ") { "${it.displayLabel} (#${it.cameraId})" }
            val hasCluster0 = completelyDeadProbes.any { it.cameraId == "0" }
            val workingProbes = probes.filter { it.anySucceeded }.joinToString(", ") { "#${it.cameraId}" }
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = if (hasCluster0) FaultDomain.MODULE_SENSOR_OR_VCM else FaultDomain.CABLE_OR_SOCKET,
                    confidencePercent = if (hasCluster0) 92 else 88,
                    title = if (hasCluster0) "Cụm Camera Sau #0 từ chối mọi luồng hình" else "Cảm biến không tạo được luồng dữ liệu",
                    location = deadIds,
                    evidence = "Thử độc lập YUV, SurfaceTexture, JPEG đều thất bại${if (workingProbes.isNotBlank()) " (Các ID hoạt động: $workingProbes)" else ""}.",
                    nextAction = "1) Mở Camera gốc Samsung test 1x/3x/5x để đối chứng; 2) Tháo cách ly lần lượt từng socket mắt (#5 Chính → #6 3x → #7 5x) trên main để tìm mắt chạm kéo sập cụm #0; 3) Kiểm tra đường áp 2.8V AVDD / 1.2V DVDD nếu tháo hết vẫn lỗi."
                )
            )
        } else if (partialProbes.isNotEmpty()) {
            val detail = partialProbes.joinToString("; ") { p ->
                val bad = p.probeResults.filter { it.supportedByMap && !it.sessionSucceeded }.joinToString(",") { it.format.label }
                "#${p.cameraId} lỗi [$bad]"
            }
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.HAL_FIRMWARE,
                    confidencePercent = 78,
                    title = "Lỗi cấu hình luồng HAL ở một số định dạng",
                    location = partialProbes.joinToString(", ") { "#${it.cameraId}" },
                    evidence = detail,
                    nextAction = "Thử cập nhật phần mềm/OneUI hoặc dùng chế độ zoom Logical #0 thay cho stream vật lý trực tiếp."
                )
            )
        }

        // 4. Logical Zoom Sweep check (did physical Tele sensors actually activate?)
        val zoomPoints = deepReport?.zoomSweep.orEmpty()
        if (zoomPoints.isNotEmpty()) {
            val failedZoom = zoomPoints.filter { !it.success }
            val teleRequested = zoomPoints.filter { it.requestedZoom >= 2.5f && it.success }
            val distinctPhys = teleRequested.mapNotNull { it.activePhysicalId }.distinct()
            if (failedZoom.isNotEmpty()) {
                hypotheses.add(
                    RankedFaultHypothesis(
                        domain = FaultDomain.MODULE_SENSOR_OR_VCM,
                        confidencePercent = 84,
                        title = "Lỗi khi chuyển mức Zoom phần cứng",
                        location = failedZoom.joinToString(", ") { "${it.requestedZoom}x" },
                        evidence = failedZoom.joinToString("; ") { "${it.requestedZoom}x: ${it.errorDetail}" },
                        nextAction = "Kiểm tra mắt Tele/Ultra-Wide tương ứng với mức zoom bị lỗi."
                    )
                )
            } else if (teleRequested.isNotEmpty() && distinctPhys.size == 1 && zoomPoints.any { it.requestedZoom == 1.0f && it.activePhysicalId == distinctPhys.first() }) {
                hypotheses.add(
                    RankedFaultHypothesis(
                        domain = FaultDomain.MODULE_SENSOR_OR_VCM,
                        confidencePercent = 74,
                        title = "Ống kính Tele không kích hoạt (đang zoom số từ cam chính)",
                        location = "Ống kính Tele (Zoom ≥ 3x)",
                        evidence = "Khi zoom lên 3x/5x, ACTIVE_PHYSICAL_ID vẫn giữ ở #${distinctPhys.first()}.",
                        nextAction = "Thử nơi đủ sáng (Samsung tắt Tele khi quá tối); nếu đủ sáng vẫn không chuyển thì nghi lỗi mắt Tele."
                    )
                )
            }
        }

        // 5. MIPI timing jitter / dropped frames check
        val badMipi = deepReport?.mipiMetrics.orEmpty().filter {
            it.maxJitterMs > 120f || it.droppedFramesEstimate > 3 || !it.timestampMonotonic
        }
        if (badMipi.isNotEmpty()) {
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.CABLE_OR_SOCKET,
                    confidencePercent = 82,
                    title = "Tín hiệu MIPI chập chờn / rớt khung hình",
                    location = badMipi.joinToString(", ") { "Camera ID #${it.cameraId}" },
                    evidence = badMipi.joinToString("; ") {
                        "#${it.cameraId}: Jitter max ${String.format("%.0f", it.maxJitterMs)}ms, rớt ~${it.droppedFramesEstimate} frame"
                    },
                    nextAction = "Kiểm tra cáp FPC, chân socket MIPI trên main (lỏng/oxy hóa gây trễ xung nhịp)."
                )
            )
        }

        // 6. VCM Focus Actuator Sweep check
        val vcm = deepReport?.vcmMetrics
        if (vcm != null && vcm.supported && !vcm.actuatorResponsive) {
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.MODULE_SENSOR_OR_VCM,
                    confidencePercent = 91,
                    title = "Kẹt motor lấy nét (VCM) / Hỏng cảm biến vị trí thấu kính",
                    location = "Camera ID #${vcm.cameraId}",
                    evidence = "${vcm.summary} (ΔSharpness = ${vcm.deltaSharpness})",
                    nextAction = "Lỗi cơ khí nằm bên trong module mắt cam — cần thay cụm mắt camera #${vcm.cameraId}."
                )
            )
        }

        // 6b. AF Stability (Manual-Lock AF_OFF vs Auto-AF hunting) check
        val afStab = deepReport?.afStability
        if (afStab != null && afStab.supported && afStab.faultDomain != FaultDomain.HEALTHY) {
            val hardwareVcmOscillation = afStab.summary.startsWith("LỖI PHẦN CỨNG") || afStab.manualMovingFrames >= 6
            hypotheses.add(
                if (hardwareVcmOscillation) {
                    RankedFaultHypothesis(
                        domain = afStab.faultDomain,
                        confidencePercent = 93,
                        title = "Dao động motor VCM / Cảm biến Hall (Khóa tay vẫn rung nét)",
                        location = "Cụm thấu kính Camera ID #${afStab.cameraId}",
                        evidence = "Ngắt phần mềm AF (AF_MODE_OFF) nhưng tiêu cự vẫn dao động ${String.format("%.2f", afStab.manualFixedSpread)} D (${afStab.manualMovingFrames} frame MOVING).",
                        nextAction = "Không phải lỗi phần mềm — kiểm tra nguồn cấp 2.8V VCM trên main hoặc thay cụm mắt cam #${afStab.cameraId}."
                    )
                } else {
                    RankedFaultHypothesis(
                        domain = afStab.faultDomain,
                        confidencePercent = 82,
                        title = "Nhảy nét tự động (AF Hunting) — Khóa tay vẫn đứng im",
                        location = "Cụm PDAF / Thuật toán AF Camera ID #${afStab.cameraId}",
                        evidence = "Khóa tay đứng im (${String.format("%.2f", afStab.manualFixedSpread)} D), nhưng AF tự động nhảy ${afStab.autoHuntTransitions} lần (Lock=${afStab.autoLockSucceeded}).",
                        nextAction = "Thử lau kính & test lại vật thể đủ sáng, tương phản cao. Nếu vẫn nhảy ở mọi cảnh thì nghi lỗi PDAF cảm biến hoặc HAL AF."
                    )
                }
            )
        }

        // 7. OIS Shake ON vs OFF check
        val oisShake = deepReport?.oisShake
        if (oisShake != null && oisShake.supported && !oisShake.effective) {
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.MODULE_SENSOR_OR_VCM,
                    confidencePercent = 87,
                    title = "Hỏng cơ cấu chống rung OIS (HAL ON nhưng không bù rung)",
                    location = "Cụm lò xo / cuộn dây OIS Camera ID #${oisShake.cameraId}",
                    evidence = oisShake.summary,
                    nextAction = "Thay cụm mắt camera #${oisShake.cameraId} — cơ cấu OIS bên trong không còn dịch chuyển bù rung."
                )
            )
        }

        // 7b. 5-zone corner sharpness / lens decentering check
        val zone = deepReport?.zoneSharpness
        if (zone != null && zone.decenteredSuspected) {
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.MODULE_SENSOR_OR_VCM,
                    confidencePercent = 84,
                    title = "Sụt nét góc ${zone.worstCornerName} — Nghi lệch trục thấu kính",
                    location = "Cụm thấu kính / OIS Camera ID #${zone.cameraId}",
                    evidence = zone.summary,
                    nextAction = "Kiểm tra kính bảo vệ ngoài có bị kênh/méo sau thay vỏ không; nếu kính phẳng chuẩn thì lỗi lệch trục bên trong mắt cam."
                )
            )
        }

        // 7c. Dust / fungus spots & dead pixel map check
        val sMap = deepReport?.sensorMap
        if (sMap != null && (sMap.dustSpotCount > 0 || sMap.hotDeadCount > 2)) {
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.MODULE_SENSOR_OR_VCM,
                    confidencePercent = 79,
                    title = if (sMap.dustSpotCount > 0) "Có bụi / mốc rễ tre trong thấu kính hoặc mặt cảm biến" else "Cụm điểm ảnh chết / Hot Pixel cố định",
                    location = "Cảm biến / Thấu kính ID #${sMap.cameraId}",
                    evidence = sMap.summary,
                    nextAction = "Vệ sinh kính ngoài trước; nếu đốm vẫn giữ nguyên tọa độ thì bụi/mốc nằm bên trong cụm ống kính."
                )
            )
        }

        // 7d. Flash sync check
        val flash = deepReport?.flashSync
        if (flash != null && flash.supported && !flash.syncHealthy) {
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.MAINBOARD_POWER_OR_BUS,
                    confidencePercent = 81,
                    title = "Lỗi đồng bộ Flash LED / IC đánh đèn",
                    location = "Mạch Flash / Driver LED Camera ID #${flash.cameraId}",
                    evidence = flash.summary,
                    nextAction = "Kiểm tra cáp đèn Flash, tụ tăng áp và đường trigger SYNC giữa camera với IC Flash."
                )
            )
        }

        // 7e. OIS Hall Sensor vs Gyro check
        val oisHall = deepReport?.oisHall
        if (oisHall != null && oisHall.supported && !oisHall.hallResponsive) {
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.MODULE_SENSOR_OR_VCM,
                    confidencePercent = 90,
                    title = "Hỏng cảm biến Hall OIS / Đứt cuộn dịch chuyển",
                    location = "Cụm chống rung OIS ID #${oisHall.cameraId}",
                    evidence = oisHall.summary,
                    nextAction = "Thay cụm mắt camera #${oisHall.cameraId} — cảm biến Hall OIS không phản hồi khi máy rung."
                )
            )
        }

        // 7f. Lens Shading 4-channel IR-cut / coating check
        val lsm = deepReport?.lensShading
        if (lsm != null && lsm.supported && !lsm.uniform) {
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.MODULE_SENSOR_OR_VCM,
                    confidencePercent = 83,
                    title = "Bất thường phủ màu 4 kênh / Hỏng kính lọc IR-cut",
                    location = "Cảm biến / Lớp phủ ống kính ID #${lsm.cameraId}",
                    evidence = lsm.summary,
                    nextAction = "Kiểm tra kính ngoài có bị ố/lệch màu không; nếu kính sạch thì hỏng lớp phủ IR-cut trên cảm biến."
                )
            )
        }

        // 7g. Power-Rail Hammer PMIC brownout check
        val hammer = deepReport?.powerRailHammer
        if (hammer != null && hammer.suspectedPmicBrownout) {
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.MAINBOARD_POWER_OR_BUS,
                    confidencePercent = 89,
                    title = "Sụt áp đường nguồn PMIC khi chuyển tải nhanh 50ms",
                    location = "IC nguồn PMIC / Tụ lọc VCAM (${hammer.failedCameras.joinToString()})",
                    evidence = hammer.summary,
                    nextAction = "Kiểm tra tụ lọc & đường áp 2.8V AVDD / 1.2V DVDD từ PMIC cấp lên socket camera trên mainboard."
                )
            )
        }

        // 8. Thermal burst drop check
        val thermal = deepReport?.thermalBurst
        if (thermal != null && (thermal.burstCaptured < thermal.burstRequested || (thermal.fpsStart > 15 && thermal.fpsEnd < thermal.fpsStart / 2))) {
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.MAINBOARD_POWER_OR_BUS,
                    confidencePercent = 76,
                    title = "Suy giảm / Lỗi khi tải nặng hoặc tăng nhiệt",
                    location = "Camera ID #${thermal.cameraId}",
                    evidence = "Chụp burst ${thermal.burstCaptured}/${thermal.burstRequested}, FPS ${thermal.fpsStart}→${thermal.fpsEnd}, nhiệt ${thermal.tempBeforeC ?: "?"}°C→${thermal.tempAfterC ?: "?"}°C.",
                    nextAction = "Nghi lỗi cảm biến suy hao nhiệt hoặc IC nguồn cấp camera sụt áp khi tải cao."
                )
            )
        }

        // 9. Fallback to individual hardware sweep failures if no deep probe ran
        if (hypotheses.isEmpty() && failedSweeps.isNotEmpty()) {
            val intermittent = failedSweeps.any { it.successCount > 0 }
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = if (intermittent) FaultDomain.CABLE_OR_SOCKET else FaultDomain.MODULE_SENSOR_OR_VCM,
                    confidencePercent = 80,
                    title = if (intermittent) "Lỗi chập chờn cáp / socket tiếp xúc" else "Lỗi module mắt camera",
                    location = failedSweeps.joinToString(", ") { "${it.displayLabel} (#${it.cameraId})" },
                    evidence = failedSweeps.joinToString("; ") { "${it.displayLabel}: ${it.lastErrorCode} (${it.successCount}/${it.totalAttempts} OK)" },
                    nextAction = "Chạy 'Chẩn đoán Chuyên sâu (6 Tầng)' để xác định lỗi ở tầng stream, VCM hay nguồn chéo."
                )
            )
        }

        if (hypotheses.isEmpty()) {
            hypotheses.add(
                RankedFaultHypothesis(
                    domain = FaultDomain.HEALTHY,
                    confidencePercent = 95,
                    title = "Không phát hiện bất thường phần cứng",
                    location = "Tất cả hạng mục đã kiểm tra",
                    evidence = "Mở luồng, chuyển zoom, MIPI timing, VCM và đổi Sau↔Trước đều đạt.",
                    nextAction = "Nếu lỗi vẫn tái diễn ngoài thực tế, kiểm tra thêm khi máy nóng hoặc chạy Stress 5x liên tục."
                )
            )
        }

        return hypotheses.sortedByDescending { it.confidencePercent }
    }

    /**
     * Maps the verdict & ranked hypotheses into 5 visual hardware pipeline nodes for FaultTreeView.
     */
    fun buildFaultTreeNodes(
        verdict: DiagnosticVerdict,
        deepReport: DeepSuiteReport?
    ): List<FaultTreeNode> {
        val hyps = deepReport?.hypotheses.orEmpty()
        if (verdict.category == FaultCategory.INCONCLUSIVE && deepReport == null) {
            return FaultTreeView.defaultNodes()
        }

        var cmosSev = FaultNodeSeverity.OK
        var vcmSev = FaultNodeSeverity.OK
        var cableSev = FaultNodeSeverity.OK
        var pmicSev = FaultNodeSeverity.OK
        var halSev = FaultNodeSeverity.OK
        var cmosPct = 0
        var vcmPct = 0
        var cablePct = 0
        var pmicPct = 0
        var halPct = 0

        for (h in hyps) {
            when (h.domain) {
                FaultDomain.MODULE_SENSOR_OR_VCM -> {
                    val isVcmOrOis = h.title.contains("VCM") || h.title.contains("OIS") || h.title.contains("AF") || h.title.contains("trục")
                    if (isVcmOrOis) {
                        vcmSev = FaultNodeSeverity.FAIL
                        vcmPct = maxOf(vcmPct, h.confidencePercent)
                    } else {
                        cmosSev = FaultNodeSeverity.FAIL
                        cmosPct = maxOf(cmosPct, h.confidencePercent)
                    }
                }
                FaultDomain.CABLE_OR_SOCKET -> {
                    cableSev = FaultNodeSeverity.FAIL
                    cablePct = maxOf(cablePct, h.confidencePercent)
                }
                FaultDomain.MAINBOARD_POWER_OR_BUS -> {
                    pmicSev = FaultNodeSeverity.FAIL
                    pmicPct = maxOf(pmicPct, h.confidencePercent)
                }
                FaultDomain.SOFTWARE_CONFLICT, FaultDomain.HAL_FIRMWARE -> {
                    halSev = if (h.confidencePercent >= 85) FaultNodeSeverity.FAIL else FaultNodeSeverity.WARN
                    halPct = maxOf(halPct, h.confidencePercent)
                }
                FaultDomain.HEALTHY -> Unit
            }
        }

        when (verdict.category) {
            FaultCategory.HARDWARE_MODULE -> if (cmosSev == FaultNodeSeverity.OK) cmosSev = FaultNodeSeverity.FAIL
            FaultCategory.OPTICS_OR_AF_HARDWARE -> if (vcmSev == FaultNodeSeverity.OK) vcmSev = FaultNodeSeverity.FAIL
            FaultCategory.HARDWARE_MAIN_OR_POWER -> if (pmicSev == FaultNodeSeverity.OK) pmicSev = FaultNodeSeverity.FAIL
            FaultCategory.SOFTWARE_CONFLICT -> if (halSev == FaultNodeSeverity.OK) halSev = FaultNodeSeverity.WARN
            FaultCategory.HEALTHY, FaultCategory.INCONCLUSIVE -> Unit
        }

        return listOf(
            FaultTreeNode("Cảm biến\nCMOS", cmosSev, cmosPct),
            FaultTreeNode("Motor\nVCM/OIS", vcmSev, vcmPct),
            FaultTreeNode("Cáp FPC\n/ Socket", cableSev, cablePct),
            FaultTreeNode("Nguồn\nPMIC/I2C", pmicSev, pmicPct),
            FaultTreeNode("Android\nHAL", halSev, halPct)
        )
    }
}
