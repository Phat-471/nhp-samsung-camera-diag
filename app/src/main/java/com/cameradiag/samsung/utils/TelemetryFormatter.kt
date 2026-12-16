package com.cameradiag.samsung.utils

import android.hardware.camera2.CaptureResult
import java.util.Locale
import kotlin.math.roundToInt

object TelemetryFormatter {

    fun formatExposureNs(exposureNs: Long?): String {
        if (exposureNs == null || exposureNs <= 0L) return "--"
        val sec = exposureNs / 1_000_000_000.0
        return if (sec >= 0.5) {
            String.format(Locale.US, "%.1fs", sec)
        } else {
            val denom = (1.0 / sec).roundToInt().coerceAtLeast(1)
            "1/${denom}s"
        }
    }

    fun formatIso(iso: Int?): String {
        return if (iso != null && iso > 0) "ISO $iso" else "ISO --"
    }

    fun formatAfState(afState: Int?): String {
        return when (afState) {
            CaptureResult.CONTROL_AF_STATE_INACTIVE -> "AF Tắt"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "AF Đang dò"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "AF Đã nét"
            CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN -> "AF Đang lấy nét"
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> "AF Khóa nét"
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> "AF Lỗi nét!"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "AF Chưa nét"
            else -> "AF --"
        }
    }

    fun formatFocusDistance(diopters: Float?): String {
        if (diopters == null) return "--"
        if (diopters <= 0.05f) return "∞"
        val cm = (100f / diopters)
        return if (cm >= 100f) {
            String.format(Locale.US, "%.1fm", cm / 100f)
        } else {
            String.format(Locale.US, "%.0fcm", cm)
        }
    }
}
