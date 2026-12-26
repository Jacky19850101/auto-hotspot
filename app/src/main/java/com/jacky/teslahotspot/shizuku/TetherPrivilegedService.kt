package com.jacky.teslahotspot.shizuku

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import androidx.annotation.Keep
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

@Keep
class TetherPrivilegedService : ITetherPrivilegedService.Stub {

    private var sysContext: Context? = null
    private var tetheringManager: Any? = null
    private var eventCallbackProxy: Any? = null
    private val callbackRegistered = AtomicBoolean(false)

    @Volatile
    private var wifiApActive: Boolean = false

    @Volatile
    private var connectedWifiClients: Int = 0

    @Volatile
    private var lastDiagnostic: String = "尚未初始化"

    private val directExecutor = Executor { it.run() }

    @Keep
    constructor() {
        initialize(null)
    }

    @Keep
    constructor(context: Context) {
        initialize(context)
    }

    private fun initialize(providedContext: Context?) {
        runCatching {
            HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/net/",
                "Landroid/app/",
                "Landroid/net/wifi/"
            )
        }
        sysContext = providedContext ?: resolveSystemContext()
        val ctx = sysContext ?: run {
            lastDiagnostic = "無法取得 System Context"
            return
        }
        tetheringManager = runCatching {
            ctx.getSystemService("tethering")
        }.getOrNull()
        registerEventCallback()
        lastDiagnostic = if (tetheringManager != null) {
            "Shizuku TetheringManager 已就緒"
        } else {
            "找不到 TetheringManager，將嘗試 ConnectivityManager"
        }
    }

    private fun resolveSystemContext(): Context? {
        return runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val current = activityThreadClass.getMethod("currentActivityThread").invoke(null)
                ?: activityThreadClass.getMethod("systemMain").invoke(null)
            activityThreadClass.getMethod("getSystemContext").invoke(current) as? Context
        }.getOrNull()
    }

    private fun registerEventCallback() {
        val tm = tetheringManager ?: return
        if (!callbackRegistered.compareAndSet(false, true)) return

        runCatching {
            val callbackInterface = Class.forName("android.net.TetheringManager\$TetheringEventCallback")
            val proxy = Proxy.newProxyInstance(
                callbackInterface.classLoader,
                arrayOf(callbackInterface)
            ) { self, method, args ->
                when (method.name) {
                    "equals" -> self === args?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(self)
                    "toString" -> "TetherEventProxy@${Integer.toHexString(System.identityHashCode(self))}"
                    "onClientsChanged" -> {
                        val clients = args?.getOrNull(0) as? Collection<*>
                        var wifiCount = 0
                        clients?.forEach { client ->
                            if (client != null) {
                                val type = runCatching {
                                    client.javaClass.getMethod("getTetheringType").invoke(client) as? Int
                                }.getOrNull()
                                // TETHERING_WIFI == 0
                                if (type == TETHERING_WIFI) {
                                    wifiCount++
                                }
                            }
                        }
                        connectedWifiClients = wifiCount
                        null
                    }
                    "onTetheredInterfacesChanged" -> {
                        val raw = args?.getOrNull(0)
                        val names = when (raw) {
                            is List<*> -> raw.mapNotNull { it as? String }
                            is Collection<*> -> raw.mapNotNull { it as? String }
                            else -> emptyList()
                        }
                        wifiApActive = names.any { isSoftApInterfaceName(it) }
                        if (!wifiApActive) {
                            connectedWifiClients = 0
                        }
                        null
                    }
                    else -> defaultReturnValue(method.returnType)
                }
            }
            eventCallbackProxy = proxy
            val regMethod = tm.javaClass.methods.firstOrNull {
                it.name == "registerTetheringEventCallback" && it.parameterTypes.size == 2
            }
            regMethod?.invoke(tm, directExecutor, proxy)
        }.onFailure { err ->
            callbackRegistered.set(false)
            lastDiagnostic = "註冊 TetheringEventCallback 失敗: ${err.message}"
        }
    }

    override fun startWifiTethering(): Boolean {
        val tm = tetheringManager
        if (tm != null) {
            val started = startViaTetheringManager(tm)
            if (started) {
                wifiApActive = true
                return true
            }
        }
        val legacy = startViaConnectivityManager()
        if (legacy) {
            wifiApActive = true
        }
        return legacy
    }

    private fun startViaTetheringManager(tm: Any): Boolean {
        val latch = CountDownLatch(1)
        val resultRef = AtomicBoolean(false)
        val errorRef = AtomicReference<String?>(null)

        return runCatching {
            val reqBuilderClass = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
            val builder = reqBuilderClass.getConstructor(Int::class.javaPrimitiveType)
                .newInstance(TETHERING_WIFI)
            val request = reqBuilderClass.getMethod("build").invoke(builder)

            val callbackClass = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
            val callbackProxy = Proxy.newProxyInstance(
                callbackClass.classLoader,
                arrayOf(callbackClass)
            ) { self, method, args ->
                when (method.name) {
                    "equals" -> self === args?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(self)
                    "toString" -> "StartTetherProxy@${Integer.toHexString(System.identityHashCode(self))}"
                    "onTetheringStarted" -> {
                        resultRef.set(true)
                        latch.countDown()
                        null
                    }
                    "onTetheringFailed" -> {
                        val code = args?.getOrNull(0)
                        errorRef.set("TetheringFailed($code)")
                        latch.countDown()
                        null
                    }
                    else -> defaultReturnValue(method.returnType)
                }
            }

            // Signature A (Android 11-16): startTethering(TetheringRequest, Executor, StartTetheringCallback)
            val methodReq = tm.javaClass.methods.firstOrNull {
                it.name == "startTethering" &&
                    it.parameterTypes.size == 3 &&
                    it.parameterTypes[0].name.contains("TetheringRequest")
            }
            if (methodReq != null) {
                methodReq.invoke(tm, request, directExecutor, callbackProxy)
            } else {
                // Signature B: startTethering(int, Executor, StartTetheringCallback)
                val methodInt = tm.javaClass.methods.firstOrNull {
                    it.name == "startTethering" &&
                        it.parameterTypes.size == 3 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType
                } ?: error("找不到 startTethering 方法")
                methodInt.invoke(tm, TETHERING_WIFI, directExecutor, callbackProxy)
            }

            val completed = latch.await(5, TimeUnit.SECONDS)
            lastDiagnostic = when {
                resultRef.get() -> "TetheringManager 開啟成功"
                errorRef.get() != null -> "TetheringManager 開啟失敗: ${errorRef.get()}"
                !completed -> "TetheringManager 開啟逾時（請確認裝置狀態）"
                else -> "未知狀態"
            }
            resultRef.get()
        }.getOrElse { err ->
            lastDiagnostic = "startTethering 例外: ${err.cause?.message ?: err.message}"
            false
        }
    }

    private fun startViaConnectivityManager(): Boolean {
        val ctx = sysContext ?: return false
        return runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val method = cm.javaClass.methods.firstOrNull {
                it.name == "startTethering" && it.parameterTypes.size == 3
            } ?: return false
            method.invoke(cm, TETHERING_WIFI, false, null)
            lastDiagnostic = "已透過 ConnectivityManager 發送開啟請求"
            true
        }.getOrElse { err ->
            lastDiagnostic = "ConnectivityManager 開啟失敗: ${err.cause?.message ?: err.message}"
            false
        }
    }

    override fun stopWifiTethering(): Boolean {
        val tm = tetheringManager
        if (tm != null) {
            val stopped = runCatching {
                val method = tm.javaClass.methods.firstOrNull {
                    it.name == "stopTethering" && it.parameterTypes.size == 1
                } ?: error("找不到 stopTethering 方法")
                method.invoke(tm, TETHERING_WIFI)
                wifiApActive = false
                connectedWifiClients = 0
                lastDiagnostic = "TetheringManager 關閉成功"
                true
            }.getOrElse { err ->
                lastDiagnostic = "stopTethering 例外: ${err.cause?.message ?: err.message}"
                false
            }
            if (stopped) return true
        }

        val ctx = sysContext ?: return false
        return runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val method = cm.javaClass.methods.firstOrNull {
                it.name == "stopTethering" && it.parameterTypes.size == 1
            } ?: return false
            method.invoke(cm, TETHERING_WIFI)
            wifiApActive = false
            connectedWifiClients = 0
            lastDiagnostic = "ConnectivityManager 關閉成功"
            true
        }.getOrElse { err ->
            lastDiagnostic = "ConnectivityManager 關閉失敗: ${err.cause?.message ?: err.message}"
            false
        }
    }

    override fun isWifiTetheringActive(): Boolean {
        val apStateOn = runCatching {
            val wm = sysContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val m = wm?.javaClass?.getMethod("getWifiApState")
            (m?.invoke(wm) as? Int) == WIFI_AP_STATE_ENABLED
        }.getOrDefault(false)
        return apStateOn || wifiApActive
    }

    override fun getConnectedWifiClientCount(): Int {
        if (!isWifiTetheringActive()) return 0
        return connectedWifiClients
    }

    override fun getDiagnostics(): String {
        val active = isWifiTetheringActive()
        val clients = getConnectedWifiClientCount()
        return "$lastDiagnostic（熱點${if (active) "開・${clients}台" else "關"}）"
    }

    override fun destroy() {
        runCatching {
            val tm = tetheringManager
            val cb = eventCallbackProxy
            if (tm != null && cb != null) {
                tm.javaClass.methods.firstOrNull {
                    it.name == "unregisterTetheringEventCallback" && it.parameterTypes.size == 1
                }?.invoke(tm, cb)
            }
        }
        exitProcess(0)
    }

    private fun defaultReturnValue(returnType: Class<*>): Any? {
        return when (returnType) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            Float::class.javaPrimitiveType -> 0f
            Double::class.javaPrimitiveType -> 0.0
            Short::class.javaPrimitiveType -> 0.toShort()
            Byte::class.javaPrimitiveType -> 0.toByte()
            Char::class.javaPrimitiveType -> '\u0000'
            else -> null
        }
    }

    companion object {
        private const val TETHERING_WIFI = 0
        private const val WIFI_AP_STATE_ENABLED = 13

        private fun isSoftApInterfaceName(name: String): Boolean {
            val lower = name.lowercase()
            return lower.startsWith("ap") ||
                lower.startsWith("swlan") ||
                lower.startsWith("softap") ||
                lower == "wlan1" ||
                lower == "wlan2"
        }
    }
}
