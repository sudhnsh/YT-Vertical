package com.foss.ytportrait.device

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager

enum class DeviceTier(
    val label: String,
    val targetMlFps: Int,
    val description: String,
) {
    LOW(
        label = "Low-End (< 4 GB RAM)",
        targetMlFps = 10,
        description = "10 FPS reframing (low-RAM device)",
    ),
    MID(
        label = "Mid-Range (4–8 GB RAM)",
        targetMlFps = 10,
        description = "10 FPS quantized face/shot reframing",
    ),
    HIGH(
        label = "High-End (> 8 GB RAM)",
        targetMlFps = 10,
        description = "10 FPS reframing + active-speaker/saliency",
    ),
}

enum class ThermalState {
    NORMAL,
    MODERATE_WARNING,
    SEVERE_THROTTLE,
}

data class DeviceProfile(
    val totalRamMb: Long,
    val cpuCores: Int,
    val isLowRamDevice: Boolean,
    val tier: DeviceTier,
) {
    val shouldWarnBeforeMl: Boolean
        get() = tier == DeviceTier.LOW
}

class DeviceCapabilityProfiler(private val context: Context) {

    fun profile(): DeviceProfile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)

        val totalRamMb = memInfo.totalMem / (1024L * 1024L)
        val isLowRam = am.isLowRamDevice
        val cpuCores = Runtime.getRuntime().availableProcessors()

        // 4 GB = 4096 MB (use 3800 MB threshold to account for kernel/GPU reserved RAM on 4 GB devices)
        // 8 GB = 8192 MB (use 7600 MB threshold for 8 GB devices)
        val tier = when {
            isLowRam || totalRamMb < 3800L -> DeviceTier.LOW
            totalRamMb <= 8200L -> DeviceTier.MID
            else -> DeviceTier.HIGH
        }

        return DeviceProfile(
            totalRamMb = totalRamMb,
            cpuCores = cpuCores,
            isLowRamDevice = isLowRam,
            tier = tier,
        )
    }

    fun currentThermalState(): ThermalState {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return ThermalState.NORMAL
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE,
            PowerManager.THERMAL_STATUS_LIGHT -> ThermalState.NORMAL
            PowerManager.THERMAL_STATUS_MODERATE -> ThermalState.MODERATE_WARNING
            else -> ThermalState.SEVERE_THROTTLE
        }
    }

    fun currentTemperatureCelsius(): Float? {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        return if (tempTenths > 0) tempTenths / 10f else null
    }
}
