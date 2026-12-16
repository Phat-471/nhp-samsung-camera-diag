package com.cameradiag.samsung.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import com.cameradiag.samsung.model.CameraDescriptor
import com.cameradiag.samsung.model.LensCategory
import com.cameradiag.samsung.utils.TelemetryFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class CameraInventory(context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val availabilityMap = ConcurrentHashMap<String, Boolean>()
    private var availabilityCallback: CameraManager.AvailabilityCallback? = null

    fun startAvailabilityMonitor(onEvent: (cameraId: String, available: Boolean, message: String) -> Unit) {
        stopAvailabilityMonitor()
        val callback = object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(cameraId: String) {
                availabilityMap[cameraId] = true
                onEvent(cameraId, true, "ID #$cameraId khả dụng")
            }

            override fun onCameraUnavailable(cameraId: String) {
                availabilityMap[cameraId] = false
                onEvent(cameraId, false, "ID #$cameraId đang bận / ngắt kết nối")
            }

            override fun onPhysicalCameraAvailable(cameraId: String, physicalCameraId: String) {
                availabilityMap["$cameraId:$physicalCameraId"] = true
                availabilityMap[physicalCameraId] = true
                onEvent(
                    "$cameraId:$physicalCameraId",
                    true,
                    "Ống kính #$physicalCameraId (cụm #$cameraId) khả dụng"
                )
            }

            override fun onPhysicalCameraUnavailable(cameraId: String, physicalCameraId: String) {
                availabilityMap["$cameraId:$physicalCameraId"] = false
                availabilityMap[physicalCameraId] = false
                onEvent(
                    "$cameraId:$physicalCameraId",
                    false,
                    "Ống kính #$physicalCameraId (cụm #$cameraId) ngắt / bận"
                )
            }
        }
        availabilityCallback = callback
        cameraManager.registerAvailabilityCallback(callback, Handler(Looper.getMainLooper()))
    }

    fun stopAvailabilityMonitor() {
        availabilityCallback?.let {
            try {
                cameraManager.unregisterAvailabilityCallback(it)
            } catch (e: Exception) {
                Log.w(TAG, "Error unregistering availability callback", e)
            }
        }
        availabilityCallback = null
    }

    fun loadAllCameras(): Pair<List<CameraDescriptor>, String?> {
        val topIds = try {
            cameraManager.cameraIdList.toList()
        } catch (e: CameraAccessException) {
            val mapped = CameraErrorMapper.fromAccessException(e.reason, e.message)
            return Pair(emptyList(), "${mapped.code}: ${mapped.title}")
        } catch (e: Exception) {
            return Pair(emptyList(), "Lỗi đọc danh sách camera: ${e.message}")
        }

        val topSet = topIds.toSet()
        val physicalParentLookup = mutableMapOf<String, String>()
        val result = mutableListOf<CameraDescriptor>()

        val topDescriptors = mutableListOf<CameraDescriptor>()
        for (id in topIds) {
            val desc = inspectCamera(id, physicalParentId = null, alsoInLogicalId = null) ?: continue
            topDescriptors.add(desc)
            for (physId in desc.physicalSubIds) {
                physicalParentLookup.putIfAbsent(physId, id)
            }
        }

        for (raw in topDescriptors) {
            val parentLogical = if (!raw.isLogicalMultiCamera) physicalParentLookup[raw.cameraId] else null
            val rebuilt = inspectCamera(
                cameraId = raw.cameraId,
                physicalParentId = null,
                alsoInLogicalId = parentLogical
            )
            if (rebuilt != null) {
                result.add(rebuilt)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            for (parent in topDescriptors) {
                for (physId in parent.physicalSubIds) {
                    if (physId !in topSet) {
                        val physDesc = inspectCamera(
                            cameraId = physId,
                            physicalParentId = parent.cameraId,
                            alsoInLogicalId = null
                        )
                        if (physDesc != null) {
                            result.add(physDesc)
                        }
                    }
                }
            }
        }

        val finalized = refineFrontCameraLabels(result)

        val sorted = finalized.sortedWith(
            compareBy<CameraDescriptor>(
                { facingOrder(it.facingLabel) },
                { it.lensCategory == LensCategory.LOGICAL_GROUP },
                { it.equivalentFocalMm ?: 999f },
                { -it.pixelArrayWidth },
                { it.cameraId }
            )
        )
        return Pair(sorted, null)
    }

    private fun inspectCamera(
        cameraId: String,
        physicalParentId: String?,
        alsoInLogicalId: String?
    ): CameraDescriptor? {
        return try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
            val facingLabel = when (facing) {
                CameraCharacteristics.LENS_FACING_FRONT -> "Trước"
                CameraCharacteristics.LENS_FACING_EXTERNAL -> "Ngoài"
                else -> "Sau"
            }

            val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val isLogicalMulti = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            } else {
                false
            }

            val physicalSubIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && physicalParentId == null) {
                chars.physicalCameraIds.sorted()
            } else {
                emptyList()
            }

            val focalMm = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val physicalSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val sensorW = physicalSize?.width
            val sensorH = physicalSize?.height
            val eqFocalMm = CameraClassifier.calculateEquivalentFocalMm(focalMm, sensorW, sensorH)
            val fovDeg = CameraClassifier.calculateFovDegrees(focalMm, sensorW, sensorH)
            val opticalFormat = CameraClassifier.calculateOpticalFormat(sensorW, sensorH)

            val pixelArray = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val pxW = pixelArray?.width ?: 0
            val pxH = pixelArray?.height ?: 0
            val mp = (pxW.toLong() * pxH.toLong()) / 1_000_000f
            val pixelPitchUm = CameraClassifier.calculatePixelPitchUm(sensorW, pxW)

            // Read true native maximum resolution (e.g., 50MP / 200MP on Samsung Quad/Tetra-Bayer sensors)
            val (nativeW, nativeH) = readNativeMaxSensorSize(chars, pxW, pxH)
            val nativeMp = (nativeW.toLong() * nativeH.toLong()) / 1_000_000f
            val nativePitchUm = CameraClassifier.calculatePixelPitchUm(sensorW, nativeW)

            val aperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()
            val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
            val hasAf = (minFocusDist ?: 0f) > 0f
            val minFocusLabel = CameraClassifier.formatMinFocusDistance(minFocusDist)

            val calInt = chars.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)
            val focusCal = when (calInt) {
                CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "Calibrated"
                CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "Approximate"
                else -> "Uncalibrated"
            }

            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val minIso = isoRange?.lower ?: 50
            val maxIso = isoRange?.upper ?: 3200
            val isoRangeStr = if (isoRange != null) "ISO $minIso–$maxIso" else "Auto"

            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val minExpNs = expRange?.lower ?: 100_000L
            val maxExpNs = expRange?.upper ?: 1_000_000_000L
            val expRangeStr = if (expRange != null) {
                "${TelemetryFormatter.formatExposureNs(minExpNs)} – ${TelemetryFormatter.formatExposureNs(maxExpNs)}"
            } else {
                "Auto"
            }
            val supportsManualSensor = capabilities.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
            )

            val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val maxJpeg = streamMap?.getOutputSizes(ImageFormat.JPEG)
                ?.maxByOrNull { it.width.toLong() * it.height.toLong() }
            val maxJpegLabel = if (nativeW > pxW && nativeH > pxH) {
                String.format(Locale.US, "%d×%d (%.0fMP)", nativeW, nativeH, nativeMp)
            } else if (maxJpeg != null) {
                val jmp = (maxJpeg.width.toLong() * maxJpeg.height.toLong()) / 1_000_000f
                String.format(Locale.US, "%d×%d (%.1fMP)", maxJpeg.width, maxJpeg.height, jmp)
            } else {
                "N/A"
            }

            val (maxFps, maxVideoSummary) = readVideoAndFpsCapabilities(chars, streamMap)

            val capList = buildList {
                if (capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)) add("RAW")
                if (supportsManualSensor) add("Manual")
                if (capabilities.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)) add("Burst")
                if (isLogicalMulti) add("Logical(${physicalSubIds.joinToString(",")})")
            }
            val capsSummary = if (capList.isNotEmpty()) capList.joinToString(" • ") else "Standard"

            val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val hwLevelInt = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            val hwLevel = when (hwLevelInt) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                else -> "UNKNOWN"
            }

            val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            val hasOis = oisModes?.any { it == CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON } == true
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val previewSize = choosePreviewSize(chars)
            val yuvSize = chooseYuvSize(chars)
            val rawMetadata = readRawMetadataSummary(chars, streamMap, physicalSubIds)

            val category = CameraClassifier.classifyLens(
                facing = facing,
                isLogicalMultiCamera = isLogicalMulti,
                equivalentFocalMm = eqFocalMm,
                megapixels = nativeMp,
                isPhysicalSubCamera = physicalParentId != null
            )

            val zoomLabel = CameraClassifier.calculateZoomLabel(category, eqFocalMm)
            val targetZoomRatio = CameraClassifier.calculateTargetZoomRatio(category, eqFocalMm)
            val (title, sub) = CameraClassifier.buildLabels(
                cameraId = cameraId,
                facingLabel = facingLabel,
                category = category,
                zoomLabel = zoomLabel,
                isPhysicalSubCamera = physicalParentId != null,
                parentId = physicalParentId,
                alsoInLogicalId = alsoInLogicalId
            )

            val key = if (physicalParentId != null) "$physicalParentId:$cameraId" else cameraId
            val available = availabilityMap[key] ?: availabilityMap[cameraId] ?: true

            CameraDescriptor(
                cameraId = cameraId,
                physicalParentId = physicalParentId,
                isLogicalMultiCamera = isLogicalMulti,
                physicalSubIds = physicalSubIds,
                facingLabel = facingLabel,
                lensCategory = category,
                displayLabel = title,
                subLabel = sub,
                focalLengthMm = focalMm,
                equivalentFocalMm = eqFocalMm,
                fovDegrees = fovDeg,
                zoomLabel = zoomLabel,
                targetZoomRatio = targetZoomRatio,
                sensorWidthMm = sensorW,
                sensorHeightMm = sensorH,
                opticalFormatLabel = opticalFormat,
                pixelPitchUm = pixelPitchUm,
                pixelArrayWidth = pxW,
                pixelArrayHeight = pxH,
                megapixels = mp,
                nativeWidth = nativeW,
                nativeHeight = nativeH,
                nativeMegapixels = nativeMp,
                nativePixelPitchUm = nativePitchUm,
                maxVideoSummary = maxVideoSummary,
                aperture = aperture,
                hasAutoFocus = hasAf,
                minFocusDistanceLabel = minFocusLabel,
                focusCalibration = focusCal,
                isoRangeLabel = isoRangeStr,
                exposureRangeLabel = expRangeStr,
                minIso = minIso,
                maxIso = maxIso,
                minExposureNs = minExpNs,
                maxExposureNs = maxExpNs,
                minFocusDistanceDiopters = minFocusDist ?: 0f,
                supportsManualSensor = supportsManualSensor,
                maxJpegSizeLabel = maxJpegLabel,
                maxFps = maxFps,
                capabilitiesSummary = capsSummary,
                sensorOrientation = orientation,
                previewWidth = previewSize.width,
                previewHeight = previewSize.height,
                yuvWidth = yuvSize.width,
                yuvHeight = yuvSize.height,
                hardwareLevel = hwLevel,
                hasOis = hasOis,
                hasFlash = hasFlash,
                rawMetadataSummary = rawMetadata,
                isAvailableNow = available
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to inspect camera $cameraId", e)
            null
        }
    }

    private fun readNativeMaxSensorSize(
        chars: CameraCharacteristics,
        binnedW: Int,
        binnedH: Int
    ): Pair<Int, Int> {
        var bestW = binnedW
        var bestH = binnedH
        var bestArea = binnedW.toLong() * binnedH.toLong()
        val sensorAspect = if (binnedH > 0) binnedW.toFloat() / binnedH.toFloat() else 4f / 3f

        fun consider(w: Int, h: Int) {
            if (w in 100..25000 && h in 100..25000) {
                // Reject 16:9 video modes (like 8K 7680x4320 = 33MP); native CMOS arrays match the 4:3 sensor aspect
                val aspect = w.toFloat() / h.toFloat()
                if (abs(aspect - sensorAspect) > 0.08f) return
                val area = w.toLong() * h.toLong()
                if (area > bestArea) {
                    bestArea = area
                    bestW = w
                    bestH = h
                }
            }
        }

        // 1. Standard Android 12+ Maximum Resolution API
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)?.let {
                    consider(it.width, it.height)
                }
                chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                    ?.getOutputSizes(ImageFormat.JPEG)
                    ?.forEach { consider(it.width, it.height) }
            } catch (_: Exception) {}
        }

        // 2. Samsung vendor high-res raw stream key (only true sensor-aspect raw/remosaic sizes, never preview 8K)
        val samsungKeys = listOf(
            "samsung.android.scaler.availableHighresRawStreamConfigurations",
            "samsung.android.scaler.availablePictureStreamConfigurations"
        )
        for (keyName in samsungKeys) {
            try {
                val key = CameraCharacteristics.Key(keyName, IntArray::class.java)
                val arr = chars.get(key) ?: continue
                var i = 0
                while (i + 3 < arr.size) {
                    val w = arr[i + 1]
                    val h = arr[i + 2]
                    val isInput = arr[i + 3]
                    if (isInput == 0) {
                        consider(w, h)
                    }
                    i += 4
                }
            } catch (_: Exception) {}
        }

        return Pair(bestW, bestH)
    }

    private fun readVideoAndFpsCapabilities(
        chars: CameraCharacteristics,
        streamMap: StreamConfigurationMap?
    ): Pair<Int, String> {
        var maxFps = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.maxOfOrNull { it.upper } ?: 30
        var has8k = false
        var max4kFps = 0
        var max1080Fps = 0

        // Standard video sizes
        try {
            streamMap?.getOutputSizes(MediaRecorder::class.java)?.forEach { s ->
                if (s.width >= 7680 || s.height >= 4320) has8k = true
                if (s.width >= 3840 && max4kFps == 0) max4kFps = maxFps.coerceAtMost(60)
            }
        } catch (_: Exception) {}

        // Standard Android High-Speed video configurations (120fps / 240fps)
        try {
            streamMap?.highSpeedVideoSizes?.forEach { size ->
                val ranges = streamMap.getHighSpeedVideoFpsRangesFor(size)
                val top = ranges?.maxOfOrNull { it.upper } ?: 0
                if (top > maxFps) maxFps = top
                if (size.width >= 3840 && top > max4kFps) max4kFps = top
                if (size.width >= 1920 && top > max1080Fps) max1080Fps = top
            }
        } catch (_: Exception) {}

        // Samsung vendor preview/high-speed keys (8K@30, 4K@120, FHD@240)
        try {
            val previewKey = CameraCharacteristics.Key(
                "samsung.android.scaler.availablePreviewStreamConfigurations",
                IntArray::class.java
            )
            val arr = chars.get(previewKey)
            if (arr != null) {
                var i = 0
                while (i + 3 < arr.size) {
                    if (arr[i + 3] == 0) {
                        if (arr[i + 1] >= 7680 && arr[i + 2] >= 4320) has8k = true
                        if (arr[i + 1] >= 3840 && arr[i + 2] >= 2160 && max4kFps == 0) {
                            max4kFps = maxFps.coerceAtMost(60)
                        }
                    }
                    i += 4
                }
            }
        } catch (_: Exception) {}

        try {
            val hsKey = CameraCharacteristics.Key(
                "samsung.android.scaler.availableHighSpeedVideoConfigurations",
                IntArray::class.java
            )
            val hsArr = chars.get(hsKey)
            if (hsArr != null) {
                var i = 0
                while (i + 4 < hsArr.size) {
                    val w = hsArr[i]
                    val fps = hsArr[i + 3]
                    if (fps in 60..960) {
                        if (fps > maxFps) maxFps = fps
                        if (w >= 3840 && fps > max4kFps) max4kFps = fps
                        if (w >= 1920 && fps > max1080Fps) max1080Fps = fps
                    }
                    i += 5
                }
            }
        } catch (_: Exception) {}

        val parts = buildList {
            if (has8k) add("8K@30")
            if (max4kFps > 0) add("4K@$max4kFps")
            if (max1080Fps > 60) add("FHD@$max1080Fps")
        }
        val summary = if (parts.isNotEmpty()) parts.joinToString(" • ") else "FHD/4K @ ${maxFps}fps"
        return Pair(maxFps, summary)
    }

    private fun choosePreviewSize(chars: CameraCharacteristics): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: return Size(1280, 960)
        val candidates = sizes.filter { it.width in 640..1920 && it.height >= 480 }
        val fourByThree = candidates.filter {
            val ratio = it.width.toFloat() / it.height.toFloat()
            abs(ratio - (4f / 3f)) < 0.08f
        }
        val pool = if (fourByThree.isNotEmpty()) fourByThree else candidates
        return pool.minByOrNull { abs(it.width - 1280) } ?: sizes.firstOrNull() ?: Size(1280, 960)
    }

    private fun chooseYuvSize(chars: CameraCharacteristics): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: return Size(640, 480)
        sizes.firstOrNull { it.width == 640 && it.height == 480 }?.let { return it }
        val fourByThree = sizes.filter {
            it.width in 320..1280 && abs((it.width.toFloat() / it.height.toFloat()) - (4f / 3f)) < 0.08f
        }
        return fourByThree.minByOrNull { abs(it.width - 640) }
            ?: sizes.minByOrNull { abs(it.width - 640) }
            ?: Size(640, 480)
    }

    private fun readRawMetadataSummary(
        chars: CameraCharacteristics,
        streamMap: StreamConfigurationMap?,
        physicalSubIds: List<String>
    ): String {
        val cfa = when (chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO -> "MONO"
            else -> "N/A"
        }
        val whiteLevel = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)?.toString() ?: "N/A"
        val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let {
                String.format(Locale.US, "%.2fx–%.1fx", it.lower, it.upper)
            } ?: "N/A"
        } else {
            "API<30"
        }
        val syncType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            when (chars.get(CameraCharacteristics.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE)) {
                CameraCharacteristics.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_APPROXIMATE -> "APPROXIMATE"
                CameraCharacteristics.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_CALIBRATED -> "CALIBRATED"
                else -> "N/A"
            }
        } else {
            "N/A"
        }
        val oisDataModes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES)?.joinToString(",") ?: "N/A"
        } else {
            "N/A"
        }
        val formatsSupported = streamMap?.outputFormats?.map { fmt ->
            when (fmt) {
                ImageFormat.YUV_420_888 -> "YUV420"
                ImageFormat.JPEG -> "JPEG"
                ImageFormat.RAW_SENSOR -> "RAW10/16"
                ImageFormat.PRIVATE -> "PRIV"
                else -> "FMT#$fmt"
            }
        }?.distinct()?.joinToString(", ") ?: "N/A"

        val masterPhys = try {
            val k = CameraCharacteristics.Key("samsung.android.logicalMultiCamera.masterPhysicalId", ByteArray::class.java)
            chars.get(k)?.let { String(it).trim('\u0000') }?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }

        return buildString {
            appendLine("CFA Bayer: $cfa | WhiteLevel: $whiteLevel")
            appendLine("ZoomRange: $zoomRange | SyncType: $syncType${masterPhys?.let { " | MasterPhys: #$it" } ?: ""}")
            appendLine("OIS DataModes: $oisDataModes | SubIDs: ${if (physicalSubIds.isEmpty()) "None" else physicalSubIds.joinToString(",")}")
            append("OutputFormats: $formatsSupported")
        }
    }

    private fun facingOrder(facingLabel: String): Int = when (facingLabel) {
        "Sau" -> 0
        "Trước" -> 1
        else -> 2
    }

    companion object {
        private const val TAG = "CameraInventory"

        fun refineFrontCameraLabels(cameras: List<CameraDescriptor>): List<CameraDescriptor> {
            val frontCams = cameras.filter { it.lensCategory == LensCategory.FRONT }
            if (frontCams.isEmpty()) return cameras

            val primaryFront = frontCams
                .filter { !it.isLogicalMultiCamera }
                .maxByOrNull { it.pixelArrayWidth.toLong() * it.pixelArrayHeight.toLong() }
                ?: frontCams.first()
            val primaryArea = primaryFront.pixelArrayWidth.toLong() * primaryFront.pixelArrayHeight.toLong()
            val minFrontFocal = frontCams.mapNotNull { it.equivalentFocalMm ?: it.focalLengthMm }.minOrNull()

            return cameras.map { cam ->
                if (cam.lensCategory != LensCategory.FRONT) {
                    cam
                } else if (frontCams.size == 1) {
                    cam.copy(displayLabel = "Camera Trước (Chính)")
                } else {
                    val camArea = cam.pixelArrayWidth.toLong() * cam.pixelArrayHeight.toLong()
                    val camFocal = cam.equivalentFocalMm ?: cam.focalLengthMm
                    val tag = when {
                        cam.isLogicalMultiCamera -> "Camera Trước • Cụm Auto"
                        cam.nativeMegapixels in 0.1f..5.5f -> "Camera Trước • Phụ / Đo sâu"
                        cam.uniqueKey == primaryFront.uniqueKey -> "Camera Trước • Góc rộng (Chính)"
                        primaryArea > 0L && camArea < (primaryArea * 0.92).toLong() ->
                            String.format(Locale.US, "Camera Trước • Góc chuẩn Crop (%.1fMP)", cam.megapixels)
                        camFocal != null && minFrontFocal != null && camFocal > minFrontFocal + 4f ->
                            "Camera Trước • Góc hẹp / Chân dung"
                        else -> "Camera Trước • Phụ (#${cam.cameraId})"
                    }
                    cam.copy(displayLabel = tag)
                }
            }
        }
    }
}
