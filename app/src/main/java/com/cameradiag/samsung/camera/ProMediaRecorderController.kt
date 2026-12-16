package com.cameradiag.samsung.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import com.cameradiag.samsung.model.CameraDescriptor
import com.cameradiag.samsung.model.ManualProParams
import com.cameradiag.samsung.utils.FrameDiagnosticAnalyzer
import com.cameradiag.samsung.utils.MediaGallerySaver
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class ProFlashMode(val labelVi: String) {
    OFF("Flash: Tắt"),
    TORCH("Flash: Bật"),
    AUTO("Flash: Auto")
}

enum class ProColorFilter(val labelVi: String) {
    NATURAL("Tự nhiên"),
    WARM("Ấm áp"),
    CINEMA("Điện ảnh"),
    BW("Đen trắng")
}

data class ProCameraSettings(
    val manualMode: Boolean = false,
    val evCompensation: Int = 0,
    val iso: Int = 200,
    val exposureNs: Long = 10_000_000L,
    val focusDistance: Float = 0f,
    val kelvin: Int = 5200,
    val flashMode: ProFlashMode = ProFlashMode.OFF,
    val colorFilter: ProColorFilter = ProColorFilter.NATURAL,
    val oisEnabled: Boolean = true,
    val prefer4kVideo: Boolean = false
)

/**
 * Full-featured Camera2 controller for the "Máy ảnh" tab supporting Photo JPEG capture
 * and Video MP4 recording directly to MediaStore Gallery with live Pro parameter controls.
 */
class ProMediaRecorderController(private val context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var cbThread: HandlerThread? = null
    private var cbHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var mediaRecorder: MediaRecorder? = null
    private var activeVideoPfd: ParcelFileDescriptor? = null
    private var activeVideoUri: Uri? = null

    private var descriptor: CameraDescriptor? = null
    private var previewSurface: Surface? = null
    private var previewTextureView: TextureView? = null
    private var settings = ProCameraSettings()
    private var useZoomRatioFallback = false

    private val isActive = AtomicBoolean(false)
    private val isRecording = AtomicBoolean(false)
    private val latestIsoRef = AtomicReference<Int?>(null)
    private val latestExpRef = AtomicReference<Long?>(null)
    private var onTelemetryCb: ((iso: Int?, expNs: Long?) -> Unit)? = null
    private var onErrorCb: ((String) -> Unit)? = null

    private fun ensureHandler(): Handler {
        var h = cbHandler
        if (h == null || cbThread?.isAlive != true) {
            val t = HandlerThread("ProCameraApp").apply { start() }
            cbThread = t
            h = Handler(t.looper)
            cbHandler = h
        }
        return h
    }

    @SuppressLint("MissingPermission")
    fun startPreview(
        cam: CameraDescriptor,
        surface: Surface,
        textureView: TextureView,
        initialSettings: ProCameraSettings,
        onTelemetry: (iso: Int?, expNs: Long?) -> Unit,
        onError: (String) -> Unit
    ) {
        stopAll()
        isActive.set(true)
        descriptor = cam
        previewSurface = surface
        previewTextureView = textureView
        settings = initialSettings
        onTelemetryCb = onTelemetry
        onErrorCb = onError
        useZoomRatioFallback = false

        val h = ensureHandler()
        val targetOpenId = cam.physicalParentId ?: cam.cameraId
        val physicalSubId = if (cam.physicalParentId != null) cam.cameraId else null

        if (physicalSubId == null) {
            jpegReader = createJpegReader(cam, h)
        }

        try {
            cameraManager.openCamera(targetOpenId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!isActive.get()) {
                        camera.close()
                        return
                    }
                    cameraDevice = camera
                    configurePreviewSession(camera, surface, jpegReader?.surface, physicalSubId, false, h)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (isActive.get()) mainHandler.post { onError("Camera bị ngắt kết nối") }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (isActive.get()) {
                        val mapped = CameraErrorMapper.fromDeviceError(error)
                        mainHandler.post { onError("${mapped.code}: ${mapped.title}") }
                    }
                }
            }, h)
        } catch (e: Exception) {
            mainHandler.post { onError("Không mở được camera: ${e.message}") }
        }
    }

    private fun createJpegReader(cam: CameraDescriptor, h: Handler): ImageReader? {
        return try {
            val chars = cameraManager.getCameraCharacteristics(cam.cameraId)
            val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.JPEG)
            val chosen = sizes
                ?.filter { it.width <= 4096 && it.height <= 3072 }
                ?.maxByOrNull { it.width * it.height }
                ?: Size(cam.previewWidth, cam.previewHeight)
            ImageReader.newInstance(chosen.width, chosen.height, ImageFormat.JPEG, 2)
        } catch (_: Exception) {
            null
        }
    }

    private fun configurePreviewSession(
        camera: CameraDevice,
        pSurface: Surface,
        jSurface: Surface?,
        physicalSubId: String?,
        fallbackZoom: Boolean,
        h: Handler
    ) {
        useZoomRatioFallback = fallbackZoom
        val targets = buildList {
            add(pSurface)
            if (jSurface != null) add(jSurface)
        }
        val stateCb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!isActive.get()) {
                    try { session.close() } catch (_: Exception) {}
                    return
                }
                captureSession = session
                applyRepeatingPreview(camera, session, pSurface, h)
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (physicalSubId != null && !fallbackZoom && isActive.get()) {
                    configurePreviewSession(camera, pSurface, null, null, true, h)
                } else {
                    mainHandler.post { onErrorCb?.invoke("Không thể cấu hình luồng hiển thị camera") }
                }
            }
        }
        try {
            val configs = targets.map { s ->
                OutputConfiguration(s).apply {
                    if (physicalSubId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        setPhysicalCameraId(physicalSubId)
                    }
                }
            }
            camera.createCaptureSession(
                SessionConfiguration(SessionConfiguration.SESSION_REGULAR, configs, Executor { h.post(it) }, stateCb)
            )
        } catch (e: Exception) {
            mainHandler.post { onErrorCb?.invoke("Lỗi session: ${e.message}") }
        }
    }

    private val captureCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            latestIsoRef.set(iso)
            latestExpRef.set(exp)
            if (isActive.get()) {
                mainHandler.post { onTelemetryCb?.invoke(iso, exp) }
            }
        }
    }

    fun updateSettings(newSettings: ProCameraSettings) {
        settings = newSettings
        val cam = cameraDevice ?: return
        val sess = captureSession ?: return
        val surf = previewSurface ?: return
        val h = cbHandler ?: return
        applyRepeatingPreview(cam, sess, surf, h)
    }

    private fun applyRepeatingPreview(
        camera: CameraDevice,
        session: CameraCaptureSession,
        pSurface: Surface,
        h: Handler,
        extraSurface: Surface? = null
    ) {
        try {
            val template = if (isRecording.get()) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            val b = camera.createCaptureRequest(template).apply {
                addTarget(pSurface)
                if (extraSurface != null) addTarget(extraSurface)
                applyProParams(this, isStill = false)
            }
            session.setRepeatingRequest(b.build(), captureCb, h)
        } catch (e: Exception) {
            Log.w(TAG, "applyRepeatingPreview failed", e)
        }
    }

    private fun applyProParams(b: CaptureRequest.Builder, isStill: Boolean) {
        val desc = descriptor ?: return
        if (useZoomRatioFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, desc.targetZoomRatio)
        }
        if (desc.hasOis) {
            b.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (settings.oisEnabled) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }
        val effectMode = when (settings.colorFilter) {
            ProColorFilter.BW -> CaptureRequest.CONTROL_EFFECT_MODE_MONO
            ProColorFilter.WARM -> CaptureRequest.CONTROL_EFFECT_MODE_SEPIA
            else -> CaptureRequest.CONTROL_EFFECT_MODE_OFF
        }
        try { b.set(CaptureRequest.CONTROL_EFFECT_MODE, effectMode) } catch (_: Exception) {}

        if (settings.manualMode && desc.supportsManualSensor) {
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, settings.iso.coerceIn(desc.minIso, desc.maxIso))
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, settings.exposureNs.coerceIn(desc.minExposureNs, desc.maxExposureNs))
            if (desc.hasAutoFocus) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, settings.focusDistance.coerceIn(0f, desc.minFocusDistanceDiopters))
            }
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, FrameDiagnosticAnalyzer.kelvinToRggbGains(settings.kelvin))
            b.set(
                CaptureRequest.FLASH_MODE,
                if (settings.flashMode == ProFlashMode.TORCH) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
        } else {
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            val aeMode = when {
                !desc.hasFlash || isRecording.get() -> CaptureRequest.CONTROL_AE_MODE_ON
                isStill && settings.flashMode == ProFlashMode.AUTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                isStill && settings.flashMode == ProFlashMode.TORCH -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else -> CaptureRequest.CONTROL_AE_MODE_ON
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
            b.set(
                CaptureRequest.FLASH_MODE,
                if (settings.flashMode == ProFlashMode.TORCH && (!isStill || isRecording.get())) {
                    CaptureRequest.FLASH_MODE_TORCH
                } else {
                    CaptureRequest.FLASH_MODE_OFF
                }
            )
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, settings.evCompensation)
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            if (desc.hasAutoFocus) {
                b.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    if (isRecording.get()) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                )
            }
        }
    }

    fun capturePhoto(onResult: (Boolean, Uri?, Bitmap?, String) -> Unit) {
        val cam = cameraDevice
        val sess = captureSession
        val reader = jpegReader
        val tv = previewTextureView
        val h = cbHandler

        if (cam == null || sess == null || tv == null || h == null || !isActive.get()) {
            onResult(false, null, null, "Camera chưa sẵn sàng để chụp")
            return
        }

        if (reader != null && !isRecording.get()) {
            reader.setOnImageAvailableListener({ r ->
                val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                val bytes = try {
                    val buf = img.planes[0].buffer
                    ByteArray(buf.remaining()).also { buf.get(it) }
                } finally {
                    img.close()
                }
                val uri = MediaGallerySaver.saveJpegToGallery(context, bytes)
                val thumb = try { tv.bitmap } catch (_: Exception) { null }
                mainHandler.post {
                    if (uri != null) onResult(true, uri, thumb, "Đã lưu ảnh vào Thư viện (Pictures/NHP Camera)")
                    else onResult(false, null, thumb, "Không thể ghi ảnh vào Bộ sưu tập")
                }
            }, h)

            try {
                val still = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    applyProParams(this, isStill = true)
                    set(CaptureRequest.JPEG_ORIENTATION, descriptor?.sensorOrientation ?: 90)
                }
                sess.capture(still.build(), null, h)
                return
            } catch (_: Exception) {}
        }

        // Fallback for physical sub-cameras or mid-recording snapshot
        val bmp = try { tv.bitmap } catch (_: Exception) { null }
        if (bmp == null) {
            onResult(false, null, null, "Không đọc được khung hình")
            return
        }
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 94, baos)
        val uri = MediaGallerySaver.saveJpegToGallery(context, baos.toByteArray())
        if (uri != null) onResult(true, uri, bmp, "Đã lưu ảnh vào Thư viện (Pictures/NHP Camera)")
        else onResult(false, null, bmp, "Không thể ghi ảnh vào Bộ sưu tập")
    }

    fun startVideoRecording(onStarted: (Boolean, String) -> Unit) {
        val cam = cameraDevice
        val pSurface = previewSurface
        val desc = descriptor
        val h = cbHandler
        if (cam == null || pSurface == null || desc == null || h == null || !isActive.get() || isRecording.get()) {
            onStarted(false, "Camera chưa sẵn sàng để quay")
            return
        }

        val entry = MediaGallerySaver.createVideoMediaStoreEntry(context)
        if (entry == null) {
            onStarted(false, "Không tạo được file video trong MediaStore")
            return
        }
        val (uri, pfd) = entry
        activeVideoUri = uri
        activeVideoPfd = pfd

        val videoSize = if (settings.prefer4kVideo && desc.maxVideoSummary.contains("4K")) {
            Size(3840, 2160)
        } else {
            Size(1920, 1080)
        }

        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        try {
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(pfd.fileDescriptor)
                setVideoEncodingBitRate(if (videoSize.width >= 3840) 28_000_000 else 12_000_000)
                setVideoFrameRate(30)
                setVideoSize(videoSize.width, videoSize.height)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setOrientationHint(desc.sensorOrientation)
                prepare()
            }
            mediaRecorder = recorder

            val recSurface = recorder.surface
            val targets = listOf(pSurface, recSurface)
            val configs = targets.map { OutputConfiguration(it) }
            val stateCb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    isRecording.set(true)
                    try {
                        applyRepeatingPreview(cam, session, pSurface, h, recSurface)
                        recorder.start()
                        mainHandler.post { onStarted(true, "Đang quay ${videoSize.height}p...") }
                    } catch (e: Exception) {
                        cleanupRecorder(deletePending = true)
                        mainHandler.post { onStarted(false, "Lỗi bắt đầu quay: ${e.message}") }
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    cleanupRecorder(deletePending = true)
                    mainHandler.post { onStarted(false, "Camera không hỗ trợ cấu hình quay ${videoSize.height}p") }
                }
            }
            cam.createCaptureSession(
                SessionConfiguration(SessionConfiguration.SESSION_REGULAR, configs, Executor { h.post(it) }, stateCb)
            )
        } catch (e: Exception) {
            cleanupRecorder(deletePending = true)
            onStarted(false, "Lỗi chuẩn bị quay: ${e.message}")
        }
    }

    fun stopVideoRecording(onStopped: (Uri?, String) -> Unit) {
        val wasRec = isRecording.getAndSet(false)
        val savedUri = activeVideoUri
        if (wasRec) {
            try {
                mediaRecorder?.stop()
            } catch (_: Exception) {}
        }
        cleanupRecorder(deletePending = !wasRec)
        if (wasRec && savedUri != null) {
            MediaGallerySaver.finalizeVideoEntry(context, savedUri)
        }

        val cam = cameraDevice
        val pSurf = previewSurface
        val h = cbHandler
        val desc = descriptor
        if (cam != null && pSurf != null && h != null && desc != null && isActive.get()) {
            val subId = if (desc.physicalParentId != null && !useZoomRatioFallback) desc.cameraId else null
            configurePreviewSession(cam, pSurf, jpegReader?.surface, subId, useZoomRatioFallback, h)
        }
        onStopped(
            if (wasRec) savedUri else null,
            if (wasRec) "Đã lưu video MP4 vào Movies/NHP Camera" else "Đã dừng quay"
        )
    }

    private fun cleanupRecorder(deletePending: Boolean) {
        try { mediaRecorder?.reset() } catch (_: Exception) {}
        try { mediaRecorder?.release() } catch (_: Exception) {}
        mediaRecorder = null
        try { activeVideoPfd?.close() } catch (_: Exception) {}
        activeVideoPfd = null
        if (deletePending) {
            activeVideoUri?.let { uri ->
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
            }
        }
        activeVideoUri = null
    }

    fun isRecordingNow(): Boolean = isRecording.get()

    fun stopAll() {
        if (isRecording.get()) {
            isRecording.set(false)
            try { mediaRecorder?.stop() } catch (_: Exception) {}
            cleanupRecorder(deletePending = false)
            activeVideoUri?.let { MediaGallerySaver.finalizeVideoEntry(context, it) }
        }
        isActive.set(false)
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { jpegReader?.close() } catch (_: Exception) {}
        jpegReader = null
    }

    fun release() {
        stopAll()
        cbThread?.quitSafely()
        cbThread = null
        cbHandler = null
    }

    companion object {
        private const val TAG = "ProMediaRecorder"
    }
}
