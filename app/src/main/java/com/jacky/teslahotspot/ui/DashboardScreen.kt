package com.jacky.teslahotspot.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.BluetoothSearching
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.jacky.teslahotspot.BuildConfig
import com.jacky.teslahotspot.domain.AutomationPhase
import com.jacky.teslahotspot.domain.EventLogEntry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    viewModel: MainViewModel,
    onRequestPermissions: () -> Unit
) {
    val context = LocalContext.current
    val config by viewModel.config.collectAsState()
    val live by viewModel.liveState.collectAsState()
    val logs by viewModel.logs.collectAsState()
    val accessibilityOk by viewModel.accessibilityConnected.collectAsState()
    val permState by viewModel.permissionState.collectAsState()

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var showScannerDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Auto Hotspot", fontWeight = FontWeight.Bold) },
                actions = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(end = 12.dp)
                    ) {
                        Text(
                            text = if (config.enabled) "啟用中" else "已暫停",
                            style = MaterialTheme.typography.labelMedium
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = config.enabled,
                            onCheckedChange = { viewModel.setMonitoringEnabled(it) }
                        )
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                StatusCard(
                    phase = live.phase,
                    rssi = live.smoothedRssiDbm?.roundToInt(),
                    hotspotOn = live.actualHotspotOn,
                    clients = live.connectedWifiClients,
                    countdown = live.countdownSeconds,
                    engineLabel = live.activeToggleMethod.label,
                    managedByTesla = live.managedByTesla,
                    lastError = live.lastError,
                    onResumeAuto = { viewModel.resumeAuto() },
                    onTestOn = { viewModel.testToggleHotspot(true) },
                    onTestOff = { viewModel.testToggleHotspot(false) }
                )
            }

            item {
                VehicleAndDistanceCard(
                    boundName = config.boundVehicleName,
                    onlyBound = config.onlyBoundVehicle,
                    enterRssi = config.enterRssiDbm,
                    exitRssi = config.exitRssiDbm,
                    currentRssi = live.smoothedRssiDbm?.roundToInt(),
                    leaveGraceSeconds = config.leaveGraceSeconds,
                    autoCloseAfterClients = config.autoCloseAfterClientsDisconnect,
                    clientGraceSeconds = config.clientDisconnectGraceSeconds,
                    onOpenScanner = {
                        viewModel.setDiscoveryMode(true)
                        showScannerDialog = true
                    },
                    onClearBinding = { viewModel.clearBoundVehicle() },
                    onToggleOnlyBound = { viewModel.setOnlyBoundVehicle(it) },
                    onEnterRssiChange = { viewModel.setEnterRssiDbm(it) },
                    onLeaveGraceChange = { viewModel.setLeaveGraceSeconds(it) },
                    onToggleAutoCloseAfterClients = { viewModel.setAutoCloseAfterClientsDisconnect(it) },
                    onClientGraceChange = { viewModel.setClientGraceSeconds(it) }
                )
            }

            item {
                HyperOsSetupCard(
                    btOk = permState.btOk,
                    notifOk = permState.notifOk,
                    shizukuStatus = live.shizukuStatus,
                    accessibilityOk = accessibilityOk,
                    batteryOk = permState.batteryOk,
                    preventControlCenterWhenScreenOn = config.preventControlCenterWhenScreenOn,
                    onTogglePreventControlCenter = { viewModel.setPreventControlCenterWhenScreenOn(it) },
                    onRequestPerms = onRequestPermissions,
                    onRequestShizuku = { viewModel.requestShizukuPermission() },
                    onOpenAccessibility = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    },
                    onOpenBattery = {
                        runCatching {
                            val intent = Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:${context.packageName}")
                            )
                            context.startActivity(intent)
                        }.onFailure {
                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    }
                )
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "近期自動化紀錄",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (logs.isNotEmpty()) {
                        TextButton(onClick = { viewModel.clearLogs() }) {
                            Text("清除")
                        }
                    }
                }
            }

            if (logs.isEmpty()) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "尚無觸發紀錄。靠近 Tesla 或點擊「立即測試」即可看到執行狀態。",
                            modifier = Modifier.padding(16.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                items(logs) { entry ->
                    LogEntryRow(entry)
                }
            }

            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "Auto Hotspot v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = "Unofficial EV Auto Hotspot Utility",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        textAlign = TextAlign.Center
                    )
                }
            }

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }

    if (showScannerDialog) {
        AlertDialog(
            onDismissRequest = {
                viewModel.setDiscoveryMode(false)
                showScannerDialog = false
            },
            title = { Text("掃描附近的 Tesla BLE") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "${live.scanStatusText}（已收到 ${live.rawPacketCount} 筆 BLE 封包）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "提示：若 Tesla App 正連著手機鑰匙，車子可能會停止廣播；系統也會同時檢查已連線的 BLE GATT 與已配對藍牙。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Text(
                        text = "自動識別的 Tesla 信標",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (live.nearbyBeacons.isEmpty()) {
                        Text(
                            text = "尚未收到符合 Tesla 特徵的信標（請確認藍牙與車子已喚醒，或從下方清單手動選擇）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    } else {
                        live.nearbyBeacons.forEach { beacon ->
                            BeaconPickerRow(beacon = beacon) {
                                viewModel.bindVehicle(beacon)
                                viewModel.setDiscoveryMode(false)
                                showScannerDialog = false
                            }
                        }
                    }

                    if (live.otherNearbyDevices.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        Text(
                            text = "其他附近 / 已配對藍牙裝置（手動選擇）",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        live.otherNearbyDevices.forEach { device ->
                            BeaconPickerRow(beacon = device) {
                                viewModel.bindVehicle(device)
                                viewModel.setDiscoveryMode(false)
                                showScannerDialog = false
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setDiscoveryMode(false)
                    showScannerDialog = false
                }) {
                    Text("關閉")
                }
            }
        )
    }
}

@Composable
private fun BeaconPickerRow(
    beacon: com.jacky.teslahotspot.ble.DetectedTeslaBeacon,
    onBind: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(beacon.displayName, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                Text(
                    "${rssiToShortLabel(beacon.rssi)} ・ ${beacon.matchReason}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    beacon.macAddress,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Button(onClick = onBind) {
                Text("綁定")
            }
        }
    }
}

@Composable
private fun StatusCard(
    phase: AutomationPhase,
    rssi: Int?,
    hotspotOn: Boolean,
    clients: Int,
    countdown: Int?,
    engineLabel: String,
    managedByTesla: Boolean,
    lastError: String?,
    onResumeAuto: () -> Unit,
    onTestOn: () -> Unit,
    onTestOff: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.WifiTethering,
                    contentDescription = null,
                    tint = if (hotspotOn) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(phase.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        text = buildString {
                            append("基地台：${if (hotspotOn) "開啟" else "關閉"}")
                            append(" ｜ 連線裝置：$clients 台")
                            if (countdown != null) append(" ｜ 倒數 ${countdown}s")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "距離訊號：${rssi?.let { rssiToShortLabel(it) } ?: "未感應到車輛"}",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text("引擎：$engineLabel", style = MaterialTheme.typography.bodySmall)
            }

            if (managedByTesla) {
                Text(
                    "目前工作階段：由 Tesla 觸發（離開且無裝置連線後將自動關閉）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }

            if (!lastError.isNullOrBlank()) {
                Text(
                    text = "提示：$lastError",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(onClick = onTestOn, modifier = Modifier.weight(1f)) {
                    Text("測試開啟")
                }
                OutlinedButton(onClick = onTestOff, modifier = Modifier.weight(1f)) {
                    Text("測試關閉")
                }
                if (phase == AutomationPhase.SUPPRESSED_UNTIL_EXIT) {
                    Button(onClick = onResumeAuto, modifier = Modifier.weight(1f)) {
                        Text("恢復自動")
                    }
                }
            }
        }
    }
}

@Composable
private fun VehicleAndDistanceCard(
    boundName: String?,
    onlyBound: Boolean,
    enterRssi: Int,
    exitRssi: Int,
    currentRssi: Int?,
    leaveGraceSeconds: Int,
    autoCloseAfterClients: Boolean,
    clientGraceSeconds: Int,
    onOpenScanner: () -> Unit,
    onClearBinding: () -> Unit,
    onToggleOnlyBound: (Boolean) -> Unit,
    onEnterRssiChange: (Int) -> Unit,
    onLeaveGraceChange: (Int) -> Unit,
    onToggleAutoCloseAfterClients: (Boolean) -> Unit,
    onClientGraceChange: (Int) -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.DirectionsCar, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("我的 Tesla 與距離門檻", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }

            Text(
                text = if (boundName != null) "已綁定：$boundName" else "尚未綁定專屬車身（目前預設感應所有 Tesla BLE）",
                style = MaterialTheme.typography.bodyMedium
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onOpenScanner) {
                    Icon(Icons.AutoMirrored.Filled.BluetoothSearching, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("掃描並綁定")
                }
                if (boundName != null) {
                    OutlinedButton(onClick = onClearBinding) {
                        Text("解除綁定")
                    }
                }
            }

            if (boundName != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("僅觸發已綁定的這台車", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = onlyBound, onCheckedChange = onToggleOnlyBound)
                }
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "觸發開啟距離：${rssiToDistanceDescription(enterRssi)}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "訊號門檻：$enterRssi dBm（離場 < $exitRssi dBm）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (currentRssi != null) {
                    TextButton(onClick = { onEnterRssiChange(currentRssi) }) {
                        Text("套用目前", maxLines = 1)
                    }
                }
            }
            Slider(
                value = enterRssi.toFloat(),
                onValueChange = { onEnterRssiChange(it.roundToInt()) },
                valueRange = -95f..-55f
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "← 較遠（早點開）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "靠近車邊才開 →",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text("離開 Tesla 緩衝時間：$leaveGraceSeconds 秒", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = leaveGraceSeconds.toFloat(),
                onValueChange = { onLeaveGraceChange(it.roundToInt()) },
                valueRange = 15f..120f
            )

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("其他裝置離線後自動關閉", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = if (autoCloseAfterClients) {
                            "離開車輛時若仍有裝置連線會保留，等全部離線滿 $clientGraceSeconds 秒後補關"
                        } else {
                            "離開車輛時若仍有裝置連線則保留熱點，後續改由手動關閉"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = autoCloseAfterClients,
                    onCheckedChange = onToggleAutoCloseAfterClients
                )
            }

            if (autoCloseAfterClients) {
                Text("其他裝置斷線後補關：$clientGraceSeconds 秒", style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = clientGraceSeconds.toFloat(),
                    onValueChange = { onClientGraceChange(it.roundToInt()) },
                    valueRange = 15f..180f
                )
            }
        }
    }
}

@Composable
private fun HyperOsSetupCard(
    btOk: Boolean,
    notifOk: Boolean,
    shizukuStatus: com.jacky.teslahotspot.shizuku.ShizukuStatus,
    accessibilityOk: Boolean,
    batteryOk: Boolean,
    preventControlCenterWhenScreenOn: Boolean,
    onTogglePreventControlCenter: (Boolean) -> Unit,
    onRequestPerms: () -> Unit,
    onRequestShizuku: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenBattery: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("HyperOS 3 權限與環境健檢", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

            ChecklistRow(
                title = "藍牙／附近裝置權限",
                detail = if (btOk) "已授權" else "需要「附近裝置」權限才能掃描 Tesla BLE",
                ok = btOk,
                actionText = "授權",
                onAction = onRequestPerms
            )
            ChecklistRow(
                title = "通知權限",
                detail = if (notifOk) "已授權" else "需要通知權限以顯示常駐監控狀態",
                ok = notifOk,
                actionText = "授權",
                onAction = onRequestPerms
            )
            ChecklistRow(
                title = "Shizuku 靜默主引擎（推薦）",
                detail = shizukuStatus.diagnostics,
                ok = shizukuStatus.running && shizukuStatus.permissionGranted,
                actionText = if (shizukuStatus.running && !shizukuStatus.permissionGranted) "授權" else "刷新",
                onAction = onRequestShizuku
            )
            ChecklistRow(
                title = "無障礙備援引擎",
                detail = if (accessibilityOk) {
                    "已啟用（僅於螢幕關閉或允許備援時接手展開控制中心）"
                } else {
                    "尚未開啟，建議啟用作為鎖屏狀態雙保險"
                },
                ok = accessibilityOk,
                actionText = "前往設定",
                onAction = onOpenAccessibility
            )
            ChecklistRow(
                title = "電池省電「無限制」",
                detail = if (batteryOk) "已加入白名單" else "避免 HyperOS 在口袋鎖屏時殺掉監控服務",
                ok = batteryOk,
                actionText = "設定",
                onAction = onOpenBattery
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "螢幕亮起時禁止展開控制中心",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = if (preventControlCenterWhenScreenOn) {
                            "僅用 Shizuku 靜默切換＋頂部橫幅通知；Shizuku 未啟動時只發通知提示，不下拉控制中心"
                        } else {
                            "Shizuku 未啟動或失敗時，允許由無障礙服務展開控制中心切換"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = preventControlCenterWhenScreenOn,
                    onCheckedChange = onTogglePreventControlCenter
                )
            }
        }
    }
}

@Composable
private fun ChecklistRow(
    title: String,
    detail: String,
    ok: Boolean,
    actionText: String,
    onAction: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Icon(
            imageVector = if (ok) Icons.Default.CheckCircle else Icons.Default.ErrorOutline,
            contentDescription = null,
            tint = if (ok) Color(0xFF10B981) else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!ok) {
            TextButton(onClick = onAction) {
                Text(actionText)
            }
        }
    }
}

@Composable
private fun LogEntryRow(entry: EventLogEntry) {
    val formatter = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val timeText = formatter.format(Date(entry.timestampMs))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = timeText,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = entry.message,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f)
        )
    }
}

private fun rssiToShortLabel(rssi: Int): String {
    return when {
        rssi >= -60 -> "極強・車內/貼近"
        rssi >= -69 -> "強・約 2～5 公尺"
        rssi >= -77 -> "適中・約 5～8 公尺"
        rssi >= -85 -> "偏弱・約 8～12 公尺"
        else -> "很弱・12 公尺以上"
    }
}

private fun rssiToDistanceDescription(rssi: Int): String {
    return when {
        rssi >= -60 -> "貼近車邊／車內（約 1～2 公尺）"
        rssi >= -69 -> "很近（約 2～5 公尺）"
        rssi >= -77 -> "適中（約 5～8 公尺，推薦）"
        rssi >= -85 -> "較遠（約 8～12 公尺）"
        else -> "非常遠（約 12 公尺以上）"
    }
}
