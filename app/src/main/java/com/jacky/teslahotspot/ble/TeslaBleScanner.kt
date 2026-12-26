package com.jacky.teslahotspot.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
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
    private var onlyBoundVehicle: Boolean = false
    private var watchdogJob: Job? = null
    private var gattPollJob: Job? = null

    private var headsetProfile: BluetoothProfile? = null
    private var a2dpProfile: BluetoothProfile? = null
    private var profileProxiesRequested = false

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            when (profile) {
                BluetoothProfile.HEADSET -> headsetProfile = proxy
                BluetoothProfile.A2DP -> a2dpProfile = proxy
            }
            pollConnectedAndBondedDevices()
        }

        override fun onServiceDisconnected(profile: Int) {
            when (profile) {
                BluetoothProfile.HEADSET -> headsetProfile = null
                BluetoothProfile.A2DP -> a2dpProfile = null
            }
        }
    }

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

        // Also match manually bound devices even if they don't carry standard Tesla UUIDs/regex
        val candidate = TeslaBleAdvertParser.parseFallbackCandidate(result, nowMs) ?: return
        val key = boundVehicleKey
        if (!key.isNullOrBlank() &&
            TeslaBleAdvertParser.matchesTarget(candidate, key, onlyBoundVehicle = true)
        ) {
            val matched = candidate.copy(isTeslaMatch = true, matchReason = "已綁定 BLE 裝置")
            synchronized(nearbyMap) {
                nearbyMap[matched.vehicleKey] = matched
                pruneStale(nearbyMap, nowMs, 25_000L)
                _nearbyBeacons.value = nearbyMap.values.sortedByDescending { it.rssi }
            }
            _beacons.tryEmit(matched)
            return
        }

        if (discoveryMode) {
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
        boundKey: String?,
        onlyBound: Boolean
    ) {
        val changed = highFrequencyMode != highFrequency ||
            discoveryMode != discovery ||
            boundVehicleKey != boundKey ||
            onlyBoundVehicle != onlyBound ||
            !_isScanning.value

        highFrequencyMode = highFrequency
        discoveryMode = discovery
        boundVehicleKey = boundKey
        onlyBoundVehicle = onlyBound

        ensureProfileProxies()
        if (!changed) {
            pollConnectedAndBondedDevices()
            return
        }
        if (discovery) {
            _rawPacketCount.value = 0
        }
        pollConnectedAndBondedDevices()
        restartScan()
    }

    private fun ensureProfileProxies() {
        if (profileProxiesRequested || !hasConnectPermission()) return
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = btManager.adapter ?: return
        profileProxiesRequested = true
        runCatching { adapter.getProfileProxy(context, profileListener, BluetoothProfile.HEADSET) }
        runCatching { adapter.getProfileProxy(context, profileListener, BluetoothProfile.A2DP) }
    }

    @SuppressLint("MissingPermission")
    fun pollConnectedAndBondedDevices() {
        if (!hasConnectPermission()) return
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val adapter = btManager.adapter ?: return
        if (!adapter.isEnabled) return

        val nowMs = System.currentTimeMillis()
        val connectedByMac = linkedMapOf<String, Pair<BluetoothDevice, String>>()

        // 1) BLE GATT connected devices (Phone Key!)
        runCatching { btManager.getConnectedDevices(BluetoothProfile.GATT) }
            .getOrDefault(emptyList())
            .forEach { d -> d.address?.let { connectedByMac[it] = d to "已連線 BLE GATT" } }

        // 2) Classic BT Headset / HFP connected devices (car hands-free!)
        runCatching { headsetProfile?.connectedDevices }
            .getOrNull()
            .orEmpty()
            .forEach { d -> d.address?.let { connectedByMac[it] = d to "已連線車機藍牙通話" } }

        // 3) Classic BT A2DP connected devices (car audio!)
        runCatching { a2dpProfile?.connectedDevices }
            .getOrNull()
            .orEmpty()
            .forEach { d -> d.address?.let { connectedByMac[it] = d to "已連線車機藍牙音訊" } }

        // 4) Fallback reflection check on bonded devices (catches active ACL links immediately)
        val bonded = runCatching { adapter.bondedDevices }.getOrDefault(emptySet())
        for (d in bonded) {
            val mac = d.address ?: continue
            if (connectedByMac.containsKey(mac)) continue
            val isAclConnected = runCatching {
                d.javaClass.getMethod("isConnected").invoke(d) as? Boolean
            }.getOrDefault(false) == true
            if (isAclConnected) {
                connectedByMac[mac] = d to "已連線藍牙"
            }
        }

        // Process all actively connected devices & EMIT matching ones to trigger hotspot!
        for ((mac, pair) in connectedByMac) {
            val (device, sourceLabel) = pair
            val name = runCatching { device.name }.getOrNull()?.trim().orEmpty()
            val parsedTesla = TeslaBleAdvertParser.parse(
                localName = name,
                serviceUuids = emptyList(),
                appleManufacturerBytes = null,
                macAddress = mac,
                rssi = -55,
                timestampMs = nowMs
            )
            val entry = DetectedTeslaBeacon(
                vehicleKey = name.ifEmpty { "mac:${mac.uppercase()}" },
                displayName = name.ifEmpty { "BT (${mac.takeLast(5)})" },
                localName = name.ifEmpty { null },
                macAddress = mac.uppercase(),
                rssi = -55,
                matchReason = if (parsedTesla != null) "$sourceLabel（Tesla）" else sourceLabel,
                lastSeenAtMs = nowMs,
                isTeslaMatch = parsedTesla != null
            )

            val matchesBound = !boundVehicleKey.isNullOrBlank() &&
                TeslaBleAdvertParser.matchesTarget(entry, boundVehicleKey, onlyBoundVehicle = true)
            val shouldTrigger = if (onlyBoundVehicle && !boundVehicleKey.isNullOrBlank()) {
                matchesBound
            } else {
                parsedTesla != null || matchesBound
            }

            if (parsedTesla != null || matchesBound) {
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

            if (shouldTrigger) {
                _beacons.tryEmit(entry)
            }
        }

        // In discovery mode, also display bonded Tesla Classic BT devices even if currently disconnected
        if (discoveryMode) {
            for (device in bonded) {
                val name = runCatching { device.name }.getOrNull()?.trim().orEmpty()
                if (name.isEmpty()) continue
                val mac = device.address ?: continue
                if (connectedByMac.containsKey(mac)) continue
                val looksTesla = name.contains("Tesla", ignoreCase = true) ||
                    name.contains("Model", ignoreCase = true) ||
                    Regex("^S[0-9a-fA-F]{16}[A-Za-z]$").matches(name)
                if (!looksTesla) continue

                val entry = DetectedTeslaBeacon(
                    vehicleKey = name,
                    displayName = name,
                    localName = name,
                    macAddress = mac.uppercase(),
                    rssi = -65,
                    matchReason = "已配對藍牙（目前未連線）",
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
                discoveryMode -> "高頻搜尋中（含 GATT/車機藍牙/所有 BLE）"
                highFrequencyMode -> "追蹤中（平衡掃描 + 連線偵測）"
                else -> "待命中（低功耗 BLE + 連線偵測）"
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
                delay(if (discoveryMode) 2_500L else 5_000L)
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
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter != null) {
            headsetProfile?.let { runCatching { adapter.closeProfileProxy(BluetoothProfile.HEADSET, it) } }
            a2dpProfile?.let { runCatching { adapter.closeProfileProxy(BluetoothProfile.A2DP, it) } }
        }
        headsetProfile = null
        a2dpProfile = null
        profileProxiesRequested = false
    }

    companion object {
        private const val SCAN_RESTART_INTERVAL_MS = 15 * 60 * 1000L
    }
}
