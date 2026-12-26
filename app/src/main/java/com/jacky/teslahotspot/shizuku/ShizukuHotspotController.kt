package com.jacky.teslahotspot.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.jacky.teslahotspot.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

data class ShizukuStatus(
    val installed: Boolean = false,
    val running: Boolean = false,
    val permissionGranted: Boolean = false,
    val serviceBound: Boolean = false,
    val diagnostics: String = "未啟動"
)

class ShizukuHotspotController(private val context: Context) {

    private val _status = MutableStateFlow(ShizukuStatus())
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val bindMutex = Mutex()

    @Volatile
    private var service: ITetherPrivilegedService? = null

    @Volatile
    private var bindDeferred: CompletableDeferred<ITetherPrivilegedService?>? = null

    @Volatile
    private var lastBindError: String? = null

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context, TetherPrivilegedService::class.java)
        )
            .daemon(false)
            .processNameSuffix("tether_priv")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val iface = binder?.let { ITetherPrivilegedService.Stub.asInterface(it) }
            service = iface
            bindDeferred?.complete(iface)
            bindDeferred = null
            refreshStatus()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bindDeferred?.complete(null)
            bindDeferred = null
            refreshStatus()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        service = null
        refreshStatus()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == REQUEST_CODE_SHIZUKU) {
            refreshStatus()
        }
    }

    fun registerListeners() {
        runCatching { Shizuku.addBinderReceivedListenerSticky(binderReceivedListener) }
        runCatching { Shizuku.addBinderDeadListener(binderDeadListener) }
        runCatching { Shizuku.addRequestPermissionResultListener(permissionResultListener) }
        refreshStatus()
    }

    fun unregisterListeners() {
        runCatching { Shizuku.removeBinderReceivedListener(binderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(binderDeadListener) }
        runCatching { Shizuku.removeRequestPermissionResultListener(permissionResultListener) }
        runCatching {
            if (service != null) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            }
        }
        service = null
    }

    fun isShizukuInstalled(): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        }.getOrDefault(false)
    }

    fun refreshStatus(): ShizukuStatus {
        val installed = isShizukuInstalled()
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = running && runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val svc = service
        val diag = when {
            !installed -> "尚未安裝 Shizuku（可先使用無障礙備援）"
            !running -> "Shizuku 未啟動（無法靜默切換）"
            !granted -> "Shizuku 已啟動，請授權本 App"
            svc != null -> runCatching { svc.diagnostics }.getOrDefault("Shizuku 連線中")
            !lastBindError.isNullOrBlank() -> "Shizuku 綁定異常：$lastBindError"
            else -> "已授權 Shizuku，等待服務綁定"
        }
        val state = ShizukuStatus(
            installed = installed,
            running = running,
            permissionGranted = granted,
            serviceBound = svc != null,
            diagnostics = diag
        )
        _status.value = state
        return state
    }

    fun requestPermission() {
        runCatching {
            if (Shizuku.pingBinder() &&
                !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED
            ) {
                Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
            }
        }
    }

    suspend fun ensureBound(): ITetherPrivilegedService? = bindMutex.withLock {
        val current = refreshStatus()
        if (!current.running || !current.permissionGranted) return@withLock null

        service?.let { existing ->
            if (existing.asBinder().isBinderAlive) return@withLock existing
            service = null
        }

        val deferred = CompletableDeferred<ITetherPrivilegedService?>()
        bindDeferred = deferred
        val bindResult = runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }

        if (bindResult.isFailure) {
            bindDeferred = null
            lastBindError = bindResult.exceptionOrNull()?.message ?: "bindUserService 失敗"
            return@withLock null
        }

        val bound = withTimeoutOrNull(5_000L) { deferred.await() }
        if (bound == null) {
            if (bindDeferred === deferred) bindDeferred = null
            lastBindError = "服務綁定逾時"
        } else {
            lastBindError = null
        }
        return@withLock bound
    }

    suspend fun setHotspotEnabled(enable: Boolean): Result<Boolean> {
        val svc = ensureBound() ?: return Result.failure(
            IllegalStateException(lastBindError ?: "Shizuku 服務未連線或未授權")
        )
        return runCatching {
            if (enable) svc.startWifiTethering() else svc.stopWifiTethering()
        }.also { refreshStatus() }
    }

    suspend fun isHotspotActive(): Boolean? {
        val svc = ensureBound() ?: return null
        return runCatching { svc.isWifiTetheringActive }.getOrNull()
    }

    suspend fun getConnectedWifiClientCount(): Int? {
        val svc = ensureBound() ?: return null
        return runCatching { svc.connectedWifiClientCount }.getOrNull()
    }

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val REQUEST_CODE_SHIZUKU = 7011
    }
}
