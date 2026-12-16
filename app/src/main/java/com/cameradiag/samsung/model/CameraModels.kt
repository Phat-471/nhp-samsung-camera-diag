package com.cameradiag.samsung.model

enum class LensCategory(val labelVi: String) {
    ULTRA_WIDE("Góc siêu rộng"),
    MAIN_WIDE("Camera chính"),
    TELEPHOTO("Camera Tele / Zoom"),
    MACRO_OR_AUX("Macro / Phụ"),
    FRONT("Camera trước"),
    LOGICAL_GROUP("Cụm đa ống kính (Auto)"),
    EXTERNAL("Camera ngoài"),
    UNKNOWN("Không xác định")
}

enum class TestStatus(val labelVi: String) {
    IDLE("Chưa test"),
    RUNNING("Đang test"),
    LIVE("Đang bật"),
    PASS("Hoạt động tốt"),
    WARNING("Chập chờn"),
    FAIL("Lỗi")
}

data class CameraDescriptor(
    val cameraId: String,
    val physicalParentId: String?,
    val isLogicalMultiCamera: Boolean,
    val physicalSubIds: List<String>,
    val facingLabel: String,
    val lensCategory: LensCategory,
    val displayLabel: String,
    val subLabel: String,
    val focalLengthMm: Float?,
    val equivalentFocalMm: Float?,
    val fovDegrees: Float?,
    val zoomLabel: String?,
    val targetZoomRatio: Float,
    val sensorWidthMm: Float?,
    val sensorHeightMm: Float?,
    val opticalFormatLabel: String?,
    val pixelPitchUm: Float?,
    val pixelArrayWidth: Int,
    val pixelArrayHeight: Int,
    val megapixels: Float,
    val nativeWidth: Int,
    val nativeHeight: Int,
    val nativeMegapixels: Float,
    val nativePixelPitchUm: Float?,
    val maxVideoSummary: String,
    val aperture: Float?,
    val hasAutoFocus: Boolean,
    val minFocusDistanceLabel: String,
    val focusCalibration: String,
    val isoRangeLabel: String,
    val exposureRangeLabel: String,
    val minIso: Int,
    val maxIso: Int,
    val minExposureNs: Long,
    val maxExposureNs: Long,
    val minFocusDistanceDiopters: Float,
    val supportsManualSensor: Boolean,
    val maxJpegSizeLabel: String,
    val maxFps: Int,
    val capabilitiesSummary: String,
    val sensorOrientation: Int,
    val previewWidth: Int,
    val previewHeight: Int,
    val yuvWidth: Int,
    val yuvHeight: Int,
    val hardwareLevel: String,
    val hasOis: Boolean,
    val hasFlash: Boolean,
    val rawMetadataSummary: String = "",
    var isAvailableNow: Boolean = true
) {
    val uniqueKey: String
        get() = if (physicalParentId != null) "$physicalParentId:$cameraId" else cameraId
}

data class AttemptLog(
    val attemptIndex: Int,
    val success: Boolean,
    val openMs: Long,
    val firstFrameMs: Long,
    val framesReceived: Int,
    val errorCode: String?,
    val errorMessage: String?
)

data class CameraTestResult(
    val uniqueKey: String,
    val cameraId: String,
    val physicalParentId: String?,
    val displayLabel: String,
    val status: TestStatus,
    val totalAttempts: Int,
    val successCount: Int,
    val failCount: Int,
    val avgOpenMs: Long,
    val avgFirstFrameMs: Long,
    val lastFramesReceived: Int,
    val lastErrorCode: String?,
    val lastErrorTitle: String?,
    val lastErrorDetail: String?,
    val probableCause: String?,
    val attemptLogs: List<AttemptLog>,
    val timestampMs: Long = System.currentTimeMillis()
)
