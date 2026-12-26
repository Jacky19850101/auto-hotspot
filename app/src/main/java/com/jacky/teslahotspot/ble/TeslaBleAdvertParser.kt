package com.jacky.teslahotspot.ble

import android.bluetooth.le.ScanResult
import java.util.Locale
import java.util.UUID

data class DetectedTeslaBeacon(
    val vehicleKey: String,
    val displayName: String,
    val localName: String?,
    val macAddress: String,
    val rssi: Int,
    val matchReason: String,
    val lastSeenAtMs: Long = 0L,
    val isTeslaMatch: Boolean = true
)

object TeslaBleAdvertParser {
    const val TESLA_VCSEC_SERVICE_UUID = "00000211-b2d1-43f0-9b88-960cebf8b91e"
    const val TESLA_SHORT_SERVICE_UUID = "00000211-0000-1000-8000-00805f9b34fb"
    const val TESLA_IBEACON_UUID = "74278bda-b644-4520-8f0c-720eaf059935"
    const val APPLE_COMPANY_ID = 0x004C
    const val TESLA_COMPANY_ID = 0x027A

    private val TESLA_LOCAL_NAME_HASH_REGEX = Regex("^S[0-9a-fA-F]{16}[A-Za-z]$")
    private val TESLA_DISPLAY_NAME_REGEX = Regex("^Tesla(\\s+.*)?$", RegexOption.IGNORE_CASE)

    fun parse(
        localName: String?,
        serviceUuids: List<String>,
        appleManufacturerBytes: ByteArray?,
        macAddress: String,
        rssi: Int,
        timestampMs: Long = 0L,
        hasTeslaManufacturerData: Boolean = false
    ): DetectedTeslaBeacon? {
        val cleanName = localName?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedUuids = serviceUuids.map { it.lowercase(Locale.US) }

        val hasVcsecUuid = normalizedUuids.any {
            it == TESLA_VCSEC_SERVICE_UUID ||
                it == TESLA_SHORT_SERVICE_UUID ||
                it.startsWith("00000211-")
        }
        val hasTeslaName = cleanName != null && (
            TESLA_LOCAL_NAME_HASH_REGEX.matches(cleanName) ||
                TESLA_DISPLAY_NAME_REGEX.matches(cleanName) ||
                cleanName.contains("Model Y", ignoreCase = true) ||
                cleanName.contains("Model 3", ignoreCase = true) ||
                cleanName.contains("Model S", ignoreCase = true) ||
                cleanName.contains("Model X", ignoreCase = true) ||
                cleanName.contains("Cybertruck", ignoreCase = true)
            )
        val iBeaconInfo = parseIBeacon(appleManufacturerBytes)
        val hasTeslaIBeacon = iBeaconInfo != null &&
            iBeaconInfo.uuid.equals(TESLA_IBEACON_UUID, ignoreCase = true)

        if (!hasVcsecUuid && !hasTeslaName && !hasTeslaIBeacon && !hasTeslaManufacturerData) {
            return null
        }

        val reasons = buildList {
            if (hasVcsecUuid) add("VCSEC UUID")
            if (hasTeslaName) add("車身名稱")
            if (hasTeslaIBeacon) add("iBeacon")
            if (hasTeslaManufacturerData) add("Tesla ID")
        }

        val vehicleKey = when {
            cleanName != null -> cleanName
            hasTeslaIBeacon -> "ibeacon:${iBeaconInfo.major}:${iBeaconInfo.minor}"
            else -> "mac:${macAddress.uppercase(Locale.US)}"
        }

        val displayName = when {
            cleanName != null -> cleanName
            hasTeslaIBeacon -> "Tesla iBeacon (${iBeaconInfo.major}/${iBeaconInfo.minor})"
            else -> "Tesla (${macAddress.takeLast(5)})"
        }

        return DetectedTeslaBeacon(
            vehicleKey = vehicleKey,
            displayName = displayName,
            localName = cleanName,
            macAddress = macAddress.uppercase(Locale.US),
            rssi = rssi,
            matchReason = reasons.joinToString(" + "),
            lastSeenAtMs = timestampMs,
            isTeslaMatch = true
        )
    }

    fun parseScanResult(result: ScanResult, nowMs: Long): DetectedTeslaBeacon? {
        val record = result.scanRecord ?: return null
        val deviceName = record.deviceName ?: runCatching { result.device.name }.getOrNull()
        val uuids = buildList {
            record.serviceUuids?.forEach { add(it.uuid.toString()) }
            record.serviceData?.keys?.forEach { add(it.uuid.toString()) }
        }
        val appleBytes = record.getManufacturerSpecificData(APPLE_COMPANY_ID)
        val hasTeslaMfr = record.getManufacturerSpecificData(TESLA_COMPANY_ID) != null
        return parse(
            localName = deviceName,
            serviceUuids = uuids,
            appleManufacturerBytes = appleBytes,
            macAddress = result.device.address ?: "00:00:00:00:00:00",
            rssi = result.rssi,
            timestampMs = nowMs,
            hasTeslaManufacturerData = hasTeslaMfr
        )
    }

    fun parseFallbackCandidate(result: ScanResult, nowMs: Long): DetectedTeslaBeacon? {
        val record = result.scanRecord
        val deviceName = (record?.deviceName ?: runCatching { result.device.name }.getOrNull())
            ?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val mac = (result.device.address ?: "00:00:00:00:00:00").uppercase(Locale.US)
        val uuidHint = record?.serviceUuids?.firstOrNull()?.uuid?.toString()?.take(8)
        return DetectedTeslaBeacon(
            vehicleKey = deviceName,
            displayName = deviceName,
            localName = deviceName,
            macAddress = mac,
            rssi = result.rssi,
            matchReason = if (uuidHint != null) "附近 BLE ($uuidHint)" else "附近 BLE",
            lastSeenAtMs = nowMs,
            isTeslaMatch = false
        )
    }

    fun matchesTarget(
        beacon: DetectedTeslaBeacon,
        boundVehicleKey: String?,
        onlyBoundVehicle: Boolean
    ): Boolean {
        if (!onlyBoundVehicle || boundVehicleKey.isNullOrBlank()) {
            return true
        }
        return beacon.vehicleKey.equals(boundVehicleKey, ignoreCase = true) ||
            (beacon.localName != null && beacon.localName.equals(boundVehicleKey, ignoreCase = true)) ||
            "mac:${beacon.macAddress}".equals(boundVehicleKey, ignoreCase = true)
    }

    data class IBeaconData(val uuid: String, val major: Int, val minor: Int)

    fun parseIBeacon(appleManufacturerBytes: ByteArray?): IBeaconData? {
        if (appleManufacturerBytes == null || appleManufacturerBytes.size < 22) return null
        if ((appleManufacturerBytes[0].toInt() and 0xFF) != 0x02) return null
        if ((appleManufacturerBytes[1].toInt() and 0xFF) != 0x15) return null

        var mostSigBits = 0L
        for (i in 2 until 10) {
            mostSigBits = (mostSigBits shl 8) or (appleManufacturerBytes[i].toLong() and 0xFF)
        }
        var leastSigBits = 0L
        for (i in 10 until 18) {
            leastSigBits = (leastSigBits shl 8) or (appleManufacturerBytes[i].toLong() and 0xFF)
        }
        val uuid = UUID(mostSigBits, leastSigBits).toString().lowercase(Locale.US)
        val major = ((appleManufacturerBytes[18].toInt() and 0xFF) shl 8) or
            (appleManufacturerBytes[19].toInt() and 0xFF)
        val minor = ((appleManufacturerBytes[20].toInt() and 0xFF) shl 8) or
            (appleManufacturerBytes[21].toInt() and 0xFF)
        return IBeaconData(uuid = uuid, major = major, minor = minor)
    }
}
