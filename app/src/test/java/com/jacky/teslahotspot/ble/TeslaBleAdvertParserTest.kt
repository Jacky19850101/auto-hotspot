package com.jacky.teslahotspot.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TeslaBleAdvertParserTest {

    @Test
    fun parsesLegacyVinHashLocalName() {
        val beacon = TeslaBleAdvertParser.parse(
            localName = "Sa6bab0d54ffaecf1C",
            serviceUuids = emptyList(),
            appleManufacturerBytes = null,
            macAddress = "AA:BB:CC:DD:EE:01",
            rssi = -68,
            timestampMs = 1000L
        )
        assertNotNull(beacon)
        assertEquals("Sa6bab0d54ffaecf1C", beacon!!.vehicleKey)
        assertEquals(-68, beacon.rssi)
        assertTrue(beacon.matchReason.contains("車身名稱"))
    }

    @Test
    fun parsesNewTeslaLocalNameAndVcsecUuid() {
        val beacon = TeslaBleAdvertParser.parse(
            localName = "Tesla 130307",
            serviceUuids = listOf(TeslaBleAdvertParser.TESLA_VCSEC_SERVICE_UUID),
            appleManufacturerBytes = null,
            macAddress = "11:22:33:44:55:66",
            rssi = -72
        )
        assertNotNull(beacon)
        assertEquals("Tesla 130307", beacon!!.vehicleKey)
        assertTrue(beacon.matchReason.contains("VCSEC UUID"))
    }

    @Test
    fun parsesTeslaIBeaconManufacturerData() {
        // 0x02 0x15 + 74278bda-b644-4520-8f0c-720eaf059935 + major(0x0102=258) + minor(0x0304=772) + txPower
        val payload = byteArrayOf(
            0x02, 0x15,
            0x74, 0x27, 0x8B.toByte(), 0xDA.toByte(),
            0xB6.toByte(), 0x44, 0x45, 0x20,
            0x8F.toByte(), 0x0C, 0x72, 0x0E,
            0xAF.toByte(), 0x05, 0x99.toByte(), 0x35,
            0x01, 0x02,
            0x03, 0x04,
            0xC5.toByte()
        )
        val beacon = TeslaBleAdvertParser.parse(
            localName = null,
            serviceUuids = emptyList(),
            appleManufacturerBytes = payload,
            macAddress = "DE:AD:BE:EF:00:01",
            rssi = -75
        )
        assertNotNull(beacon)
        assertEquals("ibeacon:258:772", beacon!!.vehicleKey)
        assertTrue(beacon.matchReason.contains("iBeacon"))
    }

    @Test
    fun parsesTeslaManufacturerIdAndModelYName() {
        val mfr = TeslaBleAdvertParser.parse(
            localName = null,
            serviceUuids = emptyList(),
            appleManufacturerBytes = null,
            macAddress = "AA:BB:CC:DD:EE:99",
            rssi = -64,
            hasTeslaManufacturerData = true
        )
        assertNotNull(mfr)
        assertTrue(mfr!!.matchReason.contains("Tesla ID"))

        val modelY = TeslaBleAdvertParser.parse(
            localName = "Model Y",
            serviceUuids = emptyList(),
            appleManufacturerBytes = null,
            macAddress = "AA:BB:CC:DD:EE:88",
            rssi = -60
        )
        assertNotNull(modelY)
        assertEquals("Model Y", modelY!!.vehicleKey)
    }

    @Test
    fun rejectsNonTeslaBeacon() {
        val beacon = TeslaBleAdvertParser.parse(
            localName = "AirPods Pro",
            serviceUuids = listOf("0000180f-0000-1000-8000-00805f9b34fb"),
            appleManufacturerBytes = byteArrayOf(0x07, 0x19, 0x01, 0x02),
            macAddress = "00:11:22:33:44:55",
            rssi = -50
        )
        assertNull(beacon)
    }

    @Test
    fun filtersByBoundVehicleWhenEnabled() {
        val myCar = DetectedTeslaBeacon(
            vehicleKey = "Sa6bab0d54ffaecf1C",
            displayName = "Sa6bab0d54ffaecf1C",
            localName = "Sa6bab0d54ffaecf1C",
            macAddress = "AA:BB:CC:DD:EE:01",
            rssi = -70,
            matchReason = "VCSEC UUID"
        )
        val neighborCar = DetectedTeslaBeacon(
            vehicleKey = "S1111222233334444C",
            displayName = "S1111222233334444C",
            localName = "S1111222233334444C",
            macAddress = "AA:BB:CC:DD:EE:02",
            rssi = -65,
            matchReason = "VCSEC UUID"
        )

        assertTrue(TeslaBleAdvertParser.matchesTarget(myCar, "Sa6bab0d54ffaecf1C", onlyBoundVehicle = true))
        assertFalse(TeslaBleAdvertParser.matchesTarget(neighborCar, "Sa6bab0d54ffaecf1C", onlyBoundVehicle = true))
        assertTrue(TeslaBleAdvertParser.matchesTarget(neighborCar, "Sa6bab0d54ffaecf1C", onlyBoundVehicle = false))
    }
}
