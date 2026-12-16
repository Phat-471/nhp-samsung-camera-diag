package com.cameradiag.samsung.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.TextureView
import com.cameradiag.samsung.model.AfStabilityReport
import com.cameradiag.samsung.model.CameraDescriptor
import com.cameradiag.samsung.model.FaultDomain
import com.cameradiag.samsung.model.FlashSyncReport
import com.cameradiag.samsung.model.LensShadingReport
import com.cameradiag.samsung.model.ManualProParams
import com.cameradiag.samsung.model.ManualVerificationResult
import com.cameradiag.samsung.model.OisHallCheckReport
import com.cameradiag.samsung.model.OisShakeReport
import com.cameradiag.samsung.model.VcmFocusPoint
import com.cameradiag.samsung.model.VcmSweepMetrics
import com.cameradiag.samsung.utils.FrameDiagnosticAnalyzer
import com.cameradiag.samsung.utils.FrameLabMetrics
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

data class LiveTelemetry(
    val fps: Int,
    val totalFrames: Int,
    val firstFrameMs: Long,
    val iso: Int?,
    val exposureNs: Long?,
    val afState: Int?,
    val focusDistance: Float?,
    val lensState: Int?,
    val oisActive: Boolean?,
    val activePhysicalId: String?,
    val routeMode: String
)

class LiveCameraController(context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var callbackThread: HandlerThread? = null
    private var callbackHandler: Handler? = null

    private var liveDevice: CameraDevice? = null
    private var liveSession: CameraCaptureSession? = null
    private var livePreviewSurface: Surface? = null
    private var livePreviewTextureView: TextureView? = null
    private var liveJpegReader: ImageReader? = null
    private var liveDescriptor: CameraDescriptor? = null

    private val liveActive = AtomicBoolean(false)
    private var liveTorchOn = false
    private var liveUseZoomRatioFallback = false
    private var liveRouteMode = "Direct"
    private var liveManualParams = ManualProParams(isManualMode = false)
    private var liveFpsRunnable: Runnable? = null
    private var liveCaptureCallback: CameraCaptureSession.CaptureCallback? = null

    private val latestIsoRef = AtomicReference<Int?>(null)
    private val latestExpRef = AtomicReference<Long?>(null)
    private val latestAfStateRef = AtomicReference<Int?>(null)
    private val latestFocusDistRef = AtomicReference<Float?>(null)
    private val latestLensStateRef = AtomicReference<Int?>(null)
    private val latestOisActiveRef = AtomicReference<Boolean?>(null)
    private val latestActivePhysicalRef = AtomicReference<String?>(null)

    private var pendingPhotoCallback: ((Boolean, String, Bitmap?, FrameLabMetrics?, ManualVerificationResult?) -> Unit)? = null
    private var pendingAfLockCallback: ((Boolean, Long, Int?) -> Unit)? = null
    private var pendingAfStartMs: Long = 0L
    private var afLockedHoldMode = false
    private var frameSampleListener: ((afState: Int?, focusDist: Float?, lensState: Int?) -> Unit)? = null
    var liveWaveformListener: ((focusDist: Float?, afState: Int?, lensState: Int?, oisActive: Boolean?) -> Unit)? = null
    var fpcTapGapListener: ((gapMs: Long) -> Unit)? = null

    private val latestOisShiftAtomic = AtomicReference<Float?>(null)
    private val latestLensShadingAtomic = AtomicReference<LensShadingReport?>(null)
    private var prevSensorTimestampNs: Long = 0L

    private fun ensureCallbackHandler(): Handler {
        val existing = callbackHandler
        if (existing != null && callbackThread?.isAlive == true) return existing
        val thread = HandlerThread("LiveCameraCallbacks").apply { start() }
        val handler = Handler(thread.looper)
        callbackThread = thread
        callbackHandler = handler
        return handler
    }

    fun isLiveRunning(): Boolean = liveActive.get()

    fun release() {
        stopLivePreview()
        callbackThread?.quitSafely()
        callbackThread = null
        callbackHandler = null
    }

    @SuppressLint("MissingPermission")
    fun startLivePreview(
        descriptor: CameraDescriptor,
        initialManualParams: ManualProParams = ManualProParams(isManualMode = false),
        previewSurfaceProvider: () -> Surface?,
        previewTextureView: TextureView? = null,
        onOpened: (openMs: Long) -> Unit,
        onLiveStats: (LiveTelemetry) -> Unit,
        onError: (MappedCameraError) -> Unit
    ) {
        stopLivePreview()
        val cHandler = ensureCallbackHandler()
        val surface = previewSurfaceProvider()
        if (surface == null || !surface.isValid) {
            onError(
                MappedCameraError(
                    code = "SURFACE_NOT_READY",
                    title = "Khung hình hiển thị chưa sẵn sàng",
                    detail = "TextureView chưa tạo Surface.",
                    probableCause = "Thử lại sau 1 giây."
                )
            )
            return
        }

        liveActive.set(true)
        liveTorchOn = false
        liveUseZoomRatioFallback = false
        afLockedHoldMode = false
        liveManualParams = initialManualParams
        liveDescriptor = descriptor
        livePreviewSurface = surface
        livePreviewTextureView = previewTextureView

        latestIsoRef.set(null)
        latestExpRef.set(null)
        latestAfStateRef.set(null)
        latestFocusDistRef.set(null)
        latestLensStateRef.set(null)
        latestOisActiveRef.set(null)
        latestActivePhysicalRef.set(null)

        val startTime = System.currentTimeMillis()
        val totalFrames = AtomicInteger(0)
        val windowFrames = AtomicInteger(0)
        val firstFrameMs = AtomicLong(0L)
        val lastFrameWallMs = AtomicLong(0L)

        val targetOpenId = descriptor.physicalParentId ?: descriptor.cameraId
        val physicalSubId = if (descriptor.physicalParentId != null) descriptor.cameraId else null
        liveRouteMode = if (physicalSubId != null) "Physical #$physicalSubId" else "Direct #${descriptor.cameraId}"

        val jpegReader = if (physicalSubId == null) createJpegReader(descriptor, cHandler) else null
        liveJpegReader = jpegReader

        val fpsTask = object : Runnable {
            override fun run() {
                if (!liveActive.get()) return
                val now = System.currentTimeMillis()
                val last = lastFrameWallMs.get()
                if (last > 0L && (now - last) > FREEZE_WATCHDOG_MS) {
                    stopLivePreview()
                    mainHandler.post { onError(CameraErrorMapper.streamFrozen(FREEZE_WATCHDOG_MS)) }
                    return
                }
                if (last == 0L && (now - startTime) > OPEN_TIMEOUT_MS) {
                    stopLivePreview()
                    mainHandler.post { onError(CameraErrorMapper.timeoutNoFrames(OPEN_TIMEOUT_MS)) }
                    return
                }
                val fps = ((windowFrames.getAndSet(0) * 1000f) / 600f).toInt().coerceAtLeast(0)
                val telemetry = buildTelemetry(fps, totalFrames.get(), firstFrameMs.get())
                mainHandler.post { if (liveActive.get()) onLiveStats(telemetry) }
                cHandler.postDelayed(this, 600L)
            }
        }
        liveFpsRunnable = fpsTask

        val captureCb = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult
            ) {
                lastFrameWallMs.set(System.currentTimeMillis())
                val count = totalFrames.incrementAndGet()
                windowFrames.incrementAndGet()

                latestIsoRef.set(result.get(CaptureResult.SENSOR_SENSITIVITY))
                latestExpRef.set(result.get(CaptureResult.SENSOR_EXPOSURE_TIME))
                val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                latestAfStateRef.set(afState)
                val focusDist = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                latestFocusDistRef.set(focusDist)
                val lensState = result.get(CaptureResult.LENS_STATE)
                latestLensStateRef.set(lensState)
                val oisMode = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
                if (oisMode != null) {
                    latestOisActiveRef.set(oisMode == CaptureResult.LENS_OPTICAL_STABILIZATION_MODE_ON)
                }

                val sensorTs = result.get(CaptureResult.SENSOR_TIMESTAMP)
                if (sensorTs != null) {
                    if (prevSensorTimestampNs > 0L) {
                        val gapMs = (sensorTs - prevSensorTimestampNs) / 1_000_000L
                        if (gapMs > 85L) {
                            fpcTapGapListener?.let { cb -> mainHandler.post { cb(gapMs) } }
                        }
                    }
                    prevSensorTimestampNs = sensorTs
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    result.get(CaptureResult.STATISTICS_OIS_SAMPLES)?.lastOrNull()?.let { sample ->
                        val mag = kotlin.math.hypot(sample.xshift.toDouble(), sample.yshift.toDouble()).toFloat()
                        latestOisShiftAtomic.set(mag)
                    }
                }
                result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { lsm ->
                    val arr = FloatArray(lsm.gainFactorCount)
                    lsm.copyGainFactors(arr, 0)
                    liveDescriptor?.let { d ->
                        latestLensShadingAtomic.set(
                            FrameDiagnosticAnalyzer.evaluateLensShadingMap(d.cameraId, arr, lsm.rowCount, lsm.columnCount)
                        )
                    }
                }

                frameSampleListener?.invoke(afState, focusDist, lensState)
                liveWaveformListener?.invoke(focusDist, afState, lensState, latestOisActiveRef.get())

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)?.let {
                        latestActivePhysicalRef.set(it)
                    }
                }

                resolvePendingAf(afState)

                if (count == 1) {
                    val elapsed = System.currentTimeMillis() - startTime
                    firstFrameMs.set(elapsed)
                    val initial = buildTelemetry(0, 1, elapsed)
                    mainHandler.post { if (liveActive.get()) onLiveStats(initial) }
                }
            }
        }
        liveCaptureCallback = captureCb

        try {
            cameraManager.openCamera(targetOpenId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!liveActive.get()) {
                        camera.close()
                        return
                    }
                    liveDevice = camera
                    val openMs = System.currentTimeMillis() - startTime
                    mainHandler.post { onOpened(openMs) }
                    configureLiveSession(camera, surface, jpegReader?.surface, physicalSubId, false, cHandler, fpsTask, captureCb, onError)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    stopLivePreview()
                    mainHandler.post {
                        onError(CameraErrorMapper.fromAccessException(CameraErrorMapper.ACCESS_CAMERA_DISCONNECTED, "Camera ngắt kết nối khi đang mở"))
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    stopLivePreview()
                    mainHandler.post { onError(CameraErrorMapper.fromDeviceError(error)) }
                }
            }, cHandler)
        } catch (e: CameraAccessException) {
            stopLivePreview()
            onError(CameraErrorMapper.fromAccessException(e.reason, e.message))
        } catch (e: SecurityException) {
            stopLivePreview()
            onError(CameraErrorMapper.securityDenied())
        } catch (e: Exception) {
            stopLivePreview()
            onError(MappedCameraError("EXCEPTION_${e.javaClass.simpleName}", "Lỗi ngoại lệ khi mở camera", e.message ?: e.toString(), "Kiểm tra cấu hình thiết bị."))
        }
    }

    private fun createJpegReader(descriptor: CameraDescriptor, cHandler: Handler): ImageReader {
        return ImageReader.newInstance(descriptor.previewWidth, descriptor.previewHeight, ImageFormat.JPEG, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
                val cb = pendingPhotoCallback
                pendingPhotoCallback = null
                if (image == null) {
                    mainHandler.post { cb?.invoke(false, "Chụp thất bại: không nhận được ảnh", null, null, null) }
                    return@setOnImageAvailableListener
                }
                val bytes = try {
                    val buf = image.planes.firstOrNull()?.buffer
                    if (buf != null) ByteArray(buf.remaining()).also { buf.get(it) } else ByteArray(0)
                } finally {
                    image.close()
                }
                if (bytes.isEmpty()) {
                    mainHandler.post { cb?.invoke(false, "Chụp thất bại: dữ liệu JPEG rỗng", null, null, null) }
                } else {
                    val (bmp, metrics) = FrameDiagnosticAnalyzer.analyzeJpegBytes(bytes)
                    val ver = buildManualVerification()
                    mainHandler.post { cb?.invoke(true, "Chụp JPEG thành công (${bytes.size / 1024} KB)", bmp, metrics, ver) }
                }
            }, cHandler)
        }
    }

    private fun configureLiveSession(
        camera: CameraDevice,
        previewSurface: Surface,
        jpegSurface: Surface?,
        physicalSubId: String?,
        useZoomFallback: Boolean,
        cHandler: Handler,
        fpsTask: Runnable,
        captureCb: CameraCaptureSession.CaptureCallback,
        onError: (MappedCameraError) -> Unit
    ) {
        val targets = mutableListOf(previewSurface)
        if (jpegSurface != null && !useZoomFallback && physicalSubId == null) {
            targets.add(jpegSurface)
        }

        val sessionCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!liveActive.get()) {
                    try { session.close() } catch (_: Exception) {}
                    return
                }
                liveSession = session
                liveUseZoomRatioFallback = useZoomFallback
                if (useZoomFallback && physicalSubId != null) {
                    val zoom = liveDescriptor?.targetZoomRatio ?: 1.0f
                    liveRouteMode = "Logical #${camera.id} @ ${zoom}x (#$physicalSubId)"
                }
                try {
                    val builder = buildLivePreviewRequest(camera, previewSurface)
                    cHandler.postDelayed(fpsTask, 600L)
                    session.setRepeatingRequest(builder.build(), captureCb, cHandler)
                } catch (e: Exception) {
                    stopLivePreview()
                    mainHandler.post { onError(CameraErrorMapper.sessionConfigFailed(e.message)) }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (physicalSubId != null && !useZoomFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    configureLiveSession(camera, previewSurface, null, physicalSubId, true, cHandler, fpsTask, captureCb, onError)
                } else {
                    stopLivePreview()
                    val msg = if (physicalSubId != null && useZoomFallback) {
                        "HAL từ chối cả mở trực tiếp ID #$physicalSubId lẫn cụm fallback #${camera.id} (nghi lỗi phần cứng cụm sau hoặc chạm socket)"
                    } else {
                        "onConfigureFailed"
                    }
                    mainHandler.post { onError(CameraErrorMapper.sessionConfigFailed(msg)) }
                }
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputConfigs = targets.map { s ->
                    OutputConfiguration(s).apply {
                        if (physicalSubId != null && !useZoomFallback) setPhysicalCameraId(physicalSubId)
                    }
                }
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputConfigs,
                    Executor { cmd -> cHandler.post(cmd) },
                    sessionCallback
                )
                camera.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(targets, sessionCallback, cHandler)
            }
        } catch (e: Exception) {
            if (physicalSubId != null && !useZoomFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                configureLiveSession(camera, previewSurface, null, physicalSubId, true, cHandler, fpsTask, captureCb, onError)
            } else {
                stopLivePreview()
                mainHandler.post { onError(CameraErrorMapper.sessionConfigFailed(e.message)) }
            }
        }
    }

    private fun buildTelemetry(fps: Int, totalFrames: Int, firstFrameMs: Long): LiveTelemetry {
        return LiveTelemetry(
            fps = fps,
            totalFrames = totalFrames,
            firstFrameMs = firstFrameMs,
            iso = latestIsoRef.get(),
            exposureNs = latestExpRef.get(),
            afState = latestAfStateRef.get(),
            focusDistance = latestFocusDistRef.get(),
            lensState = latestLensStateRef.get(),
            oisActive = latestOisActiveRef.get(),
            activePhysicalId = latestActivePhysicalRef.get(),
            routeMode = liveRouteMode
        )
    }

    fun isOisHardwareConfirmedActive(): Boolean? = latestOisActiveRef.get()

    fun getLatestLensShadingReport(): LensShadingReport? = latestLensShadingAtomic.get()

    fun getLatestOisHallShift(): Float? = latestOisShiftAtomic.get()

    private fun resolvePendingAf(afState: Int?) {
        val afCb = pendingAfLockCallback ?: return
        val elapsed = System.currentTimeMillis() - pendingAfStartMs
        when (afState) {
            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> {
                pendingAfLockCallback = null
                mainHandler.post { afCb(true, elapsed, afState) }
            }
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED -> {
                pendingAfLockCallback = null
                mainHandler.post { afCb(false, elapsed, afState) }
            }
            else -> if (elapsed > 2200L) {
                pendingAfLockCallback = null
                mainHandler.post { afCb(false, elapsed, afState) }
            }
        }
    }

    private fun buildLivePreviewRequest(camera: CameraDevice, surface: Surface): CaptureRequest.Builder {
        return camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(surface)
            applyParamsToBuilder(this, liveDescriptor, liveManualParams, liveTorchOn, liveUseZoomRatioFallback)
        }
    }

    private fun applyParamsToBuilder(
        builder: CaptureRequest.Builder,
        desc: CameraDescriptor?,
        params: ManualProParams,
        torchOn: Boolean,
        applyZoomFallback: Boolean
    ) {
        builder.set(CaptureRequest.FLASH_MODE, if (torchOn) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        if (desc?.hasOis == true) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    builder.set(CaptureRequest.STATISTICS_OIS_DATA_MODE, CaptureRequest.STATISTICS_OIS_DATA_MODE_ON)
                } catch (_: Exception) {}
            }
        }
        try {
            builder.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        } catch (_: Exception) {}
        if (applyZoomFallback && desc != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, desc.targetZoomRatio)
        }
        if (params.isManualMode && desc?.supportsManualSensor == true) {
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, params.iso.coerceIn(desc.minIso, desc.maxIso))
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, params.exposureNs.coerceIn(desc.minExposureNs, desc.maxExposureNs))
            if (desc.hasAutoFocus) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, params.focusDistance.coerceIn(0f, desc.minFocusDistanceDiopters))
            }
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, FrameDiagnosticAnalyzer.kelvinToRggbGains(params.kelvin))
        } else {
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                when {
                    desc?.hasAutoFocus != true -> CaptureRequest.CONTROL_AF_MODE_OFF
                    afLockedHoldMode -> CaptureRequest.CONTROL_AF_MODE_AUTO
                    else -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                }
            )
        }
    }

    fun updateManualParams(params: ManualProParams): Boolean {
        liveManualParams = params
        val device = liveDevice ?: return false
        val session = liveSession ?: return false
        val surface = livePreviewSurface ?: return false
        val cHandler = callbackHandler ?: return false
        return try {
            session.setRepeatingRequest(buildLivePreviewRequest(device, surface).build(), liveCaptureCallback, cHandler)
            true
        } catch (e: Exception) {
            Log.w(TAG, "updateManualParams failed", e)
            false
        }
    }

    private fun buildManualVerification(): ManualVerificationResult? {
        val params = liveManualParams
        if (!params.isManualMode) return null
        val actualIso = latestIsoRef.get()
        val actualExp = latestExpRef.get()
        val isoOk = actualIso != null && abs(actualIso - params.iso) <= (params.iso * 0.15f).coerceAtLeast(15f)
        val expOk = actualExp != null && abs(actualExp - params.exposureNs) <= (params.exposureNs * 0.2).coerceAtLeast(500_000.0)
        val matched = isoOk && expOk
        val msg = if (matched) {
            "Khớp lệnh: Cảm biến phản hồi đúng thông số chỉnh tay"
        } else {
            "Lệch nhẹ/Tự động điều chỉnh (Đặt ISO ${params.iso}, Thực tế ${actualIso ?: "--"})"
        }
        return ManualVerificationResult(params.iso, actualIso, params.exposureNs, actualExp, matched, msg)
    }

    fun triggerLiveAutoFocus(onLockResult: ((Boolean, Long, Int?) -> Unit)? = null): Boolean {
        val device = liveDevice ?: return false
        val session = liveSession ?: return false
        val surface = livePreviewSurface ?: return false
        val cHandler = callbackHandler ?: return false
        return try {
            if (onLockResult != null) {
                pendingAfStartMs = System.currentTimeMillis()
                pendingAfLockCallback = onLockResult
            }
            // Hold CONTROL_AF_MODE_AUTO on the repeating request so AF lock isn't canceled by CONTINUOUS_PICTURE!
            afLockedHoldMode = true
            val repeatingBuilder = buildLivePreviewRequest(device, surface)
            session.setRepeatingRequest(repeatingBuilder.build(), liveCaptureCallback, cHandler)

            val triggerBuilder = buildLivePreviewRequest(device, surface).apply {
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            }
            session.capture(triggerBuilder.build(), liveCaptureCallback, cHandler)
            true
        } catch (e: Exception) {
            pendingAfLockCallback = null
            Log.w(TAG, "AF trigger failed", e)
            false
        }
    }

    fun resumeContinuousAf(): Boolean {
        val device = liveDevice ?: return false
        val session = liveSession ?: return false
        val surface = livePreviewSurface ?: return false
        val cHandler = callbackHandler ?: return false
        afLockedHoldMode = false
        return try {
            session.setRepeatingRequest(buildLivePreviewRequest(device, surface).build(), liveCaptureCallback, cHandler)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun setLiveTorch(enabled: Boolean): Boolean? {
        val device = liveDevice ?: return null
        val session = liveSession ?: return null
        val surface = livePreviewSurface ?: return null
        val cHandler = callbackHandler ?: return null
        val prev = liveTorchOn
        liveTorchOn = enabled
        return try {
            session.setRepeatingRequest(buildLivePreviewRequest(device, surface).build(), liveCaptureCallback, cHandler)
            liveTorchOn
        } catch (e: Exception) {
            liveTorchOn = prev
            Log.w(TAG, "setLiveTorch failed", e)
            null
        }
    }

    fun captureLiveTestPhoto(
        onResult: (Boolean, String, Bitmap?, FrameLabMetrics?, ManualVerificationResult?) -> Unit
    ) {
        val device = liveDevice
        val session = liveSession
        val jpegSurface = liveJpegReader?.surface
        val cHandler = callbackHandler

        if (jpegSurface == null) {
            val tv = livePreviewTextureView
            if (tv == null || !liveActive.get()) {
                onResult(false, "Camera chưa sẵn sàng để chụp/soi khung hình", null, null, null)
                return
            }
            val start = System.currentTimeMillis()
            val bmp = try { tv.bitmap } catch (_: Exception) { null }
            if (bmp == null) {
                onResult(false, "Không đọc được khung hình từ TextureView", null, null, null)
                return
            }
            val metrics = FrameDiagnosticAnalyzer.analyzeBitmap(bmp)
            val elapsed = System.currentTimeMillis() - start
            onResult(true, "Chụp khung hình trực tiếp (${bmp.width}×${bmp.height}, ${elapsed}ms)", bmp, metrics, buildManualVerification())
            return
        }

        if (device == null || session == null || cHandler == null) {
            onResult(false, "Camera chưa mở sẵn sàng", null, null, null)
            return
        }

        val captureStart = System.currentTimeMillis()
        pendingPhotoCallback = { ok, msg, bmp, metrics, ver ->
            val elapsed = System.currentTimeMillis() - captureStart
            onResult(ok, if (ok) "$msg (${elapsed}ms)" else msg, bmp, metrics, ver)
        }

        try {
            val stillBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(jpegSurface)
                applyParamsToBuilder(this, liveDescriptor, liveManualParams, liveTorchOn, liveUseZoomRatioFallback)
                set(CaptureRequest.JPEG_QUALITY, 92.toByte())
                liveDescriptor?.let {
                    val rot = if (it.facingLabel == "Trước") 270 else it.sensorOrientation
                    set(CaptureRequest.JPEG_ORIENTATION, rot)
                }
            }
            session.capture(
                stillBuilder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                        val cb = pendingPhotoCallback
                        pendingPhotoCallback = null
                        mainHandler.post { cb?.invoke(false, "Lỗi chụp ảnh tĩnh (reason=${failure.reason})", null, null, null) }
                    }
                },
                cHandler
            )
        } catch (e: Exception) {
            pendingPhotoCallback = null
            onResult(false, "Ngoại lệ khi chụp: ${e.message}", null, null, null)
        }
    }

    /**
     * Sweeps manual focus across 5 positions on an open live stream to detect
     * mechanically jammed VCM focus coils (software distance changes vs real sharpness delta).
     */
    fun runVcmFocusSweep(onComplete: (VcmSweepMetrics) -> Unit) {
        val desc = liveDescriptor
        val device = liveDevice
        val session = liveSession
        val surface = livePreviewSurface
        val tv = livePreviewTextureView
        val cHandler = callbackHandler

        if (desc == null || device == null || session == null || surface == null || tv == null || cHandler == null || !liveActive.get()) {
            onComplete(VcmSweepMetrics(desc?.cameraId ?: "?", false, emptyList(), 0, false, "Camera chưa mở trực tiếp"))
            return
        }
        if (!desc.hasAutoFocus || desc.minFocusDistanceDiopters <= 0f) {
            onComplete(VcmSweepMetrics(desc.cameraId, false, emptyList(), 0, true, "Ống kính lấy nét cố định (Fixed Focus)"))
            return
        }

        val prevParams = liveManualParams
        val points = mutableListOf<VcmFocusPoint>()
        val fractions = listOf(0f, 0.25f, 0.5f, 0.75f, 1.0f)

        fun stepAt(idx: Int) {
            if (idx >= fractions.size || !liveActive.get()) {
                // Restore previous AF/AE params
                liveManualParams = prevParams
                try {
                    session.setRepeatingRequest(buildLivePreviewRequest(device, surface).build(), liveCaptureCallback, cHandler)
                } catch (_: Exception) {}

                val maxSharp = points.maxOfOrNull { it.sharpnessScore } ?: 0
                val minSharp = points.minOfOrNull { it.sharpnessScore } ?: 0
                val delta = maxSharp - minSharp
                val distChanges = points.mapNotNull { it.actualDiopters }.let { ds ->
                    if (ds.size >= 2) (ds.max() - ds.min()) > 0.2f else true
                }
                val responsive = distChanges && (delta >= 2 || maxSharp >= 8)
                val summary = if (responsive) {
                    "Motor VCM phản hồi tốt (ΔSharpness = $delta)"
                } else {
                    "Nghi kẹt motor VCM (ΔSharpness = $delta, focus phản hồi yếu)"
                }
                mainHandler.post {
                    onComplete(VcmSweepMetrics(desc.cameraId, true, points, delta, responsive, summary))
                }
                return
            }

            val targetDiopters = desc.minFocusDistanceDiopters * fractions[idx]
            try {
                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, targetDiopters)
                }
                session.setRepeatingRequest(builder.build(), liveCaptureCallback, cHandler)
            } catch (_: Exception) {}

            mainHandler.postDelayed({
                val bmp = try { tv.bitmap } catch (_: Exception) { null }
                val sharp = bmp?.let { FrameDiagnosticAnalyzer.analyzeBitmap(it).sharpnessScore } ?: 0
                points.add(
                    VcmFocusPoint(
                        targetDiopters = targetDiopters,
                        actualDiopters = latestFocusDistRef.get(),
                        lensState = latestLensStateRef.get(),
                        sharpnessScore = sharp
                    )
                )
                stepAt(idx + 1)
            }, 340L)
        }

        stepAt(0)
    }

    /**
     * 2-phase AF stability test to distinguish hardware VCM coil oscillation from software/scene AF hunting:
     * Phase 1: Locks CONTROL_AF_MODE_OFF at fixed diopters and watches if LENS_FOCUS_DISTANCE/LENS_STATE still oscillates.
     * Phase 2: Triggers CONTROL_AF_MODE_AUTO lock and counts AF state jumps over ~1.1s.
     */
    fun runAfStabilityTest(onComplete: (AfStabilityReport) -> Unit) {
        val desc = liveDescriptor
        val device = liveDevice
        val session = liveSession
        val surface = livePreviewSurface
        val cHandler = callbackHandler

        if (desc == null || device == null || session == null || surface == null || cHandler == null || !liveActive.get()) {
            onComplete(AfStabilityReport(desc?.cameraId ?: "?", false, 0f, 0, 0L, false, 0, FaultDomain.HAL_FIRMWARE, "Camera chưa mở trực tiếp"))
            return
        }
        if (!desc.hasAutoFocus || desc.minFocusDistanceDiopters <= 0f) {
            onComplete(AfStabilityReport(desc.cameraId, false, 0f, 0, 0L, true, 0, FaultDomain.HEALTHY, "Ống kính lấy nét cố định (Fixed Focus)"))
            return
        }

        val fixedDists = mutableListOf<Float>()
        var movingFrames = 0
        var collectPhase1 = false

        val autoStates = mutableListOf<Int?>()
        var collectPhase2 = false

        frameSampleListener = { afState, focusDist, lensState ->
            if (collectPhase1) {
                focusDist?.let { synchronized(fixedDists) { fixedDists.add(it) } }
                if (lensState == CaptureResult.LENS_STATE_MOVING) movingFrames++
            } else if (collectPhase2) {
                synchronized(autoStates) { autoStates.add(afState) }
            }
        }

        // Phase 1: Manual Fixed Focus
        try {
            val fixedBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.LENS_FOCUS_DISTANCE, (desc.minFocusDistanceDiopters * 0.35f))
            }
            session.setRepeatingRequest(fixedBuilder.build(), liveCaptureCallback, cHandler)
        } catch (_: Exception) {}

        mainHandler.postDelayed({
            collectPhase1 = true
            mainHandler.postDelayed({
                collectPhase1 = false

                // Phase 2: Auto AF lock & stability check
                val tStart = System.currentTimeMillis()
                var locked = false
                var lockMs = 0L
                afLockedHoldMode = true
                try {
                    val autoRep = buildLivePreviewRequest(device, surface)
                    session.setRepeatingRequest(autoRep.build(), liveCaptureCallback, cHandler)
                    val trig = buildLivePreviewRequest(device, surface).apply {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                    }
                    session.capture(trig.build(), liveCaptureCallback, cHandler)
                } catch (_: Exception) {}

                collectPhase2 = true
                mainHandler.postDelayed({
                    collectPhase2 = false
                    frameSampleListener = null
                    resumeContinuousAf()

                    val rawDist = synchronized(fixedDists) { fixedDists.toList() }
                    // Discard initial pipeline transition sample(s) so monotonic settling isn't flagged as VCM oscillation
                    val settledDist = if (rawDist.size > 4) rawDist.drop(2) else rawDist
                    val spread = if (settledDist.size >= 2) settledDist.max() - settledDist.min() else 0f
                    var reversals = 0
                    var lastDir = 0
                    for (i in 1 until settledDist.size) {
                        val diff = settledDist[i] - settledDist[i - 1]
                        val dir = when {
                            diff > 0.08f -> 1
                            diff < -0.08f -> -1
                            else -> 0
                        }
                        if (dir != 0 && lastDir != 0 && dir != lastDir) reversals++
                        if (dir != 0) lastDir = dir
                    }

                    val stateSnapshot = synchronized(autoStates) { autoStates.toList() }
                    var huntTransitions = 0
                    for (i in 1 until stateSnapshot.size) {
                        val prev = stateSnapshot[i - 1]
                        val curr = stateSnapshot[i]
                        if (curr != prev && curr == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN) {
                            huntTransitions++
                        }
                        if (curr == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED && !locked) {
                            locked = true
                            lockMs = ((i.toFloat() / stateSnapshot.size.coerceAtLeast(1)) * 1100L).toLong()
                        }
                    }
                    if (!locked && stateSnapshot.lastOrNull() == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) {
                        locked = true
                        lockMs = System.currentTimeMillis() - tStart
                    }

                    val trueHardwareOscillation = (spread > 0.40f && (reversals >= 2 || movingFrames >= 4)) || movingFrames >= 6
                    val (domain, msg) = when {
                        trueHardwareOscillation -> FaultDomain.MODULE_SENSOR_OR_VCM to
                            String.format(Locale.US, "LỖI PHẦN CỨNG VCM/HALL: Khóa tay vẫn tự rung nét (Dao động %.2f D, %d frame trượt)", spread, movingFrames)
                        !locked || huntTransitions >= 2 -> FaultDomain.MODULE_SENSOR_OR_VCM to
                            String.format(Locale.US, "Nghi lỗi PDAF / cảnh mờ: Khóa tay đứng im (%.2f D) nhưng AF tự động nhảy %d lần", spread, huntTransitions)
                        else -> FaultDomain.HEALTHY to
                            String.format(Locale.US, "AF ổn định: Khóa tay tĩnh (%.2f D), khóa nét tự động %dms", spread, lockMs.coerceAtLeast(80L))
                    }

                    onComplete(
                        AfStabilityReport(
                            cameraId = desc.cameraId,
                            supported = true,
                            manualFixedSpread = spread,
                            manualMovingFrames = movingFrames,
                            autoLockMs = lockMs,
                            autoLockSucceeded = locked,
                            autoHuntTransitions = huntTransitions,
                            faultDomain = domain,
                            summary = msg
                        )
                    )
                }, 1150L)
            }, 700L)
        }, 500L)
    }

    /**
     * Compares edge sharpness with OIS forced ON vs OFF at locked focus distance to verify whether
     * the physical OIS voice-coil actually stabilizes motion rather than only reporting HAL ON.
     */
    fun runOisShakeComparisonTest(onComplete: (OisShakeReport) -> Unit) {
        val desc = liveDescriptor
        val device = liveDevice
        val session = liveSession
        val surface = livePreviewSurface
        val tv = livePreviewTextureView
        val cHandler = callbackHandler

        if (desc == null || device == null || session == null || surface == null || tv == null || cHandler == null || !liveActive.get()) {
            onComplete(OisShakeReport(desc?.cameraId ?: "?", false, 0, 0, 0, false, "Camera chưa mở trực tiếp"))
            return
        }
        if (!desc.hasOis) {
            onComplete(OisShakeReport(desc.cameraId, false, 0, 0, 0, true, "Ống kính không tích hợp chống rung OIS"))
            return
        }

        fun sendOisRequest(oisOn: Boolean) {
            try {
                val b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    if (desc.hasAutoFocus && desc.minFocusDistanceDiopters > 0f) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, latestFocusDistRef.get() ?: (desc.minFocusDistanceDiopters * 0.25f))
                    }
                    set(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        if (oisOn) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                    )
                }
                session.setRepeatingRequest(b.build(), liveCaptureCallback, cHandler)
            } catch (_: Exception) {}
        }

        val onSamples = mutableListOf<Int>()
        val offSamples = mutableListOf<Int>()

        sendOisRequest(true)
        mainHandler.postDelayed({
            try { tv.bitmap } catch (_: Exception) { null }?.let { onSamples.add(FrameDiagnosticAnalyzer.analyzeBitmap(it).sharpnessScore) }
            mainHandler.postDelayed({
                try { tv.bitmap } catch (_: Exception) { null }?.let { onSamples.add(FrameDiagnosticAnalyzer.analyzeBitmap(it).sharpnessScore) }

                sendOisRequest(false)
                mainHandler.postDelayed({
                    try { tv.bitmap } catch (_: Exception) { null }?.let { offSamples.add(FrameDiagnosticAnalyzer.analyzeBitmap(it).sharpnessScore) }
                    mainHandler.postDelayed({
                        try { tv.bitmap } catch (_: Exception) { null }?.let { offSamples.add(FrameDiagnosticAnalyzer.analyzeBitmap(it).sharpnessScore) }

                        resumeContinuousAf()
                        val avgOn = if (onSamples.isNotEmpty()) onSamples.average().toInt() else 0
                        val avgOff = if (offSamples.isNotEmpty()) offSamples.average().toInt() else 0
                        val gain = if (avgOff > 0) (((avgOn - avgOff).toFloat() / avgOff) * 100f).toInt() else 0

                        val (effective, summary) = when {
                            gain >= 15 -> true to "OIS bù rung hiệu quả (+$gain% • Bật=$avgOn vs Tắt=$avgOff)"
                            avgOn >= 10 && avgOff >= 10 && abs(avgOn - avgOff) <= 3 ->
                                true to "Máy đứng yên khi đo (Bật=$avgOn vs Tắt=$avgOff) — Lắc nhẹ tay để thấy bù rung"
                            avgOn + 2 < avgOff ->
                                false to "Bật OIS mờ hơn Tắt OIS ($avgOn vs $avgOff) — Nghi kẹt lò xo/nam châm OIS"
                            else ->
                                true to "Chênh lệch OIS Bật=$avgOn vs Tắt=$avgOff ($gain%)"
                        }

                        onComplete(OisShakeReport(desc.cameraId, true, avgOn, avgOff, gain, effective, summary))
                    }, 350L)
                }, 450L)
            }, 350L)
        }, 450L)
    }

    /**
     * Verifies both LED hardware activation and actual image luminance delta during illumination.
     */
    fun runFlashSyncTest(onComplete: (FlashSyncReport) -> Unit) {
        val desc = liveDescriptor
        val tv = livePreviewTextureView
        if (desc == null || tv == null || !liveActive.get()) {
            onComplete(FlashSyncReport(desc?.cameraId ?: "?", false, 0, 0, 0, false, "Camera chưa mở để test Flash"))
            return
        }
        if (!desc.hasFlash) {
            onComplete(FlashSyncReport(desc.cameraId, false, 0, 0, 0, true, "Ống kính này không tích hợp Flash LED"))
            return
        }
        val baseLuma = try { tv.bitmap } catch (_: Exception) { null }
            ?.let { FrameDiagnosticAnalyzer.analyzeBitmap(it).avgBrightness } ?: 0

        if (setLiveTorch(true) != true) {
            onComplete(FlashSyncReport(desc.cameraId, true, baseLuma, baseLuma, 0, false, "Không thể kích hoạt đèn Flash LED"))
            return
        }
        mainHandler.postDelayed({
            val flashLuma = try { tv.bitmap } catch (_: Exception) { null }
                ?.let { FrameDiagnosticAnalyzer.analyzeBitmap(it).avgBrightness } ?: 0
            setLiveTorch(false)
            val delta = flashLuma - baseLuma
            val healthy = delta >= 8 || flashLuma >= 185
            val msg = if (healthy) {
                "Flash đồng bộ tốt (Sáng $baseLuma → $flashLuma, +$delta)"
            } else {
                "Flash LED có bật nhưng khung hình không tăng sáng ($baseLuma → $flashLuma)"
            }
            onComplete(FlashSyncReport(desc.cameraId, true, baseLuma, flashLuma, delta, healthy, msg))
        }, 320L)
    }

    fun stopLivePreview() {
        liveActive.set(false)
        prevSensorTimestampNs = 0L
        liveTorchOn = false
        liveUseZoomRatioFallback = false
        afLockedHoldMode = false
        frameSampleListener = null
        pendingPhotoCallback = null
        pendingAfLockCallback = null
        liveFpsRunnable?.let { callbackHandler?.removeCallbacks(it) }
        liveFpsRunnable = null
        liveCaptureCallback = null
        livePreviewSurface = null
        livePreviewTextureView = null
        liveDescriptor = null
        try { liveSession?.close() } catch (_: Exception) {}
        liveSession = null
        try { liveDevice?.close() } catch (_: Exception) {}
        liveDevice = null
        try { liveJpegReader?.close() } catch (_: Exception) {}
        liveJpegReader = null
    }

    companion object {
        private const val TAG = "LiveCameraController"
        private const val OPEN_TIMEOUT_MS = 4500L
        private const val FREEZE_WATCHDOG_MS = 2000L

        fun evaluateOisHallVsGyro(
            cameraId: String,
            oisSupported: Boolean,
            oisShifts: List<Float>,
            avgGyroDegSec: Float
        ): OisHallCheckReport {
            if (!oisSupported) {
                return OisHallCheckReport(cameraId, false, 0, 0f, avgGyroDegSec, true, "Ống kính không có OIS")
            }
            if (oisShifts.isEmpty()) {
                return OisHallCheckReport(cameraId, false, 0, 0f, avgGyroDegSec, true, "HAL không xuất dữ liệu cảm biến Hall OIS")
            }
            val maxShift = oisShifts.maxOrNull() ?: 0f
            val hallResponsive = !(avgGyroDegSec > 6.0f && maxShift < 0.001f)
            val summary = if (hallResponsive) {
                String.format(Locale.US, "Hall OIS phản hồi tốt (Max dịch %.3f • Gyro %.1f°/s)", maxShift, avgGyroDegSec)
            } else {
                String.format(Locale.US, "LỖI HALL OIS: Máy rung %.1f°/s nhưng Hall đứng im (%.4f)", avgGyroDegSec, maxShift)
            }
            return OisHallCheckReport(cameraId, true, oisShifts.size, maxShift, avgGyroDegSec, hallResponsive, summary)
        }
    }
}
