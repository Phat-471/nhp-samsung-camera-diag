package com.cameradiag.samsung.ui

import android.content.Context
import android.view.LayoutInflater
import android.widget.Toast
import com.cameradiag.samsung.databinding.DialogCameraSettingsBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder

data class CameraAppPrefs(
    val saveRaw: Boolean = false,
    val sceneOpt: Boolean = true,
    val prefer4k: Boolean = false,
    val superSteady: Boolean = true,
    val showGrid: Boolean = true,
    val rememberMode: Boolean = true
)

/**
 * Camera Settings modal matching Screen 4 mockup, persisted in SharedPreferences.
 */
object CameraSettingsDialog {

    private const val PREFS_NAME = "nhp_camera_app_prefs"

    fun load(context: Context): CameraAppPrefs {
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return CameraAppPrefs(
            saveRaw = p.getBoolean("save_raw", false),
            sceneOpt = p.getBoolean("scene_opt", true),
            prefer4k = p.getBoolean("prefer_4k", false),
            superSteady = p.getBoolean("super_steady", true),
            showGrid = p.getBoolean("show_grid", true),
            rememberMode = p.getBoolean("remember_mode", true)
        )
    }

    fun save(context: Context, prefs: CameraAppPrefs) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean("save_raw", prefs.saveRaw)
            .putBoolean("scene_opt", prefs.sceneOpt)
            .putBoolean("prefer_4k", prefs.prefer4k)
            .putBoolean("super_steady", prefs.superSteady)
            .putBoolean("show_grid", prefs.showGrid)
            .putBoolean("remember_mode", prefs.rememberMode)
            .apply()
    }

    fun show(context: Context, onChanged: (CameraAppPrefs) -> Unit) {
        val cur = load(context)
        val b = DialogCameraSettingsBinding.inflate(LayoutInflater.from(context))
        b.chkSettingRaw.isChecked = cur.saveRaw
        b.chkSettingSceneOpt.isChecked = cur.sceneOpt
        b.chkSetting4k.isChecked = cur.prefer4k
        b.chkSettingSteady.isChecked = cur.superSteady
        b.chkSettingGrid.isChecked = cur.showGrid
        b.chkSettingRemember.isChecked = cur.rememberMode

        val dialog = MaterialAlertDialogBuilder(context).setView(b.root).create()
        val applyNow = {
            val updated = CameraAppPrefs(
                saveRaw = b.chkSettingRaw.isChecked,
                sceneOpt = b.chkSettingSceneOpt.isChecked,
                prefer4k = b.chkSetting4k.isChecked,
                superSteady = b.chkSettingSteady.isChecked,
                showGrid = b.chkSettingGrid.isChecked,
                rememberMode = b.chkSettingRemember.isChecked
            )
            save(context, updated)
            onChanged(updated)
        }

        listOf(b.chkSettingRaw, b.chkSettingSceneOpt, b.chkSetting4k, b.chkSettingSteady, b.chkSettingGrid, b.chkSettingRemember)
            .forEach { it.setOnCheckedChangeListener { _, _ -> applyNow() } }

        b.btnSettingReset.setOnClickListener {
            val defaults = CameraAppPrefs()
            save(context, defaults)
            b.chkSettingRaw.isChecked = defaults.saveRaw
            b.chkSettingSceneOpt.isChecked = defaults.sceneOpt
            b.chkSetting4k.isChecked = defaults.prefer4k
            b.chkSettingSteady.isChecked = defaults.superSteady
            b.chkSettingGrid.isChecked = defaults.showGrid
            b.chkSettingRemember.isChecked = defaults.rememberMode
            onChanged(defaults)
            Toast.makeText(context, "Đã khôi phục cài đặt mặc định", Toast.LENGTH_SHORT).show()
        }
        b.btnSettingsClose.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }
}
