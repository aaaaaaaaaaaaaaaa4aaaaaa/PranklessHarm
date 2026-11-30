package com.pranklab.calibrator

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.view.Display
import java.util.Locale

/**
 * Read-only device telemetry. Everything here comes from public, permission-free system APIs
 * (Build, ActivityManager, BatteryManager, DisplayManager). Nothing is stored or transmitted.
 */
class TelemetryProvider(context: Context) {

    private val appContext = context.applicationContext

    data class Snapshot(
        val manufacturer: String,
        val model: String,
        val device: String,
        val product: String,
        val androidRelease: String,
        val sdkInt: Int,
        val buildId: String,
        val buildIncremental: String,
        val buildType: String,
        val buildTags: String,
        val hardware: String,
        val totalRamMb: Long,
        val availRamMb: Long,
        val lowMemory: Boolean,
        val batteryPercent: Int,
        val batteryTempC: Float,
        val isCharging: Boolean,
        val refreshRateHz: Float
    ) {
        /** "Samsung SM-S918B" style label without repeating the manufacturer twice. */
        val deviceLabel: String
            get() {
                val maker = manufacturer.replaceFirstChar {
                    if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString()
                }
                return if (model.startsWith(manufacturer, ignoreCase = true)) model else "$maker $model"
            }

        val androidLabel: String
            get() = "Android $androidRelease (API $sdkInt)"

        val ramLabel: String
            get() = String.format(
                Locale.US, "%.1f / %.1f GB",
                availRamMb / 1024f, totalRamMb / 1024f
            )

        val batteryLabel: String
            get() {
                val level = if (batteryPercent >= 0) "$batteryPercent%" else "n/a"
                val temp = if (batteryTempC.isNaN()) "n/a" else String.format(Locale.US, "%.1f °C", batteryTempC)
                val plug = if (isCharging) " · charging" else ""
                return "$level · $temp$plug"
            }

        val displayLabel: String
            get() = if (refreshRateHz > 0f) String.format(Locale.US, "%.0f Hz", refreshRateHz) else "n/a"
    }

    fun snapshot(): Snapshot {
        val memInfo = ActivityManager.MemoryInfo()
        val activityManager = appContext.getSystemService(ActivityManager::class.java)
        activityManager?.getMemoryInfo(memInfo)

        val batteryIntent = readBatteryIntent()
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        return Snapshot(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            device = Build.DEVICE.orEmpty(),
            product = Build.PRODUCT.orEmpty(),
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            buildId = Build.ID.orEmpty(),
            buildIncremental = Build.VERSION.INCREMENTAL.orEmpty(),
            buildType = Build.TYPE.orEmpty(),
            buildTags = Build.TAGS.orEmpty(),
            hardware = Build.HARDWARE.orEmpty(),
            totalRamMb = memInfo.totalMem / BYTES_PER_MB,
            availRamMb = memInfo.availMem / BYTES_PER_MB,
            lowMemory = memInfo.lowMemory,
            batteryPercent = readBatteryPercent(batteryIntent),
            batteryTempC = readBatteryTempC(batteryIntent),
            isCharging = charging,
            refreshRateHz = readRefreshRate()
        )
    }

    /** Battery temperature in °C, or NaN when the platform does not report it. */
    fun currentBatteryTempC(): Float = readBatteryTempC(readBatteryIntent())

    private fun readBatteryIntent(): Intent? = try {
        // ACTION_BATTERY_CHANGED is sticky: passing a null receiver just returns the last value.
        appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    } catch (e: RuntimeException) {
        null
    }

    private fun readBatteryPercent(intent: Intent?): Int {
        val batteryManager = appContext.getSystemService(BatteryManager::class.java)
        val capacity = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: Int.MIN_VALUE
        if (capacity in 0..100) return capacity
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        return if (level >= 0 && scale > 0) (level * 100) / scale else -1
    }

    private fun readBatteryTempC(intent: Intent?): Float {
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        return if (tenths == Int.MIN_VALUE) Float.NaN else tenths / 10f
    }

    private fun readRefreshRate(): Float {
        val displayManager = appContext.getSystemService(DisplayManager::class.java) ?: return 0f
        val display: Display = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: return 0f
        return display.refreshRate
    }

    private companion object {
        const val BYTES_PER_MB = 1024L * 1024L
    }
}
