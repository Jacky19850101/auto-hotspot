package com.jacky.teslahotspot.shizuku

import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.IBinder
import androidx.annotation.Keep
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

@Keep
class TetherPrivilegedService : ITetherPrivilegedService.Stub {

    private var sysContext: Context? = null
    private var shellContext: Context? = null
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
                "Landroid/os/",
                "Landroid/net/wifi/"
            )
        }
        val baseCtx = providedContext ?: resolveSystemContext()
        sysContext = baseCtx
        if (baseCtx == null) {
            lastDiagnostic = "無法取得 System Context"
            return
        }

        val wrappedShellCtx = createShellCallerContext(baseCtx)
        shellContext = wrappedShellCtx

        // Prefer constructing TetheringManager directly with the com.android.shell caller context
        // so mContext.getOpPackageName() matches Shizuku's uid=2000 (com.android.shell).
        tetheringManager = createTetheringManager(wrappedShellCtx)
            ?: runCatching { wrappedShellCtx.getSystemService("tethering") }.getOrNull()
            ?: runCatching { baseCtx.getSystemService("tethering") }.getOrNull()

        registerEventCallback()
        lastDiagnostic = if (tetheringManager != null) {
            "Shizuku TetheringManager 已就緒（com.android.shell）"
        } else {
            "找不到 TetheringManager"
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

    private fun createShellCallerContext(base: Context): Context {
        val pkgCtx = runCatching {
            base.createPackageContext(SHELL_PACKAGE, Context.CONTEXT_IGNORE_SECURITY)
        }.getOrDefault(base)
        return object : ContextWrapper(pkgCtx) {
            override fun getPackageName(): String = SHELL_PACKAGE
            override fun getOpPackageName(): String = SHELL_PACKAGE
            override fun getAttributionTag(): String? = null
        }
    }

    private fun createTetheringManager(ctx: Context): Any? {
        return runCatching {
            val tmClass = Class.forName("android.net.TetheringManager")
            val serviceManagerClass = Class.forName("android.os.ServiceManager")
            val getService = serviceManagerClass.getMethod("getService", String::class.java)
            val supplier = java.util.function.Supplier<IBinder?> {
                getService.invoke(null, "tethering") as? IBinder
            }
            val ctor = tmClass.declaredConstructors.firstOrNull {
                val p = it.parameterTypes
                p.size == 2 &&
                    Context::class.java.isAssignableFrom(p[0]) &&
                    p[1].name == "java.util.function.Supplier"
            } ?: return@runCatching null
            ctor.isAccessible = true
            ctor.newInstance(ctx, supplier)
        }.getOrNull()
    }

    private fun getTetheringConnector(): Any? {
        return runCatching {
            val serviceManagerClass = Class.forName("android.os.ServiceManager")
            val binder = serviceManagerClass.getMethod("getService", String::class.java)
                .invoke(null, "tethering") as? IBinder ?: return@runCatching null
            val stubClass = Class.forName("android.net.ITetheringConnector\$Stub")
            stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        }.getOrNull()
    }

    private fun createIntResultListener(
        latch: CountDownLatch,
        resultCode: AtomicInteger
    ): Any? {
        return runCatching {
            val listenerClass = Class.forName("android.net.IIntResultListener")
            val stubClass = Class.forName("android.net.IIntResultListener\$Stub")
            // Check if IIntResultListener is an AIDL interface (use dynamic Proxy? No, Stub is Binder).
            // Use Dex/subclass? We can't subclass at runtime without dex; instead rely on TetheringManager
            // wrapper OR pass null only if nullable. Here we verify TetheringManager directly.
            null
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
            lastDiagnostic = "註冊 TetheringEventCallback 失敗: ${err.cause?.message ?: err.message}"
        }
    }

    override fun startWifiTethering(): Boolean {
        if (isWifiTetheringActive()) {
            lastDiagnostic = "熱點已在開啟狀態"
            return true
        }
        val tm = tetheringManager
        if (tm != null && startViaTetheringManager(tm)) {
            if (waitForApState(expectedOn = true, timeoutMs = 4_000L)) {
                wifiApActive = true
                return true
            }
        }
        if (startViaConnectivityManager()) {
            if (waitForApState(expectedOn = true, timeoutMs = 4_000L)) {
                wifiApActive = true
                return true
            }
        }
        return false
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

            val methodReq = tm.javaClass.methods.firstOrNull {
                it.name == "startTethering" &&
                    it.parameterTypes.size == 3 &&
                    it.parameterTypes[0].name.contains("TetheringRequest")
            }
            if (methodReq != null) {
                methodReq.invoke(tm, request, directExecutor, callbackProxy)
            } else {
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
                !completed -> "TetheringManager 開啟逾時"
                else -> "未知狀態"
            }
            resultRef.get()
        }.getOrElse { err ->
            lastDiagnostic = "startTethering 例外: ${err.cause?.message ?: err.message}"
            false
        }
    }

    private fun startViaConnectivityManager(): Boolean {
        val ctx = shellContext ?: sysContext ?: return false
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
        if (!isWifiTetheringActive()) {
            wifiApActive = false
            connectedWifiClients = 0
            lastDiagnostic = "熱點已在關閉狀態"
            return true
        }

        // 1) Try TetheringManager constructed with com.android.shell context
        val tm = tetheringManager
        if (tm != null) {
            runCatching {
                val method = tm.javaClass.methods.firstOrNull {
                    it.name == "stopTethering" && it.parameterTypes.size == 1
                } ?: error("找不到 stopTethering 方法")
                method.invoke(tm, TETHERING_WIFI)
            }.onFailure { err ->
                lastDiagnostic = "tm.stopTethering 例外: ${err.cause?.message ?: err.message}"
            }

            if (waitForApState(expectedOn = false, timeoutMs = 3_500L)) {
                wifiApActive = false
                connectedWifiClients = 0
                lastDiagnostic = "TetheringManager 關閉成功"
                return true
            }
        }

        // 2) Try ConnectivityManager.stopTethering(0) with com.android.shell context
        val ctx = shellContext ?: sysContext
        if (ctx != null) {
            runCatching {
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.javaClass?.methods?.firstOrNull {
                    it.name == "stopTethering" && it.parameterTypes.size == 1
                }?.invoke(cm, TETHERING_WIFI)
            }.onFailure { err ->
                lastDiagnostic = "cm.stopTethering 例外: ${err.cause?.message ?: err.message}"
            }

            if (waitForApState(expectedOn = false, timeoutMs = 3_000L)) {
                wifiApActive = false
                connectedWifiClients = 0
                lastDiagnostic = "ConnectivityManager 關閉成功"
                return true
            }
        }

        // Never report fake success when AP is still active!
        lastDiagnostic = "Shizuku stopTethering 未能實際關閉熱點，交由備援引擎處理"
        return false
    }

    private fun waitForApState(expectedOn: Boolean, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (isWifiApStateRaw() == expectedOn) {
                return true
            }
            try {
                Thread.sleep(200L)
            } catch (_: InterruptedException) {
                break
            }
        }
        return isWifiApStateRaw() == expectedOn
    }

    private fun isWifiApStateRaw(): Boolean {
        return runCatching {
            val wm = (sysContext ?: shellContext)?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val m = wm?.javaClass?.getMethod("getWifiApState")
            (m?.invoke(wm) as? Int) == WIFI_AP_STATE_ENABLED
        }.getOrDefault(wifiApActive)
    }

    override fun isWifiTetheringActive(): Boolean {
        return isWifiApStateRaw()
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
        private const val SHELL_PACKAGE = "com.android.shell"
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
