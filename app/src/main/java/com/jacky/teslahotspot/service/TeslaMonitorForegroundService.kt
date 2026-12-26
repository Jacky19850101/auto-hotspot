package com.jacky.teslahotspot.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import androidx.core.content.ContextCompat
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.jacky.teslahotspot.MainActivity
import com.jacky.teslahotspot.ble.TeslaBleAdvertParser
import com.jacky.teslahotspot.ble.TeslaBleScanner
import com.jacky.teslahotspot.data.AppPreferencesRepository
import com.jacky.teslahotspot.domain.AutomationConfig
import com.jacky.teslahotspot.domain.AutomationPhase
import com.jacky.teslahotspot.domain.EngineEffect
import com.jacky.teslahotspot.domain.EventLogEntry
import com.jacky.teslahotspot.domain.HotspotAutomationEngine
import com.jacky.teslahotspot.hotspot.DualModeHotspotManager
import com.jacky.teslahotspot.hotspot.HotspotClientMonitor
import com.jacky.teslahotspot.hotspot.HotspotStateDetector
import com.jacky.teslahotspot.shizuku.ShizukuHotspotController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class TeslaMonitorForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var preferences: AppPreferencesRepository
    private lateinit var shizukuController: ShizukuHotspotController
    private lateinit var stateDetector: HotspotStateDetector
    private lateinit var clientMonitor: HotspotClientMonitor
    private lateinit var hotspotManager: DualModeHotspotManager
    private lateinit var bleScanner: TeslaBleScanner
    private val engine = HotspotAutomationEngine()

    private var currentConfig = AutomationConfig()
    private var discoveryActive = false
    private var highFrequencyScan = false
    private var tickJob: Job? = null

    private val btAclReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED,
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    bleScanner.pollConnectedAndBondedDevices()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        preferences = AppPreferencesRepository(this)
        shizukuController = ShizukuHotspotController(this)
        shizukuController.registerListeners()
        stateDetector = HotspotStateDetector(this, shizukuController)
        clientMonitor = HotspotClientMonitor(shizukuController, stateDetector)
        hotspotManager = DualModeHotspotManager(this, shizukuController, stateDetector)
        bleScanner = TeslaBleScanner(this, scope)

        runCatching {
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            }
            ContextCompat.registerReceiver(this, btAclReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        }

        createNotificationChannel()
        startAsForegroundSafe()
        observeFlows()
        startTickLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForegroundSafe()
        when (intent?.action) {
            ACTION_PAUSE -> scope.launch { preferences.setEnabled(false) }
            ACTION_RESUME -> scope.launch {
                preferences.setEnabled(true)
                val effects = engine.onManualResume(System.currentTimeMillis())
                handleEffects(effects)
                syncUiAndNotification()
            }
            ACTION_DISCOVERY_ON -> {
                discoveryActive = true
                updateScannerMode()
            }
            ACTION_DISCOVERY_OFF -> {
                discoveryActive = false
                updateScannerMode()
            }
            ACTION_MANUAL_TOGGLE_ON -> scope.launch { executeManualToggle(true) }
            ACTION_MANUAL_TOGGLE_OFF -> scope.launch { executeManualToggle(false) }
            ACTION_REFRESH_SCAN -> {
                bleScanner.restartScan()
                shizukuController.refreshStatus()
                syncUiAndNotification()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(btAclReceiver) }
        tickJob?.cancel()
        bleScanner.stop()
        shizukuController.unregisterListeners()
        ServiceStateHolder.update { it.copy(serviceRunning = false) }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startAsForegroundSafe() {
        val notification = buildNotification(engine.snapshot(System.currentTimeMillis()))
        runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
            ServiceStateHolder.update { it.copy(serviceRunning = true) }
        }.onFailure { err ->
            ServiceStateHolder.update {
                it.copy(
                    serviceRunning = false,
                    lastError = "啟動前景服務失敗（請確認已授權藍牙權限）: ${err.message}"
                )
            }
        }
    }

    private fun observeFlows() {
        scope.launch {
            preferences.configFlow.collectLatest { cfg ->
                currentConfig = cfg
                val effects = engine.updateConfig(cfg, System.currentTimeMillis())
                handleEffects(effects)
                updateScannerMode()
                syncUiAndNotification()
            }
        }

        scope.launch {
            bleScanner.nearbyBeacons.collect { list ->
                ServiceStateHolder.update { it.copy(nearbyBeacons = list) }
            }
        }

        scope.launch {
            bleScanner.otherNearbyDevices.collect { list ->
                ServiceStateHolder.update { it.copy(otherNearbyDevices = list) }
            }
        }

        scope.launch {
            bleScanner.rawPacketCount.collect { count ->
                ServiceStateHolder.update { it.copy(rawPacketCount = count) }
            }
        }

        scope.launch {
            bleScanner.scanStatusText.collect { text ->
                ServiceStateHolder.update { it.copy(scanStatusText = text) }
            }
        }

        scope.launch {
            bleScanner.beacons.collect { beacon ->
                val cfg = currentConfig
                if (!cfg.enabled) return@collect
                if (!TeslaBleAdvertParser.matchesTarget(beacon, cfg.boundVehicleKey, cfg.onlyBoundVehicle)) {
                    return@collect
                }
                val isHotspotOn = stateDetector.isHotspotEnabled()
                val clients = if (engine.phase == AutomationPhase.TESLA_LOST_GRACE ||
                    engine.phase == AutomationPhase.WAITING_CLIENTS_EXIT
                ) {
                    clientMonitor.getConnectedClientCount(isHotspotOn)
                } else {
                    ServiceStateHolder.state.value.connectedWifiClients
                }
                val effects = engine.onTeslaBeacon(
                    rawRssiDbm = beacon.rssi,
                    nowMs = System.currentTimeMillis(),
                    actualHotspotOn = isHotspotOn,
                    connectedWifiClients = clients
                )
                handleEffects(effects)
                syncUiAndNotification(isHotspotOn, clients)
            }
        }
    }

    private fun startTickLoop() {
        tickJob?.cancel()
        tickJob = scope.launch {
            var loopCount = 0
            while (isActive) {
                val nowMs = System.currentTimeMillis()
                val isHotspotOn = stateDetector.isHotspotEnabled()
                val needClients = isHotspotOn && (
                    engine.phase == AutomationPhase.TESLA_LOST_GRACE ||
                        engine.phase == AutomationPhase.WAITING_CLIENTS_EXIT ||
                        loopCount % 4 == 0
                    )
                val clients = if (needClients) {
                    clientMonitor.getConnectedClientCount(isHotspotOn)
                } else if (!isHotspotOn) {
                    0
                } else {
                    ServiceStateHolder.state.value.connectedWifiClients
                }

                val effects = engine.onTick(
                    nowMs = nowMs,
                    actualHotspotOn = isHotspotOn,
                    connectedWifiClients = clients
                )
                handleEffects(effects)
                syncUiAndNotification(isHotspotOn, clients)

                loopCount++
                delay(TICK_INTERVAL_MS)
            }
        }
    }

    private suspend fun executeManualToggle(enable: Boolean) {
        val result = hotspotManager.setHotspotEnabled(
            enable = enable,
            preventControlCenterWhenScreenOn = currentConfig.preventControlCenterWhenScreenOn
        )
        val message = result.fold(
            onSuccess = { method ->
                showTopBanner(
                    title = if (enable) "基地台已開啟" else "基地台已關閉",
                    body = "手動測試完成（${method.label}）"
                )
                "手動測試${if (enable) "開啟" else "關閉"}基地台成功（${method.label}）"
            },
            onFailure = { err ->
                showTopBanner(
                    title = "無法${if (enable) "開啟" else "關閉"}基地台",
                    body = err.message ?: "請檢查 Shizuku 狀態"
                )
                "手動測試${if (enable) "開啟" else "關閉"}失敗：${err.message}"
            }
        )
        ServiceStateHolder.update {
            it.copy(lastError = result.exceptionOrNull()?.message)
        }
        preferences.appendLog(EventLogEntry(System.currentTimeMillis(), message))
        delay(500L)
        syncUiAndNotification()
    }

    private suspend fun handleEffects(effects: List<EngineEffect>) {
        for (effect in effects) {
            when (effect) {
                is EngineEffect.LogEvent -> {
                    preferences.appendLog(EventLogEntry(System.currentTimeMillis(), effect.message))
                }
                is EngineEffect.UpdateScanMode -> {
                    highFrequencyScan = effect.highFrequency
                    updateScannerMode()
                }
                is EngineEffect.RequestHotspotChange -> {
                    val result = hotspotManager.setHotspotEnabled(
                        enable = effect.enable,
                        preventControlCenterWhenScreenOn = currentConfig.preventControlCenterWhenScreenOn
                    )
                    result.onSuccess { method ->
                        ServiceStateHolder.update { it.copy(lastError = null) }
                        showTopBanner(
                            title = if (effect.enable) "基地台已開啟" else "基地台已關閉",
                            body = "${effect.reason}（${method.label}）"
                        )
                        preferences.appendLog(
                            EventLogEntry(
                                System.currentTimeMillis(),
                                "${effect.reason}（${method.label}）"
                            )
                        )
                    }.onFailure { err ->
                        ServiceStateHolder.update { it.copy(lastError = err.message) }
                        showTopBanner(
                            title = "自動${if (effect.enable) "開啟" else "關閉"}基地台失敗",
                            body = err.message ?: "請檢查 Shizuku 狀態"
                        )
                        preferences.appendLog(
                            EventLogEntry(
                                System.currentTimeMillis(),
                                "切換基地台失敗：${err.message}"
                            )
                        )
                    }
                }
            }
        }
    }

    private fun updateScannerMode() {
        if (!currentConfig.enabled && !discoveryActive) {
            bleScanner.stop()
            return
        }
        bleScanner.startOrUpdate(
            highFrequency = highFrequencyScan,
            discovery = discoveryActive,
            boundKey = currentConfig.boundVehicleKey,
            onlyBound = currentConfig.onlyBoundVehicle
        )
    }

    private fun syncUiAndNotification(
        knownHotspotOn: Boolean? = null,
        knownClients: Int? = null
    ) {
        val snap = engine.snapshot(System.currentTimeMillis())
        val shizuku = shizukuController.refreshStatus()
        val method = hotspotManager.currentPreferredMethod()
        val hotspotOn = knownHotspotOn ?: snap.actualHotspotOn
        val clients = knownClients ?: snap.connectedWifiClients

        ServiceStateHolder.update {
            it.copy(
                phase = snap.phase,
                managedByTesla = snap.managedByTesla,
                rawRssiDbm = snap.rawRssiDbm,
                smoothedRssiDbm = snap.smoothedRssiDbm,
                lastSeenAtMs = snap.lastSeenAtMs,
                countdownSeconds = snap.countdownSeconds,
                actualHotspotOn = hotspotOn,
                connectedWifiClients = clients,
                activeToggleMethod = method,
                shizukuStatus = shizuku
            )
        }

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(snap))
    }

    private fun createNotificationChannel() {
        val monitorChannel = NotificationChannel(
            CHANNEL_ID,
            "Auto Hotspot 監控狀態",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "顯示目前 Tesla BLE 感應狀態、基地台與連線裝置數"
            setShowBadge(false)
        }
        val alertChannel = NotificationChannel(
            ALERT_CHANNEL_ID,
            "Auto Hotspot 切換提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "基地台開啟／關閉時在頂部顯示靜音橫幅提醒（不展開控制中心）"
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(monitorChannel)
        nm.createNotificationChannel(alertChannel)
    }

    private fun showTopBanner(title: String, body: String) {
        runCatching {
            val openIntent = PendingIntent.getActivity(
                this,
                3,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle(title)
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setSound(null)
                .setVibrate(longArrayOf(0L))
                .setOnlyAlertOnce(false)
                .setAutoCancel(true)
                .setTimeoutAfter(3_200L)
                .setContentIntent(openIntent)
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(ALERT_NOTIFICATION_ID)
            nm.notify(ALERT_NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(snap: com.jacky.teslahotspot.domain.EngineSnapshot): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val rssiText = snap.smoothedRssiDbm?.let { "${it.toInt()} dBm" } ?: "未偵測"
        val countdownText = snap.countdownSeconds?.let { "（倒數 ${it}s）" }.orEmpty()
        val hotspotText = if (snap.actualHotspotOn) "熱點開・${snap.connectedWifiClients}台連線" else "熱點關"

        val contentText = "$hotspotText | Tesla: $rssiText$countdownText"

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("${snap.phase.label}")
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)

        if (snap.phase == AutomationPhase.PAUSED || snap.phase == AutomationPhase.SUPPRESSED_UNTIL_EXIT) {
            val resumePi = PendingIntent.getService(
                this,
                1,
                Intent(this, TeslaMonitorForegroundService::class.java).setAction(ACTION_RESUME),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, "恢復自動", resumePi)
        } else {
            val pausePi = PendingIntent.getService(
                this,
                2,
                Intent(this, TeslaMonitorForegroundService::class.java).setAction(ACTION_PAUSE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, "暫停監控", pausePi)
        }

        return builder.build()
    }

    companion object {
        const val CHANNEL_ID = "tesla_hotspot_monitor"
        const val ALERT_CHANNEL_ID = "tesla_hotspot_alert"
        const val NOTIFICATION_ID = 1001
        const val ALERT_NOTIFICATION_ID = 1002

        const val ACTION_PAUSE = "com.jacky.teslahotspot.ACTION_PAUSE"
        const val ACTION_RESUME = "com.jacky.teslahotspot.ACTION_RESUME"
        const val ACTION_DISCOVERY_ON = "com.jacky.teslahotspot.ACTION_DISCOVERY_ON"
        const val ACTION_DISCOVERY_OFF = "com.jacky.teslahotspot.ACTION_DISCOVERY_OFF"
        const val ACTION_MANUAL_TOGGLE_ON = "com.jacky.teslahotspot.ACTION_MANUAL_TOGGLE_ON"
        const val ACTION_MANUAL_TOGGLE_OFF = "com.jacky.teslahotspot.ACTION_MANUAL_TOGGLE_OFF"
        const val ACTION_REFRESH_SCAN = "com.jacky.teslahotspot.ACTION_REFRESH_SCAN"

        private const val TICK_INTERVAL_MS = 2_500L

        fun sendAction(context: Context, action: String) {
            val intent = Intent(context, TeslaMonitorForegroundService::class.java).setAction(action)
            runCatching {
                context.startForegroundService(intent)
            }
        }
    }
}
