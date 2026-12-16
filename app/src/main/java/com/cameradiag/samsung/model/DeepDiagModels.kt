package com.cameradiag.samsung.model

enum class StreamFormatKind(val label: String) {
    YUV("YUV_420_888"),
    PREVIEW("SurfaceTexture (PRIV)"),
    JPEG("JPEG Still"),
    RAW("RAW_SENSOR")
}

data class StreamFormatProbeResult(
    val format: StreamFormatKind,
    val supportedByMap: Boolean,
    val sessionSucceeded: Boolean,
    val framesReceived: Int,
    val latencyMs: Long,
    val errorDetail: String?
)

data class StreamProbeReport(
    val cameraId: String,
    val uniqueKey: String,
    val displayLabel: String,
    val probeResults: List<StreamFormatProbeResult>
) {
    val anySucceeded: Boolean
        get() = probeResults.any { it.sessionSucceeded && it.framesReceived > 0 }
}

data class ZoomSweepPoint(
    val requestedZoom: Float,
    val activePhysicalId: String?,
    val firstFrameMs: Long,
    val success: Boolean,
    val errorDetail: String?
)

data class MipiTimingMetrics(
    val cameraId: String,
    val frameCount: Int,
    val avgIntervalMs: Float,
    val maxJitterMs: Float,
    val droppedFramesEstimate: Int,
    val timestampMonotonic: Boolean
)

data class VcmFocusPoint(
    val targetDiopters: Float,
    val actualDiopters: Float?,
    val lensState: Int?,
    val sharpnessScore: Int
)

data class VcmSweepMetrics(
    val cameraId: String,
    val supported: Boolean,
    val points: List<VcmFocusPoint>,
    val deltaSharpness: Int,
    val actuatorResponsive: Boolean,
    val summary: String
)

data class AfStabilityReport(
    val cameraId: String,
    val supported: Boolean,
    val manualFixedSpread: Float,
    val manualMovingFrames: Int,
    val autoLockMs: Long,
    val autoLockSucceeded: Boolean,
    val autoHuntTransitions: Int,
    val faultDomain: FaultDomain,
    val summary: String
)

data class CrossPairResult(
    val pairLabel: String,
    val camA: CameraDescriptor,
    val camB: CameraDescriptor,
    val totalSteps: Int,
    val failCount: Int,
    val errorCodes: List<String>
)

data class ThermalBurstMetrics(
    val cameraId: String,
    val tempBeforeC: Float?,
    val tempAfterC: Float?,
    val thermalStatusBefore: Int?,
    val thermalStatusAfter: Int?,
    val burstCaptured: Int,
    val burstRequested: Int,
    val fpsStart: Int,
    val fpsEnd: Int
)

data class ZoneSharpnessReport(
    val cameraId: String,
    val topLeft: Int,
    val topRight: Int,
    val center: Int,
    val bottomLeft: Int,
    val bottomRight: Int,
    val minCorner: Int,
    val cornerToCenterRatio: Float,
    val decenteredSuspected: Boolean,
    val worstCornerName: String,
    val summary: String
)

data class DefectPoint(
    val xNorm: Float,
    val yNorm: Float,
    val isHotOrDead: Boolean,
    val label: String
)

data class SensorDefectMapReport(
    val cameraId: String,
    val mode: String,
    val hotDeadCount: Int,
    val dustSpotCount: Int,
    val points: List<DefectPoint>,
    val uniformityScore: Int,
    val summary: String
)

data class OisShakeReport(
    val cameraId: String,
    val supported: Boolean,
    val oisOnSharpness: Int,
    val oisOffSharpness: Int,
    val compensationGainPercent: Int,
    val effective: Boolean,
    val summary: String
)

data class FlashSyncReport(
    val cameraId: String,
    val supported: Boolean,
    val baselineLuma: Int,
    val flashLuma: Int,
    val lumaDelta: Int,
    val syncHealthy: Boolean,
    val summary: String
)

data class OisHallCheckReport(
    val cameraId: String,
    val supported: Boolean,
    val sampleCount: Int,
    val maxShiftPx: Float,
    val gyroDegSec: Float,
    val hallResponsive: Boolean,
    val summary: String
)

data class LensShadingReport(
    val cameraId: String,
    val supported: Boolean,
    val cornerToCenterGainRatio: Float,
    val rbChannelTilt: Float,
    val uniform: Boolean,
    val summary: String
)

data class PowerRailHammerReport(
    val totalCycles: Int,
    val failCycles: Int,
    val failedCameras: List<String>,
    val suspectedPmicBrownout: Boolean,
    val summary: String
)

enum class FaultDomain(val labelVi: String) {
    HEALTHY("ỔN ĐỊNH"),
    SOFTWARE_CONFLICT("LỖI PHẦN MỀM / XUNG ĐỘT"),
    CABLE_OR_SOCKET("LỖI CÁP / SOCKET TIẾP XÚC"),
    MODULE_SENSOR_OR_VCM("LỖI MODULE MẮT CAMERA"),
    MAINBOARD_POWER_OR_BUS("LỖI NGUỒN PMIC / BUS MAINBOARD"),
    HAL_FIRMWARE("LỖI TẦNG HAL / FIRMWARE")
}

data class RankedFaultHypothesis(
    val domain: FaultDomain,
    val confidencePercent: Int,
    val title: String,
    val location: String,
    val evidence: String,
    val nextAction: String
)

data class DeepSuiteReport(
    val streamProbes: List<StreamProbeReport> = emptyList(),
    val zoomSweep: List<ZoomSweepPoint> = emptyList(),
    val mipiMetrics: List<MipiTimingMetrics> = emptyList(),
    val vcmMetrics: VcmSweepMetrics? = null,
    val afStability: AfStabilityReport? = null,
    val oisShake: OisShakeReport? = null,
    val oisHall: OisHallCheckReport? = null,
    val lensShading: LensShadingReport? = null,
    val powerRailHammer: PowerRailHammerReport? = null,
    val zoneSharpness: ZoneSharpnessReport? = null,
    val sensorMap: SensorDefectMapReport? = null,
    val flashSync: FlashSyncReport? = null,
    val crossPairs: List<CrossPairResult> = emptyList(),
    val thermalBurst: ThermalBurstMetrics? = null,
    val hypotheses: List<RankedFaultHypothesis> = emptyList(),
    val timestampMs: Long = System.currentTimeMillis()
)
