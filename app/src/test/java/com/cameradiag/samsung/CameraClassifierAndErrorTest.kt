package com.cameradiag.samsung

import com.cameradiag.samsung.camera.CameraClassifier
import com.cameradiag.samsung.camera.CameraDiagnosticRunner
import com.cameradiag.samsung.camera.CameraErrorMapper
import com.cameradiag.samsung.camera.CameraInventory
import com.cameradiag.samsung.camera.CrossSwitchStep
import com.cameradiag.samsung.camera.FaultCategory
import com.cameradiag.samsung.camera.FaultLocalizationEngine
import com.cameradiag.samsung.camera.HardwareVsSoftwareDiagnoser
import com.cameradiag.samsung.camera.LiveCameraController
import com.cameradiag.samsung.model.AfStabilityReport
import com.cameradiag.samsung.model.CameraDescriptor
import com.cameradiag.samsung.model.CameraTestResult
import com.cameradiag.samsung.model.CheckStatus
import com.cameradiag.samsung.model.CheckType
import com.cameradiag.samsung.model.CrossPairResult
import com.cameradiag.samsung.model.DeepSuiteReport
import com.cameradiag.samsung.model.FaultDomain
import com.cameradiag.samsung.model.FlashSyncReport
import com.cameradiag.samsung.model.HardwareCheckItem
import com.cameradiag.samsung.model.LensCategory
import com.cameradiag.samsung.model.MipiTimingMetrics
import com.cameradiag.samsung.model.OisShakeReport
import com.cameradiag.samsung.model.PowerRailHammerReport
import com.cameradiag.samsung.model.SensorDefectMapReport
import com.cameradiag.samsung.model.StreamFormatKind
import com.cameradiag.samsung.model.StreamFormatProbeResult
import com.cameradiag.samsung.model.StreamProbeReport
import com.cameradiag.samsung.model.TestStatus
import com.cameradiag.samsung.model.VcmSweepMetrics
import com.cameradiag.samsung.ui.views.FaultNodeSeverity
import com.cameradiag.samsung.utils.AppUpdateManager
import com.cameradiag.samsung.utils.DeviceHealthReader
import com.cameradiag.samsung.utils.FrameDiagnosticAnalyzer
import com.cameradiag.samsung.utils.TelemetryFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraClassifierAndErrorTest {

    private fun dummyCam(id: String, facing: String, parent: String? = null): CameraDescriptor {
        return CameraDescriptor(
            cameraId = id,
            physicalParentId = parent,
            isLogicalMultiCamera = parent == null && id == "0",
            physicalSubIds = emptyList(),
            facingLabel = facing,
            lensCategory = if (facing == "Trước") LensCategory.FRONT else LensCategory.MAIN_WIDE,
            displayLabel = "$facing #$id",
            subLabel = "ID #$id",
            focalLengthMm = 5.4f,
            equivalentFocalMm = 24f,
            fovDegrees = 82f,
            zoomLabel = if (facing == "Trước") null else "1x",
            targetZoomRatio = 1.0f,
            sensorWidthMm = 8.16f,
            sensorHeightMm = 6.12f,
            opticalFormatLabel = "1/1.57\"",
            pixelPitchUm = 2.0f,
            pixelArrayWidth = 4080,
            pixelArrayHeight = 3060,
            megapixels = 12.5f,
            nativeWidth = 8160,
            nativeHeight = 6120,
            nativeMegapixels = 50.0f,
            nativePixelPitchUm = 1.0f,
            maxVideoSummary = "8K@30 • 4K@120",
            aperture = 1.8f,
            hasAutoFocus = true,
            minFocusDistanceLabel = "~10cm",
            focusCalibration = "Calibrated",
            isoRangeLabel = "ISO 50–3200",
            exposureRangeLabel = "1/12000s – 10s",
            minIso = 50,
            maxIso = 3200,
            minExposureNs = 100_000L,
            maxExposureNs = 10_000_000_000L,
            minFocusDistanceDiopters = 10f,
            supportsManualSensor = true,
            maxJpegSizeLabel = "8160×6120",
            maxFps = 240,
            capabilitiesSummary = "RAW",
            sensorOrientation = 90,
            previewWidth = 1280,
            previewHeight = 960,
            yuvWidth = 640,
            yuvHeight = 480,
            hardwareLevel = "FULL",
            hasOis = true,
            hasFlash = facing != "Trước"
        )
    }

    @Test
    fun `equivalent focal length classifies ultrawide, main, and tele on S24+ and S24 Ultra`() {
        val uwEq = CameraClassifier.calculateEquivalentFocalMm(2.2f, 5.6f, 4.2f)
        assertNotNull(uwEq)
        val uwCat = CameraClassifier.classifyLens(1, false, uwEq, 12.0f, false)
        assertEquals(LensCategory.ULTRA_WIDE, uwCat)
        assertEquals("0.6x", CameraClassifier.calculateZoomLabel(uwCat, uwEq))

        val mainEq = CameraClassifier.calculateEquivalentFocalMm(5.4f, 8.16f, 6.12f)
        assertNotNull(mainEq)
        val mainCat = CameraClassifier.classifyLens(1, false, mainEq, 12.5f, true)
        assertEquals(LensCategory.MAIN_WIDE, mainCat)
        assertEquals("1x", CameraClassifier.calculateZoomLabel(mainCat, mainEq))

        val teleEq = CameraClassifier.calculateEquivalentFocalMm(7.0f, 3.648f, 2.736f)
        assertNotNull(teleEq)
        val teleCat = CameraClassifier.classifyLens(1, false, teleEq, 10.0f, true)
        assertEquals(LensCategory.TELEPHOTO, teleCat)
        assertEquals("3x", CameraClassifier.calculateZoomLabel(teleCat, teleEq))
        assertEquals(3.0f, CameraClassifier.calculateTargetZoomRatio(teleCat, teleEq), 0.01f)

        assertEquals("3x", CameraClassifier.calculateZoomLabel(LensCategory.TELEPHOTO, 61.0f))
        assertEquals("5x", CameraClassifier.calculateZoomLabel(LensCategory.TELEPHOTO, 113.0f))
        assertEquals(5.0f, CameraClassifier.calculateTargetZoomRatio(LensCategory.TELEPHOTO, 113.0f), 0.01f)
    }

    @Test
    fun `deep optical calculations compute FOV, pixel pitch, optical format, and focus distance`() {
        val pitch = CameraClassifier.calculatePixelPitchUm(8.16f, 4080)
        assertNotNull(pitch)
        assertEquals(2.0f, pitch!!, 0.01f)
        assertEquals("1/1.57\"", CameraClassifier.calculateOpticalFormat(8.16f, 6.12f))
        val fov = CameraClassifier.calculateFovDegrees(5.4f, 8.16f, 6.12f)
        assertTrue(fov!! in 80f..90f)
        assertEquals("Fixed (∞)", CameraClassifier.formatMinFocusDistance(0f))
        assertEquals("~10cm", CameraClassifier.formatMinFocusDistance(10f))
        assertEquals("~1.0m", CameraClassifier.formatMinFocusDistance(1f))
    }

    @Test
    fun `error mapper and telemetry formatter behave accurately`() {
        assertEquals("ERR_CAMERA_DEVICE (4)", CameraErrorMapper.fromDeviceError(4).code)
        assertEquals("TIMEOUT_NO_FRAMES", CameraErrorMapper.timeoutNoFrames(4500L).code)
        assertEquals("STREAM_FROZEN", CameraErrorMapper.streamFrozen(2000L).code)
        assertEquals("1/100s", TelemetryFormatter.formatExposureNs(10_000_000L))
        assertEquals("ISO 400", TelemetryFormatter.formatIso(400))
        assertEquals("25cm", TelemetryFormatter.formatFocusDistance(4.0f))
        assertEquals("AF Đã nét", TelemetryFormatter.formatAfState(2))
    }

    @Test
    fun `diagnoser identifies S24 Ultra cluster #0 session failure instead of mislabeling optics`() {
        val sweep = mapOf(
            "2" to CameraTestResult("2", "2", null, "0.6x Siêu rộng", TestStatus.PASS, 1, 1, 0, 23, 80, 3, null, null, null, null, emptyList()),
            "1" to CameraTestResult("1", "1", null, "Camera Trước", TestStatus.PASS, 1, 1, 0, 11, 70, 3, null, null, null, null, emptyList()),
            "0" to CameraTestResult("0", "0", null, "Cụm Auto", TestStatus.FAIL, 1, 0, 1, 11, 0, 0, "SESSION_CONFIG_FAILED", "Fail", "Fail", "HAL", emptyList()),
            "0:5" to CameraTestResult("0:5", "5", "0", "1x Chính", TestStatus.FAIL, 1, 0, 1, 11, 0, 0, "SESSION_CONFIG_FAILED", "Fail", "Fail", "HAL", emptyList())
        )
        val labChecks = mapOf(
            "0:5" to listOf(
                HardwareCheckItem(CheckType.SENSOR_CONNECTION, "Kết nối", "SESSION_CONFIG_FAILED", CheckStatus.FAIL),
                HardwareCheckItem(CheckType.AUTOFOCUS, "AF", "Camera chưa mở để test AF", CheckStatus.FAIL)
            )
        )
        val verdict = HardwareVsSoftwareDiagnoser.analyze(emptyList(), sweep, labChecks, emptyList())
        assertEquals(FaultCategory.HARDWARE_MODULE, verdict.category)
        assertTrue(verdict.headline.contains("CỤM CAMERA SAU"))
    }

    @Test
    fun `fault localization engine ranks deep probe, VCM jam, cross-pair, and MIPI jitter accurately`() {
        val cam0 = dummyCam("0", "Sau")
        val cam2 = dummyCam("2", "Sau")
        val cam1 = dummyCam("1", "Trước")

        val deep = DeepSuiteReport(
            streamProbes = listOf(
                StreamProbeReport(
                    "0", "0", "Cụm Auto",
                    listOf(StreamFormatProbeResult(StreamFormatKind.YUV, true, false, 0, 12L, "onConfigureFailed"))
                ),
                StreamProbeReport(
                    "2", "2", "0.6x Siêu rộng",
                    listOf(StreamFormatProbeResult(StreamFormatKind.YUV, true, true, 2, 95L, null))
                )
            ),
            crossPairs = listOf(
                CrossPairResult("0.6x ↔ Trước", cam2, cam1, 4, 0, emptyList()),
                CrossPairResult("1x ↔ Trước", cam0, cam1, 4, 2, listOf("ERR_CAMERA_DEVICE (4)"))
            ),
            mipiMetrics = listOf(
                MipiTimingMetrics("0", 35, 33.3f, 150.0f, 5, true)
            ),
            vcmMetrics = VcmSweepMetrics("5", true, emptyList(), 0, false, "Nghi kẹt motor VCM")
        )

        val ranked = FaultLocalizationEngine.rankHypotheses(
            cameras = listOf(cam0, cam2, cam1),
            sweepResults = emptyMap(),
            labChecks = emptyMap(),
            crossSteps = emptyList(),
            deepReport = deep
        )
        assertTrue(ranked.size >= 4)
        assertTrue(ranked.any { it.domain == FaultDomain.MAINBOARD_POWER_OR_BUS && it.confidencePercent >= 88 })
        assertTrue(ranked.any { it.domain == FaultDomain.MODULE_SENSOR_OR_VCM && it.title.contains("VCM") })
        assertTrue(ranked.any { it.domain == FaultDomain.CABLE_OR_SOCKET && it.title.contains("MIPI") })
    }

    @Test
    fun `mipi timing stats and row banding detect jitter and striping`() {
        val ts = listOf(0L, 33_000_000L, 66_000_000L, 210_000_000L, 243_000_000L)
        val mipi = CameraDiagnosticRunner.computeMipiStats("5", ts)
        assertTrue(mipi.timestampMonotonic)
        assertEquals(1, mipi.droppedFramesEstimate)
        assertTrue(mipi.maxJitterMs > 50f)

        val smoothRows = listOf(100f, 101f, 100f, 102f, 101f)
        val stripedRows = listOf(40f, 190f, 42f, 195f, 38f)
        assertTrue(FrameDiagnosticAnalyzer.computeRowBandingScore(smoothRows) < 2f)
        assertTrue(FrameDiagnosticAnalyzer.computeRowBandingScore(stripedRows) > 100f)
        assertFalse(CameraDiagnosticRunner.computeMipiStats("5", listOf(100L, 50L, 200L)).timestampMonotonic)
    }

    @Test
    fun `gyroscope evaluator distinguishes hand motion from stationary hardware drift`() {
        val handHeld = DeviceHealthReader.evaluateGyroSamples(listOf(34.0f, 41.2f, 38.0f, 44.1f, 38.1f))
        assertTrue(handHeld.available)
        assertTrue(handHeld.isDeviceMoving)
        assertFalse(handHeld.hasHardwareDrift)

        val stationaryDrift = DeviceHealthReader.evaluateGyroSamples(listOf(3.10f, 3.14f, 3.12f, 3.16f, 3.18f))
        assertTrue(stationaryDrift.available)
        assertFalse(stationaryDrift.isDeviceMoving)
        assertTrue(stationaryDrift.hasHardwareDrift)

        val stationaryHealthy = DeviceHealthReader.evaluateGyroSamples(listOf(0.12f, 0.15f, 0.11f, 0.14f, 0.13f))
        assertTrue(stationaryHealthy.available)
        assertFalse(stationaryHealthy.isDeviceMoving)
        assertFalse(stationaryHealthy.hasHardwareDrift)
    }

    @Test
    fun `fault localization distinguishes VCM oscillation in AF_OFF from AF hunting in AUTO`() {
        val cam5 = dummyCam("5", "Sau")

        val hwOsc = DeepSuiteReport(
            afStability = AfStabilityReport(
                cameraId = "5",
                supported = true,
                manualFixedSpread = 1.45f,
                manualMovingFrames = 12,
                autoLockMs = 0L,
                autoLockSucceeded = false,
                autoHuntTransitions = 4,
                faultDomain = FaultDomain.MODULE_SENSOR_OR_VCM,
                summary = "LỖI PHẦN CỨNG VCM/HALL"
            )
        )
        val rankedHw = FaultLocalizationEngine.rankHypotheses(
            cameras = listOf(cam5),
            sweepResults = emptyMap(),
            labChecks = emptyMap(),
            crossSteps = emptyList(),
            deepReport = hwOsc
        )
        assertTrue(rankedHw.any { it.confidencePercent >= 90 && it.title.contains("Dao động motor VCM") })

        val afHunt = DeepSuiteReport(
            afStability = AfStabilityReport(
                cameraId = "5",
                supported = true,
                manualFixedSpread = 0.02f,
                manualMovingFrames = 0,
                autoLockMs = 1150L,
                autoLockSucceeded = false,
                autoHuntTransitions = 4,
                faultDomain = FaultDomain.MODULE_SENSOR_OR_VCM,
                summary = "Nghi lỗi PDAF / VCM"
            )
        )
        val rankedHunt = FaultLocalizationEngine.rankHypotheses(
            cameras = listOf(cam5),
            sweepResults = emptyMap(),
            labChecks = emptyMap(),
            crossSteps = emptyList(),
            deepReport = afHunt
        )
        assertTrue(rankedHunt.any { it.title.contains("AF Hunting") })
    }

    @Test
    fun `front camera classifier differentiates wide 12MP and crop 8_6MP front lenses`() {
        val frontWide = dummyCam("1", "Trước").copy(
            pixelArrayWidth = 4000,
            pixelArrayHeight = 3000,
            megapixels = 12.0f,
            nativeWidth = 4000,
            nativeHeight = 3000,
            nativeMegapixels = 12.0f
        )
        val frontCrop = dummyCam("3", "Trước").copy(
            pixelArrayWidth = 3392,
            pixelArrayHeight = 2544,
            megapixels = 8.6f,
            nativeWidth = 3392,
            nativeHeight = 2544,
            nativeMegapixels = 8.6f
        )
        val refined = CameraInventory.refineFrontCameraLabels(listOf(dummyCam("5", "Sau"), frontWide, frontCrop))
        val f1 = refined.first { it.cameraId == "1" }
        val f3 = refined.first { it.cameraId == "3" }
        assertTrue(f1.displayLabel.contains("Góc rộng"))
        assertTrue(f3.displayLabel.contains("Crop") && f3.displayLabel.contains("8.6MP"))
        assertEquals("Trước Rộng 12MP", com.cameradiag.samsung.ui.UiHelpers.shortPillLabel(f1))
        assertEquals("Trước Chuẩn 8.6MP", com.cameradiag.samsung.ui.UiHelpers.shortPillLabel(f3))
    }

    @Test
    fun `5-zone corner sharpness and flat-field dust detection flag decentering and spots`() {
        val balanced = FrameDiagnosticAnalyzer.evaluateZoneScores("5", 88, 91, 96, 85, 89)
        assertFalse(balanced.decenteredSuspected)

        val decentered = FrameDiagnosticAnalyzer.evaluateZoneScores("5", 88, 91, 96, 20, 89)
        assertTrue(decentered.decenteredSuspected)
        assertEquals("Dưới-Trái", decentered.worstCornerName)

        // Casual uneven desk scene (TL=11 vs Center=28, ratio=0.39) should NOT false-flag optical decentering
        val casualRoom = FrameDiagnosticAnalyzer.evaluateZoneScores("5", 11, 20, 28, 30, 31)
        assertFalse(casualRoom.decenteredSuspected)

        // 5x5 uniform bright wall (mean 200) except tile (2,2) dropped to 155 (dust smudge)
        val means = IntArray(25) { 200 }
        val grads = IntArray(25) { 4 }
        means[2 * 5 + 2] = 155
        val dust = FrameDiagnosticAnalyzer.evaluateTileUniformityAndDust(means, grads, 5, 5)
        assertEquals(1, dust.size)
        assertFalse(dust.first().isHotOrDead)
    }

    @Test
    fun `fault localization ranks OIS mechanical jam, decentered lens, flash sync, and fault tree nodes`() {
        val cam5 = dummyCam("5", "Sau")
        val deep = DeepSuiteReport(
            oisShake = OisShakeReport("5", true, 30, 42, -28, false, "Bật OIS mờ hơn Tắt OIS"),
            zoneSharpness = FrameDiagnosticAnalyzer.evaluateZoneScores("5", 85, 84, 92, 20, 86),
            sensorMap = SensorDefectMapReport("5", "FLAT_FIELD", 0, 2, emptyList(), 78, "Nghi 2 đốm bụi"),
            flashSync = FlashSyncReport("5", true, 50, 52, 2, false, "Flash không tăng sáng")
        )
        val hyps = FaultLocalizationEngine.rankHypotheses(
            cameras = listOf(cam5),
            sweepResults = emptyMap(),
            labChecks = emptyMap(),
            crossSteps = emptyList(),
            deepReport = deep
        )
        assertTrue(hyps.any { it.title.contains("chống rung OIS") })
        assertTrue(hyps.any { it.title.contains("lệch trục") })
        assertTrue(hyps.any { it.title.contains("bụi") })
        assertTrue(hyps.any { it.title.contains("Flash") })

        val verdict = HardwareVsSoftwareDiagnoser.analyze(listOf(cam5), emptyMap(), emptyMap(), emptyList())
        val nodes = FaultLocalizationEngine.buildFaultTreeNodes(verdict, deep.copy(hypotheses = hyps))
        assertEquals(5, nodes.size)
        assertEquals(FaultNodeSeverity.FAIL, nodes[1].severity) // Motor VCM/OIS
        assertEquals(FaultNodeSeverity.FAIL, nodes[3].severity) // PMIC/I2C (Flash driver)
    }

    @Test
    fun `app updater compares semver cleanly and deep v5 analyzers detect OIS Hall, IR-cut, and PMIC brownout`() {
        assertTrue(AppUpdateManager.isNewerVersion("4.0.0", "5.0.0"))
        assertTrue(AppUpdateManager.isNewerVersion("5.0.0", "v5.0.1"))
        assertFalse(AppUpdateManager.isNewerVersion("5.0.0", "5.0.0"))
        assertFalse(AppUpdateManager.isNewerVersion("5.1.0", "5.0.9"))

        val lsmNormal = FloatArray(3 * 3 * 4) { 1.2f }
        assertTrue(FrameDiagnosticAnalyzer.evaluateLensShadingMap("5", lsmNormal, 3, 3).uniform)

        val lsmIrBroken = FloatArray(3 * 3 * 4) { 1.2f }
        lsmIrBroken[0] = 3.5f // R channel corner spike vs B=1.2
        assertFalse(FrameDiagnosticAnalyzer.evaluateLensShadingMap("5", lsmIrBroken, 3, 3).uniform)

        val stuckHall = LiveCameraController.evaluateOisHallVsGyro("5", true, listOf(0f, 0f, 0f), 14.5f)
        assertFalse(stuckHall.hallResponsive)

        val cam5 = dummyCam("5", "Sau")
        val deepV5 = DeepSuiteReport(
            oisHall = stuckHall,
            lensShading = FrameDiagnosticAnalyzer.evaluateLensShadingMap("5", lsmIrBroken, 3, 3),
            powerRailHammer = PowerRailHammerReport(6, 2, listOf("#5 (ERR)"), true, "Sụt áp PMIC 2/6")
        )
        val ranked = FaultLocalizationEngine.rankHypotheses(listOf(cam5), emptyMap(), emptyMap(), emptyList(), deepV5)
        assertTrue(ranked.any { it.title.contains("Hall OIS") })
        assertTrue(ranked.any { it.title.contains("IR-cut") })
        assertTrue(ranked.any { it.title.contains("PMIC") })
    }

    @Test
    fun `diagnoser differentiates intermittent cluster failure with prior pass and gives isolation steps`() {
        val sweep = mapOf(
            "2" to CameraTestResult("2", "2", null, "0.6x Siêu rộng", TestStatus.PASS, 1, 1, 0, 20, 80, 3, null, null, null, null, emptyList()),
            "0" to CameraTestResult("0", "0", null, "Cụm Auto", TestStatus.FAIL, 1, 0, 1, 12, 0, 0, "SESSION_CONFIG_FAILED", "Fail", "Fail", "HAL", emptyList()),
            "0:5" to CameraTestResult("0:5", "5", "0", "1x Chính", TestStatus.FAIL, 1, 0, 1, 12, 0, 0, "SESSION_CONFIG_FAILED", "Fail", "Fail", "HAL", emptyList())
        )
        val labChecksWithPriorPass = mapOf(
            "0:5" to listOf(
                HardwareCheckItem(CheckType.AUTOFOCUS, "AF", "AF ổn định 534ms", CheckStatus.PASS)
            )
        )
        val verdict = HardwareVsSoftwareDiagnoser.analyze(emptyList(), sweep, labChecksWithPriorPass, emptyList())
        assertEquals(FaultCategory.HARDWARE_MODULE, verdict.category)
        assertTrue(verdict.headline.contains("CHẬP CHỜN CỤM CAMERA SAU"))
        assertTrue(verdict.recommendedAction.contains("Bước 1") && verdict.recommendedAction.contains("#5"))
    }
}
