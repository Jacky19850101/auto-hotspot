package com.jacky.teslahotspot.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.jacky.teslahotspot.domain.AutomationConfig
import com.jacky.teslahotspot.domain.EventLogEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.teslaDataStore by preferencesDataStore(name = "tesla_hotspot_prefs")

class AppPreferencesRepository(private val context: Context) {

    val configFlow: Flow<AutomationConfig> = context.teslaDataStore.data.map { prefs ->
        AutomationConfig(
            enabled = prefs[KEY_ENABLED] ?: true,
            boundVehicleKey = prefs[KEY_BOUND_VEHICLE_KEY],
            boundVehicleName = prefs[KEY_BOUND_VEHICLE_NAME],
            onlyBoundVehicle = prefs[KEY_ONLY_BOUND_VEHICLE] ?: false,
            enterRssiDbm = prefs[KEY_ENTER_RSSI_DBM] ?: -78,
            hysteresisDb = 8,
            packetTimeoutSeconds = 12,
            leaveGraceSeconds = prefs[KEY_LEAVE_GRACE_SECONDS] ?: 45,
            autoCloseAfterClientsDisconnect = prefs[KEY_AUTO_CLOSE_AFTER_CLIENTS] ?: true,
            clientDisconnectGraceSeconds = prefs[KEY_CLIENT_GRACE_SECONDS] ?: 60,
            suppressionResetSeconds = 120,
            preventControlCenterWhenScreenOn = prefs[KEY_PREVENT_CONTROL_CENTER_SCREEN_ON] ?: true
        )
    }

    val logsFlow: Flow<List<EventLogEntry>> = context.teslaDataStore.data.map { prefs ->
        val raw = prefs[KEY_EVENT_LOGS].orEmpty()
        if (raw.isBlank()) {
            emptyList()
        } else {
            raw.lines().mapNotNull { line ->
                val idx = line.indexOf('|')
                if (idx <= 0) null
                else {
                    val ts = line.substring(0, idx).toLongOrNull() ?: return@mapNotNull null
                    EventLogEntry(ts, line.substring(idx + 1))
                }
            }
        }
    }

    suspend fun setEnabled(enabled: Boolean) {
        context.teslaDataStore.edit { it[KEY_ENABLED] = enabled }
    }

    suspend fun bindVehicle(vehicleKey: String, displayName: String) {
        context.teslaDataStore.edit {
            it[KEY_BOUND_VEHICLE_KEY] = vehicleKey
            it[KEY_BOUND_VEHICLE_NAME] = displayName
            it[KEY_ONLY_BOUND_VEHICLE] = true
        }
    }

    suspend fun clearBoundVehicle() {
        context.teslaDataStore.edit {
            it.remove(KEY_BOUND_VEHICLE_KEY)
            it.remove(KEY_BOUND_VEHICLE_NAME)
            it[KEY_ONLY_BOUND_VEHICLE] = false
        }
    }

    suspend fun setOnlyBoundVehicle(onlyBound: Boolean) {
        context.teslaDataStore.edit { it[KEY_ONLY_BOUND_VEHICLE] = onlyBound }
    }

    suspend fun setEnterRssiDbm(rssi: Int) {
        context.teslaDataStore.edit { it[KEY_ENTER_RSSI_DBM] = rssi.coerceIn(-95, -55) }
    }

    suspend fun setLeaveGraceSeconds(seconds: Int) {
        context.teslaDataStore.edit { it[KEY_LEAVE_GRACE_SECONDS] = seconds.coerceIn(15, 180) }
    }

    suspend fun setAutoCloseAfterClientsDisconnect(enabled: Boolean) {
        context.teslaDataStore.edit { it[KEY_AUTO_CLOSE_AFTER_CLIENTS] = enabled }
    }

    suspend fun setClientDisconnectGraceSeconds(seconds: Int) {
        context.teslaDataStore.edit { it[KEY_CLIENT_GRACE_SECONDS] = seconds.coerceIn(15, 300) }
    }

    suspend fun setPreventControlCenterWhenScreenOn(prevent: Boolean) {
        context.teslaDataStore.edit { it[KEY_PREVENT_CONTROL_CENTER_SCREEN_ON] = prevent }
    }

    suspend fun appendLog(entry: EventLogEntry) {
        context.teslaDataStore.edit { prefs ->
            val current = prefs[KEY_EVENT_LOGS].orEmpty()
                .lines()
                .filter { it.isNotBlank() }
            val safeMessage = entry.message.replace('\n', ' ')
            val updated = (listOf("${entry.timestampMs}|$safeMessage") + current)
                .take(MAX_LOGS)
            prefs[KEY_EVENT_LOGS] = updated.joinToString("\n")
        }
    }

    suspend fun clearLogs() {
        context.teslaDataStore.edit { it.remove(KEY_EVENT_LOGS) }
    }

    companion object {
        private val KEY_ENABLED = booleanPreferencesKey("monitoring_enabled")
        private val KEY_BOUND_VEHICLE_KEY = stringPreferencesKey("bound_vehicle_key")
        private val KEY_BOUND_VEHICLE_NAME = stringPreferencesKey("bound_vehicle_name")
        private val KEY_ONLY_BOUND_VEHICLE = booleanPreferencesKey("only_bound_vehicle")
        private val KEY_ENTER_RSSI_DBM = intPreferencesKey("enter_rssi_dbm")
        private val KEY_LEAVE_GRACE_SECONDS = intPreferencesKey("leave_grace_seconds")
        private val KEY_AUTO_CLOSE_AFTER_CLIENTS = booleanPreferencesKey("auto_close_after_clients")
        private val KEY_CLIENT_GRACE_SECONDS = intPreferencesKey("client_disconnect_grace_seconds")
        private val KEY_PREVENT_CONTROL_CENTER_SCREEN_ON = booleanPreferencesKey("prevent_control_center_screen_on")
        private val KEY_EVENT_LOGS = stringPreferencesKey("event_logs")
        private const val MAX_LOGS = 30
    }
}
