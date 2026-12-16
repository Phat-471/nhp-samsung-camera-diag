package com.cameradiag.samsung.camera

import com.cameradiag.samsung.model.LensCategory
import java.util.Locale
import kotlin.math.atan
import kotlin.math.hypot
import kotlin.math.roundToInt

object CameraClassifier {

    private const val FULL_FRAME_DIAGONAL_MM = 43.2666f
    private const val REFERENCE_MAIN_EQ_MM = 24.0f
    private const val OPTICAL_FORMAT_REF_MM = 16.0f

    fun calculateEquivalentFocalMm(
        focalLengthMm: Float?,
        sensorWidthMm: Float?,
        sensorHeightMm: Float?
    ): Float? {
        if (focalLengthMm == null || focalLengthMm <= 0f) return null
        if (sensorWidthMm == null || sensorHeightMm == null) return null
        if (sensorWidthMm <= 0f || sensorHeightMm <= 0f) return null

        val sensorDiag = hypot(sensorWidthMm.toDouble(), sensorHeightMm.toDouble()).toFloat()
        if (sensorDiag <= 0f) return null
        return focalLengthMm * (FULL_FRAME_DIAGONAL_MM / sensorDiag)
    }

    fun calculateFovDegrees(
        focalLengthMm: Float?,
        sensorWidthMm: Float?,
        sensorHeightMm: Float?
    ): Float? {
        if (focalLengthMm == null || focalLengthMm <= 0f) return null
        if (sensorWidthMm == null || sensorHeightMm == null) return null
        if (sensorWidthMm <= 0f || sensorHeightMm <= 0f) return null
        val diag = hypot(sensorWidthMm.toDouble(), sensorHeightMm.toDouble())
        val rad = 2.0 * atan(diag / (2.0 * focalLengthMm))
        return Math.toDegrees(rad).toFloat()
    }

    fun calculatePixelPitchUm(sensorWidthMm: Float?, pixelArrayWidth: Int): Float? {
        if (sensorWidthMm == null || sensorWidthMm <= 0f || pixelArrayWidth <= 0) return null
        return (sensorWidthMm * 1000f) / pixelArrayWidth
    }

    fun calculateOpticalFormat(sensorWidthMm: Float?, sensorHeightMm: Float?): String? {
        if (sensorWidthMm == null || sensorHeightMm == null) return null
        if (sensorWidthMm <= 0f || sensorHeightMm <= 0f) return null
        val diag = hypot(sensorWidthMm.toDouble(), sensorHeightMm.toDouble()).toFloat()
        if (diag <= 0f) return null
        val denom = OPTICAL_FORMAT_REF_MM / diag
        return String.format(Locale.US, "1/%.2f\"", denom)
    }

    fun formatMinFocusDistance(diopters: Float?): String {
        if (diopters == null || diopters <= 0f) return "Fixed (∞)"
        val cm = 100f / diopters
        return if (cm >= 100f) {
            String.format(Locale.US, "~%.1fm", cm / 100f)
        } else {
            String.format(Locale.US, "~%.0fcm", cm)
        }
    }

    fun calculateZoomLabel(
        category: LensCategory,
        equivalentFocalMm: Float?
    ): String? {
        if (equivalentFocalMm == null) return null
        if (category == LensCategory.FRONT || category == LensCategory.LOGICAL_GROUP) return null

        val ratio = equivalentFocalMm / REFERENCE_MAIN_EQ_MM
        return when {
            ratio < 0.85f -> {
                val rounded = (ratio * 10f).roundToInt() / 10f
                "${rounded}x"
            }
            ratio <= 1.25f -> "1x"
            ratio in 1.85f..2.15f -> "2x"
            ratio in 2.45f..3.25f -> "3x"
            ratio in 4.45f..5.35f -> "5x"
            ratio in 9.2f..10.8f -> "10x"
            else -> {
                val rounded = (ratio * 10f).roundToInt() / 10f
                if (rounded % 1.0f == 0f) "${rounded.toInt()}x" else "${rounded}x"
            }
        }
    }

    fun calculateTargetZoomRatio(
        category: LensCategory,
        equivalentFocalMm: Float?
    ): Float {
        if (equivalentFocalMm == null || equivalentFocalMm <= 0f) return 1.0f
        return when (category) {
            LensCategory.ULTRA_WIDE -> 0.6f
            LensCategory.MAIN_WIDE -> 1.0f
            LensCategory.TELEPHOTO -> {
                val ratio = equivalentFocalMm / REFERENCE_MAIN_EQ_MM
                when {
                    ratio in 2.45f..3.25f -> 3.0f
                    ratio in 4.45f..5.35f -> 5.0f
                    ratio in 9.2f..10.8f -> 10.0f
                    else -> ((ratio * 10f).roundToInt() / 10f).coerceAtLeast(1.5f)
                }
            }
            else -> 1.0f
        }
    }

    fun classifyLens(
        facing: Int,
        isLogicalMultiCamera: Boolean,
        equivalentFocalMm: Float?,
        megapixels: Float,
        isPhysicalSubCamera: Boolean
    ): LensCategory {
        if (facing == 0) return LensCategory.FRONT
        if (facing == 2) return LensCategory.EXTERNAL
        if (isLogicalMultiCamera && !isPhysicalSubCamera) return LensCategory.LOGICAL_GROUP
        if (equivalentFocalMm != null) {
            return when {
                equivalentFocalMm < 19.5f -> LensCategory.ULTRA_WIDE
                equivalentFocalMm <= 36.0f -> {
                    if (megapixels in 0.1f..5.5f && isPhysicalSubCamera) {
                        LensCategory.MACRO_OR_AUX
                    } else {
                        LensCategory.MAIN_WIDE
                    }
                }
                else -> LensCategory.TELEPHOTO
            }
        }
        return if (megapixels in 0.1f..5.5f) LensCategory.MACRO_OR_AUX else LensCategory.UNKNOWN
    }

    fun buildLabels(
        cameraId: String,
        facingLabel: String,
        category: LensCategory,
        zoomLabel: String?,
        isPhysicalSubCamera: Boolean,
        parentId: String?,
        alsoInLogicalId: String?
    ): Pair<String, String> {
        val zoomPart = zoomLabel?.let { " ($it)" } ?: ""
        val title = when (category) {
            LensCategory.LOGICAL_GROUP -> "Camera $facingLabel • Cụm Auto"
            LensCategory.FRONT -> "Camera Trước"
            else -> "Camera $facingLabel • ${category.labelVi}$zoomPart"
        }

        val sub = when {
            isPhysicalSubCamera && parentId != null -> "ID vật lý #$cameraId (bên trong cụm #$parentId)"
            alsoInLogicalId != null -> "ID độc lập #$cameraId (thuộc cụm #$alsoInLogicalId)"
            category == LensCategory.LOGICAL_GROUP -> "ID logical #$cameraId (tự chuyển ống kính)"
            else -> "Camera ID #$cameraId"
        }
        return Pair(title, sub)
    }
}
