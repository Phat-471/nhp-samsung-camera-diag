package com.cameradiag.samsung.ui

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.cameradiag.samsung.R
import com.cameradiag.samsung.camera.LiveCameraController
import com.cameradiag.samsung.databinding.ViewTabManualBinding
import com.cameradiag.samsung.model.CameraDescriptor
import com.cameradiag.samsung.model.CheckStatus
import com.cameradiag.samsung.model.ManualProParams
import com.cameradiag.samsung.utils.TelemetryFormatter
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

class ManualTabController(
    private val context: Context,
    private val binding: ViewTabManualBinding,
    private val state: AppDiagState,
    private val liveController: LiveCameraController,
    private val onBackToLab: () -> Unit
) {

    var manualSurfaceTexture: SurfaceTexture? = null
    var manualSurface: Surface? = null
    private var manualParams = ManualProParams(isManualMode = true)
    private var isTabActive = false

    fun setup() {
        binding.layoutManualViewfinder.clipToOutline = true
        binding.btnManualBack.setOnClickListener { onBackToLab() }

        binding.textureManualPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                manualSurfaceTexture = surface
                manualSurface = Surface(surface)
                state.currentLens()?.let {
                    UiHelpers.applyPreviewAspectRatio(it, binding.layoutManualViewfinder, binding.textureManualPreview, surface)
                    if (isTabActive) startPreview()
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                state.currentLens()?.let {
                    UiHelpers.applyPreviewAspectRatio(it, binding.layoutManualViewfinder, binding.textureManualPreview, surface)
                }
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                manualSurface?.release()
                manualSurface = null
                manualSurfaceTexture = null
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        binding.btnManualModeToggle.setOnClickListener {
            manualParams = manualParams.copy(isManualMode = !manualParams.isManualMode)
            updateManualModeUi()
            liveController.updateManualParams(manualParams)
        }

        binding.btnManualReset.setOnClickListener {
            manualParams = ManualProParams(isManualMode = true)
            bindBounds()
            liveController.updateManualParams(manualParams)
        }

        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val cam = state.currentLens() ?: return
                recomputeFromSeekbars(cam)
                liveController.updateManualParams(manualParams)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
        binding.seekIso.setOnSeekBarChangeListener(listener)
        binding.seekShutter.setOnSeekBarChangeListener(listener)
        binding.seekFocus.setOnSeekBarChangeListener(listener)
        binding.seekWb.setOnSeekBarChangeListener(listener)

        binding.btnManualVerifyCapture.setOnClickListener {
            if (!liveController.isLiveRunning()) return@setOnClickListener
            binding.btnManualVerifyCapture.isEnabled = false
            liveController.captureLiveTestPhoto { ok, msg, bmp, metrics, ver ->
                binding.btnManualVerifyCapture.isEnabled = true
                if (ver != null) {
                    binding.tvManualMatchStatus.text = if (ver.matched) "Khớp lệnh" else "Lệch / Auto"
                    UiHelpers.setStatusBadgeColors(
                        context,
                        binding.tvManualMatchStatus,
                        if (ver.matched) CheckStatus.PASS else CheckStatus.WARNING
                    )
                }
                if (ok && bmp != null && metrics != null) {
                    UiHelpers.showCapturedPhotoDialog(context, msg, bmp, metrics, ver)
                } else {
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun onTabShown() {
        isTabActive = true
        buildManualLensPills()
        bindBounds()
        startPreview()
    }

    private fun buildManualLensPills() {
        val container = binding.layoutManualLensPills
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
                setBackgroundResource(if (selected) R.drawable.bg_pill_selected else R.drawable.bg_pill_outline)
                setTextColor(
                    androidx.core.content.ContextCompat.getColor(
                        context,
                        if (selected) R.color.text_on_accent else R.color.text_primary
                    )
                )
                setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                setOnClickListener {
                    state.selectedLensIndex = idx
                    buildManualLensPills()
                    bindBounds()
                    startPreview()
                }
            }
            container.addView(pill)
        }
    }

    fun onTabHidden() {
        isTabActive = false
    }

    fun bindBounds() {
        val cam = state.currentLens() ?: return
        binding.tvManualSub.text = "Chế độ Pro • ${cam.displayLabel}"
        binding.tvManualCapBadge.text = if (cam.supportsManualSensor) "Manual HAL" else "Auto-Only"
        binding.seekIso.progress = 20
        binding.seekShutter.progress = 45
        binding.seekFocus.progress = 5
        binding.seekWb.progress = 55
        recomputeFromSeekbars(cam)
        updateManualModeUi()
    }

    private fun updateManualModeUi() {
        val cam = state.currentLens()
        val manualSupported = cam?.supportsManualSensor == true
        val activeManual = manualParams.isManualMode && manualSupported
        binding.btnManualModeToggle.text = when {
            !manualSupported -> "Chỉ hỗ trợ Auto"
            activeManual -> "Chỉnh tay (MF/ISO)"
            else -> "Tự động (AF/AE)"
        }
        binding.tvManualHudBottomLeft.text = if (activeManual) "AE: Manual" else "AE: Auto"
        binding.seekIso.isEnabled = activeManual
        binding.seekShutter.isEnabled = activeManual
        binding.seekFocus.isEnabled = activeManual && (cam?.hasAutoFocus == true)
        binding.seekWb.isEnabled = activeManual
    }

    private fun recomputeFromSeekbars(cam: CameraDescriptor) {
        val isoRatio = binding.seekIso.progress / 100f
        val iso = (cam.minIso + (cam.maxIso - cam.minIso) * isoRatio).toInt()

        val minExp = cam.minExposureNs.coerceAtLeast(100_000L).toDouble()
        val maxExp = cam.maxExposureNs.coerceAtMost(1_000_000_000L).coerceAtLeast(1_000_000L).toDouble()
        val expNs = exp(ln(minExp) + (ln(maxExp) - ln(minExp)) * (binding.seekShutter.progress / 100.0)).toLong()
        val focusDist = cam.minFocusDistanceDiopters * (binding.seekFocus.progress / 100f)
        val kelvin = 2300 + ((7500 - 2300) * (binding.seekWb.progress / 100f)).toInt()

        manualParams = manualParams.copy(iso = iso, exposureNs = expNs, focusDistance = focusDist, kelvin = kelvin)

        binding.tvValIso.text = "ISO $iso"
        binding.tvValShutter.text = TelemetryFormatter.formatExposureNs(expNs)
        binding.tvValFocus.text = TelemetryFormatter.formatFocusDistance(focusDist)
        binding.tvValWb.text = "${kelvin}K"
        binding.tvManualHudBottomRight.text = "MF: ${TelemetryFormatter.formatFocusDistance(focusDist)}"
    }

    fun startPreview() {
        val cam = state.currentLens() ?: return
        val surf = manualSurface ?: return
        UiHelpers.applyPreviewAspectRatio(cam, binding.layoutManualViewfinder, binding.textureManualPreview, manualSurfaceTexture)

        liveController.startLivePreview(
            descriptor = cam,
            initialManualParams = manualParams,
            previewSurfaceProvider = { surf },
            previewTextureView = binding.textureManualPreview,
            onOpened = {},
            onLiveStats = { tel ->
                val isoTxt = TelemetryFormatter.formatIso(tel.iso)
                val expTxt = TelemetryFormatter.formatExposureNs(tel.exposureNs)
                binding.tvManualHudTop.text = "$isoTxt • $expTxt • ${manualParams.kelvin}K"
                if (manualParams.isManualMode && cam.supportsManualSensor && tel.iso != null) {
                    val close = abs(tel.iso - manualParams.iso) <= (manualParams.iso * 0.2f).coerceAtLeast(20f)
                    binding.tvManualMatchStatus.text = if (close) "Khớp lệnh" else "Đang chỉnh..."
                    UiHelpers.setStatusBadgeColors(
                        context,
                        binding.tvManualMatchStatus,
                        if (close) CheckStatus.PASS else CheckStatus.WARNING
                    )
                }
            },
            onError = { err ->
                Toast.makeText(context, "${err.code}: ${err.title}", Toast.LENGTH_LONG).show()
            }
        )
    }

    fun releaseSurfaces() {
        manualSurface?.release()
        manualSurface = null
    }
}
