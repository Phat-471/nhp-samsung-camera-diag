package com.cameradiag.samsung.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import com.cameradiag.samsung.databinding.ItemSensorSpecBinding
import com.cameradiag.samsung.databinding.ViewTabSensorsBinding
import java.util.Locale

class SensorsTabController(
    private val context: Context,
    private val binding: ViewTabSensorsBinding,
    private val state: AppDiagState,
    private val onBackToLab: () -> Unit
) {

    private val expandedRawKeys = mutableSetOf<String>()

    fun setup() {
        binding.btnSensorsBack.setOnClickListener { onBackToLab() }
    }

    fun render() {
        val cameras = state.cameras
        binding.tvSensorsSubtitle.text = "${cameras.size} mô-đun phần cứng • Camera2 API"
        binding.tvSensorsCountBadge.text = "${cameras.size} Ống kính"
        val container = binding.layoutSensorsContainer
        container.removeAllViews()
        val inflater = LayoutInflater.from(context)

        val groups = cameras.groupBy { it.facingLabel }
        for ((facing, groupCams) in groups) {
            container.addView(UiHelpers.createFacingSectionHeader(context, facing, groupCams.size))
            for (cam in groupCams) {
                val card = ItemSensorSpecBinding.inflate(inflater, container, false)
                card.tvSpecIdTag.text = "ID ${cam.cameraId} • ${cam.facingLabel.uppercase(Locale.US)} • ${cam.lensCategory.name}"
                val mpLabel = if (cam.nativeWidth > cam.pixelArrayWidth) {
                    String.format(Locale.US, "%.0f MP", cam.nativeMegapixels)
                } else {
                    String.format(Locale.US, "%.1f MP", cam.megapixels)
                }
                card.tvSpecTitle.text = "${UiHelpers.shortPillLabel(cam)} • $mpLabel"
                card.tvSpecAperture.text = cam.aperture?.let { "f/$it" } ?: "--"

                card.tvSpecSensor.text = if (cam.nativeWidth > cam.pixelArrayWidth) {
                    "${cam.nativeWidth}×${cam.nativeHeight} (Bin ${cam.pixelArrayWidth}×${cam.pixelArrayHeight})"
                } else {
                    "${cam.pixelArrayWidth}×${cam.pixelArrayHeight}"
                }
                val pitch = (cam.nativePixelPitchUm ?: cam.pixelPitchUm)?.let { String.format(Locale.US, "%.2fµm", it) } ?: "--"
                card.tvSpecSizePitch.text = "${cam.opticalFormatLabel ?: "--"} • $pitch"

                val eqFocal = cam.equivalentFocalMm?.let { String.format(Locale.US, "%.0fmm", it) } ?: "--"
                val afOis = buildList {
                    if (cam.hasAutoFocus) add("AF") else add("Fixed")
                    if (cam.hasOis) add("OIS")
                }.joinToString(" • ")
                card.tvSpecFocalAf.text = "$eqFocal • $afOis"
                card.tvSpecHalFps.text = "${cam.maxVideoSummary} • ${cam.hardwareLevel}"

                val isExpanded = expandedRawKeys.contains(cam.uniqueKey)
                card.tvSpecRawBody.text = cam.rawMetadataSummary
                card.tvSpecRawBody.visibility = if (isExpanded) View.VISIBLE else View.GONE
                card.tvSpecRawToggle.text = if (isExpanded) {
                    "Thu gọn Metadata Camera2 thô ▴"
                } else {
                    "Metadata Camera2 thô (CFA / Sync / Formats) ▾"
                }
                card.tvSpecRawToggle.setOnClickListener {
                    if (expandedRawKeys.contains(cam.uniqueKey)) expandedRawKeys.remove(cam.uniqueKey)
                    else expandedRawKeys.add(cam.uniqueKey)
                    render()
                }

                container.addView(card.root)
            }
        }
    }
}
