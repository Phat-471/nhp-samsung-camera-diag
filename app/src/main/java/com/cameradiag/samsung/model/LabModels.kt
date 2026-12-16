package com.cameradiag.samsung.model

enum class CheckStatus(val labelVi: String) {
    PENDING("Chờ kiểm"),
    RUNNING("Đang đo..."),
    PASS("Đạt chuẩn"),
    WARNING("Cần lưu ý"),
    FAIL("Lỗi"),
    UNSUPPORTED("Không hỗ trợ")
}

enum class CheckType {
    SENSOR_CONNECTION,
    DEAD_PIXEL,
    AUTOFOCUS,
    OIS_GYRO,
    FLASH_LED,
    LENS_CLARITY_AWB
}

data class HardwareCheckItem(
    val type: CheckType,
    val title: String,
    val detail: String,
    val status: CheckStatus
)

data class ManualProParams(
    val isManualMode: Boolean = true,
    val iso: Int = 200,
    val exposureNs: Long = 8_333_333L, // 1/120s
    val focusDistance: Float = 0f,     // 0f = infinity
    val kelvin: Int = 5200
)

data class ManualVerificationResult(
    val requestedIso: Int,
    val actualIso: Int?,
    val requestedExpNs: Long,
    val actualExpNs: Long?,
    val matched: Boolean,
    val message: String
)
