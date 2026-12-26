package com.jacky.teslahotspot.service

import com.jacky.teslahotspot.ble.DetectedTeslaBeacon
import com.jacky.teslahotspot.domain.AutomationPhase
import com.jacky.teslahotspot.domain.ToggleMethod
import com.jacky.teslahotspot.shizuku.ShizukuStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class LiveServiceState(
    val serviceRunning: Boolean = false,
    val phase: AutomationPhase = AutomationPhase.IDLE_LOW_POWER,
    val managedByTesla: Boolean = false,
    val rawRssiDbm: Int? = null,
    val smoothedRssiDbm: Double? = null,
    val lastSeenAtMs: Long? = null,
    val countdownSeconds: Int? = null,
    val actualHotspotOn: Boolean = false,
    val connectedWifiClients: Int = 0,
    val activeToggleMethod: ToggleMethod = ToggleMethod.NONE,
    val shizukuStatus: ShizukuStatus = ShizukuStatus(),
    val nearbyBeacons: List<DetectedTeslaBeacon> = emptyList(),
    val otherNearbyDevices: List<DetectedTeslaBeacon> = emptyList(),
    val scanStatusText: String = "待命中",
    val rawPacketCount: Int = 0,
    val lastError: String? = null
)

object ServiceStateHolder {
    private val _state = MutableStateFlow(LiveServiceState())
    val state: StateFlow<LiveServiceState> = _state.asStateFlow()

    fun update(transform: (LiveServiceState) -> LiveServiceState) {
        _state.value = transform(_state.value)
    }
}
