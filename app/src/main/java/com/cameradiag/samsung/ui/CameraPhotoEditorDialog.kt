package com.cameradiag.samsung.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.net.Uri
import android.view.LayoutInflater
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.cameradiag.samsung.R
import com.cameradiag.samsung.databinding.DialogPhotoEditorBinding
import com.cameradiag.samsung.utils.MediaGallerySaver
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.ByteArrayOutputStream

/**
 * Post-capture Photo Editor & EXIF Viewer dialog matching Screen 3 mockup.
 */
object CameraPhotoEditorDialog {

    fun show(
        context: Context,
        sourceBitmap: Bitmap,
        focalLabel: String,
        apertureLabel: String,
        shutterLabel: String,
        isoLabel: String,
        badgeLabel: String,
        onSavedCopy: (Uri) -> Unit
    ) {
        val b = DialogPhotoEditorBinding.inflate(LayoutInflater.from(context))
        b.tvEditorSub.text = "NHP Camera • $badgeLabel"
        b.tvEditorBadge.text = badgeLabel
        b.tvExifFocal.text = focalLabel
        b.tvExifAperture.text = apertureLabel
        b.tvExifShutter.text = shutterLabel
        b.tvExifIso.text = isoLabel
        b.ivEditorPreview.setImageBitmap(sourceBitmap)

        var presetWarm = false
        var presetBw = false

        fun applyFilter() {
            val bright = (b.seekEditorBright.progress - 100) * 1.1f
            val contrast = b.seekEditorContrast.progress / 100f
            val sat = if (presetBw) 0f else b.seekEditorSat.progress / 100f

            b.tvEditorBright.text = "Độ sáng: ${b.seekEditorBright.progress}%"
            b.tvEditorContrast.text = "Tương phản: ${b.seekEditorContrast.progress}%"
            b.tvEditorSat.text = "Độ bão hòa màu: ${if (presetBw) 0 else b.seekEditorSat.progress}%"

            val cm = ColorMatrix()
            cm.setSaturation(sat)

            val scale = contrast
            val translate = (-0.5f * scale + 0.5f) * 255f + bright
            val rBoost = if (presetWarm) 1.08f else 1.0f
            val bBoost = if (presetWarm) 0.90f else 1.0f
            val tone = ColorMatrix(
                floatArrayOf(
                    scale * rBoost, 0f, 0f, 0f, translate,
                    0f, scale, 0f, 0f, translate,
                    0f, 0f, scale * bBoost, 0f, translate,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            cm.postConcat(tone)
            b.ivEditorPreview.colorFilter = ColorMatrixColorFilter(cm)
        }

        fun selectPreset(active: TextView) {
            listOf(b.btnPresetOrig, b.btnPresetCrisp, b.btnPresetWarm, b.btnPresetBw).forEach { tv ->
                val sel = tv == active
                tv.setBackgroundResource(if (sel) R.drawable.bg_pill_selected else R.drawable.bg_pill_outline)
                tv.setTextColor(ContextCompat.getColor(context, if (sel) R.color.text_on_accent else R.color.text_primary))
            }
        }

        b.btnPresetOrig.setOnClickListener {
            selectPreset(b.btnPresetOrig)
            presetWarm = false; presetBw = false
            b.seekEditorBright.progress = 100; b.seekEditorContrast.progress = 100; b.seekEditorSat.progress = 100
            applyFilter()
        }
        b.btnPresetCrisp.setOnClickListener {
            selectPreset(b.btnPresetCrisp)
            presetWarm = false; presetBw = false
            b.seekEditorBright.progress = 106; b.seekEditorContrast.progress = 118; b.seekEditorSat.progress = 115
            applyFilter()
        }
        b.btnPresetWarm.setOnClickListener {
            selectPreset(b.btnPresetWarm)
            presetWarm = true; presetBw = false
            b.seekEditorBright.progress = 104; b.seekEditorContrast.progress = 108; b.seekEditorSat.progress = 112
            applyFilter()
        }
        b.btnPresetBw.setOnClickListener {
            selectPreset(b.btnPresetBw)
            presetWarm = false; presetBw = true
            b.seekEditorBright.progress = 102; b.seekEditorContrast.progress = 122; b.seekEditorSat.progress = 0
            applyFilter()
        }

        val seekListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) applyFilter()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }
        b.seekEditorBright.setOnSeekBarChangeListener(seekListener)
        b.seekEditorContrast.setOnSeekBarChangeListener(seekListener)
        b.seekEditorSat.setOnSeekBarChangeListener(seekListener)

        val dialog = MaterialAlertDialogBuilder(context).setView(b.root).create()
        b.btnEditorClose.setOnClickListener { dialog.dismiss() }
        b.btnEditorSaveCopy.setOnClickListener {
            val out = Bitmap.createBitmap(sourceBitmap.width, sourceBitmap.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val paint = Paint().apply { colorFilter = b.ivEditorPreview.colorFilter }
            canvas.drawBitmap(sourceBitmap, 0f, 0f, paint)
            val baos = ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.JPEG, 95, baos)
            val uri = MediaGallerySaver.saveJpegToGallery(context, baos.toByteArray())
            if (uri != null) {
                onSavedCopy(uri)
                Toast.makeText(context, "Đã lưu bản sao vào Pictures/NHP Camera", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            } else {
                Toast.makeText(context, "Lỗi lưu bản sao ảnh", Toast.LENGTH_SHORT).show()
            }
        }
        dialog.show()
    }
}
