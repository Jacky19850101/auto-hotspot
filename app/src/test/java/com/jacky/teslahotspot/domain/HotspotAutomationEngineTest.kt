package com.jacky.teslahotspot.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HotspotAutomationEngineTest {

    private fun defaultConfig() = AutomationConfig(
        enabled = true,
        enterRssiDbm = -78,
        hysteresisDb = 8,
        packetTimeoutSeconds = 12,
        leaveGraceSeconds = 45,
        clientDisconnectGraceSeconds = 60,
        suppressionResetSeconds = 120
    )

    @Test
    fun approachingTeslaTurnsOnHotspot() {
        val engine = HotspotAutomationEngine(defaultConfig())
        val effects = engine.onTeslaBeacon(
            rawRssiDbm = -70,
            nowMs = 1_000L,
            actualHotspotOn = false,
            connectedWifiClients = 0
        )

        assertEquals(AutomationPhase.TESLA_ACTIVE, engine.phase)
        assertTrue(engine.managedByTesla)
        assertTrue(effects.any { it is EngineEffect.RequestHotspotChange && it.enable })
        assertTrue(effects.any { it is EngineEffect.UpdateScanMode && it.highFrequency })
    }

    @Test
    fun hysteresisPreventsClosingWhenSignalStaysAboveExitThreshold() {
        val engine = HotspotAutomationEngine(defaultConfig())
        engine.onTeslaBeacon(-70, nowMs = 0L, actualHotspotOn = false, connectedWifiClients = 0)
        // Confirm hotspot turned on
        engine.onTick(nowMs = 2_000L, actualHotspotOn = true, connectedWifiClients = 0)

        // Fluctuate between -80 and -84 (below enter -78, but above exit -86)
        val e1 = engine.onTeslaBeacon(-82, nowMs = 4_000L, actualHotspotOn = true, connectedWifiClients = 0)
        val e2 = engine.onTeslaBeacon(-84, nowMs = 6_000L, actualHotspotOn = true, connectedWifiClients = 0)

        assertEquals(AutomationPhase.TESLA_ACTIVE, engine.phase)
        assertTrue(e1.none { it is EngineEffect.RequestHotspotChange })
        assertTrue(e2.none { it is EngineEffect.RequestHotspotChange })
    }

    @Test
    fun leavingTeslaWithZeroClientsTurnsOffAfterGracePeriod() {
        val engine = HotspotAutomationEngine(defaultConfig())
        engine.onTeslaBeacon(-68, nowMs = 0L, actualHotspotOn = false, connectedWifiClients = 0)
        engine.onTick(nowMs = 2_000L, actualHotspotOn = true, connectedWifiClients = 0)

        // Exceeds packet timeout (12s)
        engine.onTick(nowMs = 15_000L, actualHotspotOn = true, connectedWifiClients = 0)
        assertEquals(AutomationPhase.TESLA_LOST_GRACE, engine.phase)

        // 44s after grace started: still waiting
        val before = engine.onTick(nowMs = 59_000L, actualHotspotOn = true, connectedWifiClients = 0)
        assertTrue(before.none { it is EngineEffect.RequestHotspotChange })

        // 45s after grace started with 0 clients -> turn off hotspot
        val after = engine.onTick(nowMs = 60_000L, actualHotspotOn = true, connectedWifiClients = 0)
        assertEquals(AutomationPhase.IDLE_LOW_POWER, engine.phase)
        assertFalse(engine.managedByTesla)
        assertTrue(after.any { it is EngineEffect.RequestHotspotChange && !it.enable })
    }

    @Test
    fun leavingTeslaWithOtherWifiClientKeepsHotspotOnUntilClientDisconnects() {
        val engine = HotspotAutomationEngine(defaultConfig())
        engine.onTeslaBeacon(-65, nowMs = 0L, actualHotspotOn = false, connectedWifiClients = 1)
        engine.onTick(nowMs = 2_000L, actualHotspotOn = true, connectedWifiClients = 1)

        // Lose signal -> grace starts at 15_000
        engine.onTick(nowMs = 15_000L, actualHotspotOn = true, connectedWifiClients = 1)
        // Grace ends at 60_000, but 1 client (e.g., iPad) is still connected
        val waitEffects = engine.onTick(nowMs = 60_000L, actualHotspotOn = true, connectedWifiClients = 1)
        assertEquals(AutomationPhase.WAITING_CLIENTS_EXIT, engine.phase)
        assertTrue(waitEffects.none { it is EngineEffect.RequestHotspotChange })

        // Client disconnects at 120_000 -> starts 60s zero-client timer
        engine.onTick(nowMs = 120_000L, actualHotspotOn = true, connectedWifiClients = 0)
        val midWait = engine.onTick(nowMs = 170_000L, actualHotspotOn = true, connectedWifiClients = 0)
        assertEquals(AutomationPhase.WAITING_CLIENTS_EXIT, engine.phase)
        assertTrue(midWait.none { it is EngineEffect.RequestHotspotChange })

        // 60s later (180_000) -> auto turn off
        val closeEffects = engine.onTick(nowMs = 180_000L, actualHotspotOn = true, connectedWifiClients = 0)
        assertEquals(AutomationPhase.IDLE_LOW_POWER, engine.phase)
        assertTrue(closeEffects.any { it is EngineEffect.RequestHotspotChange && !it.enable })
    }

    @Test
    fun manualHotspotWithoutTeslaIsNeverAutoClosed() {
        val engine = HotspotAutomationEngine(defaultConfig())
        val e1 = engine.onTick(nowMs = 0L, actualHotspotOn = true, connectedWifiClients = 0)
        val e2 = engine.onTick(nowMs = 300_000L, actualHotspotOn = true, connectedWifiClients = 0)

        assertEquals(AutomationPhase.IDLE_LOW_POWER, engine.phase)
        assertFalse(engine.managedByTesla)
        assertTrue(e1.none { it is EngineEffect.RequestHotspotChange })
        assertTrue(e2.none { it is EngineEffect.RequestHotspotChange })
    }

    @Test
    fun manualTurnOffNearTeslaSuppressesAutoReopenUntilFullExit() {
        val engine = HotspotAutomationEngine(defaultConfig())
        engine.onTeslaBeacon(-65, nowMs = 0L, actualHotspotOn = false, connectedWifiClients = 0)
        engine.onTick(nowMs = 2_000L, actualHotspotOn = true, connectedWifiClients = 0)

        // User manually toggles hotspot OFF while standing next to Tesla
        val suppressEffects = engine.onTick(nowMs = 5_000L, actualHotspotOn = false, connectedWifiClients = 0)
        assertEquals(AutomationPhase.SUPPRESSED_UNTIL_EXIT, engine.phase)
        assertTrue(suppressEffects.any { it is EngineEffect.LogEvent })

        // Still near Tesla -> MUST NOT re-open
        val blocked = engine.onTeslaBeacon(-60, nowMs = 10_000L, actualHotspotOn = false, connectedWifiClients = 0)
        assertEquals(AutomationPhase.SUPPRESSED_UNTIL_EXIT, engine.phase)
        assertTrue(blocked.none { it is EngineEffect.RequestHotspotChange })

        // User leaves car completely for 120s -> resets to IDLE_LOW_POWER
        engine.onTick(nowMs = 131_000L, actualHotspotOn = false, connectedWifiClients = 0)
        assertEquals(AutomationPhase.IDLE_LOW_POWER, engine.phase)

        // Next approach triggers hotspot ON again
        val reopen = engine.onTeslaBeacon(-68, nowMs = 150_000L, actualHotspotOn = false, connectedWifiClients = 0)
        assertEquals(AutomationPhase.TESLA_ACTIVE, engine.phase)
        assertTrue(reopen.any { it is EngineEffect.RequestHotspotChange && it.enable })
    }

    @Test
    fun disablingAutoCloseAfterClientsLeavesHotspotOnWhenClientsWereConnected() {
        val engine = HotspotAutomationEngine(
            defaultConfig().copy(autoCloseAfterClientsDisconnect = false)
        )
        engine.onTeslaBeacon(-65, nowMs = 0L, actualHotspotOn = false, connectedWifiClients = 1)
        engine.onTick(nowMs = 2_000L, actualHotspotOn = true, connectedWifiClients = 1)

        // Lose signal -> grace starts at 15_000
        engine.onTick(nowMs = 15_000L, actualHotspotOn = true, connectedWifiClients = 1)
        // Grace ends at 60_000 with 1 client still connected -> release ownership to idle, do NOT wait/close
        val exitEffects = engine.onTick(nowMs = 60_000L, actualHotspotOn = true, connectedWifiClients = 1)
        assertEquals(AutomationPhase.IDLE_LOW_POWER, engine.phase)
        assertFalse(engine.managedByTesla)
        assertTrue(exitEffects.none { it is EngineEffect.RequestHotspotChange })

        // Later when client disconnects -> must NOT auto-close hotspot
        val laterEffects = engine.onTick(nowMs = 300_000L, actualHotspotOn = true, connectedWifiClients = 0)
        assertEquals(AutomationPhase.IDLE_LOW_POWER, engine.phase)
        assertTrue(laterEffects.none { it is EngineEffect.RequestHotspotChange })
    }
}
