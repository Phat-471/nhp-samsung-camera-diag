package com.cameradiag.samsung.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.cameradiag.samsung.R
import com.cameradiag.samsung.camera.CrossSwitchStep
import com.cameradiag.samsung.databinding.DialogPhotoPreviewBinding
import com.cameradiag.samsung.model.AfStabilityReport
import com.cameradiag.samsung.model.CameraDescriptor
import com.cameradiag.samsung.model.CameraTestResult
import com.cameradiag.samsung.model.CheckStatus
import com.cameradiag.samsung.model.CheckType
import com.cameradiag.samsung.model.DeepSuiteReport
import com.cameradiag.samsung.model.FlashSyncReport
import com.cameradiag.samsung.model.HardwareCheckItem
import com.cameradiag.samsung.model.LensCategory
import com.cameradiag.samsung.model.LensShadingReport
import com.cameradiag.samsung.model.ManualVerificationResult
import com.cameradiag.samsung.model.OisHallCheckReport
import com.cameradiag.samsung.model.OisShakeReport
import com.cameradiag.samsung.model.PowerRailHammerReport
import com.cameradiag.samsung.model.SensorDefectMapReport
import com.cameradiag.samsung.model.ThermalBurstMetrics
import com.cameradiag.samsung.model.VcmSweepMetrics
import com.cameradiag.samsung.model.ZoneSharpnessReport
import com.cameradiag.samsung.utils.FrameLabMetrics
import com.cameradiag.samsung.utils.GyroMeasurement
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AppDiagState {
    var cameras: List<CameraDescriptor> = emptyList()
    var selectedLensIndex: Int = 0
    val perLensChecks = mutableMapOf<String, MutableList<HardwareCheckItem>>()
    val perLensSweepResults = mutableMapOf<String, CameraTestResult>()
    val crossSwitchSteps = mutableListOf<CrossSwitchStep>()
    val systemLogs = mutableListOf<String>()
    var lastFrameMetrics: FrameLabMetrics? = null
    var lastGyroDriftDegSec: Float? = null
    var lastGyroMeasurement: GyroMeasurement? = null
    var lastVcmMetrics: VcmSweepMetrics? = null
    var lastAfStability: AfStabilityReport? = null
    var lastOisShake: OisShakeReport? = null
    var lastOisHall: OisHallCheckReport? = null
    var lastLensShading: LensShadingReport? = null
    var lastPowerRailHammer: PowerRailHammerReport? = null
    var lastZoneSharpness: ZoneSharpnessReport? = null
    var lastSensorMap: SensorDefectMapReport? = null
    var lastFlashSync: FlashSyncReport? = null
    var lastThermalBurst: ThermalBurstMetrics? = null
    var lastTempC: Float? = null
    var deepSuiteReport: DeepSuiteReport? = null
    var isBusy: Boolean = false

    fun currentLens(): CameraDescriptor? = cameras.getOrNull(selectedLensIndex)

    fun appendLog(tag: String, message: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        systemLogs.add("[$ts] $tag  $message")
        if (systemLogs.size > 80) systemLogs.removeAt(0)
    }

    fun createDefaultChecks(): MutableList<HardwareCheckItem> = mutableListOf(
        HardwareCheckItem(CheckType.SENSOR_CONNECTION, "Kết nối cảm biến & Luồng hình", "Chưa kiểm tra kết nối Camera2", CheckStatus.PENDING),
        HardwareCheckItem(CheckType.DEAD_PIXEL, "Điểm ảnh chết / Điểm kẹt", "Quét khung hình thực tế tìm pixel lỗi", CheckStatus.PENDING),
        HardwareCheckItem(CheckType.AUTOFOCUS, "Lấy nét tự động (AF)", "Kiểm tra khóa nét & motor VCM", CheckStatus.PENDING),
        HardwareCheckItem(CheckType.OIS_GYRO, "Chống rung OIS & Gyroscope", "Đo độ ổn định con quay hồi chuyển", CheckStatus.PENDING),
        HardwareCheckItem(CheckType.FLASH_LED, "Đèn Flash LED", "Kiểm tra bật/tắt đồng bộ Flash", CheckStatus.PENDING),
        HardwareCheckItem(CheckType.LENS_CLARITY_AWB, "Độ trong thấu kính & AWB", "Đo độ nét, độ sáng, banding & cân bằng trắng", CheckStatus.PENDING)
    )
}

object UiHelpers {

    fun shortPillLabel(cam: CameraDescriptor): String {
        return when {
            cam.lensCategory == LensCategory.MAIN_WIDE -> "1x Chính"
            cam.lensCategory == LensCategory.ULTRA_WIDE -> "${cam.zoomLabel ?: "0.6x"} Siêu rộng"
            cam.lensCategory == LensCategory.TELEPHOTO -> "${cam.zoomLabel ?: "3x"} Tele"
            cam.lensCategory == LensCategory.FRONT -> when {
                cam.displayLabel.contains("Cụm Auto") -> "Trước Auto"
                cam.displayLabel.contains("Góc rộng") -> String.format(Locale.US, "Trước Rộng %.0fMP", cam.nativeMegapixels)
                cam.displayLabel.contains("Crop") -> String.format(Locale.US, "Trước Chuẩn %.1fMP", cam.megapixels)
                cam.displayLabel.contains("Đo sâu") -> "Trước Đo sâu"
                cam.displayLabel.contains("Góc hẹp") -> "Trước Hẹp"
                cam.displayLabel.contains("Phụ") -> "Trước Phụ #${cam.cameraId}"
                else -> "Trước (Chính)"
            }
            cam.lensCategory == LensCategory.LOGICAL_GROUP -> "Cụm Auto"
            else -> cam.displayLabel
        }
    }

    fun setStatusBadgeColors(context: Context, tv: TextView, status: CheckStatus) {
        val (bgRes, textRes) = when (status) {
            CheckStatus.PASS -> R.color.status_pass_bg to R.color.status_pass_text
            CheckStatus.WARNING -> R.color.status_warn_bg to R.color.status_warn_text
            CheckStatus.FAIL -> R.color.status_fail_bg to R.color.status_fail_text
            CheckStatus.RUNNING -> R.color.status_run_bg to R.color.status_run_text
            CheckStatus.PENDING, CheckStatus.UNSUPPORTED -> R.color.status_idle_bg to R.color.status_idle_text
        }
        val bg = tv.background
        if (bg is GradientDrawable) {
            bg.setColor(ContextCompat.getColor(context, bgRes))
        } else {
            tv.setBackgroundColor(ContextCompat.getColor(context, bgRes))
        }
        tv.setTextColor(ContextCompat.getColor(context, textRes))
    }

    fun applyPreviewAspectRatio(
        descriptor: CameraDescriptor,
        container: FrameLayout,
        textureView: TextureView,
        surfaceTexture: SurfaceTexture?
    ) {
        val cw = container.width
        val ch = container.height
        if (cw <= 0 || ch <= 0) return

        surfaceTexture?.setDefaultBufferSize(descriptor.previewWidth, descriptor.previewHeight)
        val isRotated = descriptor.sensorOrientation % 180 == 90
        val imgW = if (isRotated) descriptor.previewHeight else descriptor.previewWidth
        val imgH = if (isRotated) descriptor.previewWidth else descriptor.previewHeight

        val scale = minOf(cw.toFloat() / imgW, ch.toFloat() / imgH)
        val lp = textureView.layoutParams as FrameLayout.LayoutParams
        val targetW = (imgW * scale).toInt().coerceAtLeast(1)
        val targetH = (imgH * scale).toInt().coerceAtLeast(1)
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            textureView.layoutParams = lp
        }
    }

    fun showCapturedPhotoDialog(
        context: Context,
        msg: String,
        bmp: Bitmap,
        metrics: FrameLabMetrics,
        verification: ManualVerificationResult?
    ) {
        val dialogBinding = DialogPhotoPreviewBinding.inflate(LayoutInflater.from(context))
        dialogBinding.ivCapturedPhoto.setImageBitmap(bmp)

        val verdict = when {
            metrics.avgBrightness < 8 && metrics.maxBrightness < 20 ->
                "Cảnh báo: Khung hình đen (Sáng ${metrics.avgBrightness}/255)"
            metrics.channelCollapse != null ->
                "Cảnh báo: ${metrics.channelCollapse}"
            metrics.rowBandingScore > 18f ->
                "Cảnh báo: Nhiễu sọc ngang MIPI (Banding=${String.format(Locale.US, "%.1f", metrics.rowBandingScore)})"
            metrics.sharpnessScore < 6 ->
                "Cảnh báo: Ảnh mờ/thiếu nét (Điểm nét ${metrics.sharpnessScore})"
            else ->
                "Ảnh chụp rõ nét, ánh sáng & màu sắc đạt chuẩn"
        }
        dialogBinding.tvPhotoVerdict.text = verdict
        dialogBinding.tvPhotoVerdict.setTextColor(
            ContextCompat.getColor(
                context,
                if (verdict.startsWith("Cảnh báo")) R.color.status_warn_text else R.color.status_pass_text
            )
        )
        dialogBinding.tvPhotoMetrics.text = buildString {
            appendLine(msg)
            append(
                String.format(
                    Locale.US,
                    "Sáng: %d/255 | Nét: %d | Banding: %.1f | Điểm chết: %d | AWB: %s",
                    metrics.avgBrightness,
                    metrics.sharpnessScore,
                    metrics.rowBandingScore,
                    metrics.deadOrHotPixels,
                    metrics.dominantCast
                )
            )
            if (verification != null) {
                appendLine()
                append(verification.message)
            }
        }

        MaterialAlertDialogBuilder(context)
            .setTitle("Kết quả phân tích ảnh chụp thực tế")
            .setView(dialogBinding.root)
            .setPositiveButton("Đóng", null)
            .show()
    }

    fun createFacingSectionHeader(context: Context, facingLabel: String, count: Int): TextView {
        val dp = context.resources.displayMetrics.density
        val title = when (facingLabel) {
            "Sau" -> "CỤM CAMERA SAU ($count ống kính)"
            "Trước" -> "CỤM CAMERA TRƯỚC ($count chế độ / ống kính)"
            else -> "CAMERA KHÁC ($count)"
        }
        return TextView(context).apply {
            text = title
            textSize = 11f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(context, R.color.brand_primary_dark))
            setPadding((2 * dp).toInt(), (8 * dp).toInt(), 0, (4 * dp).toInt())
        }
    }
}
