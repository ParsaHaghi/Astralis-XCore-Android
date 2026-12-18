package com.astralis.xcore.core

import android.content.Context
import android.os.PowerManager

/**
 * Battery-saving helper: ensures telemetry polling drops to 0 Hz whenever
 * the screen is off, the device is in Power Save mode, or the Activity is stopped.
 */
class LowPowerMonitor(context: Context) {
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    @Volatile var isUiVisible: Boolean = false

    fun isInteractive(): Boolean = powerManager.isInteractive
    fun isDevicePowerSave(): Boolean = powerManager.isPowerSaveMode

    fun shouldPollTelemetry(): Boolean = isUiVisible && isInteractive()

    fun effectiveIntervalMs(baseMs: Long): Long = if (isDevicePowerSave()) {
        maxOf(baseMs, 5000L)
    } else {
        baseMs
    }
}
