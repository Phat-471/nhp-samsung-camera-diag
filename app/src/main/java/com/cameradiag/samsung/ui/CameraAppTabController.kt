package com.cameradiag.samsung.ui

import android.content.Context
import android.content.Intent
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

    private var surfaceTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var isTabActive = false
    private var isVideoMode = false
    private var settings = ProCameraSettings()
    private var lastSavedUri: Uri? = null
    private var recSeconds = 0
    private val mainHandler = Handler(Looper.getMainLooper())

    private val recTimerRunnable = object : Runnable {
        override fun run() {
            if (!proController.isRecordingNow()) return
            recSeconds++
            val mins = recSeconds / 60
            val secs = recSeconds % 60
            binding.tvCamRecTimer.text = String.format(Locale.US, "● REC %02d:%02d", mins, secs)
            mainHandler.postDelayed(this, 1000L)
        }
    }

    fun setup() {
        binding.layoutCamViewfinder.clipToOutline = true
        binding.overlayCamGrid.showGrid = true
        binding.overlayCamGrid.showReticle = false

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

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        binding.btnModePhoto.setOnClickListener {
            if (proController.isRecordingNow()) return@setOnClickListener
            isVideoMode = false
            updateModeUi()
        }

        binding.btnModeVideo.setOnClickListener {
            if (proController.isRecordingNow()) return@setOnClickListener
            isVideoMode = true
            updateModeUi()
        }

        binding.btnCamFlash.setOnClickListener {
            val modes = ProFlashMode.values()
            val next = modes[(settings.flashMode.ordinal + 1) % modes.size]
            settings = settings.copy(flashMode = next)
            binding.btnCamFlash.text = next.labelVi
            proController.updateSettings(settings)
        }

        binding.btnCamRes.setOnClickListener {
            if (proController.isRecordingNow()) return@setOnClickListener
            settings = settings.copy(prefer4kVideo = !settings.prefer4kVideo)
            binding.btnCamRes.text = if (settings.prefer4kVideo) "4K" else "1080p"
        }

        binding.btnCamFlip.setOnClickListener {
            if (proController.isRecordingNow() || state.cameras.isEmpty()) return@setOnClickListener
            val current = state.currentLens()
            val nextIdx = if (current?.facingLabel != "Trước") {
                state.cameras.indexOfFirst { it.facingLabel == "Trước" }
            } else {
                state.cameras.indexOfFirst { it.lensCategory == LensCategory.MAIN_WIDE }
                    .takeIf { it >= 0 }
                    ?: state.cameras.indexOfFirst { it.facingLabel == "Sau" }
            }
            if (nextIdx >= 0) {
                state.selectedLensIndex = nextIdx
                buildLensPills()
                startPreview()
            }
        }

        binding.btnCamProToggle.setOnClickListener {
            val cam = state.currentLens()
            if (!settings.manualMode && cam?.supportsManualSensor != true) {
                Toast.makeText(context, "Ống kính này chỉ hỗ trợ chỉnh bù sáng EV", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            settings = settings.copy(manualMode = !settings.manualMode)
            binding.btnCamProToggle.text = if (settings.manualMode) "Pro: Bật" else "Pro: Tắt"
            binding.layoutCamManualSliders.visibility = if (settings.manualMode) View.VISIBLE else View.GONE
            proController.updateSettings(settings)
        }

        binding.btnCamShutter.setOnClickListener {
            if (!isVideoMode) {
                binding.btnCamShutter.isEnabled = false
                proController.capturePhoto { ok, uri, thumb, msg ->
                    binding.btnCamShutter.isEnabled = true
                    if (thumb != null) binding.ivCamLastThumb.setImageBitmap(thumb)
                    if (uri != null) lastSavedUri = uri
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
            } else {
                if (proController.isRecordingNow()) {
                    stopRecordingUi()
                } else {
                    if (!hasAudioPermission()) {
                        onRequestAudioPermission()
                        return@setOnClickListener
                    }
                    startRecordingUi()
                }
            }
        }

        binding.ivCamLastThumb.setOnClickListener {
            val uri = lastSavedUri ?: return@setOnClickListener
            try {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, if (isVideoMode) "video/*" else "image/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(context, "Không tìm thấy ứng dụng xem ảnh/video", Toast.LENGTH_SHORT).show()
            }
        }

        setupSliders()
    }

    private fun setupSliders() {
        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val cam = state.currentLens() ?: return
                recomputeParams(cam)
                proController.updateSettings(settings)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
        binding.seekCamEv.setOnSeekBarChangeListener(listener)
        binding.seekCamIso.setOnSeekBarChangeListener(listener)
        binding.seekCamShutter.setOnSeekBarChangeListener(listener)
        binding.seekCamFocus.setOnSeekBarChangeListener(listener)
        binding.seekCamWb.setOnSeekBarChangeListener(listener)
    }

    private fun recomputeParams(cam: CameraDescriptor) {
        val ev = binding.seekCamEv.progress - 12
        val iso = (cam.minIso + (cam.maxIso - cam.minIso) * (binding.seekCamIso.progress / 100f)).toInt()
        val minExp = cam.minExposureNs.coerceAtLeast(100_000L).toDouble()
        val maxExp = cam.maxExposureNs.coerceAtMost(1_000_000_000L).coerceAtLeast(1_000_000L).toDouble()
        val expNs = exp(ln(minExp) + (ln(maxExp) - ln(minExp)) * (binding.seekCamShutter.progress / 100.0)).toLong()
        val focusDist = cam.minFocusDistanceDiopters * (binding.seekCamFocus.progress / 100f)
        val kelvin = 2300 + ((7500 - 2300) * (binding.seekCamWb.progress / 100f)).toInt()

        settings = settings.copy(
            evCompensation = ev,
            iso = iso,
            exposureNs = expNs,
            focusDistance = focusDist,
            kelvin = kelvin
        )
        binding.tvCamValEv.text = if (ev > 0) "EV +$ev" else "EV $ev"
        binding.tvCamValIso.text = "ISO $iso"
        binding.tvCamValShutter.text = TelemetryFormatter.formatExposureNs(expNs)
        binding.tvCamValFocus.text = TelemetryFormatter.formatFocusDistance(focusDist)
        binding.tvCamValWb.text = "${kelvin}K"
    }

    fun startRecordingAfterPermission() {
        if (isTabActive && isVideoMode && !proController.isRecordingNow()) {
            startRecordingUi()
        }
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

    private fun updateModeUi() {
        stylePill(binding.btnModePhoto, !isVideoMode)
        stylePill(binding.btnModeVideo, isVideoMode)
        binding.btnCamShutter.setBackgroundResource(if (isVideoMode) R.drawable.bg_shutter_video else R.drawable.bg_shutter_photo)
    }

    private fun stylePill(tv: TextView, selected: Boolean) {
        tv.setBackgroundResource(if (selected) R.drawable.bg_pill_selected else R.drawable.bg_pill_outline)
        tv.setTextColor(
            ContextCompat.getColor(context, if (selected) R.color.text_on_accent else R.color.text_primary)
        )
    }

    fun onTabShown() {
        isTabActive = true
        buildLensPills()
        updateModeUi()
        startPreview()
    }

    fun onTabHidden() {
        isTabActive = false
        if (proController.isRecordingNow()) {
            stopRecordingUi()
        } else {
            proController.stopAll()
        }
    }

    fun startPreview() {
        val cam = state.currentLens() ?: return
        val surf = previewSurface ?: return
        binding.tvCamLensSub.text = "${cam.displayLabel} • ID #${cam.cameraId}"
        recomputeParams(cam)
        UiHelpers.applyPreviewAspectRatio(cam, binding.layoutCamViewfinder, binding.textureCamPreview, surfaceTexture)
        proController.startPreview(
            cam = cam,
            surface = surf,
            textureView = binding.textureCamPreview,
            initialSettings = settings,
            onTelemetry = { iso, exp ->
                val modeTag = if (settings.manualMode) "PRO" else "AUTO"
                binding.tvCamHudStats.text = "$modeTag • ${TelemetryFormatter.formatIso(iso)} • ${TelemetryFormatter.formatExposureNs(exp)}"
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
            val pill = TextView(context).apply {
                text = UiHelpers.shortPillLabel(cam)
                textSize = 11f
                setPadding((11 * dp).toInt(), (5 * dp).toInt(), (11 * dp).toInt(), (5 * dp).toInt())
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * dp).toInt() }
                stylePill(this, selected)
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
