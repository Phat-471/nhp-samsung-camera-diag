package com.cameradiag.samsung.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.LayoutInflater
import android.view.Surface
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.cameradiag.samsung.R
import com.cameradiag.samsung.camera.CameraDiagnosticRunner
import com.cameradiag.samsung.camera.FaultCategory
import com.cameradiag.samsung.camera.FaultLocalizationEngine
import com.cameradiag.samsung.camera.HardwareVsSoftwareDiagnoser
import com.cameradiag.samsung.camera.LiveCameraController
import com.cameradiag.samsung.databinding.ItemLensReportBinding
import com.cameradiag.samsung.databinding.ViewTabReportBinding
import com.cameradiag.samsung.model.CheckStatus
import com.cameradiag.samsung.model.CheckType
import com.cameradiag.samsung.model.CrossPairResult
import com.cameradiag.samsung.model.DeepSuiteReport
import com.cameradiag.samsung.model.FaultDomain
import com.cameradiag.samsung.model.LensCategory
import com.cameradiag.samsung.model.MipiTimingMetrics
import com.cameradiag.samsung.model.PowerRailHammerReport
import com.cameradiag.samsung.model.StreamProbeReport
import com.cameradiag.samsung.model.TestStatus
import com.cameradiag.samsung.model.ThermalBurstMetrics
import com.cameradiag.samsung.model.ZoomSweepPoint
import com.cameradiag.samsung.utils.DeviceHealthReader
import com.cameradiag.samsung.utils.PdfReportExporter
import com.cameradiag.samsung.utils.ReportFormatter
import androidx.core.content.FileProvider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ReportTabController(
    private val context: Context,
    private val binding: ViewTabReportBinding,
    private val state: AppDiagState,
    private val liveController: LiveCameraController,
    private val diagRunner: CameraDiagnosticRunner,
    private val previewSurfaceProvider: () -> Surface?,
    private val onBackToLab: () -> Unit,
    private val onCheckItemUpdated: (com.cameradiag.samsung.model.CameraDescriptor, CheckType, String, CheckStatus) -> Unit
) {

    fun setup() {
        binding.btnReportBack.setOnClickListener { onBackToLab() }
        binding.tvReportPdfBtn.setOnClickListener { exportAndSharePdf() }
        binding.tvReportCopyBtn.setOnClickListener { copyFullReport() }
        binding.tvReportShareBtn.setOnClickListener { shareFullReport() }
        binding.btnReportSweepAll.setOnClickListener { sweepAllCameras() }
        binding.btnReportCrossSwitch.setOnClickListener { runCrossSwitchBackFront(false) }
        binding.btnRunDeepSuite.setOnClickListener { runFullDeepSuite() }
    }

    fun render() {
        val temp = DeviceHealthReader.readDeviceTemperatureCelsius(context)
        state.lastTempC = temp
        binding.tvReportMetricTemp.text = temp?.let { String.format(Locale.US, "%.1f°C", it) } ?: "--°C"

        val dateStr = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()).format(Date())
        binding.tvReportHeaderSub.text = "${Build.MODEL} • $dateStr"

        var totalChecks = 0
        var passedChecks = 0
        val container = binding.layoutReportLenses
        container.removeAllViews()
        val inflater = LayoutInflater.from(context)

        val groups = state.cameras.groupBy { it.facingLabel }
        for ((facing, groupCams) in groups) {
            container.addView(UiHelpers.createFacingSectionHeader(context, facing, groupCams.size))
            for (cam in groupCams) {
                val row = ItemLensReportBinding.inflate(inflater, container, false)
                val sweep = state.perLensSweepResults[cam.uniqueKey]
                val checks = state.perLensChecks[cam.uniqueKey].orEmpty()
                val doneChecks = checks.filter { it.status != CheckStatus.PENDING && it.status != CheckStatus.RUNNING }
                val passCount = doneChecks.count { it.status == CheckStatus.PASS || it.status == CheckStatus.UNSUPPORTED }
                totalChecks += doneChecks.size
                passedChecks += passCount

                val mpShow = if (cam.nativeWidth > cam.pixelArrayWidth) cam.nativeMegapixels else cam.megapixels
                row.tvReportLensTitle.text = "${UiHelpers.shortPillLabel(cam)} (${String.format(Locale.US, "%.1fMP", mpShow)})"

                val lensStatus = when {
                    sweep?.status == TestStatus.FAIL -> CheckStatus.FAIL
                    sweep?.status == TestStatus.WARNING -> CheckStatus.WARNING
                    doneChecks.any { it.status == CheckStatus.FAIL } -> CheckStatus.FAIL
                    doneChecks.any { it.status == CheckStatus.WARNING } -> CheckStatus.WARNING
                    sweep?.status == TestStatus.PASS || doneChecks.isNotEmpty() -> CheckStatus.PASS
                    else -> CheckStatus.PENDING
                }

                row.tvReportLensSub.text = when {
                    sweep != null && doneChecks.isNotEmpty() -> "ID #${cam.cameraId} • Mở ${sweep.avgOpenMs}ms • Đạt $passCount/${doneChecks.size}"
                    sweep != null -> "ID #${cam.cameraId} • Mở ${sweep.avgOpenMs}ms • Test ${sweep.successCount}/${sweep.totalAttempts}"
                    else -> "ID #${cam.cameraId} • ${cam.subLabel}"
                }

                row.tvReportLensBadge.text = when (lensStatus) {
                    CheckStatus.PASS -> "Đạt chuẩn"
                    CheckStatus.WARNING -> "Cần lưu ý"
                    CheckStatus.FAIL -> "Lỗi"
                    else -> "Chưa quét"
                }
                UiHelpers.setStatusBadgeColors(context, row.tvReportLensBadge, lensStatus)

                if (sweep?.lastErrorCode != null) {
                    row.tvReportLensWarning.visibility = View.VISIBLE
                    row.tvReportLensWarning.text = "${sweep.lastErrorCode}: ${sweep.lastErrorTitle}\n${sweep.probableCause}"
                } else {
                    row.tvReportLensWarning.visibility = View.GONE
                }

                container.addView(row.root)
            }
        }

        val sweepTotal = state.perLensSweepResults.size
        val sweepPass = state.perLensSweepResults.values.count { it.status == TestStatus.PASS }
        binding.tvReportBigScore.text = if (totalChecks > 0) "$passedChecks / $totalChecks Đạt" else "$sweepPass / ${state.cameras.size} Ống kính"

        val hasError = state.perLensSweepResults.values.any { it.status == TestStatus.FAIL } ||
            state.perLensChecks.values.flatten().any { it.status == CheckStatus.FAIL }
        val hasWarn = state.perLensSweepResults.values.any { it.status == TestStatus.WARNING } ||
            state.perLensChecks.values.flatten().any { it.status == CheckStatus.WARNING }

        when {
            sweepTotal == 0 && totalChecks == 0 && state.deepSuiteReport == null -> {
                binding.tvReportGlobalPill.text = "Chưa quét"
                UiHelpers.setStatusBadgeColors(context, binding.tvReportGlobalPill, CheckStatus.PENDING)
                binding.tvReportVerdictDesc.text = "Bấm 'Chẩn đoán Chuyên sâu (6 Tầng)' để phân tích gốc rễ."
            }
            hasError -> {
                binding.tvReportGlobalPill.text = "Phát hiện lỗi"
                UiHelpers.setStatusBadgeColors(context, binding.tvReportGlobalPill, CheckStatus.FAIL)
                binding.tvReportVerdictDesc.text = "Phát hiện lỗi phần cứng hoặc HAL. Xem bảng xếp hạng nguyên nhân bên dưới."
            }
            hasWarn -> {
                binding.tvReportGlobalPill.text = "Cần lưu ý"
                UiHelpers.setStatusBadgeColors(context, binding.tvReportGlobalPill, CheckStatus.WARNING)
                binding.tvReportVerdictDesc.text = "Đa số ống kính ổn định, có cảnh báo cần lưu ý."
            }
            else -> {
                binding.tvReportGlobalPill.text = "Ổn định"
                UiHelpers.setStatusBadgeColors(context, binding.tvReportGlobalPill, CheckStatus.PASS)
                binding.tvReportVerdictDesc.text = "Các ống kính đã kiểm tra đều mở và truyền khung hình bình thường."
            }
        }

        binding.tvReportMetricDeadPx.text = state.lastFrameMetrics?.let { "${it.deadOrHotPixels} px" } ?: "-- px"
        binding.tvReportMetricGyro.text = when {
            state.lastGyroMeasurement?.isDeviceMoving == true ->
                String.format(Locale.US, "%.1f°/s (Rung)", state.lastGyroMeasurement!!.avgDegPerSec)
            state.lastGyroDriftDegSec != null ->
                String.format(Locale.US, "%.2f°/s", state.lastGyroDriftDegSec)
            else -> "--°/s"
        }
        binding.tvReportSystemLog.text = if (state.systemLogs.isEmpty()) "(Chưa có nhật ký)" else state.systemLogs.takeLast(12).joinToString("\n")

        renderVerdictAndDeepHypotheses()
    }

    private fun renderVerdictAndDeepHypotheses() {
        val verdict = HardwareVsSoftwareDiagnoser.analyze(
            cameras = state.cameras,
            sweepResults = state.perLensSweepResults,
            labChecks = state.perLensChecks,
            crossSteps = state.crossSwitchSteps
        )
        binding.tvDiagCategoryBadge.text = verdict.category.badgeVi
        val badgeStatus = when (verdict.category) {
            FaultCategory.HEALTHY -> CheckStatus.PASS
            FaultCategory.SOFTWARE_CONFLICT -> CheckStatus.WARNING
            FaultCategory.HARDWARE_MODULE,
            FaultCategory.HARDWARE_MAIN_OR_POWER,
            FaultCategory.OPTICS_OR_AF_HARDWARE -> CheckStatus.FAIL
            FaultCategory.INCONCLUSIVE -> CheckStatus.PENDING
        }
        UiHelpers.setStatusBadgeColors(context, binding.tvDiagCategoryBadge, badgeStatus)
        binding.tvDiagHeadline.text = verdict.headline
        binding.tvDiagLocation.text = "Vị trí lỗi: ${verdict.faultLocation}"
        binding.tvDiagExplanation.text = verdict.explanation
        binding.tvDiagAction.text = "Hướng xử lý: ${verdict.recommendedAction}"

        val deep = state.deepSuiteReport
        binding.faultTreeView.setNodes(FaultLocalizationEngine.buildFaultTreeNodes(verdict, deep))

        val sMap = deep?.sensorMap ?: state.lastSensorMap
        binding.sensorDefectMapView.setPoints(sMap?.points.orEmpty())
        binding.tvSensorMapSummary.text = sMap?.summary ?: "Chưa quét bản đồ điểm lỗi (bấm Soi bụi/Điểm chết ở tab Kiểm tra)"

        val zRep = deep?.zoneSharpness ?: state.lastZoneSharpness
        binding.zoneSharpnessGridView.setZoneReport(zRep)
        binding.tvZoneSharpnessSummary.text = zRep?.summary ?: "Chưa đo độ nét 5 vùng (bấm Nét 5 góc ở tab Kiểm tra)"

        val hypContainer = binding.layoutDeepHypotheses
        hypContainer.removeAllViews()
        if (deep == null) {
            binding.tvDeepMatrixDetails.visibility = View.GONE
            return
        }

        val dp = context.resources.displayMetrics.density
        for (h in deep.hypotheses) {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * dp).toInt() }
            }
            val titleTv = TextView(context).apply {
                text = "[${h.confidencePercent}% • ${h.domain.labelVi}] ${h.title}"
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                val colorRes = when (h.domain) {
                    FaultDomain.HEALTHY -> R.color.status_pass_text
                    FaultDomain.SOFTWARE_CONFLICT, FaultDomain.HAL_FIRMWARE -> R.color.status_warn_text
                    else -> R.color.status_fail_text
                }
                setTextColor(ContextCompat.getColor(context, colorRes))
            }
            val bodyTv = TextView(context).apply {
                text = "Vị trí: ${h.location}\nBằng chứng: ${h.evidence}\nXử lý: ${h.nextAction}"
                textSize = 11f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            card.addView(titleTv)
            card.addView(bodyTv)
            hypContainer.addView(card)
        }

        val matrixTxt = ReportFormatter.formatDeepMatrixBlock(deep)
        if (matrixTxt.isNotBlank()) {
            binding.tvDeepMatrixDetails.visibility = View.VISIBLE
            binding.tvDeepMatrixDetails.text = matrixTxt.trim()
        } else {
            binding.tvDeepMatrixDetails.visibility = View.GONE
        }
    }

    fun runCrossSwitchBackFront(onCompleteCallback: Boolean = false, afterDone: (() -> Unit)? = null) {
        if (state.isBusy) return
        val backCam = state.cameras.firstOrNull { it.lensCategory == LensCategory.MAIN_WIDE }
            ?: state.cameras.firstOrNull { it.facingLabel == "Sau" }
        val frontCam = state.cameras.firstOrNull { it.facingLabel == "Trước" }
        if (backCam == null || frontCam == null) {
            Toast.makeText(context, "Không tìm thấy đủ Camera Sau và Trước để test chéo", Toast.LENGTH_LONG).show()
            return
        }

        state.isBusy = true
        liveController.stopLivePreview()
        setButtonsEnabled(false)
        binding.btnReportCrossSwitch.text = "Đang đảo Sau↔Trước..."

        diagRunner.runCrossSwitchTest(
            backCam = backCam,
            frontCam = frontCam,
            cycles = 3,
            previewSurfaceProvider = previewSurfaceProvider,
            onProgress = { step, total, _ ->
                binding.btnReportCrossSwitch.text = "Bước $step/$total..."
            },
            onComplete = { steps ->
                state.isBusy = false
                state.crossSwitchSteps.clear()
                state.crossSwitchSteps.addAll(steps)
                setButtonsEnabled(true)
                binding.btnReportCrossSwitch.text = "Test chéo Sau↔Trước"

                val fails = steps.count { !it.success }
                state.appendLog("CROSS_SWITCH", "Back↔Front 3 cycles: ${steps.size - fails}/${steps.size} OK")
                steps.filter { !it.success }.forEach {
                    state.appendLog("CROSS_FAIL", "Cycle ${it.cycle} ${it.label}: ${it.errorCode}")
                }
                render()
                afterDone?.invoke()
                Toast.makeText(
                    context,
                    if (fails == 0) "Test chéo Sau↔Trước: Đạt ${steps.size}/${steps.size}" else "Phát hiện $fails/${steps.size} lỗi khi đổi Sau↔Trước!",
                    Toast.LENGTH_LONG
                ).show()
            }
        )
    }

    private fun sweepAllCameras() {
        if (state.isBusy || state.cameras.isEmpty()) return
        state.isBusy = true
        liveController.stopLivePreview()
        setButtonsEnabled(false)

        fun sweepIndex(idx: Int) {
            if (idx >= state.cameras.size) {
                state.isBusy = false
                setButtonsEnabled(true)
                binding.btnReportSweepAll.text = "Quét toàn cụm"
                render()
                Toast.makeText(context, "Hoàn tất quét ${state.cameras.size} ống kính!", Toast.LENGTH_SHORT).show()
                return
            }
            val cam = state.cameras[idx]
            binding.btnReportSweepAll.text = "Quét ${idx + 1}/${state.cameras.size}..."
            diagRunner.testCamera(cam, 1, { null }, { _, _, _ -> }) { res ->
                state.perLensSweepResults[cam.uniqueKey] = res
                state.appendLog("SWEEP_${res.status.name}", "ID #${cam.cameraId} open=${res.avgOpenMs}ms frame1=${res.avgFirstFrameMs}ms")
                onCheckItemUpdated(
                    cam,
                    CheckType.SENSOR_CONNECTION,
                    if (res.status == TestStatus.PASS) "Mở ${res.avgOpenMs}ms • Frame1 ${res.avgFirstFrameMs}ms" else "${res.lastErrorCode}: ${res.lastErrorTitle}",
                    if (res.status == TestStatus.PASS) CheckStatus.PASS else CheckStatus.FAIL
                )
                sweepIndex(idx + 1)
            }
        }
        sweepIndex(0)
    }

    private fun runFullDeepSuite() {
        if (state.isBusy || state.cameras.isEmpty()) return
        state.isBusy = true
        liveController.stopLivePreview()
        setButtonsEnabled(false)
        binding.tvDeepSuiteProgress.visibility = View.VISIBLE
        binding.tvDeepSuiteProgress.text = "Tầng 1/5: Đang thăm dò đa định dạng luồng (YUV/PRIV/JPEG/RAW)..."

        var streamProbes: List<StreamProbeReport> = emptyList()
        var zoomPoints: List<ZoomSweepPoint> = emptyList()
        val mipiList = mutableListOf<MipiTimingMetrics>()
        var crossPairs: List<CrossPairResult> = emptyList()

        diagRunner.probeAllStreamFormats(
            cameras = state.cameras,
            previewSurfaceProvider = previewSurfaceProvider,
            onProgress = { msg -> binding.tvDeepSuiteProgress.text = "Tầng 1/5: $msg" },
            onComplete = { probes ->
                streamProbes = probes
                state.appendLog("DEEP_STREAM", "Probed ${probes.size} cameras across stream formats")

                val logicalCam = state.cameras.firstOrNull { it.isLogicalMultiCamera }
                val step2Start: () -> Unit = {
                    binding.tvDeepSuiteProgress.text = "Tầng 3/5: Đo MIPI Timing & Jitter..."
                    val mipiTargets = listOfNotNull(
                        state.cameras.firstOrNull { it.lensCategory == LensCategory.MAIN_WIDE } ?: state.cameras.firstOrNull { it.facingLabel == "Sau" },
                        state.cameras.firstOrNull { it.facingLabel == "Trước" }
                    ).distinctBy { it.uniqueKey }

                    fun runMipiAt(idx: Int) {
                        if (idx >= mipiTargets.size) {
                            val stressTarget = mipiTargets.firstOrNull() ?: state.cameras.firstOrNull()
                            val startCrossMatrix: (ThermalBurstMetrics?) -> Unit = { thermalMetrics ->
                                state.lastThermalBurst = thermalMetrics
                                binding.tvDeepSuiteProgress.text = "Tầng 5/5: Ma trận cách ly từng cặp Sau ↔ Trước..."
                                diagRunner.runCrossPairMatrix(
                                    cameras = state.cameras,
                                    onProgress = { msg -> binding.tvDeepSuiteProgress.text = "Tầng 5/5: $msg" },
                                    onComplete = { pairs ->
                                        crossPairs = pairs
                                        binding.tvDeepSuiteProgress.text = "Tầng 5+: Power-Rail Hammer 50ms (PMIC)..."
                                        diagRunner.runPowerRailHammerTest(
                                            cameras = state.cameras,
                                            onProgress = { cyc, tot ->
                                                binding.tvDeepSuiteProgress.text = "Power-Rail Hammer $cyc/$tot..."
                                            },
                                            onComplete = { hammer ->
                                                state.lastPowerRailHammer = hammer
                                                finishDeepSuite(streamProbes, zoomPoints, mipiList, thermalMetrics, hammer, crossPairs)
                                            }
                                        )
                                    }
                                )
                            }

                            if (stressTarget != null) {
                                binding.tvDeepSuiteProgress.text = "Tầng 4/5: Stress tải nặng & nhiệt 6 giây trên #${stressTarget.cameraId}..."
                                diagRunner.runThermalBurstTest(
                                    cam = stressTarget,
                                    durationMs = 6_000L,
                                    onProgress = { sec, fps, tempC ->
                                        binding.tvDeepSuiteProgress.text = "Tầng 4/5: ${sec}s • ${fps} FPS • ${tempC ?: "--"}°C"
                                    },
                                    onComplete = { metrics ->
                                        state.appendLog("THERMAL_BURST", "#${metrics.cameraId}: ${metrics.burstCaptured}f FPS ${metrics.fpsStart}->${metrics.fpsEnd}")
                                        startCrossMatrix(metrics)
                                    }
                                )
                            } else {
                                startCrossMatrix(null)
                            }
                            return
                        }
                        diagRunner.measureMipiTiming(mipiTargets[idx]) { m ->
                            if (m != null) mipiList.add(m)
                            runMipiAt(idx + 1)
                        }
                    }
                    runMipiAt(0)
                }

                if (logicalCam != null) {
                    binding.tvDeepSuiteProgress.text = "Tầng 2/5: Logical Zoom Sweep trên cụm #${logicalCam.cameraId}..."
                    val targetRatios = buildList {
                        add(0.6f)
                        add(1.0f)
                        if (state.cameras.any { it.zoomLabel == "3x" }) add(3.0f)
                        if (state.cameras.any { it.zoomLabel == "5x" }) add(5.0f)
                    }
                    diagRunner.runLogicalZoomSweep(
                        logicalCam = logicalCam,
                        targetRatios = targetRatios,
                        onProgress = { msg -> binding.tvDeepSuiteProgress.text = "Tầng 2/5: $msg" },
                        onComplete = { zPts ->
                            zoomPoints = zPts
                            step2Start()
                        }
                    )
                } else {
                    step2Start()
                }
            }
        )
    }

    private fun finishDeepSuite(
        probes: List<StreamProbeReport>,
        zoomPoints: List<ZoomSweepPoint>,
        mipiList: List<MipiTimingMetrics>,
        thermalBurst: ThermalBurstMetrics?,
        powerRailHammer: PowerRailHammerReport?,
        crossPairs: List<CrossPairResult>
    ) {
        val prelim = DeepSuiteReport(
            streamProbes = probes,
            zoomSweep = zoomPoints,
            mipiMetrics = mipiList,
            vcmMetrics = state.lastVcmMetrics,
            afStability = state.lastAfStability,
            oisShake = state.lastOisShake,
            oisHall = state.lastOisHall,
            lensShading = state.lastLensShading,
            powerRailHammer = powerRailHammer ?: state.lastPowerRailHammer,
            zoneSharpness = state.lastZoneSharpness,
            sensorMap = state.lastSensorMap,
            flashSync = state.lastFlashSync,
            thermalBurst = thermalBurst ?: state.lastThermalBurst,
            crossPairs = crossPairs
        )
        val hypotheses = FaultLocalizationEngine.rankHypotheses(
            cameras = state.cameras,
            sweepResults = state.perLensSweepResults,
            labChecks = state.perLensChecks,
            crossSteps = state.crossSwitchSteps,
            deepReport = prelim
        )
        state.deepSuiteReport = prelim.copy(hypotheses = hypotheses)
        state.isBusy = false
        setButtonsEnabled(true)
        binding.tvDeepSuiteProgress.visibility = View.GONE
        state.appendLog("DEEP_DONE", "Top hypothesis: ${hypotheses.firstOrNull()?.title ?: "N/A"}")
        render()
        Toast.makeText(context, "Hoàn tất Chẩn đoán Chuyên sâu!", Toast.LENGTH_SHORT).show()
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        binding.btnRunDeepSuite.isEnabled = enabled
        binding.btnReportSweepAll.isEnabled = enabled
        binding.btnReportCrossSwitch.isEnabled = enabled
    }

    private fun buildReportText(): String {
        val verdict = HardwareVsSoftwareDiagnoser.analyze(
            cameras = state.cameras,
            sweepResults = state.perLensSweepResults,
            labChecks = state.perLensChecks,
            crossSteps = state.crossSwitchSteps
        )
        return ReportFormatter.buildFullReport(
            cameras = state.cameras,
            results = state.perLensSweepResults,
            availabilityEvents = state.systemLogs,
            verdict = verdict,
            crossSteps = state.crossSwitchSteps,
            deepReport = state.deepSuiteReport
        )
    }

    private fun copyFullReport() {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("NHP CameraDiag Report", buildReportText()))
        Toast.makeText(context, "Đã sao chép báo cáo chẩn đoán!", Toast.LENGTH_SHORT).show()
    }

    private fun exportAndSharePdf() {
        try {
            val file = PdfReportExporter.exportTextToPdf(context, buildReportText())
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_SUBJECT, "NHP CameraDiag Pro - ${Build.MODEL}")
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "Xuất / Chia sẻ báo cáo PDF"))
        } catch (e: Exception) {
            Toast.makeText(context, "Lỗi xuất PDF: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareFullReport() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Báo cáo chẩn đoán camera - ${Build.MODEL}")
            putExtra(Intent.EXTRA_TEXT, buildReportText())
        }
        context.startActivity(Intent.createChooser(intent, "Chia sẻ báo cáo chẩn đoán"))
    }
}
