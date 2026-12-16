package com.cameradiag.samsung.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.cameradiag.samsung.BuildConfig
import com.cameradiag.samsung.R
import com.cameradiag.samsung.camera.CameraDiagnosticRunner
import com.cameradiag.samsung.camera.CameraInventory
import com.cameradiag.samsung.camera.LiveCameraController
import com.cameradiag.samsung.camera.ProMediaRecorderController
import com.cameradiag.samsung.databinding.ActivityMainBinding
import com.cameradiag.samsung.model.LensCategory
import com.cameradiag.samsung.utils.AppUpdateManager

class MainActivity : AppCompatActivity() {

    private enum class ActiveTab { LAB, CAMERA, MANUAL, REPORT, SENSORS }

    private lateinit var binding: ActivityMainBinding
    private lateinit var inventory: CameraInventory
    private lateinit var liveController: LiveCameraController
    private lateinit var proController: ProMediaRecorderController
    private lateinit var diagRunner: CameraDiagnosticRunner

    private val state = AppDiagState()
    private var activeTab = ActiveTab.LAB

    private lateinit var labController: LabTabController
    private lateinit var cameraAppController: CameraAppTabController
    private lateinit var manualController: ManualTabController
    private lateinit var reportController: ReportTabController
    private lateinit var sensorsController: SensorsTabController

    private val requestAudioLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            cameraAppController.startRecordingAfterPermission()
        } else {
            Toast.makeText(this, "Cần quyền Micro để quay video có âm thanh", Toast.LENGTH_LONG).show()
        }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            labController.showPermissionBanner(false)
            scanCameras()
        } else {
            labController.showPermissionBanner(true)
            Toast.makeText(this, "Cần cấp quyền Camera để kiểm tra", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        inventory = CameraInventory(this)
        liveController = LiveCameraController(this)
        proController = ProMediaRecorderController(this)
        diagRunner = CameraDiagnosticRunner(this)

        initControllers()
        setupBottomNavigation()
        labController.refreshTemperature()
        checkPermissionAndScan()
        AppUpdateManager.checkForUpdates(this, BuildConfig.VERSION_NAME, silentIfUpToDate = true)
    }

    private fun initControllers() {
        labController = LabTabController(
            context = this,
            binding = binding.tabLab,
            state = state,
            liveController = liveController,
            diagRunner = diagRunner,
            onRequestPermission = { requestPermissionLauncher.launch(Manifest.permission.CAMERA) },
            onCrossSwitchRequested = {
                reportController.runCrossSwitchBackFront(afterDone = {
                    binding.bottomNav.selectedItemId = R.id.nav_report
                })
            }
        )
        cameraAppController = CameraAppTabController(
            context = this,
            binding = binding.tabCamera,
            state = state,
            proController = proController,
            hasAudioPermission = {
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            },
            onRequestAudioPermission = { requestAudioLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        )
        manualController = ManualTabController(
            context = this,
            binding = binding.tabManual,
            state = state,
            liveController = liveController,
            onBackToLab = { binding.bottomNav.selectedItemId = R.id.nav_lab }
        )
        reportController = ReportTabController(
            context = this,
            binding = binding.tabReport,
            state = state,
            liveController = liveController,
            diagRunner = diagRunner,
            previewSurfaceProvider = { if (activeTab == ActiveTab.LAB) labController.labSurface else null },
            onBackToLab = { binding.bottomNav.selectedItemId = R.id.nav_lab },
            onCheckItemUpdated = { cam, type, detail, status ->
                labController.updateCheckItem(cam, type, detail, status)
            }
        )
        sensorsController = SensorsTabController(
            context = this,
            binding = binding.tabSensors,
            state = state,
            onBackToLab = { binding.bottomNav.selectedItemId = R.id.nav_lab }
        )

        labController.setup()
        cameraAppController.setup()
        manualController.setup()
        reportController.setup()
        sensorsController.setup()
    }

    private fun setupBottomNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            val target = when (item.itemId) {
                R.id.nav_lab -> ActiveTab.LAB
                R.id.nav_camera -> ActiveTab.CAMERA
                R.id.nav_manual -> ActiveTab.MANUAL
                R.id.nav_report -> ActiveTab.REPORT
                R.id.nav_sensors -> ActiveTab.SENSORS
                else -> ActiveTab.LAB
            }
            if (state.isBusy || proController.isRecordingNow()) {
                Toast.makeText(this, "Đang chạy kiểm tra / quay video, vui lòng chờ...", Toast.LENGTH_SHORT).show()
                return@setOnItemSelectedListener false
            }
            switchTab(target)
            true
        }
    }

    private fun switchTab(tab: ActiveTab) {
        activeTab = tab
        liveController.stopLivePreview()
        proController.stopAll()

        labController.onTabHidden()
        cameraAppController.onTabHidden()
        manualController.onTabHidden()

        binding.tabLab.root.visibility = if (tab == ActiveTab.LAB) View.VISIBLE else View.GONE
        binding.tabCamera.root.visibility = if (tab == ActiveTab.CAMERA) View.VISIBLE else View.GONE
        binding.tabManual.root.visibility = if (tab == ActiveTab.MANUAL) View.VISIBLE else View.GONE
        binding.tabReport.root.visibility = if (tab == ActiveTab.REPORT) View.VISIBLE else View.GONE
        binding.tabSensors.root.visibility = if (tab == ActiveTab.SENSORS) View.VISIBLE else View.GONE

        when (tab) {
            ActiveTab.LAB -> labController.onTabShown()
            ActiveTab.CAMERA -> cameraAppController.onTabShown()
            ActiveTab.MANUAL -> manualController.onTabShown()
            ActiveTab.REPORT -> reportController.render()
            ActiveTab.SENSORS -> sensorsController.render()
        }
    }

    private fun checkPermissionAndScan() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            labController.showPermissionBanner(false)
            scanCameras()
        } else {
            labController.showPermissionBanner(true)
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun scanCameras() {
        val (found, err) = inventory.loadAllCameras()
        state.cameras = found
        if (err != null) {
            state.appendLog("HAL_SCAN_ERR", err)
            Toast.makeText(this, err, Toast.LENGTH_LONG).show()
            return
        }
        state.appendLog("CAM_INVENTORY", "Detected ${found.size} lenses (${Build.MODEL})")

        val mainIdx = found.indexOfFirst { it.lensCategory == LensCategory.MAIN_WIDE }
        state.selectedLensIndex = if (mainIdx >= 0) mainIdx else 0
        for (cam in found) {
            state.perLensChecks.putIfAbsent(cam.uniqueKey, state.createDefaultChecks())
        }

        inventory.startAvailabilityMonitor { id, available, message ->
            state.appendLog(if (available) "AVAIL_ON" else "AVAIL_DROP", message)
            state.cameras.filter { it.uniqueKey == id || it.cameraId == id }.forEach {
                it.isAvailableNow = available
            }
        }

        labController.buildLensPills()
        labController.selectLens(state.selectedLensIndex)
    }

    override fun onPause() {
        super.onPause()
        labController.onTabHidden()
        cameraAppController.onTabHidden()
        liveController.stopLivePreview()
    }

    override fun onResume() {
        super.onResume()
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted && state.cameras.isNotEmpty() && !state.isBusy) {
            when (activeTab) {
                ActiveTab.LAB -> labController.onTabShown()
                ActiveTab.CAMERA -> cameraAppController.onTabShown()
                ActiveTab.MANUAL -> manualController.startPreview()
                else -> Unit
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        inventory.stopAvailabilityMonitor()
        liveController.release()
        proController.release()
        diagRunner.release()
        labController.releaseSurfaces()
        cameraAppController.releaseSurfaces()
        manualController.releaseSurfaces()
    }
}
