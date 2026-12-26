package com.jacky.teslahotspot.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class TeslaBleScanner(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val _beacons = MutableSharedFlow<DetectedTeslaBeacon>(extraBufferCapacity = 32)
    val beacons: SharedFlow<DetectedTeslaBeacon> = _beacons.asSharedFlow()

    private val _nearbyBeacons = MutableStateFlow<List<DetectedTeslaBeacon>>(emptyList())
    val nearbyBeacons: StateFlow<List<DetectedTeslaBeacon>> = _nearbyBeacons.asStateFlow()

    private val _otherNearbyDevices = MutableStateFlow<List<DetectedTeslaBeacon>>(emptyList())
    val otherNearbyDevices: StateFlow<List<DetectedTeslaBeacon>> = _otherNearbyDevices.asStateFlow()

    private val _rawPacketCount = MutableStateFlow(0)
    val rawPacketCount: StateFlow<Int> = _rawPacketCount.asStateFlow()

    private val _scanStatusText = MutableStateFlow("待命中")
    val scanStatusText: StateFlow<String> = _scanStatusText.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val nearbyMap = linkedMapOf<String, DetectedTeslaBeacon>()
    private val otherMap = linkedMapOf<String, DetectedTeslaBeacon>()

    private var currentScanner: BluetoothLeScanner? = null
    private var highFrequencyMode: Boolean = false
    private var discoveryMode: Boolean = false
    private var boundVehicleKey: String? = null
    private var watchdogJob: Job? = null
    private var gattPollJob: Job? = null

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handleResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { handleResult(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            _isScanning.value = false
            _scanStatusText.value = "BLE 掃描失敗（錯誤碼 $errorCode）"
        }
    }

    private fun handleResult(result: ScanResult) {
        val nowMs = System.currentTimeMillis()
        _rawPacketCount.value = _rawPacketCount.value + 1

        val parsed = TeslaBleAdvertParser.parseScanResult(result, nowMs)
        if (parsed != null) {
            synchronized(nearbyMap) {
                nearbyMap[parsed.vehicleKey] = parsed
                pruneStale(nearbyMap, nowMs, 25_000L)
                _nearbyBeacons.value = nearbyMap.values.sortedByDescending { it.rssi }
            }
            _beacons.tryEmit(parsed)
            return
        }

        if (discoveryMode) {
            val candidate = TeslaBleAdvertParser.parseFallbackCandidate(result, nowMs) ?: return
            synchronized(otherMap) {
                otherMap[candidate.vehicleKey] = candidate
                pruneStale(otherMap, nowMs, 25_000L)
                _otherNearbyDevices.value = otherMap.values
                    .sortedByDescending { it.rssi }
                    .take(15)
            }
        }
    }

    private fun pruneStale(map: MutableMap<String, DetectedTeslaBeacon>, nowMs: Long, maxAgeMs: Long) {
        val cutoff = nowMs - maxAgeMs
        map.entries.removeAll { it.value.lastSeenAtMs < cutoff }
    }

    fun hasScanPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_SCAN
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasConnectPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun startOrUpdate(
        highFrequency: Boolean,
        discovery: Boolean,
        boundKey: String?
    ) {
        val changed = highFrequencyMode != highFrequency ||
            discoveryMode != discovery ||
            boundVehicleKey != boundKey ||
            !_isScanning.value

        highFrequencyMode = highFrequency
        discoveryMode = discovery
        boundVehicleKey = boundKey

        if (!changed) return
        if (discovery) {
            _rawPacketCount.value = 0
            pollConnectedAndBondedDevices()
        }
        restartScan()
    }

    @SuppressLint("MissingPermission")
    fun pollConnectedAndBondedDevices() {
        if (!hasConnectPermission()) return
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = btManager.adapter ?: return
        if (!adapter.isEnabled) return

        val nowMs = System.currentTimeMillis()
        val gattConnected = runCatching {
            btManager.getConnectedDevices(BluetoothProfile.GATT)
        }.getOrDefault(emptyList())

        for (device in gattConnected) {
            val name = runCatching { device.name }.getOrNull()?.trim().orEmpty()
            val mac = device.address ?: continue
            val isTesla = TeslaBleAdvertParser.parse(
                localName = name,
                serviceUuids = emptyList(),
                appleManufacturerBytes = null,
                macAddress = mac,
                rssi = -60,
                timestampMs = nowMs
            ) != null

            val entry = DetectedTeslaBeacon(
                vehicleKey = name.ifEmpty { "mac:$mac" },
                displayName = name.ifEmpty { "GATT (${mac.takeLast(5)})" },
                localName = name.ifEmpty { null },
                macAddress = mac,
                rssi = -60,
                matchReason = if (isTesla) "已連線 BLE GATT（Tesla）" else "已連線 BLE GATT",
                lastSeenAtMs = nowMs,
                isTeslaMatch = isTesla
            )
            if (isTesla) {
                synchronized(nearbyMap) {
                    nearbyMap[entry.vehicleKey] = entry
                    _nearbyBeacons.value = nearbyMap.values.sortedByDescending { it.rssi }
                }
            } else if (discoveryMode) {
                synchronized(otherMap) {
                    otherMap[entry.vehicleKey] = entry
                    _otherNearbyDevices.value = otherMap.values
                        .sortedByDescending { it.rssi }
                        .take(15)
                }
            }
        }

        if (discoveryMode) {
            val bonded = runCatching { adapter.bondedDevices }.getOrDefault(emptySet())
            for (device in bonded) {
                val name = runCatching { device.name }.getOrNull()?.trim().orEmpty()
                if (name.isEmpty()) continue
                val mac = device.address ?: continue
                val looksTesla = name.contains("Tesla", ignoreCase = true) ||
                    name.contains("Model", ignoreCase = true) ||
                    Regex("^S[0-9a-fA-F]{16}[A-Za-z]$").matches(name)
                if (!looksTesla) continue

                val entry = DetectedTeslaBeacon(
                    vehicleKey = name,
                    displayName = name,
                    localName = name,
                    macAddress = mac,
                    rssi = -65,
                    matchReason = "已配對藍牙（Tesla）",
                    lastSeenAtMs = nowMs,
                    isTeslaMatch = true
                )
                synchronized(otherMap) {
                    otherMap["bonded:${entry.vehicleKey}"] = entry
                    _otherNearbyDevices.value = otherMap.values
                        .sortedByDescending { it.rssi }
                        .take(15)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun restartScan() {
        stopInternal()
        if (!hasScanPermission()) {
            _scanStatusText.value = "缺少 BLUETOOTH_SCAN 權限"
            return
        }

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _scanStatusText.value = "手機藍牙尚未開啟"
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            _scanStatusText.value = "無法取得系統 BLE 掃描器"
            return
        }
        currentScanner = scanner

        val filters = buildFilters()
        val settings = ScanSettings.Builder()
            .setScanMode(
                when {
                    discoveryMode -> ScanSettings.SCAN_MODE_LOW_LATENCY
                    highFrequencyMode -> ScanSettings.SCAN_MODE_BALANCED
                    else -> ScanSettings.SCAN_MODE_LOW_POWER
                }
            )
            .setReportDelay(0L)
            .build()

        runCatching {
            scanner.startScan(filters, settings, scanCallback)
            _isScanning.value = true
            _scanStatusText.value = when {
                discoveryMode -> "高頻搜尋中（含 GATT 與所有附近 BLE）"
                highFrequencyMode -> "追蹤中（平衡掃描）"
                else -> "待命中（硬體低功耗掃描）"
            }
            startWatchdog()
            startGattPolling()
        }.onFailure { err ->
            _isScanning.value = false
            _scanStatusText.value = "啟動掃描例外：${err.message}"
        }
    }

    private fun buildFilters(): List<ScanFilter> {
        if (discoveryMode) return emptyList()

        val list = mutableListOf<ScanFilter>()
        list += ScanFilter.Builder()
            .setServiceUuid(ParcelUuid.fromString(TeslaBleAdvertParser.TESLA_VCSEC_SERVICE_UUID))
            .build()

        val key = boundVehicleKey
        if (!key.isNullOrBlank() && !key.startsWith("mac:") && !key.startsWith("ibeacon:")) {
            list += ScanFilter.Builder()
                .setDeviceName(key)
                .build()
        }
        return list
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive) {
                delay(SCAN_RESTART_INTERVAL_MS)
                restartScan()
            }
        }
    }

    private fun startGattPolling() {
        gattPollJob?.cancel()
        gattPollJob = scope.launch {
            while (isActive) {
                pollConnectedAndBondedDevices()
                delay(if (discoveryMode) 3_000L else 10_000L)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopInternal() {
        watchdogJob?.cancel()
        watchdogJob = null
        gattPollJob?.cancel()
        gattPollJob = null
        val scanner = currentScanner
        if (scanner != null && hasScanPermission()) {
            runCatching { scanner.stopScan(scanCallback) }
        }
        _isScanning.value = false
    }

    fun stop() {
        stopInternal()
        currentScanner = null
    }

    companion object {
        private const val SCAN_RESTART_INTERVAL_MS = 15 * 60 * 1000L
    }
}
