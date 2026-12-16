package com.cameradiag.samsung.utils

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlin.math.sqrt

data class GyroMeasurement(
    val available: Boolean,
    val avgDegPerSec: Float,
    val stdDevDegPerSec: Float,
    val isDeviceMoving: Boolean,
    val hasHardwareDrift: Boolean
)

object DeviceHealthReader {

    fun readDeviceTemperatureCelsius(context: Context): Float? {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            if (tenths != null && tenths != Int.MIN_VALUE && tenths > 0) {
                tenths / 10.0f
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun readThermalStatus(context: Context): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.currentThermalStatus
        } catch (_: Exception) {
            null
        }
    }

    fun formatThermalStatus(status: Int?): String {
        return when (status) {
            null -> "N/A"
            PowerManager.THERMAL_STATUS_NONE -> "Bình thường"
            PowerManager.THERMAL_STATUS_LIGHT -> "Ấm nhẹ"
            PowerManager.THERMAL_STATUS_MODERATE -> "Nóng vừa"
            PowerManager.THERMAL_STATUS_SEVERE -> "Nóng cao (Throttling)"
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "Quá nhiệt!"
            else -> "Mức $status"
        }
    }

    fun evaluateGyroSamples(samplesDegPerSec: List<Float>): GyroMeasurement {
        if (samplesDegPerSec.isEmpty()) {
            return GyroMeasurement(false, 0f, 0f, isDeviceMoving = false, hasHardwareDrift = false)
        }
        val avg = samplesDegPerSec.average().toFloat()
        val variance = samplesDegPerSec.map { (it - avg) * (it - avg) }.average()
        val stdDev = sqrt(variance).toFloat()

        // Hand motion creates high fluctuation (stdDev > 1.5 deg/s) and high rate (> 4 deg/s).
        // True stationary zero-rate bias drift has low stdDev (< 1.2) while resting still, yet avg > 2.0 deg/s.
        val moving = stdDev > 1.5f || avg > 6.0f
        val drift = !moving && avg > 2.0f
        return GyroMeasurement(
            available = true,
            avgDegPerSec = avg,
            stdDevDegPerSec = stdDev,
            isDeviceMoving = moving,
            hasHardwareDrift = drift
        )
    }

    fun measureGyroscopeDetailedAsync(
        context: Context,
        onResult: (GyroMeasurement) -> Unit
    ) {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val gyro = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        if (sensorManager == null || gyro == null) {
            onResult(GyroMeasurement(false, 0f, 0f, isDeviceMoving = false, hasHardwareDrift = false))
            return
        }

        val samples = mutableListOf<Float>()
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val magRad = sqrt(
                    event.values[0] * event.values[0] +
                        event.values[1] * event.values[1] +
                        event.values[2] * event.values[2]
                )
                val degPerSec = Math.toDegrees(magRad.toDouble()).toFloat()
                synchronized(samples) {
                    samples.add(degPerSec)
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

        sensorManager.registerListener(listener, gyro, SensorManager.SENSOR_DELAY_GAME)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            sensorManager.unregisterListener(listener)
            val snapshot = synchronized(samples) { samples.toList() }
            onResult(evaluateGyroSamples(snapshot))
        }, 480L)
    }

    fun measureGyroscopeAsync(
        context: Context,
        onResult: (available: Boolean, avgDriftDegPerSec: Float) -> Unit
    ) {
        measureGyroscopeDetailedAsync(context) { res ->
            onResult(res.available, res.avgDegPerSec)
        }
    }
}
