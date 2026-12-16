package com.cameradiag.samsung.ui

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.cameradiag.samsung.R
import com.cameradiag.samsung.camera.CameraDiagnosticRunner
import com.cameradiag.samsung.camera.LiveCameraController
import com.cameradiag.samsung.camera.MappedCameraError
import com.cameradiag.samsung.databinding.ItemHwCheckBinding
import com.cameradiag.samsung.databinding.ViewTabLabBinding
import com.cameradiag.samsung.model.AfStabilityReport
import com.cameradiag.samsung.model.CameraDescriptor
import com.cameradiag.samsung.model.CheckStatus
import com.cameradiag.samsung.model.CheckType
import com.cameradiag.samsung.model.FaultDomain
import com.cameradiag.samsung.model.HardwareCheckItem
import com.cameradiag.samsung.model.ManualProParams
import com.cameradiag.samsung.model.TestStatus
import com.cameradiag.samsung.utils.DeviceHealthReader
import com.cameradiag.samsung.utils.FrameDiagnosticAnalyzer
import com.cameradiag.samsung.utils.TelemetryFormatter
import java.util.Locale
import kotlin.math.sqrt

class LabTabController(
    private val context: Context,
    private val binding: ViewTabLabBinding,
    private val state: AppDiagState,
    private val liveController: LiveCameraController,
    private val diagRunner: CameraDiagnosticRunner,
    private val onRequestPermission: () -> Unit,
    private val onCrossSwitchRequested: () -> Unit
) {

    private enum class FacingFilter { ALL, BACK, FRONT }

    private val mainHandler = Handler(Looper.getMainLooper())
    var labSurfaceTexture: SurfaceTexture? = null
    var labSurface: Surface? = null
    private var isTabActive = true
    private var facingFilter = FacingFilter.ALL

    @Volatile
    private var latestGyroDegSec = 0f
    private var lastWavePostMs = 0L
    private var sensorManager: SensorManager? = null
    private var gyroSensorListener: SensorEventListener? = null

    fun setup() {
        binding.layoutLabViewfinder.clipToOutline = true
        binding.tvLabDeviceSubtitle.text = "${Build.MANUFACTURER} ${Build.MODEL} • Android ${Build.VERSION.RELEASE}"
        binding.btnGrantPermission.setOnClickListener { onRequestPermission() }
        binding.btnCheckUpdate.setOnClickListener {
            (context as? android.app.Activity)?.let { act ->
                com.cameradiag.samsung.utils.AppUpdateManager.checkForUpdates(
                    act,
                    com.cameradiag.samsung.BuildConfig.VERSION_NAME,
                    silentIfUpToDate = false
                )
            }
        }

        binding.textureLabPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                labSurfaceTexture = surface
                labSurface = Surface(surface)
                state.currentLens()?.let {
                    UiHelpers.applyPreviewAspectRatio(it, binding.layoutLabViewfinder, binding.textureLabPreview, surface)
                    if (isTabActive && !state.isBusy) startPreviewForSelectedLens()
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                state.currentLens()?.let {
                    UiHelpers.applyPreviewAspectRatio(it, binding.layoutLabViewfinder, binding.textureLabPreview, surface)
                }
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                labSurface?.release()
                labSurface = null
                labSurfaceTexture = null
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        binding.btnToggleGrid.setOnClickListener {
            val next = !binding.overlayLabGrid.showGrid
            binding.overlayLabGrid.showGrid = next
            binding.btnToggleGrid.text = if (next) "Lưới 3x3: Bật" else "Lưới 3x3: Tắt"
        }

        binding.btnToggleReticle.setOnClickListener {
            val next = !binding.overlayLabGrid.showReticle
            binding.overlayLabGrid.showReticle = next
            binding.btnToggleReticle.text = if (next) "Tâm nét: Bật" else "Tâm nét: Tắt"
        }

        binding.textureLabPreview.setOnClickListener {
            if (liveController.isLiveRunning() && liveController.triggerLiveAutoFocus()) {
                Toast.makeText(context, "Đang lấy nét...", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnLabQuickCapture.setOnClickListener {
            if (!liveController.isLiveRunning()) {
                Toast.makeText(context, "Camera chưa sẵn sàng để chụp", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.btnLabQuickCapture.isEnabled = false
            liveController.captureLiveTestPhoto { ok, msg, bmp, metrics, _ ->
                binding.btnLabQuickCapture.isEnabled = true
                if (ok && bmp != null && metrics != null) {
                    state.lastFrameMetrics = metrics
                    UiHelpers.showCapturedPhotoDialog(context, msg, bmp, metrics, null)
                } else {
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.btnLabVcmSweep.setOnClickListener {
            val cam = state.currentLens() ?: return@setOnClickListener
            if (!liveController.isLiveRunning()) {
                Toast.makeText(context, "Cần mở camera trực tiếp để quét VCM & AF", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.btnLabVcmSweep.isEnabled = false
            updateCheckItem(cam, CheckType.AUTOFOCUS, "Đang quét 5 điểm motor VCM & đo ổn định AF...", CheckStatus.RUNNING)
            liveController.runVcmFocusSweep { vcm ->
                state.lastVcmMetrics = vcm
                state.appendLog("VCM_SWEEP", "ID #${cam.cameraId}: ${vcm.summary}")
                if (!vcm.supported) {
                    binding.btnLabVcmSweep.isEnabled = true
                    updateCheckItem(cam, CheckType.AUTOFOCUS, vcm.summary, CheckStatus.UNSUPPORTED)
                    Toast.makeText(context, vcm.summary, Toast.LENGTH_LONG).show()
                    return@runVcmFocusSweep
                }
                liveController.runAfStabilityTest { af ->
                    state.lastAfStability = af
                    binding.btnLabVcmSweep.isEnabled = true
                    val st = when {
                        !vcm.actuatorResponsive -> CheckStatus.FAIL
                        af.summary.startsWith("LỖI PHẦN CỨNG") -> CheckStatus.FAIL
                        af.faultDomain != FaultDomain.HEALTHY -> CheckStatus.WARNING
                        else -> CheckStatus.PASS
                    }
                    val combined = "VCM: ${vcm.summary} | ${af.summary}"
                    updateAfPhaseChips(af)
                    updateCheckItem(cam, CheckType.AUTOFOCUS, combined, st)
                    state.appendLog("AF_STABILITY", "ID #${cam.cameraId}: ${af.summary}")
                    Toast.makeText(context, af.summary, Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.btnLabOisShake.setOnClickListener {
            val cam = state.currentLens() ?: return@setOnClickListener
            if (!liveController.isLiveRunning()) {
                Toast.makeText(context, "Cần mở camera trực tiếp để test OIS", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.btnLabOisShake.isEnabled = false
            updateCheckItem(cam, CheckType.OIS_GYRO, "Hãy lắc nhẹ tay: đang so sánh OIS Bật vs Tắt...", CheckStatus.RUNNING)
            Toast.makeText(context, "Hãy lắc nhẹ điện thoại ~2 giây để đo bù rung OIS!", Toast.LENGTH_SHORT).show()
            liveController.runOisShakeComparisonTest { rep ->
                state.lastOisShake = rep
                binding.btnLabOisShake.isEnabled = true
                val st = when {
                    !rep.supported -> CheckStatus.UNSUPPORTED
                    rep.effective -> CheckStatus.PASS
                    else -> CheckStatus.FAIL
                }
                updateCheckItem(cam, CheckType.OIS_GYRO, rep.summary, st)
                state.appendLog("OIS_SHAKE", "ID #${cam.cameraId}: ${rep.summary}")
                Toast.makeText(context, rep.summary, Toast.LENGTH_LONG).show()
            }
        }

        binding.btnLabZones5.setOnClickListener {
            val cam = state.currentLens() ?: return@setOnClickListener
            val bmp = try { binding.textureLabPreview.bitmap } catch (_: Exception) { null }
            if (bmp == null) {
                Toast.makeText(context, "Chưa có khung hình để đo 5 góc", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val zone = FrameDiagnosticAnalyzer.analyzeZoneSharpness(cam.cameraId, bmp)
            state.lastZoneSharpness = zone
            val st = if (zone.decenteredSuspected) CheckStatus.FAIL else CheckStatus.PASS
            updateCheckItem(cam, CheckType.LENS_CLARITY_AWB, zone.summary, st)
            state.appendLog("ZONE_5", "ID #${cam.cameraId}: ${zone.summary}")
            Toast.makeText(context, zone.summary, Toast.LENGTH_LONG).show()
        }

        binding.btnLabDustScan.setOnClickListener {
            val cam = state.currentLens() ?: return@setOnClickListener
            val bmp = try { binding.textureLabPreview.bitmap } catch (_: Exception) { null }
            if (bmp == null) {
                Toast.makeText(context, "Chưa có khung hình để soi bụi/điểm chết", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val map = FrameDiagnosticAnalyzer.analyzeDefectMap(cam.cameraId, bmp)
            state.lastSensorMap = map
            val st = when {
                map.hotDeadCount > 2 || map.dustSpotCount > 0 -> CheckStatus.WARNING
                map.hotDeadCount > 0 -> CheckStatus.WARNING
                else -> CheckStatus.PASS
            }
            updateCheckItem(cam, CheckType.DEAD_PIXEL, map.summary, st)
            state.appendLog("DEFECT_MAP", "ID #${cam.cameraId}: ${map.summary}")
            Toast.makeText(context, "${map.summary}\n(Mẹo: Úp kín cam = Dark-Frame • Chĩa tường trắng = Soi bụi)", Toast.LENGTH_LONG).show()
        }

        binding.btnLabStress5x.setOnClickListener {
            val cam = state.currentLens() ?: return@setOnClickListener
            runIntermittentStress5x(cam)
        }

        binding.btnLabCrossSwitch.setOnClickListener { onCrossSwitchRequested() }

        binding.btnFacingAll.setOnClickListener { applyFacingFilter(FacingFilter.ALL) }
        binding.btnFacingBack.setOnClickListener { applyFacingFilter(FacingFilter.BACK) }
        binding.btnFacingFront.setOnClickListener { applyFacingFilter(FacingFilter.FRONT) }
        binding.btnFlipCameraFacing.setOnClickListener { toggleFrontBackLens() }

        binding.btnRunFullCheck.setOnClickListener {
            val cam = state.currentLens() ?: return@setOnClickListener
            runChecksSequence(cam, CheckType.values().toList())
        }
    }

    private fun applyFacingFilter(filter: FacingFilter) {
        if (state.isBusy || state.cameras.isEmpty()) return
        facingFilter = filter
        val current = state.currentLens()
        val nextIndex = when (filter) {
            FacingFilter.ALL -> state.selectedLensIndex
            FacingFilter.BACK -> {
                if (current?.facingLabel == "Sau") state.selectedLensIndex
                else state.cameras.indexOfFirst { it.lensCategory == com.cameradiag.samsung.model.LensCategory.MAIN_WIDE }
                    .takeIf { it >= 0 }
                    ?: state.cameras.indexOfFirst { it.facingLabel == "Sau" }
            }
            FacingFilter.FRONT -> {
                if (current?.facingLabel == "Trước") state.selectedLensIndex
                else state.cameras.indexOfFirst { it.facingLabel == "Trước" }
            }
        }
        buildLensPills()
        if (nextIndex >= 0 && nextIndex != state.selectedLensIndex) {
            selectLens(nextIndex)
        } else if (nextIndex < 0 && filter == FacingFilter.FRONT) {
            Toast.makeText(context, "Thiết bị không báo cáo Camera trước qua Camera2", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleFrontBackLens() {
        if (state.isBusy || state.cameras.isEmpty()) return
        val current = state.currentLens()
        val goingToFront = current?.facingLabel != "Trước"
        if (goingToFront) {
            val frontIdx = state.cameras.indexOfFirst { it.facingLabel == "Trước" }
            if (frontIdx < 0) {
                Toast.makeText(context, "Không tìm thấy Camera trước trên máy", Toast.LENGTH_SHORT).show()
                return
            }
            facingFilter = FacingFilter.FRONT
            buildLensPills()
            selectLens(frontIdx)
        } else {
            val backIdx = state.cameras.indexOfFirst { it.lensCategory == com.cameradiag.samsung.model.LensCategory.MAIN_WIDE }
                .takeIf { it >= 0 }
                ?: state.cameras.indexOfFirst { it.facingLabel == "Sau" }
            if (backIdx >= 0) {
                facingFilter = FacingFilter.BACK
                buildLensPills()
                selectLens(backIdx)
            }
        }
    }

    fun showPermissionBanner(show: Boolean) {
        binding.layoutPermission.visibility = if (show) View.VISIBLE else View.GONE
    }

    fun onTabShown() {
        isTabActive = true
        startGyroOscilloscope()
        refreshTemperature()
        if (!state.isBusy) startPreviewForSelectedLens()
    }

    fun onTabHidden() {
        isTabActive = false
        stopGyroOscilloscope()
    }

    private fun startGyroOscilloscope() {
        liveController.fpcTapGapListener = { gapMs ->
            if (isTabActive && !state.isBusy) {
                state.appendLog("FPC_TAP_GAP", "Đột biến xung nhịp MIPI ${gapMs}ms (nghi lỏng cáp/socket khi rung)")
            }
        }
        liveController.liveWaveformListener = { focusDist, _, _, _ ->
            val now = System.currentTimeMillis()
            if (now - lastWavePostMs >= 70L) {
                lastWavePostMs = now
                val gyroVal = latestGyroDegSec
                mainHandler.post {
                    if (isTabActive) binding.waveformLabLive.pushSample(focusDist, gyroVal)
                }
            }
        }
        if (gyroSensorListener != null) return
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
        sensorManager = sm
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val rad = sqrt(
                    (event.values[0] * event.values[0] +
                        event.values[1] * event.values[1] +
                        event.values[2] * event.values[2]).toDouble()
                )
                latestGyroDegSec = Math.toDegrees(rad).toFloat()
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        gyroSensorListener = listener
        sm.registerListener(listener, gyro, SensorManager.SENSOR_DELAY_UI)
    }

    private fun stopGyroOscilloscope() {
        liveController.liveWaveformListener = null
        liveController.fpcTapGapListener = null
        gyroSensorListener?.let { listener ->
            try { sensorManager?.unregisterListener(listener) } catch (_: Exception) {}
        }
        gyroSensorListener = null
    }

    private fun updateAfPhaseChips(af: AfStabilityReport) {
        binding.tvWavePhase1Chip.text = String.format(
            Locale.US,
            "Pha 1 Khóa tay: %.2f D (%d MOV)",
            af.manualFixedSpread, af.manualMovingFrames
        )
        binding.tvWavePhase2Chip.text = if (af.autoLockSucceeded) {
            "Pha 2 AF: ${af.autoLockMs}ms (${af.autoHuntTransitions} nhảy)"
        } else {
            "Pha 2 AF: Không khóa (${af.autoHuntTransitions} nhảy)"
        }
    }

    fun refreshTemperature() {
        val temp = DeviceHealthReader.readDeviceTemperatureCelsius(context)
        state.lastTempC = temp
        binding.tvLabTemp.text = temp?.let { String.format(Locale.US, "%.1f°C", it) } ?: "--°C"
    }

    fun buildLensPills() {
        val backCount = state.cameras.count { it.facingLabel == "Sau" }
        val frontCount = state.cameras.count { it.facingLabel == "Trước" }
        binding.btnFacingAll.text = "Tất cả (${state.cameras.size})"
        binding.btnFacingBack.text = "Sau ($backCount)"
        binding.btnFacingFront.text = "Trước ($frontCount)"
        styleFacingButton(binding.btnFacingAll, facingFilter == FacingFilter.ALL)
        styleFacingButton(binding.btnFacingBack, facingFilter == FacingFilter.BACK)
        styleFacingButton(binding.btnFacingFront, facingFilter == FacingFilter.FRONT)

        val container = binding.layoutLensPills
        container.removeAllViews()
        val dp = context.resources.displayMetrics.density
        state.cameras.forEachIndexed { idx, cam ->
            val include = when (facingFilter) {
                FacingFilter.ALL -> true
                FacingFilter.BACK -> cam.facingLabel == "Sau"
                FacingFilter.FRONT -> cam.facingLabel == "Trước"
            }
            if (!include) return@forEachIndexed

            val pill = TextView(context).apply {
                tag = idx
                text = UiHelpers.shortPillLabel(cam)
                textSize = 12f
                setPadding((14 * dp).toInt(), (7 * dp).toInt(), (14 * dp).toInt(), (7 * dp).toInt())
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (8 * dp).toInt() }
                setOnClickListener {
                    if (!state.isBusy) selectLens(idx)
                }
            }
            container.addView(pill)
        }
        updateLensPillsStyle()
    }

    private fun styleFacingButton(tv: TextView, selected: Boolean) {
        tv.setBackgroundResource(if (selected) R.drawable.bg_pill_selected else R.drawable.bg_pill_outline)
        tv.setTextColor(
            androidx.core.content.ContextCompat.getColor(
                context,
                if (selected) R.color.text_on_accent else R.color.text_primary
            )
        )
        tv.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    fun selectLens(index: Int) {
        if (index !in state.cameras.indices) return
        state.selectedLensIndex = index
        updateLensPillsStyle()
        val cam = state.cameras[index]
        binding.waveformLabLive.clearSamples()
        binding.waveformLabLive.setMaxDiopters(cam.minFocusDistanceDiopters)
        bindDetailGrid(cam)
        renderHardwareChecks(cam)
        refreshTemperature()
        if (isTabActive && !state.isBusy) startPreviewForSelectedLens()
    }

    private fun updateLensPillsStyle() {
        val container = binding.layoutLensPills
        var activeChild: View? = null
        for (i in 0 until container.childCount) {
            val tv = container.getChildAt(i) as? TextView ?: continue
            val camIndex = tv.tag as? Int ?: continue
            val selected = camIndex == state.selectedLensIndex
            if (selected) activeChild = tv
            tv.setBackgroundResource(if (selected) R.drawable.bg_pill_selected else R.drawable.bg_pill_outline)
            tv.setTextColor(
                androidx.core.content.ContextCompat.getColor(
                    context,
                    if (selected) R.color.text_on_accent else R.color.text_primary
                )
            )
            tv.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
        activeChild?.let { child ->
            binding.scrollLensPills.post {
                val targetX = (child.left - (binding.scrollLensPills.width / 4)).coerceAtLeast(0)
                binding.scrollLensPills.smoothScrollTo(targetX, 0)
            }
        }
    }

    private fun bindDetailGrid(cam: CameraDescriptor) {
        binding.tvLabSpecTag.text = "${cam.zoomLabel ?: cam.facingLabel} • ID #${cam.cameraId}"
        binding.tvGridMpMain.text = if (cam.nativeWidth > cam.pixelArrayWidth) {
            String.format(Locale.US, "%.0f MP (Bin %.1f MP)", cam.nativeMegapixels, cam.megapixels)
        } else {
            String.format(Locale.US, "%.1f MP", cam.megapixels)
        }
        binding.tvGridMpSub.text = "Cảm biến ${cam.opticalFormatLabel ?: "N/A"}"
        binding.tvGridApertureMain.text = cam.aperture?.let { "f/$it" } ?: "N/A"
        binding.tvGridApertureSub.text = cam.equivalentFocalMm?.let {
            String.format(Locale.US, "Quy đổi %.0fmm", it)
        } ?: (cam.focalLengthMm?.let { String.format(Locale.US, "%.1fmm", it) } ?: "N/A")

        binding.tvGridSensorMain.text = if (cam.nativeWidth > cam.pixelArrayWidth) {
            "${cam.nativeWidth}×${cam.nativeHeight}"
        } else {
            "${cam.pixelArrayWidth}×${cam.pixelArrayHeight}"
        }
        binding.tvGridSensorSub.text = if (cam.nativeWidth > cam.pixelArrayWidth && cam.nativePixelPitchUm != null) {
            String.format(Locale.US, "%.2f µm (Bin %.2f µm)", cam.nativePixelPitchUm, cam.pixelPitchUm ?: 0f)
        } else {
            cam.pixelPitchUm?.let { String.format(Locale.US, "Điểm ảnh %.2f µm", it) } ?: "Kích thước N/A"
        }

        binding.tvGridExposureMain.text = "-- • ISO --"
        binding.tvGridExposureSub.text = "${if (cam.hasOis) "OIS" else "No-OIS"} • ${if (cam.hasAutoFocus) "AF" else "Fixed"}"
        binding.tvGridVideoMain.text = cam.maxVideoSummary
        binding.tvGridVideoSub.text = "Max ${cam.maxFps}fps • ${cam.fovDegrees?.let { String.format(Locale.US, "FOV %.0f°", it) } ?: cam.maxJpegSizeLabel}"
        binding.tvGridHalMain.text = "HAL ${cam.hardwareLevel}"
        binding.tvGridHalSub.text = cam.capabilitiesSummary
    }

    fun startPreviewForSelectedLens() {
        val cam = state.currentLens() ?: return
        val surf = labSurface ?: return
        UiHelpers.applyPreviewAspectRatio(cam, binding.layoutLabViewfinder, binding.textureLabPreview, labSurfaceTexture)

        binding.textureLabPreview.visibility = View.INVISIBLE
        binding.layoutLabIdle.visibility = View.VISIBLE
        binding.layoutLabError.visibility = View.GONE
        binding.tvLabHudResFps.text = "${cam.previewWidth}×${cam.previewHeight} • Mở..."
        binding.tvLabHudAf.text = "AF --"

        liveController.startLivePreview(
            descriptor = cam,
            initialManualParams = ManualProParams(isManualMode = false),
            previewSurfaceProvider = { surf },
            previewTextureView = binding.textureLabPreview,
            onOpened = { openMs -> state.appendLog("LIVE_OPEN", "ID #${cam.cameraId} opened in ${openMs}ms") },
            onLiveStats = { tel ->
                binding.textureLabPreview.visibility = View.VISIBLE
                binding.layoutLabIdle.visibility = View.GONE
                binding.layoutLabError.visibility = View.GONE
                val activeTag = tel.activePhysicalId?.let { " • Act #$it" } ?: ""
                binding.tvLabHudResFps.text = "${cam.previewWidth}×${cam.previewHeight} • ${tel.fps} FPS$activeTag"
                binding.tvLabHudAf.text = "${TelemetryFormatter.formatAfState(tel.afState)} • ${tel.firstFrameMs}ms"
                binding.tvGridExposureMain.text =
                    "${TelemetryFormatter.formatExposureNs(tel.exposureNs)} • ${TelemetryFormatter.formatIso(tel.iso)}"
            },
            onError = { err -> showErrorOverlay(cam, err) }
        )
    }

    private fun showErrorOverlay(cam: CameraDescriptor, err: MappedCameraError) {
        binding.textureLabPreview.visibility = View.INVISIBLE
        binding.layoutLabIdle.visibility = View.GONE
        binding.layoutLabError.visibility = View.VISIBLE
        binding.tvLabErrCode.text = err.code
        binding.tvLabErrDetail.text = "${err.title}\n${err.probableCause}"
        binding.tvLabGlobalStatus.text = "Có lỗi"
        UiHelpers.setStatusBadgeColors(context, binding.tvLabGlobalStatus, CheckStatus.FAIL)
        state.appendLog("CAM_ERR", "ID #${cam.cameraId}: ${err.code} - ${err.title}")
    }

    fun renderHardwareChecks(cam: CameraDescriptor) {
        val checks = state.perLensChecks.getOrPut(cam.uniqueKey) { state.createDefaultChecks() }
        val container = binding.layoutHwChecksContainer
        container.removeAllViews()
        val inflater = LayoutInflater.from(context)

        for (item in checks) {
            val row = ItemHwCheckBinding.inflate(inflater, container, false)
            row.tvCheckTitle.text = item.title
            row.tvCheckDetail.text = item.detail
            row.tvCheckBadge.text = item.status.labelVi
            UiHelpers.setStatusBadgeColors(context, row.tvCheckBadge, item.status)
            row.ivCheckIcon.setImageResource(
                when (item.type) {
                    CheckType.SENSOR_CONNECTION -> R.drawable.ic_chk_sensor
                    CheckType.DEAD_PIXEL -> R.drawable.ic_chk_pixel
                    CheckType.AUTOFOCUS -> R.drawable.ic_chk_af
                    CheckType.OIS_GYRO -> R.drawable.ic_chk_ois
                    CheckType.FLASH_LED -> R.drawable.ic_chk_flash
                    CheckType.LENS_CLARITY_AWB -> R.drawable.ic_chk_clarity
                }
            )
            row.root.setOnClickListener {
                if (!state.isBusy) runChecksSequence(cam, listOf(item.type))
            }
            container.addView(row.root)
        }
        updateVerdictSummary(cam, checks)
    }

    private fun updateVerdictSummary(cam: CameraDescriptor, checks: List<HardwareCheckItem>) {
        val completed = checks.count { it.status != CheckStatus.PENDING && it.status != CheckStatus.RUNNING }
        val fails = checks.count { it.status == CheckStatus.FAIL }
        val warns = checks.count { it.status == CheckStatus.WARNING }
        val passed = checks.count { it.status == CheckStatus.PASS || it.status == CheckStatus.UNSUPPORTED }

        binding.tvHwVerdictScore.text = "$passed/${checks.size}"
        when {
            completed == 0 -> {
                binding.tvHwVerdictTitle.text = "Chưa kiểm tra"
                binding.tvHwVerdictSub.text = "Bấm 'Chạy kiểm tra toàn bộ' để đo 6 hạng mục thực tế"
                binding.tvLabGlobalStatus.text = "Sẵn sàng"
                UiHelpers.setStatusBadgeColors(context, binding.tvLabGlobalStatus, CheckStatus.PASS)
            }
            fails > 0 -> {
                binding.tvHwVerdictTitle.text = "Phát hiện $fails lỗi"
                binding.tvHwVerdictSub.text = "${cam.displayLabel} có dấu hiệu lỗi phần cứng"
                binding.tvLabGlobalStatus.text = "Có lỗi"
                UiHelpers.setStatusBadgeColors(context, binding.tvLabGlobalStatus, CheckStatus.FAIL)
            }
            warns > 0 -> {
                binding.tvHwVerdictTitle.text = "Cần lưu ý ($warns)"
                binding.tvHwVerdictSub.text = "${cam.displayLabel} có cảnh báo nhẹ"
                binding.tvLabGlobalStatus.text = "Cảnh báo"
                UiHelpers.setStatusBadgeColors(context, binding.tvLabGlobalStatus, CheckStatus.WARNING)
            }
            else -> {
                binding.tvHwVerdictTitle.text = "Không có lỗi"
                binding.tvHwVerdictSub.text = "${cam.displayLabel} hoạt động ổn định"
                binding.tvLabGlobalStatus.text = "Đạt chuẩn"
                UiHelpers.setStatusBadgeColors(context, binding.tvLabGlobalStatus, CheckStatus.PASS)
            }
        }
    }

    fun updateCheckItem(cam: CameraDescriptor, type: CheckType, detail: String, status: CheckStatus) {
        val list = state.perLensChecks.getOrPut(cam.uniqueKey) { state.createDefaultChecks() }
        val idx = list.indexOfFirst { it.type == type }
        if (idx >= 0) {
            list[idx] = list[idx].copy(detail = detail, status = status)
            if (state.currentLens()?.uniqueKey == cam.uniqueKey) renderHardwareChecks(cam)
        }
    }

    private fun runChecksSequence(cam: CameraDescriptor, types: List<CheckType>) {
        if (state.isBusy) return
        state.isBusy = true
        binding.btnRunFullCheck.isEnabled = false
        binding.btnRunFullCheck.text = "Đang kiểm tra phần cứng..."
        refreshTemperature()

        fun executeAt(idx: Int) {
            if (idx >= types.size) {
                state.isBusy = false
                binding.btnRunFullCheck.isEnabled = true
                binding.btnRunFullCheck.text = "Chạy kiểm tra toàn bộ"
                refreshTemperature()
                state.appendLog("LAB_DONE", "Finished ${types.size} checks for ID #${cam.cameraId}")
                if (!liveController.isLiveRunning() && isTabActive) startPreviewForSelectedLens()
                return
            }

            val step = types[idx]
            updateCheckItem(cam, step, "Đang thực hiện đo kiểm...", CheckStatus.RUNNING)

            when (step) {
                CheckType.SENSOR_CONNECTION -> {
                    liveController.stopLivePreview()
                    diagRunner.testCamera(cam, 1, { labSurface }, { _, _, _ -> }) { res ->
                        state.perLensSweepResults[cam.uniqueKey] = res
                        if (res.status == TestStatus.PASS) {
                            updateCheckItem(cam, step, "Mở ${res.avgOpenMs}ms • Lên hình ${res.avgFirstFrameMs}ms (${res.lastFramesReceived}f)", CheckStatus.PASS)
                        } else {
                            updateCheckItem(cam, step, "${res.lastErrorCode}: ${res.lastErrorTitle}", CheckStatus.FAIL)
                        }
                        startPreviewForSelectedLens()
                        mainHandler.postDelayed({ executeAt(idx + 1) }, 550L)
                    }
                }
                CheckType.DEAD_PIXEL -> {
                    if (!liveController.isLiveRunning()) {
                        updateCheckItem(cam, step, "Không có luồng hình để quét pixel", CheckStatus.FAIL)
                        executeAt(idx + 1)
                        return
                    }
                    liveController.captureLiveTestPhoto { ok, msg, bmp, metrics, _ ->
                        if (ok && metrics != null) {
                            state.lastFrameMetrics = metrics
                            if (bmp != null) {
                                state.lastSensorMap = FrameDiagnosticAnalyzer.analyzeDefectMap(cam.cameraId, bmp)
                            }
                            val st = when {
                                metrics.deadOrHotPixels == 0 -> CheckStatus.PASS
                                metrics.deadOrHotPixels <= 3 -> CheckStatus.WARNING
                                else -> CheckStatus.FAIL
                            }
                            updateCheckItem(cam, step, "${metrics.deadOrHotPixels} điểm bất thường / ${metrics.sampledPixels} mẫu", st)
                        } else {
                            updateCheckItem(cam, step, msg, CheckStatus.FAIL)
                        }
                        executeAt(idx + 1)
                    }
                }
                CheckType.AUTOFOCUS -> {
                    if (!cam.hasAutoFocus || cam.minFocusDistanceDiopters <= 0f) {
                        updateCheckItem(cam, step, "Ống kính lấy nét cố định (Fixed Focus)", CheckStatus.UNSUPPORTED)
                        executeAt(idx + 1)
                        return
                    }
                    if (!liveController.isLiveRunning()) {
                        updateCheckItem(cam, step, "Camera chưa mở để test AF", CheckStatus.FAIL)
                        executeAt(idx + 1)
                        return
                    }
                    updateCheckItem(cam, step, "Đang khóa nét tay (kiểm tra rung VCM) & test AF tự động...", CheckStatus.RUNNING)
                    liveController.runAfStabilityTest { af ->
                        state.lastAfStability = af
                        updateAfPhaseChips(af)
                        val st = when {
                            !af.supported -> CheckStatus.UNSUPPORTED
                            af.summary.startsWith("LỖI PHẦN CỨNG") -> CheckStatus.FAIL
                            af.faultDomain != FaultDomain.HEALTHY -> CheckStatus.WARNING
                            else -> CheckStatus.PASS
                        }
                        updateCheckItem(cam, step, af.summary, st)
                        state.appendLog("AF_STABILITY", "ID #${cam.cameraId}: ${af.summary}")
                        executeAt(idx + 1)
                    }
                }
                CheckType.OIS_GYRO -> {
                    DeviceHealthReader.measureGyroscopeDetailedAsync(context) { res ->
                        state.lastGyroMeasurement = res
                        state.lastGyroDriftDegSec = if (res.available) res.avgDegPerSec else null
                        if (!res.available) {
                            updateCheckItem(cam, step, "Không tìm thấy cảm biến Gyroscope", CheckStatus.UNSUPPORTED)
                        } else {
                            val oisConfirmed = liveController.isOisHardwareConfirmedActive()
                            val oisLabel = when {
                                !cam.hasOis -> "Không có OIS"
                                oisConfirmed == true -> "OIS HAL: Đang bật"
                                oisConfirmed == false -> "OIS HAL: Đang tắt!"
                                else -> "OIS phần cứng"
                            }
                            val (detail, st) = when {
                                res.isDeviceMoving -> String.format(
                                    Locale.US,
                                    "%s • Máy đang rung/cầm tay (%.1f°/s, ±%.2f) - Đặt lên bàn để đo chuẩn",
                                    oisLabel, res.avgDegPerSec, res.stdDevDegPerSec
                                ) to CheckStatus.WARNING
                                res.hasHardwareDrift -> String.format(
                                    Locale.US,
                                    "%s • LỖI TRÔI GYRO %.2f°/s (lúc máy đứng yên)",
                                    oisLabel, res.avgDegPerSec
                                ) to CheckStatus.FAIL
                                cam.hasOis && oisConfirmed == false -> String.format(
                                    Locale.US,
                                    "%s • Gyro tĩnh chuẩn %.2f°/s",
                                    oisLabel, res.avgDegPerSec
                                ) to CheckStatus.WARNING
                                else -> String.format(
                                    Locale.US,
                                    "%s • Gyro tĩnh chuẩn %.2f°/s",
                                    oisLabel, res.avgDegPerSec
                                ) to CheckStatus.PASS
                            }
                            updateCheckItem(cam, step, detail, st)
                            state.appendLog("OIS_GYRO", detail)
                        }
                        executeAt(idx + 1)
                    }
                }
                CheckType.FLASH_LED -> {
                    if (!cam.hasFlash) {
                        updateCheckItem(cam, step, "Ống kính này không tích hợp Flash LED", CheckStatus.UNSUPPORTED)
                        executeAt(idx + 1)
                        return
                    }
                    if (!liveController.isLiveRunning()) {
                        updateCheckItem(cam, step, "Camera chưa mở để test Flash", CheckStatus.FAIL)
                        executeAt(idx + 1)
                        return
                    }
                    liveController.runFlashSyncTest { rep ->
                        state.lastFlashSync = rep
                        val st = if (!rep.supported) CheckStatus.UNSUPPORTED else if (rep.syncHealthy) CheckStatus.PASS else CheckStatus.WARNING
                        updateCheckItem(cam, step, rep.summary, st)
                        state.appendLog("FLASH_SYNC", "ID #${cam.cameraId}: ${rep.summary}")
                        executeAt(idx + 1)
                    }
                }
                CheckType.LENS_CLARITY_AWB -> {
                    if (!liveController.isLiveRunning()) {
                        updateCheckItem(cam, step, "Không có luồng hình để đánh giá", CheckStatus.FAIL)
                        executeAt(idx + 1)
                        return
                    }
                    liveController.captureLiveTestPhoto { ok, msg, bmp, metrics, _ ->
                        if (ok && metrics != null) {
                            state.lastFrameMetrics = metrics
                            liveController.getLatestLensShadingReport()?.let { state.lastLensShading = it }
                            val zone = bmp?.let { FrameDiagnosticAnalyzer.analyzeZoneSharpness(cam.cameraId, it) }
                            if (zone != null) state.lastZoneSharpness = zone
                            val st = when {
                                (metrics.avgBrightness < 8 && metrics.maxBrightness < 20) || metrics.channelCollapse != null -> CheckStatus.FAIL
                                zone?.decenteredSuspected == true -> CheckStatus.WARNING
                                metrics.sharpnessScore < 6 || metrics.awbDelta > 3.5f || metrics.rowBandingScore > 18f -> CheckStatus.WARNING
                                else -> CheckStatus.PASS
                            }
                            val zoneTxt = zone?.let { " • Lệch góc=${it.decenteredSuspected}" } ?: ""
                            updateCheckItem(
                                cam,
                                step,
                                String.format(Locale.US, "Sáng %d/255 • Nét %d • %s%s", metrics.avgBrightness, metrics.sharpnessScore, metrics.dominantCast, zoneTxt),
                                st
                            )
                        } else {
                            updateCheckItem(cam, step, msg, CheckStatus.FAIL)
                        }
                        executeAt(idx + 1)
                    }
                }
            }
        }
        executeAt(0)
    }

    private fun runIntermittentStress5x(cam: CameraDescriptor) {
        if (state.isBusy) return
        state.isBusy = true
        binding.btnLabStress5x.isEnabled = false
        binding.btnRunFullCheck.isEnabled = false
        liveController.stopLivePreview()
        updateCheckItem(cam, CheckType.SENSOR_CONNECTION, "Đang test chập chờn 5 lần liên tiếp...", CheckStatus.RUNNING)

        diagRunner.testCamera(
            descriptor = cam,
            repeatCount = 5,
            previewSurfaceProvider = { labSurface },
            onAttemptProgress = { attempt, total, phase ->
                binding.tvLabHudResFps.text = "Test $attempt/$total • $phase"
            },
            onComplete = { res ->
                state.isBusy = false
                binding.btnLabStress5x.isEnabled = true
                binding.btnRunFullCheck.isEnabled = true
                state.perLensSweepResults[cam.uniqueKey] = res
                val st = when (res.status) {
                    TestStatus.PASS -> CheckStatus.PASS
                    TestStatus.WARNING -> CheckStatus.WARNING
                    else -> CheckStatus.FAIL
                }
                val detail = if (res.lastErrorCode != null) {
                    "Đạt ${res.successCount}/5 • Lỗi: ${res.lastErrorCode}"
                } else {
                    "Đạt 5/5 • Mở TB ${res.avgOpenMs}ms • Frame1 ${res.avgFirstFrameMs}ms"
                }
                updateCheckItem(cam, CheckType.SENSOR_CONNECTION, detail, st)
                state.appendLog("STRESS_5X", "ID #${cam.cameraId}: ${res.successCount}/5 OK")
                startPreviewForSelectedLens()
                Toast.makeText(context, "Test 5x xong: ${res.successCount}/5 thành công", Toast.LENGTH_LONG).show()
            }
        )
    }

    fun releaseSurfaces() {
        stopGyroOscilloscope()
        labSurface?.release()
        labSurface = null
    }
}
