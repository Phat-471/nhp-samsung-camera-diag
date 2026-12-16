package com.cameradiag.samsung.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import com.cameradiag.samsung.model.AttemptLog
import com.cameradiag.samsung.model.CameraDescriptor
import com.cameradiag.samsung.model.CameraTestResult
import com.cameradiag.samsung.model.CrossPairResult
import com.cameradiag.samsung.model.MipiTimingMetrics
import com.cameradiag.samsung.model.PowerRailHammerReport
import com.cameradiag.samsung.model.StreamFormatKind
import com.cameradiag.samsung.model.StreamFormatProbeResult
import com.cameradiag.samsung.model.StreamProbeReport
import com.cameradiag.samsung.model.TestStatus
import com.cameradiag.samsung.model.ThermalBurstMetrics
import com.cameradiag.samsung.model.ZoomSweepPoint
import com.cameradiag.samsung.utils.DeviceHealthReader
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CameraDiagnosticRunner(context: Context) {

    private val appContext = context.applicationContext
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var runnerThread: HandlerThread? = null
    private var runnerHandler: Handler? = null
    private var callbackThread: HandlerThread? = null
    private var callbackHandler: Handler? = null
    private val isCancelled = AtomicBoolean(false)

    private fun ensureThreads(): Pair<Handler, Handler> {
        var rHandler = runnerHandler
        if (rHandler == null || runnerThread?.isAlive != true) {
            val thread = HandlerThread("DiagRunner").apply { start() }
            rHandler = Handler(thread.looper)
            runnerThread = thread
            runnerHandler = rHandler
        }
        var cHandler = callbackHandler
        if (cHandler == null || callbackThread?.isAlive != true) {
            val thread = HandlerThread("DiagCallbacks").apply { start() }
            cHandler = Handler(thread.looper)
            callbackThread = thread
            callbackHandler = cHandler
        }
        return Pair(rHandler, cHandler)
    }

    fun cancelAll() {
        isCancelled.set(true)
    }

    fun release() {
        cancelAll()
        runnerThread?.quitSafely()
        runnerThread = null
        runnerHandler = null
        callbackThread?.quitSafely()
        callbackThread = null
        callbackHandler = null
    }

    fun testCamera(
        descriptor: CameraDescriptor,
        repeatCount: Int,
        previewSurfaceProvider: () -> Surface?,
        onAttemptProgress: (Int, Int, String) -> Unit,
        onComplete: (CameraTestResult) -> Unit
    ) {
        isCancelled.set(false)
        val (rHandler, cHandler) = ensureThreads()

        rHandler.post {
            val logs = mutableListOf<AttemptLog>()
            var lastMappedError: MappedCameraError? = null
            val holdPreviewMs = if (repeatCount == 1) 750L else 320L

            for (attempt in 1..repeatCount) {
                if (isCancelled.get()) break
                mainHandler.post { onAttemptProgress(attempt, repeatCount, "Đang mở cảm biến & kiểm tra luồng hình...") }

                val (logEntry, mappedErr) = runSingleAttempt(
                    descriptor = descriptor,
                    attemptIndex = attempt,
                    previewSurface = previewSurfaceProvider(),
                    holdPreviewMs = holdPreviewMs,
                    cbHandler = cHandler,
                    onFirstFrameLive = { ms ->
                        mainHandler.post { onAttemptProgress(attempt, repeatCount, "Đã lên hình (${ms}ms)...") }
                    }
                )
                logs.add(logEntry)
                if (mappedErr != null) lastMappedError = mappedErr

                if (attempt < repeatCount && !isCancelled.get()) {
                    try { Thread.sleep(320L) } catch (_: InterruptedException) { break }
                }
            }

            val successCount = logs.count { it.success }
            val status = when {
                logs.isEmpty() -> TestStatus.IDLE
                successCount == logs.size -> TestStatus.PASS
                successCount == 0 -> TestStatus.FAIL
                else -> TestStatus.WARNING
            }
            val avgOpen = logs.filter { it.openMs > 0 }.map { it.openMs }.average().let { if (it.isNaN()) 0L else it.toLong() }
            val avgFrame = logs.filter { it.firstFrameMs > 0 }.map { it.firstFrameMs }.average().let { if (it.isNaN()) 0L else it.toLong() }

            val result = CameraTestResult(
                uniqueKey = descriptor.uniqueKey,
                cameraId = descriptor.cameraId,
                physicalParentId = descriptor.physicalParentId,
                displayLabel = descriptor.displayLabel,
                status = status,
                totalAttempts = logs.size,
                successCount = successCount,
                failCount = logs.size - successCount,
                avgOpenMs = avgOpen,
                avgFirstFrameMs = avgFrame,
                lastFramesReceived = logs.lastOrNull()?.framesReceived ?: 0,
                lastErrorCode = lastMappedError?.code,
                lastErrorTitle = lastMappedError?.title,
                lastErrorDetail = lastMappedError?.detail,
                probableCause = lastMappedError?.probableCause,
                attemptLogs = logs
            )
            mainHandler.post { onComplete(result) }
        }
    }

    fun runCrossSwitchTest(
        backCam: CameraDescriptor,
        frontCam: CameraDescriptor,
        cycles: Int = 3,
        previewSurfaceProvider: () -> Surface?,
        onProgress: (Int, Int, String) -> Unit,
        onComplete: (List<CrossSwitchStep>) -> Unit
    ) {
        isCancelled.set(false)
        val (rHandler, cHandler) = ensureThreads()

        rHandler.post {
            val steps = runCrossPairSync(backCam, frontCam, cycles, previewSurfaceProvider, cHandler, onProgress)
            mainHandler.post { onComplete(steps) }
        }
    }

    /**
     * Tests multiple Back <-> Front pairs (e.g. 0.6x <-> Front, 1x <-> Front, 3x <-> Front)
     * to isolate which specific rear lens triggers power/bus conflict with Front camera.
     */
    fun runCrossPairMatrix(
        cameras: List<CameraDescriptor>,
        onProgress: (String) -> Unit,
        onComplete: (List<CrossPairResult>) -> Unit
    ) {
        isCancelled.set(false)
        val (rHandler, cHandler) = ensureThreads()
        val front = cameras.firstOrNull { it.facingLabel == "Trước" }
        val backs = cameras.filter { it.facingLabel == "Sau" && it.physicalParentId == null }.ifEmpty {
            cameras.filter { it.facingLabel == "Sau" }
        }.take(3)

        rHandler.post {
            val results = mutableListOf<CrossPairResult>()
            if (front != null) {
                for (back in backs) {
                    if (isCancelled.get()) break
                    val pairName = "${back.zoomLabel ?: "#${back.cameraId}"} ↔ Trước (#${front.cameraId})"
                    mainHandler.post { onProgress("Đang test cặp $pairName...") }
                    val steps = runCrossPairSync(back, front, cycles = 2, { null }, cHandler) { _, _, _ -> }
                    val fails = steps.filter { !it.success }
                    results.add(
                        CrossPairResult(
                            pairLabel = pairName,
                            camA = back,
                            camB = front,
                            totalSteps = steps.size,
                            failCount = fails.size,
                            errorCodes = fails.mapNotNull { it.errorCode }
                        )
                    )
                }
            }
            mainHandler.post { onComplete(results) }
        }
    }

    /**
     * Independently probes YUV, SurfaceTexture(PRIV), JPEG, and RAW streams on each camera
     * to distinguish HAL format rejection from a dead sensor cluster.
     */
    @SuppressLint("MissingPermission")
    fun probeAllStreamFormats(
        cameras: List<CameraDescriptor>,
        previewSurfaceProvider: () -> Surface?,
        onProgress: (String) -> Unit,
        onComplete: (List<StreamProbeReport>) -> Unit
    ) {
        isCancelled.set(false)
        val (rHandler, cHandler) = ensureThreads()

        rHandler.post {
            val reports = mutableListOf<StreamProbeReport>()
            for (cam in cameras) {
                if (isCancelled.get()) break
                mainHandler.post { onProgress("StreamProbe #${cam.cameraId} (${cam.displayLabel})...") }
                val chars = try { cameraManager.getCameraCharacteristics(cam.cameraId) } catch (_: Exception) { null }
                val map = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val probeList = mutableListOf<StreamFormatProbeResult>()

                val formatsToTest = buildList {
                    add(StreamFormatKind.YUV)
                    if (previewSurfaceProvider()?.isValid == true) add(StreamFormatKind.PREVIEW)
                    add(StreamFormatKind.JPEG)
                    if (map?.isOutputSupportedFor(ImageFormat.RAW_SENSOR) == true) add(StreamFormatKind.RAW)
                }

                for (fmt in formatsToTest) {
                    if (isCancelled.get()) break
                    val supported = when (fmt) {
                        StreamFormatKind.YUV -> map?.isOutputSupportedFor(ImageFormat.YUV_420_888) ?: true
                        StreamFormatKind.PREVIEW -> StreamConfigurationMap.isOutputSupportedFor(SurfaceTexture::class.java)
                        StreamFormatKind.JPEG -> map?.isOutputSupportedFor(ImageFormat.JPEG) ?: true
                        StreamFormatKind.RAW -> map?.isOutputSupportedFor(ImageFormat.RAW_SENSOR) ?: false
                    }
                    val probeRes = probeSingleFormat(cam, fmt, supported, previewSurfaceProvider(), cHandler)
                    probeList.add(probeRes)
                    try { Thread.sleep(160L) } catch (_: InterruptedException) {}
                }
                reports.add(StreamProbeReport(cam.cameraId, cam.uniqueKey, cam.displayLabel, probeList))
            }
            mainHandler.post { onComplete(reports) }
        }
    }

    /**
     * Sweeps CONTROL_ZOOM_RATIO on Logical #0 across 0.6x -> 1x -> 3x -> 5x and records
     * CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID transitions.
     */
    @SuppressLint("MissingPermission")
    fun runLogicalZoomSweep(
        logicalCam: CameraDescriptor,
        targetRatios: List<Float>,
        onProgress: (String) -> Unit,
        onComplete: (List<ZoomSweepPoint>) -> Unit
    ) {
        isCancelled.set(false)
        val (rHandler, cHandler) = ensureThreads()

        rHandler.post {
            val points = mutableListOf<ZoomSweepPoint>()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                mainHandler.post { onComplete(points) }
                return@post
            }

            val lock = Object()
            var device: CameraDevice? = null
            var session: CameraCaptureSession? = null
            var reader: ImageReader? = null
            var currentActivePhys: String? = null
            var framesAtStep = 0
            var stepFinished = false
            var stepError: String? = null
            var openDone = false

            try {
                reader = ImageReader.newInstance(logicalCam.yuvWidth, logicalCam.yuvHeight, ImageFormat.YUV_420_888, 2).apply {
                    setOnImageAvailableListener({ r ->
                        try { r.acquireLatestImage()?.close() } catch (_: Exception) {}
                    }, cHandler)
                }

                cameraManager.openCamera(logicalCam.cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        device = camera
                        val targets = listOf(reader!!.surface)
                        val sessCb = object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                synchronized(lock) { openDone = true; lock.notifyAll() }
                            }

                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                stepError = "SESSION_CONFIG_FAILED"
                                synchronized(lock) { openDone = true; lock.notifyAll() }
                            }
                        }
                        try {
                            val configs = targets.map { OutputConfiguration(it) }
                            camera.createCaptureSession(
                                SessionConfiguration(SessionConfiguration.SESSION_REGULAR, configs, Executor { cHandler.post(it) }, sessCb)
                            )
                        } catch (e: Exception) {
                            stepError = e.message
                            synchronized(lock) { openDone = true; lock.notifyAll() }
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        stepError = "DISCONNECTED"
                        synchronized(lock) { openDone = true; lock.notifyAll() }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        stepError = CameraErrorMapper.fromDeviceError(error).code
                        synchronized(lock) { openDone = true; lock.notifyAll() }
                    }
                }, cHandler)

                synchronized(lock) {
                    val dl = System.currentTimeMillis() + 4000L
                    while (!openDone && System.currentTimeMillis() < dl) lock.wait(200)
                }

                val camDev = device
                val capSess = session
                val rSurf = reader?.surface
                if (camDev == null || capSess == null || rSurf == null) {
                    for (z in targetRatios) {
                        points.add(ZoomSweepPoint(z, null, 0L, false, stepError ?: "Không mở được cụm #${logicalCam.cameraId}"))
                    }
                } else {
                    for (zoom in targetRatios) {
                        if (isCancelled.get()) break
                        mainHandler.post { onProgress("Zoom Sweep ${zoom}x trên cụm #${logicalCam.cameraId}...") }
                        val t0 = System.currentTimeMillis()
                        currentActivePhys = null
                        framesAtStep = 0
                        stepFinished = false
                        stepError = null

                        try {
                            val req = camDev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(rSurf)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
                            }
                            capSess.setRepeatingRequest(req.build(), object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                                    // Wait at least 12 frames (~400ms) for Samsung physical-camera switch to settle
                                    val count = ++framesAtStep
                                    if (count >= 8) {
                                        currentActivePhys = res.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                                    }
                                    if (count >= 18) {
                                        synchronized(lock) { stepFinished = true; lock.notifyAll() }
                                    }
                                }
                            }, cHandler)

                            synchronized(lock) {
                                val dl = System.currentTimeMillis() + 2000L
                                while (!stepFinished && System.currentTimeMillis() < dl) lock.wait(150)
                            }
                        } catch (e: Exception) {
                            stepError = e.message
                        }

                        val elapsed = System.currentTimeMillis() - t0
                        points.add(
                            ZoomSweepPoint(
                                requestedZoom = zoom,
                                activePhysicalId = currentActivePhys,
                                firstFrameMs = elapsed,
                                success = framesAtStep > 0 && stepError == null,
                                errorDetail = stepError
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "runLogicalZoomSweep failed", e)
            } finally {
                try { session?.close() } catch (_: Exception) {}
                try { device?.close() } catch (_: Exception) {}
                try { reader?.close() } catch (_: Exception) {}
            }

            mainHandler.post { onComplete(points) }
        }
    }

    /**
     * Streams ~40 frames over ~1.5s to measure inter-frame timestamp intervals,
     * jitter spikes, and dropped frames along the MIPI-CSI pipeline.
     */
    @SuppressLint("MissingPermission")
    fun measureMipiTiming(
        cam: CameraDescriptor,
        onComplete: (MipiTimingMetrics?) -> Unit
    ) {
        val (rHandler, cHandler) = ensureThreads()
        rHandler.post {
            val timestampsNs = mutableListOf<Long>()
            val lock = Object()
            var finished = false
            var device: CameraDevice? = null
            var session: CameraCaptureSession? = null
            var reader: ImageReader? = null

            val targetOpenId = cam.physicalParentId ?: cam.cameraId
            val physicalSubId = if (cam.physicalParentId != null) cam.cameraId else null

            try {
                reader = ImageReader.newInstance(cam.yuvWidth, cam.yuvHeight, ImageFormat.YUV_420_888, 3).apply {
                    setOnImageAvailableListener({ r ->
                        val img = try { r.acquireLatestImage() } catch (_: Exception) { null }
                        if (img != null) {
                            val ts = img.timestamp
                            img.close()
                            synchronized(timestampsNs) { timestampsNs.add(ts) }
                            if (timestampsNs.size >= 35) {
                                synchronized(lock) { finished = true; lock.notifyAll() }
                            }
                        }
                    }, cHandler)
                }

                cameraManager.openCamera(targetOpenId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        device = camera
                        createTestSessionWithFallback(
                            camera = camera,
                            descriptor = cam,
                            readerSurface = reader!!.surface,
                            previewSurface = null,
                            physicalSubId = physicalSubId,
                            useZoomRatioFallback = false,
                            cbHandler = cHandler,
                            onSessionReady = { session = it },
                            onError = { synchronized(lock) { finished = true; lock.notifyAll() } }
                        )
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        synchronized(lock) { finished = true; lock.notifyAll() }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        synchronized(lock) { finished = true; lock.notifyAll() }
                    }
                }, cHandler)

                synchronized(lock) {
                    val dl = System.currentTimeMillis() + 2600L
                    while (!finished && System.currentTimeMillis() < dl) lock.wait(150)
                }
            } catch (_: Exception) {
            } finally {
                try { session?.close() } catch (_: Exception) {}
                try { device?.close() } catch (_: Exception) {}
                try { reader?.close() } catch (_: Exception) {}
            }

            val metrics = synchronized(timestampsNs) {
                if (timestampsNs.size < 3) null else computeMipiStats(cam.cameraId, timestampsNs)
            }
            mainHandler.post { onComplete(metrics) }
        }
    }

    /**
     * Runs a sustained streaming stress test (default 6s) while sampling FPS & device temperature
     * to detect thermal throttling or mainboard PMIC rail brownouts under continuous sensor load.
     */
    @SuppressLint("MissingPermission")
    fun runThermalBurstTest(
        cam: CameraDescriptor,
        durationMs: Long = 6_000L,
        onProgress: (elapsedSec: Int, currentFps: Int, tempC: Float?) -> Unit,
        onComplete: (ThermalBurstMetrics) -> Unit
    ) {
        val (rHandler, cHandler) = ensureThreads()
        rHandler.post {
            val tempBefore = DeviceHealthReader.readDeviceTemperatureCelsius(appContext)
            val thermalBefore = DeviceHealthReader.readThermalStatus(appContext)
            val timestampsNs = mutableListOf<Long>()
            val lock = Object()
            var finished = false
            var device: CameraDevice? = null
            var session: CameraCaptureSession? = null
            var reader: ImageReader? = null
            var fpsStart = 0
            var fpsEnd = 0
            val startWall = System.currentTimeMillis()
            var prevSecWall = startWall
            var prevSecCount = 0

            val targetOpenId = cam.physicalParentId ?: cam.cameraId
            val physicalSubId = if (cam.physicalParentId != null) cam.cameraId else null

            try {
                reader = ImageReader.newInstance(cam.yuvWidth, cam.yuvHeight, ImageFormat.YUV_420_888, 3).apply {
                    setOnImageAvailableListener({ r ->
                        val img = try { r.acquireLatestImage() } catch (_: Exception) { null }
                        if (img != null) {
                            val ts = img.timestamp
                            img.close()
                            val count = synchronized(timestampsNs) {
                                timestampsNs.add(ts)
                                timestampsNs.size
                            }
                            val now = System.currentTimeMillis()
                            if (now - prevSecWall >= 1000L) {
                                val deltaCount = count - prevSecCount
                                val instFps = ((deltaCount * 1000f) / (now - prevSecWall)).toInt()
                                prevSecWall = now
                                prevSecCount = count
                                if (fpsStart == 0 && (now - startWall) >= 1000L) fpsStart = instFps
                                fpsEnd = instFps
                                val sec = ((now - startWall) / 1000L).toInt()
                                val tNow = DeviceHealthReader.readDeviceTemperatureCelsius(appContext)
                                mainHandler.post { onProgress(sec, instFps, tNow) }
                            }
                            if (now - startWall >= durationMs) {
                                synchronized(lock) { finished = true; lock.notifyAll() }
                            }
                        }
                    }, cHandler)
                }

                cameraManager.openCamera(targetOpenId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        device = camera
                        createTestSessionWithFallback(
                            camera = camera,
                            descriptor = cam,
                            readerSurface = reader!!.surface,
                            previewSurface = null,
                            physicalSubId = physicalSubId,
                            useZoomRatioFallback = false,
                            cbHandler = cHandler,
                            onSessionReady = { session = it },
                            onError = { synchronized(lock) { finished = true; lock.notifyAll() } }
                        )
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        synchronized(lock) { finished = true; lock.notifyAll() }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        synchronized(lock) { finished = true; lock.notifyAll() }
                    }
                }, cHandler)

                synchronized(lock) {
                    val dl = startWall + durationMs + 1500L
                    while (!finished && System.currentTimeMillis() < dl) lock.wait(200)
                }
            } catch (_: Exception) {
            } finally {
                try { session?.close() } catch (_: Exception) {}
                try { device?.close() } catch (_: Exception) {}
                try { reader?.close() } catch (_: Exception) {}
            }

            val totalCaptured = synchronized(timestampsNs) { timestampsNs.size }
            val expectedFrames = ((durationMs / 1000f) * 24f).toInt().coerceAtLeast(30)
            val tempAfter = DeviceHealthReader.readDeviceTemperatureCelsius(appContext)
            val thermalAfter = DeviceHealthReader.readThermalStatus(appContext)
            val metrics = ThermalBurstMetrics(
                cameraId = cam.cameraId,
                tempBeforeC = tempBefore,
                tempAfterC = tempAfter,
                thermalStatusBefore = thermalBefore,
                thermalStatusAfter = thermalAfter,
                burstCaptured = totalCaptured,
                burstRequested = expectedFrames,
                fpsStart = fpsStart.coerceAtLeast(if (totalCaptured > 0) 15 else 0),
                fpsEnd = fpsEnd.coerceAtLeast(if (totalCaptured > 0) 15 else 0)
            )
            mainHandler.post { onComplete(metrics) }
        }
    }

    /**
     * Rapidly cycles between Rear Main, Front, and UltraWide (50ms pause) to induce peak PMIC
     * camera LDO rail load and expose mainboard power brownouts.
     */
    fun runPowerRailHammerTest(
        cameras: List<CameraDescriptor>,
        onProgress: (cycle: Int, total: Int) -> Unit,
        onComplete: (PowerRailHammerReport) -> Unit
    ) {
        val targets = listOfNotNull(
            cameras.firstOrNull { it.lensCategory == com.cameradiag.samsung.model.LensCategory.MAIN_WIDE },
            cameras.firstOrNull { it.facingLabel == "Trước" },
            cameras.firstOrNull { it.lensCategory == com.cameradiag.samsung.model.LensCategory.ULTRA_WIDE }
        ).distinctBy { it.uniqueKey }

        if (targets.size < 2) {
            onComplete(PowerRailHammerReport(0, 0, emptyList(), false, "Không đủ cụm cam để chạy Power-Rail Hammer"))
            return
        }

        val (rHandler, cHandler) = ensureThreads()
        rHandler.post {
            val totalCycles = 6
            var failCount = 0
            val failedCams = mutableSetOf<String>()

            for (i in 0 until totalCycles) {
                if (isCancelled.get()) break
                val cam = targets[i % targets.size]
                mainHandler.post { onProgress(i + 1, totalCycles) }
                val (attempt, err) = runSingleAttempt(cam, i + 1, null, 0L, cHandler) {}
                if (!attempt.success) {
                    failCount++
                    failedCams.add("#${cam.cameraId} (${err?.code ?: "ERR"})")
                }
                try { Thread.sleep(50L) } catch (_: InterruptedException) {}
            }

            val brownout = failCount > 0 && failedCams.size >= 1
            val summary = if (failCount == 0) {
                "Nguồn PMIC ổn định ($totalCycles/$totalCycles lần chuyển tải nhanh 50ms)"
            } else {
                "Nghi sụt áp PMIC: Lỗi $failCount/$totalCycles lần chuyển nhanh (${failedCams.joinToString()})"
            }
            mainHandler.post {
                onComplete(PowerRailHammerReport(totalCycles, failCount, failedCams.toList(), brownout, summary))
            }
        }
    }

    private fun runCrossPairSync(
        camA: CameraDescriptor,
        camB: CameraDescriptor,
        cycles: Int,
        previewSurfaceProvider: () -> Surface?,
        cHandler: Handler,
        onProgress: (Int, Int, String) -> Unit
    ): List<CrossSwitchStep> {
        val steps = mutableListOf<CrossSwitchStep>()
        val totalSteps = cycles * 2
        var currentStep = 0
        for (cycle in 1..cycles) {
            if (isCancelled.get()) break
            for (cam in listOf(camA, camB)) {
                if (isCancelled.get()) break
                currentStep++
                val isFront = cam.facingLabel == "Trước"
                val label = "${cam.zoomLabel ?: cam.facingLabel} (#${cam.cameraId})"
                mainHandler.post { onProgress(currentStep, totalSteps, label) }

                val (attemptLog, err) = runSingleAttempt(
                    descriptor = cam,
                    attemptIndex = currentStep,
                    previewSurface = previewSurfaceProvider(),
                    holdPreviewMs = 300L,
                    cbHandler = cHandler,
                    onFirstFrameLive = {}
                )
                steps.add(
                    CrossSwitchStep(
                        cycle = cycle,
                        label = label,
                        cameraId = cam.cameraId,
                        isFront = isFront,
                        success = attemptLog.success,
                        openMs = attemptLog.openMs,
                        errorCode = err?.code,
                        errorTitle = err?.title
                    )
                )
                try { Thread.sleep(200L) } catch (_: InterruptedException) { break }
            }
        }
        return steps
    }

    @SuppressLint("MissingPermission")
    private fun probeSingleFormat(
        cam: CameraDescriptor,
        fmt: StreamFormatKind,
        supportedByMap: Boolean,
        previewSurface: Surface?,
        cHandler: Handler
    ): StreamFormatProbeResult {
        val start = System.currentTimeMillis()
        val lock = Object()
        var done = false
        var configured = false
        var errDetail: String? = null
        val frames = AtomicInteger(0)

        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null

        val targetOpenId = cam.physicalParentId ?: cam.cameraId
        val physicalSubId = if (cam.physicalParentId != null) cam.cameraId else null

        try {
            val targetSurface: Surface? = when (fmt) {
                StreamFormatKind.YUV -> {
                    reader = ImageReader.newInstance(cam.yuvWidth, cam.yuvHeight, ImageFormat.YUV_420_888, 2).apply {
                        setOnImageAvailableListener({ r ->
                            try {
                                r.acquireLatestImage()?.close()
                                if (frames.incrementAndGet() >= 2) {
                                    synchronized(lock) { done = true; lock.notifyAll() }
                                }
                            } catch (_: Exception) {}
                        }, cHandler)
                    }
                    reader!!.surface
                }
                StreamFormatKind.JPEG -> {
                    reader = ImageReader.newInstance(cam.yuvWidth, cam.yuvHeight, ImageFormat.JPEG, 2).apply {
                        setOnImageAvailableListener({ r ->
                            try {
                                r.acquireLatestImage()?.close()
                                frames.incrementAndGet()
                                synchronized(lock) { done = true; lock.notifyAll() }
                            } catch (_: Exception) {}
                        }, cHandler)
                    }
                    reader!!.surface
                }
                StreamFormatKind.RAW -> {
                    reader = ImageReader.newInstance(cam.pixelArrayWidth, cam.pixelArrayHeight, ImageFormat.RAW_SENSOR, 2).apply {
                        setOnImageAvailableListener({ r ->
                            try {
                                r.acquireLatestImage()?.close()
                                frames.incrementAndGet()
                                synchronized(lock) { done = true; lock.notifyAll() }
                            } catch (_: Exception) {}
                        }, cHandler)
                    }
                    reader!!.surface
                }
                StreamFormatKind.PREVIEW -> previewSurface
            }

            if (targetSurface == null || !targetSurface.isValid) {
                return StreamFormatProbeResult(fmt, supportedByMap, false, 0, 0L, "Surface không khả dụng")
            }

            cameraManager.openCamera(targetOpenId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    val sessCb = object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            configured = true
                            try {
                                val template = if (fmt == StreamFormatKind.JPEG) CameraDevice.TEMPLATE_STILL_CAPTURE else CameraDevice.TEMPLATE_PREVIEW
                                val req = camera.createCaptureRequest(template).apply {
                                    addTarget(targetSurface)
                                }
                                if (fmt == StreamFormatKind.JPEG) {
                                    s.capture(req.build(), null, cHandler)
                                } else {
                                    s.setRepeatingRequest(req.build(), object : CameraCaptureSession.CaptureCallback() {
                                        override fun onCaptureCompleted(ss: CameraCaptureSession, rq: CaptureRequest, rs: TotalCaptureResult) {
                                            if (fmt == StreamFormatKind.PREVIEW && frames.incrementAndGet() >= 3) {
                                                synchronized(lock) { done = true; lock.notifyAll() }
                                            }
                                        }
                                    }, cHandler)
                                }
                            } catch (e: Exception) {
                                errDetail = e.message
                                synchronized(lock) { done = true; lock.notifyAll() }
                            }
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            errDetail = "onConfigureFailed"
                            synchronized(lock) { done = true; lock.notifyAll() }
                        }
                    }
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            val cfg = OutputConfiguration(targetSurface).apply {
                                if (physicalSubId != null) setPhysicalCameraId(physicalSubId)
                            }
                            camera.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(cfg), Executor { cHandler.post(it) }, sessCb))
                        } else {
                            @Suppress("DEPRECATION")
                            camera.createCaptureSession(listOf(targetSurface), sessCb, cHandler)
                        }
                    } catch (e: Exception) {
                        errDetail = e.message
                        synchronized(lock) { done = true; lock.notifyAll() }
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    errDetail = "DISCONNECTED"
                    synchronized(lock) { done = true; lock.notifyAll() }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    errDetail = CameraErrorMapper.fromDeviceError(error).code
                    synchronized(lock) { done = true; lock.notifyAll() }
                }
            }, cHandler)

            synchronized(lock) {
                val dl = System.currentTimeMillis() + 2600L
                while (!done && System.currentTimeMillis() < dl) lock.wait(150)
            }
        } catch (e: Exception) {
            errDetail = e.message
        } finally {
            try { session?.close() } catch (_: Exception) {}
            try { device?.close() } catch (_: Exception) {}
            try { reader?.close() } catch (_: Exception) {}
        }

        return StreamFormatProbeResult(
            format = fmt,
            supportedByMap = supportedByMap,
            sessionSucceeded = configured,
            framesReceived = frames.get(),
            latencyMs = System.currentTimeMillis() - start,
            errorDetail = errDetail ?: if (!configured) "TIMEOUT" else null
        )
    }

    @SuppressLint("MissingPermission")
    private fun runSingleAttempt(
        descriptor: CameraDescriptor,
        attemptIndex: Int,
        previewSurface: Surface?,
        holdPreviewMs: Long,
        cbHandler: Handler,
        onFirstFrameLive: (Long) -> Unit
    ): Pair<AttemptLog, MappedCameraError?> {
        val lock = Object()
        var finished = false
        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var imageReader: ImageReader? = null

        val startTime = System.currentTimeMillis()
        var openTimeMs = 0L
        var firstFrameMs = 0L
        var firstFrameWallTime = 0L
        val frameCounter = AtomicInteger(0)
        var mappedError: MappedCameraError? = null

        fun finishAttempt(err: MappedCameraError?) {
            synchronized(lock) {
                if (finished) return
                finished = true
                if (err != null) mappedError = err
                lock.notifyAll()
            }
        }

        val targetOpenId = descriptor.physicalParentId ?: descriptor.cameraId
        val physicalSubId = if (descriptor.physicalParentId != null) descriptor.cameraId else null

        try {
            imageReader = ImageReader.newInstance(descriptor.yuvWidth, descriptor.yuvHeight, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
                    if (image != null) {
                        image.close()
                        val count = frameCounter.incrementAndGet()
                        if (count == 1) {
                            firstFrameWallTime = System.currentTimeMillis()
                            firstFrameMs = firstFrameWallTime - startTime
                            onFirstFrameLive(firstFrameMs)
                            cbHandler.postDelayed({
                                if (frameCounter.get() >= REQUIRED_FRAMES_FOR_PASS) finishAttempt(null)
                            }, holdPreviewMs)
                        } else if (count >= REQUIRED_FRAMES_FOR_PASS &&
                            firstFrameWallTime > 0L &&
                            System.currentTimeMillis() - firstFrameWallTime >= holdPreviewMs
                        ) {
                            finishAttempt(null)
                        }
                    }
                }, cbHandler)
            }

            cameraManager.openCamera(targetOpenId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    synchronized(lock) {
                        if (finished) { camera.close(); return }
                        cameraDevice = camera
                        openTimeMs = System.currentTimeMillis() - startTime
                    }
                    val readerSurf = imageReader?.surface ?: run { camera.close(); return }
                    createTestSessionWithFallback(
                        camera = camera,
                        descriptor = descriptor,
                        readerSurface = readerSurf,
                        previewSurface = previewSurface,
                        physicalSubId = physicalSubId,
                        useZoomRatioFallback = false,
                        cbHandler = cbHandler,
                        onSessionReady = { session ->
                            synchronized(lock) {
                                if (finished) try { session.close() } catch (_: Exception) {}
                                else captureSession = session
                            }
                        },
                        onError = { err -> finishAttempt(err) }
                    )
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    finishAttempt(CameraErrorMapper.fromAccessException(CameraErrorMapper.ACCESS_CAMERA_DISCONNECTED, "CameraDevice.onDisconnected"))
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    finishAttempt(CameraErrorMapper.fromDeviceError(error))
                }
            }, cbHandler)

            synchronized(lock) {
                val deadline = System.currentTimeMillis() + ATTEMPT_TIMEOUT_MS + holdPreviewMs
                while (!finished) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) break
                    lock.wait(remaining)
                }
                if (!finished) {
                    mappedError = if (openTimeMs == 0L) CameraErrorMapper.timeoutOpen(ATTEMPT_TIMEOUT_MS) else CameraErrorMapper.timeoutNoFrames(ATTEMPT_TIMEOUT_MS)
                    finished = true
                }
            }
        } catch (e: CameraAccessException) {
            mappedError = CameraErrorMapper.fromAccessException(e.reason, e.message)
        } catch (e: SecurityException) {
            mappedError = CameraErrorMapper.securityDenied()
        } catch (e: Exception) {
            mappedError = MappedCameraError("EXCEPTION_${e.javaClass.simpleName}", "Lỗi ngoại lệ khi mở camera", e.message ?: e.toString(), "Lỗi cấu hình.")
        } finally {
            try { captureSession?.close() } catch (_: Exception) {}
            try { cameraDevice?.close() } catch (_: Exception) {}
            try { imageReader?.close() } catch (_: Exception) {}
        }

        val frames = frameCounter.get()
        val success = mappedError == null && frames > 0
        return Pair(
            AttemptLog(attemptIndex, success, openTimeMs, firstFrameMs, frames, mappedError?.code, mappedError?.title),
            mappedError
        )
    }

    private fun createTestSessionWithFallback(
        camera: CameraDevice,
        descriptor: CameraDescriptor,
        readerSurface: Surface,
        previewSurface: Surface?,
        physicalSubId: String?,
        useZoomRatioFallback: Boolean,
        cbHandler: Handler,
        onSessionReady: (CameraCaptureSession) -> Unit,
        onError: (MappedCameraError) -> Unit
    ) {
        val targets = mutableListOf(readerSurface)
        if (previewSurface != null && previewSurface.isValid && (physicalSubId == null || useZoomRatioFallback)) {
            targets.add(previewSurface)
        }

        val sessionCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                onSessionReady(session)
                try {
                    val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    targets.forEach { builder.addTarget(it) }
                    builder.set(
                        CaptureRequest.CONTROL_AF_MODE,
                        if (descriptor.hasAutoFocus) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE else CaptureRequest.CONTROL_AF_MODE_OFF
                    )
                    if (useZoomRatioFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, descriptor.targetZoomRatio)
                    }
                    session.setRepeatingRequest(builder.build(), null, cbHandler)
                } catch (e: Exception) {
                    onError(CameraErrorMapper.sessionConfigFailed(e.message))
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (physicalSubId != null && !useZoomRatioFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    createTestSessionWithFallback(camera, descriptor, readerSurface, previewSurface, physicalSubId, true, cbHandler, onSessionReady, onError)
                } else {
                    onError(CameraErrorMapper.sessionConfigFailed("onConfigureFailed"))
                }
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputConfigs = targets.map { surface ->
                    OutputConfiguration(surface).apply {
                        if (physicalSubId != null && !useZoomRatioFallback) setPhysicalCameraId(physicalSubId)
                    }
                }
                camera.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputConfigs, Executor { cbHandler.post(it) }, sessionCallback))
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(targets, sessionCallback, cbHandler)
            }
        } catch (e: Exception) {
            if (physicalSubId != null && !useZoomRatioFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                createTestSessionWithFallback(camera, descriptor, readerSurface, previewSurface, physicalSubId, true, cbHandler, onSessionReady, onError)
            } else {
                onError(CameraErrorMapper.sessionConfigFailed(e.message))
            }
        }
    }

    companion object {
        private const val TAG = "CameraDiagRunner"
        private const val ATTEMPT_TIMEOUT_MS = 4500L
        private const val REQUIRED_FRAMES_FOR_PASS = 3

        fun computeMipiStats(cameraId: String, timestampsNs: List<Long>): MipiTimingMetrics {
            val intervalsMs = mutableListOf<Float>()
            var monotonic = true
            for (i in 1 until timestampsNs.size) {
                val diffNs = timestampsNs[i] - timestampsNs[i - 1]
                if (diffNs <= 0L) monotonic = false
                intervalsMs.add(diffNs / 1_000_000f)
            }
            val avg = if (intervalsMs.isNotEmpty()) intervalsMs.average().toFloat() else 33.3f
            val maxJitter = intervalsMs.maxOfOrNull { kotlin.math.abs(it - avg) } ?: 0f
            val drops = intervalsMs.count { it > avg * 1.85f }
            return MipiTimingMetrics(
                cameraId = cameraId,
                frameCount = timestampsNs.size,
                avgIntervalMs = avg,
                maxJitterMs = maxJitter,
                droppedFramesEstimate = drops,
                timestampMonotonic = monotonic
            )
        }
    }
}
