package com.tinysync.thermal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class ThermalState(
    val temperatureC: Float = 0f,
    val thresholdC: Float = 42.0f,
    val isOverheatTripped: Boolean = false,
    val tripReason: String? = null,
    val canManualResume: Boolean = true,
    val systemThermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
)

/**
 * Dual-source Wi-Fi Overheat Hard-Breaker:
 * 1. Battery temperature sensor (ACTION_BATTERY_CHANGED) compared against user threshold (default 42.0°C).
 * 2. Android 10+ PowerManager thermal status (THERMAL_STATUS_SEVERE+) as a hardware safety fallback.
 *
 * When tripped, active file transfers MUST be cancelled immediately and can only be manually resumed
 * after temperature cools down by at least HYSTERESIS_C (2.0°C) AND system thermal status is below MODERATE.
 */
class ThermalGuard(
    context: Context,
    private val onHardTrip: (ThermalState) -> Unit,
) {
    companion object {
        const val MIN_THRESHOLD_C = 38.0f
        const val MAX_THRESHOLD_C = 45.0f
        const val DEFAULT_THRESHOLD_C = 42.0f
        const val HYSTERESIS_C = 2.0f
        private const val PREFS_NAME = "tinysync_prefs"
        private const val KEY_THRESHOLD_C = "thermal_threshold_c"
    }

    private val appContext: Context = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(
        ThermalState(
            thresholdC = prefs.getFloat(KEY_THRESHOLD_C, DEFAULT_THRESHOLD_C)
                .coerceIn(MIN_THRESHOLD_C, MAX_THRESHOLD_C),
        )
    )
    val state: StateFlow<ThermalState> = _state.asStateFlow()

    private var registered = false
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val rawTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?: return
            if (rawTenths == Int.MIN_VALUE) return
            updateTemperature(rawTenths / 10.0f)
        }
    }

    fun start() {
        if (registered) return
        registered = true

        val sticky = appContext.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val initTenths = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (initTenths != null && initTenths != Int.MIN_VALUE) {
            updateTemperature(initTenths / 10.0f)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null) {
                updateSystemThermalStatus(pm.currentThermalStatus)
                val listener = PowerManager.OnThermalStatusChangedListener { status ->
                    updateSystemThermalStatus(status)
                }
                thermalListener = listener
                pm.addThermalStatusListener(listener)
            }
        }
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { appContext.unregisterReceiver(batteryReceiver) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            thermalListener?.let { runCatching { pm?.removeThermalStatusListener(it) } }
            thermalListener = null
        }
    }

    fun setThreshold(newThresholdC: Float) {
        val clamped = newThresholdC.coerceIn(MIN_THRESHOLD_C, MAX_THRESHOLD_C)
        prefs.edit().putFloat(KEY_THRESHOLD_C, clamped).apply()
        var shouldTrip = false
        _state.update { cur ->
            shouldTrip = !cur.isOverheatTripped && cur.temperatureC >= clamped
            cur.copy(
                thresholdC = clamped,
                canManualResume = isSafeToResume(cur.temperatureC, clamped, cur.systemThermalStatus),
            )
        }
        if (shouldTrip) {
            triggerHardTrip("battery_threshold")
        }
    }

    /**
     * Called when the user explicitly taps "继续传输" after the device has cooled down.
     */
    fun manualResumeIfSafe(): Boolean {
        var resumed = false
        _state.update { cur ->
            if (!cur.canManualResume) {
                cur
            } else {
                resumed = true
                cur.copy(isOverheatTripped = false, tripReason = null)
            }
        }
        return resumed
    }

    private fun updateTemperature(tempC: Float) {
        if (_state.value.temperatureC == tempC) return
        var shouldTrip = false
        _state.update { cur ->
            shouldTrip = !cur.isOverheatTripped && tempC >= cur.thresholdC
            cur.copy(
                temperatureC = tempC,
                canManualResume = isSafeToResume(tempC, cur.thresholdC, cur.systemThermalStatus),
            )
        }
        if (shouldTrip) {
            triggerHardTrip("battery_threshold")
        }
    }

    private fun updateSystemThermalStatus(status: Int) {
        _state.update { cur ->
            cur.copy(
                systemThermalStatus = status,
                canManualResume = isSafeToResume(cur.temperatureC, cur.thresholdC, status),
            )
        }
        if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
            triggerHardTrip("system_thermal_severe")
        }
    }

    private fun isSafeToResume(tempC: Float, thresholdC: Float, systemThermalStatus: Int): Boolean {
        return tempC <= thresholdC - HYSTERESIS_C &&
            systemThermalStatus < PowerManager.THERMAL_STATUS_MODERATE
    }

    private fun triggerHardTrip(reason: String) {
        var trippedState: ThermalState? = null
        _state.update { cur ->
            if (cur.isOverheatTripped) {
                trippedState = null
                cur
            } else {
                cur.copy(
                    isOverheatTripped = true,
                    tripReason = reason,
                    canManualResume = false,
                ).also { trippedState = it }
            }
        }
        trippedState?.let(onHardTrip)
    }
}
