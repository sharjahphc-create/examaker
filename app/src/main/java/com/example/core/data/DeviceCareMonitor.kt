package com.example.core.data

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.StatFs

data class DeviceHealthStatus(
    val batteryPercent: Int = 100,
    val isCharging: Boolean = false,
    val isLowBattery: Boolean = false,
    val availableStorageMb: Long = 1024L,
    val isLowStorage: Boolean = false,
)

class DeviceCareMonitor(private val context: Context) {
    companion object {
        const val LOW_BATTERY_THRESHOLD = 20
        const val LOW_STORAGE_THRESHOLD_MB = 100L
    }

    fun inspect(): DeviceHealthStatus {
        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()

        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1

        val batteryPercent = if (level >= 0 && scale > 0) {
            (level * 100) / scale
        } else {
            100
        }
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val availableMb = runCatching {
            val stat = StatFs(context.filesDir.absolutePath)
            (stat.availableBlocksLong * stat.blockSizeLong) / (1024L * 1024L)
        }.getOrDefault(1024L)

        return DeviceHealthStatus(
            batteryPercent = batteryPercent,
            isCharging = isCharging,
            isLowBattery = batteryPercent <= LOW_BATTERY_THRESHOLD && !isCharging,
            availableStorageMb = availableMb,
            isLowStorage = availableMb < LOW_STORAGE_THRESHOLD_MB,
        )
    }
}
