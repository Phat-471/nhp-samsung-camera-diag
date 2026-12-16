package com.cameradiag.samsung.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.cameradiag.samsung.R
import com.cameradiag.samsung.camera.ProCameraSettings
import com.cameradiag.samsung.camera.ProColorFilter
import com.cameradiag.samsung.camera.ProFlashMode
import com.cameradiag.samsung.camera.ProMediaRecorderController
import com.cameradiag.samsung.databinding.ViewTabCameraBinding
import com.cameradiag.samsung.model.CameraDescriptor
import com.cameradiag.samsung.model.LensCategory
import com.cameradiag.samsung.utils.TelemetryFormatter
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln

class CameraAppTabController(
    private val context: Context,
    private val binding: ViewTabCameraBinding,
    private val state: AppDiagState,
    private val proController: ProMediaRecorderController,
    private val hasAudioPermission: () -> Boolean,
    private val onRequestAudioPermission: () -> Unit
) {

    private enum class ProParam { ISO, SPEED, EV, FOCUS, WB }

    private var surfaceTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var isTabActive = false
    private var isProScreen = false
    private var isVideoMode = false
    private var timerSeconds = 0
    private var aspectMode = 0 // 0=3:4, 1=9:16, 2=1:1
    private var activeProParam = ProParam.ISO
    private var isoProg = 20
    private var speedProg = 45
    private var evProg = 12
    private var focusProg = 0
    private var wbProg = 55

    private var settings = ProCameraSettings()
    private var lastSavedUri: Uri? = null
    private var lastCapturedBmp: Bitmap? = null
    private var lastShutterLabel = "1/100s"
    private var lastIsoLabel = "200"
    private var recSeconds = 0
    private var lastHistMs = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (!proController.isRecordingNow()) return
            recSeconds++
            binding.tvCamRecTimer.text = String.format(Locale.US, "● REC %02d:%02d", recSeconds / 60, recSeconds % 60)
            mainHandler.postDelayed(this, 1000L)
        }
    }

    fun setup() {
        binding.layoutCamViewfinder.clipToOutline = true
        val prefs = CameraSettingsDialog.load(context)
        applyPrefs(prefs)

        binding.textureCamPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                surfaceTexture = surface
                previewSurface = Surface(surface)
                state.currentLens()?.let {
                    UiHelpers.applyPreviewAspectRatio(it, binding.layoutCamViewfinder, binding.textureCamPreview, surface)
                    if (isTabActive) startPreview()
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                state.currentLens()?.let {
                    UiHelpers.applyPreviewAspectRatio(it, binding.layoutCamViewfinder, binding.textureCamPreview, surface)
                }
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                previewSurface?.release()
                previewSurface = null
                surfaceTexture = null
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                if (isProScreen && isTabActive) {
                    val now = System.currentTimeMillis()
                    if (now - lastHistMs > 260L) {
                        lastHistMs = now
                        try { binding.textureCamPreview.bitmap } catch (_: Exception) { null }?.let { bmp ->
                            binding.histogramCamLive.updateFromBitmap(bmp)
                        }
                    }
                }
            }
        }

        // Top Bar Controls (Basic)
        binding.btnCamFlash.setOnClickListener {
            val modes = ProFlashMode.values()
            val next = modes[(settings.flashMode.ordinal + 1) % modes.size]
            settings = settings.copy(flashMode = next)
            binding.btnCamFlash.text = next.labelVi
            proController.updateSettings(settings)
        }

        binding.btnCamTimer.setOnClickListener {
            timerSeconds = when (timerSeconds) { 0 -> 3; 3 -> 10; else -> 0 }
            binding.btnCamTimer.text = "${timerSeconds}s"
        }

        binding.btnCamRatio.setOnClickListener {
            aspectMode = (aspectMode + 1) % 3
            val (label, hDp) = when (aspectMode) {
                1 -> "9:16" to 380
                2 -> "1:1" to 280
                else -> "3:4" to 320
            }
            binding.btnCamRatio.text = label
            val lp = binding.layoutCamViewfinder.layoutParams
            lp.height = (hDp * context.resources.displayMetrics.density).toInt()
            binding.layoutCamViewfinder.layoutParams = lp
        }

        binding.btnCamGrid.setOnClickListener {
            val next = !binding.overlayCamGrid.showGrid
            binding.overlayCamGrid.showGrid = next
            binding.overlayCamGrid.showReticle = next
        }

        val openSettings = View.OnClickListener {
            CameraSettingsDialog.show(context) { updated -> applyPrefs(updated) }
        }
        binding.btnCamSettings.setOnClickListener(openSettings)
        binding.btnCamSettingsPro.setOnClickListener(openSettings)

        // Basic Mode Strip
        binding.btnModeNight.setOnClickListener { switchBasicMode(video = false, active = binding.btnModeNight) }
        binding.btnModePortrait.setOnClickListener { switchBasicMode(video = false, active = binding.btnModePortrait) }
        binding.btnModePhoto.setOnClickListener { switchBasicMode(video = false, active = binding.btnModePhoto) }
        binding.btnModeVideo.setOnClickListener { switchBasicMode(video = true, active = binding.btnModeVideo) }
        binding.btnModeProEntry.setOnClickListener { enterProScreen(video = false) }

        // Basic Filters & EV
        binding.btnFilterNatural.setOnClickListener { selectFilter(ProColorFilter.NATURAL, binding.btnFilterNatural) }
        binding.btnFilterWarm.setOnClickListener { selectFilter(ProColorFilter.WARM, binding.btnFilterWarm) }
        binding.btnFilterCinema.setOnClickListener { selectFilter(ProColorFilter.CINEMA, binding.btnFilterCinema) }
        binding.btnFilterBw.setOnClickListener { selectFilter(ProColorFilter.BW, binding.btnFilterBw) }

        binding.seekCamEvBasic.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                evProg = progress
                val ev = progress - 12
                binding.tvCamEvBasic.text = String.format(Locale.US, "EV %+.1f", ev * 0.25f)
                settings = settings.copy(evCompensation = ev)
                proController.updateSettings(settings)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Pro Screen Controls
        binding.btnProPhotoMode.setOnClickListener { enterProScreen(video = false) }
        binding.btnProVideoMode.setOnClickListener { enterProScreen(video = true) }
        binding.btnProBackBasic.setOnClickListener { exitProScreen() }
        binding.btnProAutoReset.setOnClickListener {
            settings = settings.copy(manualMode = false, evCompensation = 0)
            evProg = 12; focusProg = 0
            proController.updateSettings(settings)
            refreshProCards()
            Toast.makeText(context, "Đã đặt lại Auto (AF/AE)", Toast.LENGTH_SHORT).show()
        }
        binding.btnProLutCycle.setOnClickListener {
            val vals = ProColorFilter.values()
            val next = vals[(settings.colorFilter.ordinal + 1) % vals.size]
            settings = settings.copy(colorFilter = next)
            binding.btnProLutCycle.text = "LUT: ${next.labelVi}"
            proController.updateSettings(settings)
        }
        binding.btnProFocusAssist.setOnClickListener {
            binding.overlayCamGrid.showReticle = !binding.overlayCamGrid.showReticle
        }

        // 5 Pro Parameter Cards
        binding.cardParamIso.setOnClickListener { selectProParam(ProParam.ISO) }
        binding.cardParamSpeed.setOnClickListener { selectProParam(ProParam.SPEED) }
        binding.cardParamEv.setOnClickListener { selectProParam(ProParam.EV) }
        binding.cardParamFocus.setOnClickListener { selectProParam(ProParam.FOCUS) }
        binding.cardParamWb.setOnClickListener { selectProParam(ProParam.WB) }

        binding.seekProActiveParam.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val cam = state.currentLens() ?: return
                when (activeProParam) {
                    ProParam.ISO -> isoProg = progress
                    ProParam.SPEED -> speedProg = progress
                    ProParam.EV -> evProg = progress
                    ProParam.FOCUS -> focusProg = progress
                    ProParam.WB -> wbProg = progress
                }
                settings = settings.copy(manualMode = activeProParam != ProParam.EV && cam.supportsManualSensor)
                applyProValues(cam)
                proController.updateSettings(settings)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Flip Rear/Front
        binding.btnCamFlip.setOnClickListener {
            if (proController.isRecordingNow() || state.cameras.isEmpty()) return@setOnClickListener
            val current = state.currentLens()
            val nextIdx = if (current?.facingLabel != "Trước") {
                state.cameras.indexOfFirst { it.facingLabel == "Trước" }
            } else {
                state.cameras.indexOfFirst { it.lensCategory == LensCategory.MAIN_WIDE }
                    .takeIf { it >= 0 } ?: state.cameras.indexOfFirst { it.facingLabel == "Sau" }
            }
            if (nextIdx >= 0) {
                state.selectedLensIndex = nextIdx
                buildLensPills()
                startPreview()
            }
        }

        // Shutter Button
        binding.btnCamShutter.setOnClickListener {
            if (isVideoMode) {
                if (proController.isRecordingNow()) {
                    stopRecordingUi()
                } else if (!hasAudioPermission()) {
                    onRequestAudioPermission()
                } else {
                    startRecordingUi()
                }
            } else {
                if (timerSeconds > 0) runCountdownAndCapture(timerSeconds) else triggerCapturePhoto()
            }
        }

        // Thumbnail -> Open Screen 3 Photo Editor & EXIF (for photos) or Gallery (for video)
        binding.ivCamLastThumb.setOnClickListener {
            val bmp = lastCapturedBmp
            val cam = state.currentLens()
            if (bmp != null && !isVideoMode) {
                val focal = cam?.equivalentFocalMm?.let { String.format(Locale.US, "%.0fmm", it) } ?: "23mm"
                val ap = cam?.aperture?.let { "f/$it" } ?: "f/1.8"
                CameraPhotoEditorDialog.show(
                    context = context,
                    sourceBitmap = bmp,
                    focalLabel = focal,
                    apertureLabel = ap,
                    shutterLabel = lastShutterLabel,
                    isoLabel = lastIsoLabel,
                    badgeLabel = if (settings.colorFilter == ProColorFilter.NATURAL) "JPEG" else settings.colorFilter.labelVi
                ) { uri ->
                    lastSavedUri = uri
                }
            } else {
                lastSavedUri?.let { uri ->
                    try {
                        val i = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "video/*")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(i)
                    } catch (_: Exception) {}
                }
            }
        }
    }

    private fun applyPrefs(prefs: CameraAppPrefs) {
        binding.overlayCamGrid.showGrid = prefs.showGrid
        binding.overlayCamGrid.showReticle = prefs.showGrid
        binding.btnProRawBadge.text = if (prefs.saveRaw) "RAW+JPG" else "JPEG"
        settings = settings.copy(prefer4kVideo = prefs.prefer4k, oisEnabled = prefs.superSteady)
        if (isTabActive) proController.updateSettings(settings)
    }

    private fun switchBasicMode(video: Boolean, active: TextView) {
        if (proController.isRecordingNow()) return
        isVideoMode = video
        listOf(binding.btnModeNight, binding.btnModePortrait, binding.btnModePhoto, binding.btnModeVideo).forEach { tv ->
            val sel = tv == active
            tv.setBackgroundResource(if (sel) R.drawable.bg_pill_selected else 0)
            tv.setTextColor(ContextCompat.getColor(context, if (sel) R.color.text_on_accent else R.color.text_secondary))
        }
        binding.btnCamShutter.setBackgroundResource(if (video) R.drawable.bg_shutter_video else R.drawable.bg_shutter_photo)
    }

    private fun enterProScreen(video: Boolean) {
        if (proController.isRecordingNow()) return
        isProScreen = true
        isVideoMode = video
        binding.layoutCamTopBasic.visibility = View.GONE
        binding.layoutCamTopPro.visibility = View.VISIBLE
        binding.layoutCamPanelBasic.visibility = View.GONE
        binding.layoutCamPanelPro.visibility = View.VISIBLE
        binding.histogramCamLive.visibility = View.VISIBLE
        binding.ivCamLastThumb.visibility = View.GONE
        binding.btnProAutoReset.visibility = View.VISIBLE
        binding.btnCamFlip.visibility = View.GONE
        binding.btnProBackBasic.visibility = View.VISIBLE

        stylePill(binding.btnProPhotoMode, !video)
        stylePill(binding.btnProVideoMode, video)
        binding.btnCamShutter.setBackgroundResource(if (video) R.drawable.bg_shutter_video else R.drawable.bg_shutter_photo)
        selectProParam(activeProParam)
    }

    private fun exitProScreen() {
        if (proController.isRecordingNow()) return
        isProScreen = false
        settings = settings.copy(manualMode = false)
        proController.updateSettings(settings)
        binding.layoutCamTopBasic.visibility = View.VISIBLE
        binding.layoutCamTopPro.visibility = View.GONE
        binding.layoutCamPanelBasic.visibility = View.VISIBLE
        binding.layoutCamPanelPro.visibility = View.GONE
        binding.histogramCamLive.visibility = View.GONE
        binding.ivCamLastThumb.visibility = View.VISIBLE
        binding.btnProAutoReset.visibility = View.GONE
        binding.btnCamFlip.visibility = View.VISIBLE
        binding.btnProBackBasic.visibility = View.GONE
        switchBasicMode(video = false, active = binding.btnModePhoto)
    }

    private fun selectFilter(filter: ProColorFilter, activeBtn: TextView) {
        settings = settings.copy(colorFilter = filter)
        listOf(binding.btnFilterNatural, binding.btnFilterWarm, binding.btnFilterCinema, binding.btnFilterBw).forEach { tv ->
            val sel = tv == activeBtn
            tv.setBackgroundResource(if (sel) R.drawable.bg_chip else R.drawable.bg_pill_outline)
            tv.setTextColor(ContextCompat.getColor(context, if (sel) R.color.brand_primary_dark else R.color.text_primary))
        }
        proController.updateSettings(settings)
    }

    private fun selectProParam(param: ProParam) {
        activeProParam = param
        val (name, prog, maxProg) = when (param) {
            ProParam.ISO -> Triple("ISO", isoProg, 100)
            ProParam.SPEED -> Triple("SPEED", speedProg, 100)
            ProParam.EV -> Triple("EV", evProg, 24)
            ProParam.FOCUS -> Triple("FOCUS", focusProg, 100)
            ProParam.WB -> Triple("WB", wbProg, 100)
        }
        binding.tvProActiveParamName.text = name
        binding.seekProActiveParam.max = maxProg
        binding.seekProActiveParam.progress = prog
        state.currentLens()?.let { applyProValues(it) }
    }

    private fun applyProValues(cam: CameraDescriptor) {
        val iso = (cam.minIso + (cam.maxIso - cam.minIso) * (isoProg / 100f)).toInt()
        val minExp = cam.minExposureNs.coerceAtLeast(100_000L).toDouble()
        val maxExp = cam.maxExposureNs.coerceAtMost(1_000_000_000L).coerceAtLeast(1_000_000L).toDouble()
        val expNs = exp(ln(minExp) + (ln(maxExp) - ln(minExp)) * (speedProg / 100.0)).toLong()
        val ev = evProg - 12
        val focusDist = cam.minFocusDistanceDiopters * (focusProg / 100f)
        val kelvin = 2300 + ((7500 - 2300) * (wbProg / 100f)).toInt()

        settings = settings.copy(evCompensation = ev, iso = iso, exposureNs = expNs, focusDistance = focusDist, kelvin = kelvin)
        refreshProCards()
    }

    private fun refreshProCards() {
        val speedTxt = TelemetryFormatter.formatExposureNs(settings.exposureNs)
        val evTxt = String.format(Locale.US, "%+.1f", settings.evCompensation * 0.25f)
        val focusTxt = if (!settings.manualMode || focusProg == 0) "AF-C" else TelemetryFormatter.formatFocusDistance(settings.focusDistance)
        val wbTxt = "${settings.kelvin}K"

        binding.cardParamIso.text = "ISO\n${settings.iso}"
        binding.cardParamSpeed.text = "SPEED\n$speedTxt"
        binding.cardParamEv.text = "EV\n$evTxt"
        binding.cardParamFocus.text = "FOCUS\n$focusTxt"
        binding.cardParamWb.text = "WB\n$wbTxt"

        binding.tvProActiveParamVal.text = when (activeProParam) {
            ProParam.ISO -> settings.iso.toString()
            ProParam.SPEED -> speedTxt
            ProParam.EV -> evTxt
            ProParam.FOCUS -> focusTxt
            ProParam.WB -> wbTxt
        }

        val map = mapOf(
            ProParam.ISO to binding.cardParamIso,
            ProParam.SPEED to binding.cardParamSpeed,
            ProParam.EV to binding.cardParamEv,
            ProParam.FOCUS to binding.cardParamFocus,
            ProParam.WB to binding.cardParamWb
        )
        map.forEach { (p, tv) ->
            val sel = p == activeProParam
            tv.setBackgroundResource(if (sel) R.drawable.bg_chip else R.drawable.bg_pill_outline)
            tv.setTextColor(ContextCompat.getColor(context, if (sel) R.color.brand_primary_dark else R.color.text_primary))
        }
    }

    private fun runCountdownAndCapture(sec: Int) {
        binding.btnCamShutter.isEnabled = false
        binding.tvCamCountdown.visibility = View.VISIBLE
        fun step(rem: Int) {
            if (rem <= 0) {
                binding.tvCamCountdown.visibility = View.GONE
                triggerCapturePhoto()
                return
            }
            binding.tvCamCountdown.text = rem.toString()
            mainHandler.postDelayed({ step(rem - 1) }, 1000L)
        }
        step(sec)
    }

    private fun triggerCapturePhoto() {
        binding.btnCamShutter.isEnabled = false
        proController.capturePhoto { _, uri, thumb, msg ->
            binding.btnCamShutter.isEnabled = true
            if (thumb != null) {
                lastCapturedBmp = thumb
                binding.ivCamLastThumb.setImageBitmap(thumb)
            }
            if (uri != null) lastSavedUri = uri
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun startRecordingAfterPermission() {
        if (isTabActive && isVideoMode && !proController.isRecordingNow()) startRecordingUi()
    }

    private fun startRecordingUi() {
        proController.startVideoRecording { ok, msg ->
            if (ok) {
                recSeconds = 0
                binding.tvCamRecTimer.text = "● REC 00:00"
                binding.tvCamRecTimer.visibility = View.VISIBLE
                mainHandler.postDelayed(recTimerRunnable, 1000L)
            }
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopRecordingUi() {
        mainHandler.removeCallbacks(recTimerRunnable)
        binding.tvCamRecTimer.visibility = View.GONE
        proController.stopVideoRecording { uri, msg ->
            if (uri != null) lastSavedUri = uri
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun stylePill(tv: TextView, selected: Boolean) {
        tv.setBackgroundResource(if (selected) R.drawable.bg_pill_selected else R.drawable.bg_pill_outline)
        tv.setTextColor(ContextCompat.getColor(context, if (selected) R.color.text_on_accent else R.color.text_primary))
    }

    fun onTabShown() {
        isTabActive = true
        buildLensPills()
        startPreview()
    }

    fun onTabHidden() {
        isTabActive = false
        if (proController.isRecordingNow()) stopRecordingUi() else proController.stopAll()
    }

    fun startPreview() {
        val cam = state.currentLens() ?: return
        val surf = previewSurface ?: return
        applyProValues(cam)
        UiHelpers.applyPreviewAspectRatio(cam, binding.layoutCamViewfinder, binding.textureCamPreview, surfaceTexture)
        val focal = cam.equivalentFocalMm?.let { String.format(Locale.US, "%.0fmm", it) } ?: "23mm"
        val ap = cam.aperture?.let { "f/$it" } ?: "f/1.8"
        proController.startPreview(
            cam = cam,
            surface = surf,
            textureView = binding.textureCamPreview,
            initialSettings = settings,
            onTelemetry = { iso, exp ->
                lastIsoLabel = iso?.toString() ?: "--"
                lastShutterLabel = TelemetryFormatter.formatExposureNs(exp)
                binding.tvCamHudStats.text = "$focal • $ap • ISO $lastIsoLabel • $lastShutterLabel"
            },
            onError = { errMsg ->
                Toast.makeText(context, errMsg, Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun buildLensPills() {
        val container = binding.layoutCamLensPills
        container.removeAllViews()
        val dp = context.resources.displayMetrics.density
        state.cameras.forEachIndexed { idx, cam ->
            val selected = idx == state.selectedLensIndex
            val label = when {
                cam.lensCategory == LensCategory.ULTRA_WIDE -> ".6"
                cam.lensCategory == LensCategory.MAIN_WIDE -> "1x"
                cam.lensCategory == LensCategory.TELEPHOTO -> cam.zoomLabel ?: "3x"
                cam.lensCategory == LensCategory.FRONT -> if (cam.displayLabel.contains("Crop")) "T2" else "T1"
                else -> "Auto"
            }
            val pill = TextView(context).apply {
                text = label
                textSize = 11f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding((11 * dp).toInt(), (4 * dp).toInt(), (11 * dp).toInt(), (4 * dp).toInt())
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (4 * dp).toInt() }
                if (selected) {
                    setBackgroundResource(R.drawable.bg_pill_selected)
                    setTextColor(ContextCompat.getColor(context, R.color.text_on_accent))
                } else {
                    background = null
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                }
                setOnClickListener {
                    if (proController.isRecordingNow()) return@setOnClickListener
                    state.selectedLensIndex = idx
                    buildLensPills()
                    startPreview()
                }
            }
            container.addView(pill)
        }
    }

    fun releaseSurfaces() {
        mainHandler.removeCallbacks(recTimerRunnable)
        previewSurface?.release()
        previewSurface = null
    }
}
