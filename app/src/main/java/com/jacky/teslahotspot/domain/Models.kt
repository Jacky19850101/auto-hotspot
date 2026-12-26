package com.jacky.teslahotspot.domain

enum class AutomationPhase(val label: String) {
    PAUSED("已暫停監控"),
    IDLE_LOW_POWER("待命中（低功耗掃描）"),
    TESLA_ACTIVE("已感應 Tesla・基地台開啟中"),
    TESLA_LOST_GRACE("已離開 Tesla・關閉倒數中"),
    WAITING_CLIENTS_EXIT("等待其他裝置離線後關閉"),
    SUPPRESSED_UNTIL_EXIT("已手動關閉（離開車旁後恢復）")
}

enum class ToggleMethod(val label: String) {
    SHIZUKU("Shizuku 靜默引擎"),
    ACCESSIBILITY("無障礙備援引擎"),
    NONE("未就緒")
}

data class AutomationConfig(
    val enabled: Boolean = true,
    val boundVehicleKey: String? = null,
    val boundVehicleName: String? = null,
    val onlyBoundVehicle: Boolean = false,
    val enterRssiDbm: Int = -78,
    val hysteresisDb: Int = 8,
    val packetTimeoutSeconds: Int = 12,
    val leaveGraceSeconds: Int = 45,
    val autoCloseAfterClientsDisconnect: Boolean = true,
    val clientDisconnectGraceSeconds: Int = 60,
    val suppressionResetSeconds: Int = 120,
    val preventControlCenterWhenScreenOn: Boolean = true
) {
    val exitRssiDbm: Int
        get() = enterRssiDbm - hysteresisDb
}

sealed interface EngineEffect {
    data class RequestHotspotChange(val enable: Boolean, val reason: String) : EngineEffect
    data class UpdateScanMode(val highFrequency: Boolean) : EngineEffect
    data class LogEvent(val message: String) : EngineEffect
}

data class EngineSnapshot(
    val phase: AutomationPhase,
    val managedByTesla: Boolean,
    val rawRssiDbm: Int?,
    val smoothedRssiDbm: Double?,
    val lastSeenAtMs: Long?,
    val countdownSeconds: Int?,
    val actualHotspotOn: Boolean,
    val connectedWifiClients: Int
)

data class EventLogEntry(
    val timestampMs: Long,
    val message: String
)
