package com.jacky.teslahotspot.ui

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.Manifest
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jacky.teslahotspot.accessibility.HotspotAccessibilityService
import com.jacky.teslahotspot.ble.DetectedTeslaBeacon
import com.jacky.teslahotspot.data.AppPreferencesRepository
import com.jacky.teslahotspot.domain.AutomationConfig
import com.jacky.teslahotspot.domain.EventLogEntry
import com.jacky.teslahotspot.service.LiveServiceState
import com.jacky.teslahotspot.service.ServiceStateHolder
import com.jacky.teslahotspot.service.TeslaMonitorForegroundService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

data class PermissionUiState(
    val btOk: Boolean,
    val notifOk: Boolean,
    val batteryOk: Boolean
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext
    private val preferences = AppPreferencesRepository(appContext)

    val config: StateFlow<AutomationConfig> = preferences.configFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AutomationConfig()
    )

    val logs: StateFlow<List<EventLogEntry>> = preferences.logsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList()
    )

    val liveState: StateFlow<LiveServiceState> = ServiceStateHolder.state
    val accessibilityConnected: StateFlow<Boolean> = HotspotAccessibilityService.isConnected

    private val _permissionState = MutableStateFlow(readPermissionUiState())
    val permissionState: StateFlow<PermissionUiState> = _permissionState.asStateFlow()

    init {
        viewModelScope.launch {
            while (isActive) {
                _permissionState.value = readPermissionUiState()
                delay(2_000L)
            }
        }
    }

    fun refreshPermissions() {
        val state = readPermissionUiState()
        _permissionState.value = state
        if (state.btOk) {
            startServiceIfReady()
        }
    }

    private fun readPermissionUiState(): PermissionUiState {
        return PermissionUiState(
            btOk = hasBluetoothPermission(),
            notifOk = hasNotificationPermission(),
            batteryOk = isBatteryOptimizationIgnored()
        )
    }

    fun startServiceIfReady() {
        if (hasBluetoothPermission()) {
            TeslaMonitorForegroundService.sendAction(
                appContext,
                TeslaMonitorForegroundService.ACTION_REFRESH_SCAN
            )
        }
    }

    fun setMonitoringEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setEnabled(enabled)
            if (enabled && hasBluetoothPermission()) {
                TeslaMonitorForegroundService.sendAction(
                    appContext,
                    TeslaMonitorForegroundService.ACTION_RESUME
                )
            }
        }
    }

    fun resumeAuto() {
        TeslaMonitorForegroundService.sendAction(
            appContext,
            TeslaMonitorForegroundService.ACTION_RESUME
        )
    }

    fun setDiscoveryMode(enabled: Boolean) {
        TeslaMonitorForegroundService.sendAction(
            appContext,
            if (enabled) {
                TeslaMonitorForegroundService.ACTION_DISCOVERY_ON
            } else {
                TeslaMonitorForegroundService.ACTION_DISCOVERY_OFF
            }
        )
    }

    fun bindVehicle(beacon: DetectedTeslaBeacon) {
        viewModelScope.launch {
            preferences.bindVehicle(beacon.vehicleKey, beacon.displayName)
            preferences.appendLog(
                EventLogEntry(
                    System.currentTimeMillis(),
                    "已綁定 Tesla：${beacon.displayName}（${beacon.matchReason}）"
                )
            )
        }
    }

    fun clearBoundVehicle() {
        viewModelScope.launch {
            preferences.clearBoundVehicle()
        }
    }

    fun setOnlyBoundVehicle(onlyBound: Boolean) {
        viewModelScope.launch {
            preferences.setOnlyBoundVehicle(onlyBound)
        }
    }

    fun setEnterRssiDbm(rssi: Int) {
        viewModelScope.launch {
            preferences.setEnterRssiDbm(rssi)
        }
    }

    fun setLeaveGraceSeconds(seconds: Int) {
        viewModelScope.launch {
            preferences.setLeaveGraceSeconds(seconds)
        }
    }

    fun setAutoCloseAfterClientsDisconnect(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setAutoCloseAfterClientsDisconnect(enabled)
        }
    }

    fun setClientGraceSeconds(seconds: Int) {
        viewModelScope.launch {
            preferences.setClientDisconnectGraceSeconds(seconds)
        }
    }

    fun setPreventControlCenterWhenScreenOn(prevent: Boolean) {
        viewModelScope.launch {
            preferences.setPreventControlCenterWhenScreenOn(prevent)
        }
    }

    fun testToggleHotspot(enable: Boolean) {
        TeslaMonitorForegroundService.sendAction(
            appContext,
            if (enable) {
                TeslaMonitorForegroundService.ACTION_MANUAL_TOGGLE_ON
            } else {
                TeslaMonitorForegroundService.ACTION_MANUAL_TOGGLE_OFF
            }
        )
    }

    fun requestShizukuPermission() {
        runCatching {
            if (Shizuku.pingBinder() &&
                !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
            ) {
                Shizuku.requestPermission(7011)
            }
        }
    }

    fun clearLogs() {
        viewModelScope.launch { preferences.clearLogs() }
    }

    fun hasBluetoothPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.BLUETOOTH_SCAN
        ) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isBatteryOptimizationIgnored(): Boolean {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(appContext.packageName)
    }
}
