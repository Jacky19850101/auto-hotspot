package com.jacky.teslahotspot.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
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

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val nearbyMap = linkedMapOf<String, DetectedTeslaBeacon>()

    private var currentScanner: BluetoothLeScanner? = null
    private var highFrequencyMode: Boolean = false
    private var discoveryMode: Boolean = false
    private var boundVehicleKey: String? = null
    private var watchdogJob: Job? = null

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handleResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { handleResult(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            _isScanning.value = false
        }
    }

    private fun handleResult(result: ScanResult) {
        val nowMs = System.currentTimeMillis()
        val parsed = TeslaBleAdvertParser.parseScanResult(result, nowMs) ?: return
        synchronized(nearbyMap) {
            nearbyMap[parsed.vehicleKey] = parsed
            // Prune stale beacons older than 20s
            val cutoff = nowMs - 20_000L
            nearbyMap.entries.removeAll { it.value.lastSeenAtMs < cutoff }
            _nearbyBeacons.value = nearbyMap.values.sortedByDescending { it.rssi }
        }
        _beacons.tryEmit(parsed)
    }

    fun hasScanPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_SCAN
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
        restartScan()
    }

    @SuppressLint("MissingPermission")
    fun restartScan() {
        stopInternal()
        if (!hasScanPermission()) return

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter ?: return
        if (!adapter.isEnabled) return
        val scanner = adapter.bluetoothLeScanner ?: return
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
            startWatchdog()
        }.onFailure {
            _isScanning.value = false
        }
    }

    private fun buildFilters(): List<ScanFilter> {
        // Hardware scan filters allow low-power offloaded scanning while screen is off.
        val list = mutableListOf<ScanFilter>()
        list += ScanFilter.Builder()
            .setServiceUuid(ParcelUuid.fromString(TeslaBleAdvertParser.TESLA_VCSEC_SERVICE_UUID))
            .build()

        val key = boundVehicleKey
        if (!discoveryMode && !key.isNullOrBlank() && !key.startsWith("mac:") && !key.startsWith("ibeacon:")) {
            list += ScanFilter.Builder()
                .setDeviceName(key)
                .build()
        }

        // In discovery mode or when no hardware filter covers iBeacon-only adverts, keep unfiltered
        // fallback only during active foreground discovery so idle stays battery-friendly.
        return if (discoveryMode) emptyList() else list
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

    @SuppressLint("MissingPermission")
    private fun stopInternal() {
        watchdogJob?.cancel()
        watchdogJob = null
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
        // Restart scan every 15 minutes to avoid Android's 30-minute continuous scan throttling.
        private const val SCAN_RESTART_INTERVAL_MS = 15 * 60 * 1000L
    }
}
