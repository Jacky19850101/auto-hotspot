package com.jacky.teslahotspot.domain

import kotlin.math.ceil

class HotspotAutomationEngine(
    initialConfig: AutomationConfig = AutomationConfig()
) {
    private var config: AutomationConfig = initialConfig

    var phase: AutomationPhase = if (initialConfig.enabled) {
        AutomationPhase.IDLE_LOW_POWER
    } else {
        AutomationPhase.PAUSED
    }
        private set

    var managedByTesla: Boolean = false
        private set

    private var smoothedRssi: Double? = null
    private var rawRssi: Int? = null
    private var lastSeenAtMs: Long? = null
    private var lastStrongSignalAtMs: Long? = null
    private var actualHotspotOn: Boolean = false
    private var connectedWifiClients: Int = 0

    private var hotspotConfirmedOnInSession: Boolean = false
    private var turnOnRequestedAtMs: Long? = null
    private var turnOnRetryCount: Int = 0
    private var selfTurnOffInProgressUntilMs: Long = 0L

    private var graceStartedAtMs: Long? = null
    private var zeroClientsSinceMs: Long? = null

    fun updateConfig(newConfig: AutomationConfig, nowMs: Long): List<EngineEffect> {
        val wasEnabled = config.enabled
        config = newConfig
        val effects = mutableListOf<EngineEffect>()
        if (!newConfig.enabled && wasEnabled) {
            phase = AutomationPhase.PAUSED
            managedByTesla = false
            hotspotConfirmedOnInSession = false
            graceStartedAtMs = null
            zeroClientsSinceMs = null
            turnOnRequestedAtMs = null
            effects += EngineEffect.UpdateScanMode(highFrequency = false)
            effects += EngineEffect.LogEvent("已暫停自動監控")
        } else if (newConfig.enabled && !wasEnabled) {
            phase = AutomationPhase.IDLE_LOW_POWER
            managedByTesla = false
            hotspotConfirmedOnInSession = false
            graceStartedAtMs = null
            zeroClientsSinceMs = null
            turnOnRequestedAtMs = null
            effects += EngineEffect.UpdateScanMode(highFrequency = false)
            effects += EngineEffect.LogEvent("已恢復自動監控")
        }
        return effects
    }

    fun onManualResume(nowMs: Long): List<EngineEffect> {
        if (!config.enabled) return emptyList()
        if (phase == AutomationPhase.SUPPRESSED_UNTIL_EXIT ||
            phase == AutomationPhase.TESLA_LOST_GRACE ||
            phase == AutomationPhase.WAITING_CLIENTS_EXIT
        ) {
            phase = AutomationPhase.IDLE_LOW_POWER
            managedByTesla = false
            hotspotConfirmedOnInSession = false
            graceStartedAtMs = null
            zeroClientsSinceMs = null
            turnOnRequestedAtMs = null
            return listOf(
                EngineEffect.UpdateScanMode(highFrequency = false),
                EngineEffect.LogEvent("已手動恢復自動開啟條件")
            )
        }
        return emptyList()
    }

    fun onTeslaBeacon(
        rawRssiDbm: Int,
        nowMs: Long,
        actualHotspotOn: Boolean,
        connectedWifiClients: Int
    ): List<EngineEffect> {
        if (!config.enabled) return emptyList()

        val previousLastSeen = lastSeenAtMs
        val prevSmoothed = smoothedRssi
        val nextSmoothed = if (previousLastSeen == null || prevSmoothed == null ||
            nowMs - previousLastSeen > 15_000L
        ) {
            rawRssiDbm.toDouble()
        } else {
            ALPHA * rawRssiDbm + (1.0 - ALPHA) * prevSmoothed
        }

        this.rawRssi = rawRssiDbm
        this.smoothedRssi = nextSmoothed
        this.lastSeenAtMs = nowMs
        if (rawRssiDbm >= config.exitRssiDbm) {
            this.lastStrongSignalAtMs = nowMs
        }

        this.actualHotspotOn = actualHotspotOn
        this.connectedWifiClients = connectedWifiClients

        val effects = mutableListOf<EngineEffect>()

        when (phase) {
            AutomationPhase.PAUSED -> Unit

            AutomationPhase.IDLE_LOW_POWER -> {
                if (nextSmoothed >= config.enterRssiDbm) {
                    enterTeslaActive(nowMs, nextSmoothed, actualHotspotOn, effects)
                }
            }

            AutomationPhase.TESLA_ACTIVE -> {
                if (actualHotspotOn) {
                    hotspotConfirmedOnInSession = true
                } else if (hotspotConfirmedOnInSession && nowMs > selfTurnOffInProgressUntilMs) {
                    enterSuppressed(nowMs, effects)
                    return effects
                }
                if (nextSmoothed < config.exitRssiDbm) {
                    startLostGrace(nowMs, effects, "訊號轉弱 (${nextSmoothed.toInt()} dBm)，開始離開倒數")
                }
            }

            AutomationPhase.TESLA_LOST_GRACE -> {
                if (actualHotspotOn) {
                    hotspotConfirmedOnInSession = true
                } else if (hotspotConfirmedOnInSession && nowMs > selfTurnOffInProgressUntilMs) {
                    enterSuppressed(nowMs, effects)
                    return effects
                }
                if (nextSmoothed >= config.exitRssiDbm + REENTER_MARGIN_DB) {
                    phase = AutomationPhase.TESLA_ACTIVE
                    graceStartedAtMs = null
                    effects += EngineEffect.LogEvent("重新偵測到 Tesla (${nextSmoothed.toInt()} dBm)，取消關閉倒數")
                }
            }

            AutomationPhase.WAITING_CLIENTS_EXIT -> {
                if (!actualHotspotOn) {
                    resetToIdle(effects, "基地台已關閉，回到低功耗待命")
                    return effects
                }
                if (nextSmoothed >= config.enterRssiDbm) {
                    phase = AutomationPhase.TESLA_ACTIVE
                    hotspotConfirmedOnInSession = true
                    zeroClientsSinceMs = null
                    graceStartedAtMs = null
                    effects += EngineEffect.UpdateScanMode(highFrequency = true)
                    effects += EngineEffect.LogEvent("再次靠近 Tesla (${nextSmoothed.toInt()} dBm)，繼續保持基地台開啟")
                }
            }

            AutomationPhase.SUPPRESSED_UNTIL_EXIT -> {
                // Intentionally ignore strong signals while suppressed so we never fight the user.
            }
        }

        return effects
    }

    fun onTick(
        nowMs: Long,
        actualHotspotOn: Boolean,
        connectedWifiClients: Int
    ): List<EngineEffect> {
        if (!config.enabled) return emptyList()

        this.actualHotspotOn = actualHotspotOn
        this.connectedWifiClients = connectedWifiClients

        val effects = mutableListOf<EngineEffect>()
        val packetTimedOut = lastSeenAtMs == null ||
            (nowMs - lastSeenAtMs!!) > config.packetTimeoutSeconds * 1000L

        when (phase) {
            AutomationPhase.PAUSED -> Unit

            AutomationPhase.IDLE_LOW_POWER -> {
                // User may manually turn hotspot on/off at a café; managedByTesla stays false.
            }

            AutomationPhase.TESLA_ACTIVE -> {
                if (actualHotspotOn) {
                    hotspotConfirmedOnInSession = true
                } else if (hotspotConfirmedOnInSession && nowMs > selfTurnOffInProgressUntilMs) {
                    enterSuppressed(nowMs, effects)
                    return effects
                } else if (!hotspotConfirmedOnInSession &&
                    turnOnRequestedAtMs != null &&
                    nowMs - turnOnRequestedAtMs!! >= TURN_ON_RETRY_MS &&
                    turnOnRetryCount < MAX_TURN_ON_RETRIES
                ) {
                    turnOnRetryCount++
                    turnOnRequestedAtMs = nowMs
                    effects += EngineEffect.RequestHotspotChange(
                        enable = true,
                        reason = "基地台尚未開啟，重試開啟（第 ${turnOnRetryCount} 次）"
                    )
                }

                val signalWeak = smoothedRssi != null && smoothedRssi!! < config.exitRssiDbm
                if (packetTimedOut || signalWeak) {
                    startLostGrace(
                        nowMs = nowMs,
                        effects = effects,
                        message = if (packetTimedOut) {
                            "已超過 ${config.packetTimeoutSeconds} 秒未收到 Tesla BLE，開始離開倒數"
                        } else {
                            "訊號低於離場門檻，開始離開倒數"
                        }
                    )
                }
            }

            AutomationPhase.TESLA_LOST_GRACE -> {
                if (actualHotspotOn) {
                    hotspotConfirmedOnInSession = true
                } else if (hotspotConfirmedOnInSession && nowMs > selfTurnOffInProgressUntilMs) {
                    enterSuppressed(nowMs, effects)
                    return effects
                }

                val startedAt = graceStartedAtMs ?: nowMs.also { graceStartedAtMs = it }
                if (nowMs - startedAt >= config.leaveGraceSeconds * 1000L) {
                    if (!actualHotspotOn) {
                        resetToIdle(effects, "離開 Tesla，基地台已處於關閉狀態")
                    } else if (connectedWifiClients <= 0) {
                        requestCloseHotspot(
                            nowMs = nowMs,
                            effects = effects,
                            reason = "已離開 Tesla 滿 ${config.leaveGraceSeconds} 秒且無其他裝置連線，自動關閉基地台"
                        )
                    } else if (config.autoCloseAfterClientsDisconnect) {
                        phase = AutomationPhase.WAITING_CLIENTS_EXIT
                        graceStartedAtMs = null
                        zeroClientsSinceMs = null
                        effects += EngineEffect.LogEvent(
                            "已離開 Tesla，但仍有 $connectedWifiClients 台裝置連在基地台上，暫時保留熱點"
                        )
                    } else {
                        resetToIdle(
                            effects,
                            "已離開 Tesla，但仍有 $connectedWifiClients 台裝置連線，已設定不自動補關，保留熱點"
                        )
                    }
                }
            }

            AutomationPhase.WAITING_CLIENTS_EXIT -> {
                if (!config.autoCloseAfterClientsDisconnect) {
                    resetToIdle(effects, "已關閉「其他裝置離線後補關」，保留目前熱點")
                    return effects
                }
                if (!actualHotspotOn) {
                    resetToIdle(effects, "基地台已手動關閉，回到低功耗待命")
                    return effects
                }
                if (connectedWifiClients > 0) {
                    if (zeroClientsSinceMs != null) {
                        zeroClientsSinceMs = null
                        effects += EngineEffect.LogEvent("偵測到裝置重新連上基地台（$connectedWifiClients 台），取消關閉倒數")
                    }
                } else {
                    val zeroSince = zeroClientsSinceMs ?: nowMs.also {
                        zeroClientsSinceMs = it
                        effects += EngineEffect.LogEvent(
                            "所有 Wi-Fi 裝置已斷線，${config.clientDisconnectGraceSeconds} 秒後自動補關基地台"
                        )
                    }
                    if (nowMs - zeroSince >= config.clientDisconnectGraceSeconds * 1000L) {
                        requestCloseHotspot(
                            nowMs = nowMs,
                            effects = effects,
                            reason = "最後一台 Wi-Fi 裝置已斷線滿 ${config.clientDisconnectGraceSeconds} 秒，自動補關基地台"
                        )
                    }
                }
            }

            AutomationPhase.SUPPRESSED_UNTIL_EXIT -> {
                val lastStrong = lastStrongSignalAtMs ?: lastSeenAtMs
                if (lastStrong == null || nowMs - lastStrong >= config.suppressionResetSeconds * 1000L) {
                    resetToIdle(effects, "已完全離開 Tesla 範圍，恢復下次靠近自動開啟")
                }
            }
        }

        return effects
    }

    fun snapshot(nowMs: Long): EngineSnapshot {
        val countdownSeconds = when (phase) {
            AutomationPhase.TESLA_LOST_GRACE -> {
                val started = graceStartedAtMs ?: nowMs
                remainingSeconds(nowMs, started, config.leaveGraceSeconds)
            }
            AutomationPhase.WAITING_CLIENTS_EXIT -> {
                val zeroSince = zeroClientsSinceMs ?: return EngineSnapshot(
                    phase = phase,
                    managedByTesla = managedByTesla,
                    rawRssiDbm = rawRssi,
                    smoothedRssiDbm = smoothedRssi,
                    lastSeenAtMs = lastSeenAtMs,
                    countdownSeconds = null,
                    actualHotspotOn = actualHotspotOn,
                    connectedWifiClients = connectedWifiClients
                )
                remainingSeconds(nowMs, zeroSince, config.clientDisconnectGraceSeconds)
            }
            AutomationPhase.SUPPRESSED_UNTIL_EXIT -> {
                val lastStrong = lastStrongSignalAtMs ?: lastSeenAtMs ?: nowMs
                remainingSeconds(nowMs, lastStrong, config.suppressionResetSeconds)
            }
            else -> null
        }

        return EngineSnapshot(
            phase = phase,
            managedByTesla = managedByTesla,
            rawRssiDbm = rawRssi,
            smoothedRssiDbm = smoothedRssi,
            lastSeenAtMs = lastSeenAtMs,
            countdownSeconds = countdownSeconds,
            actualHotspotOn = actualHotspotOn,
            connectedWifiClients = connectedWifiClients
        )
    }

    private fun enterTeslaActive(
        nowMs: Long,
        currentSmoothed: Double,
        isHotspotOn: Boolean,
        effects: MutableList<EngineEffect>
    ) {
        phase = AutomationPhase.TESLA_ACTIVE
        managedByTesla = true
        hotspotConfirmedOnInSession = isHotspotOn
        turnOnRequestedAtMs = nowMs
        turnOnRetryCount = 0
        graceStartedAtMs = null
        zeroClientsSinceMs = null
        effects += EngineEffect.UpdateScanMode(highFrequency = true)
        if (!isHotspotOn) {
            effects += EngineEffect.RequestHotspotChange(
                enable = true,
                reason = "感應到 Tesla (${currentSmoothed.toInt()} dBm)，自動開啟基地台"
            )
        } else {
            effects += EngineEffect.LogEvent("感應到 Tesla (${currentSmoothed.toInt()} dBm)，接管目前開啟中的基地台")
        }
    }

    private fun startLostGrace(
        nowMs: Long,
        effects: MutableList<EngineEffect>,
        message: String
    ) {
        phase = AutomationPhase.TESLA_LOST_GRACE
        graceStartedAtMs = nowMs
        effects += EngineEffect.LogEvent(message)
    }

    private fun enterSuppressed(
        nowMs: Long,
        effects: MutableList<EngineEffect>
    ) {
        phase = AutomationPhase.SUPPRESSED_UNTIL_EXIT
        managedByTesla = false
        hotspotConfirmedOnInSession = false
        graceStartedAtMs = null
        zeroClientsSinceMs = null
        turnOnRequestedAtMs = null
        lastStrongSignalAtMs = nowMs
        effects += EngineEffect.LogEvent("偵測到手動關閉基地台，本次駐留暫停自動重開")
    }

    private fun requestCloseHotspot(
        nowMs: Long,
        effects: MutableList<EngineEffect>,
        reason: String
    ) {
        phase = AutomationPhase.IDLE_LOW_POWER
        managedByTesla = false
        hotspotConfirmedOnInSession = false
        graceStartedAtMs = null
        zeroClientsSinceMs = null
        turnOnRequestedAtMs = null
        selfTurnOffInProgressUntilMs = nowMs + SELF_OFF_GUARD_MS
        effects += EngineEffect.RequestHotspotChange(enable = false, reason = reason)
        effects += EngineEffect.UpdateScanMode(highFrequency = false)
    }

    private fun resetToIdle(
        effects: MutableList<EngineEffect>,
        message: String
    ) {
        phase = AutomationPhase.IDLE_LOW_POWER
        managedByTesla = false
        hotspotConfirmedOnInSession = false
        graceStartedAtMs = null
        zeroClientsSinceMs = null
        turnOnRequestedAtMs = null
        effects += EngineEffect.UpdateScanMode(highFrequency = false)
        effects += EngineEffect.LogEvent(message)
    }

    private fun remainingSeconds(nowMs: Long, startMs: Long, durationSec: Int): Int {
        val remainMs = (durationSec * 1000L) - (nowMs - startMs)
        return if (remainMs <= 0L) 0 else ceil(remainMs / 1000.0).toInt()
    }

    companion object {
        private const val ALPHA = 0.35
        private const val REENTER_MARGIN_DB = 2
        private const val TURN_ON_RETRY_MS = 12_000L
        private const val MAX_TURN_ON_RETRIES = 2
        private const val SELF_OFF_GUARD_MS = 10_000L
    }
}
