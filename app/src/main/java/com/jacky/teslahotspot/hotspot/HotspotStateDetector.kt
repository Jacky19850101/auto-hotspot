package com.jacky.teslahotspot.hotspot

import android.content.Context
import android.net.wifi.WifiManager
import com.jacky.teslahotspot.shizuku.ShizukuHotspotController
import java.net.Inet4Address
import java.net.NetworkInterface

class HotspotStateDetector(
    private val context: Context,
    private val shizukuController: ShizukuHotspotController
) {
    suspend fun isHotspotEnabled(): Boolean {
        shizukuController.isHotspotActive()?.let { return it }
        return isHotspotEnabledFallback()
    }

    fun isHotspotEnabledFallback(): Boolean {
        val viaReflection = runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val method = wm.javaClass.getMethod("getWifiApState")
            (method.invoke(wm) as? Int) == WIFI_AP_STATE_ENABLED
        }.getOrNull()
        if (viaReflection == true) return true

        return findSoftApIpv4Address() != null
    }

    fun findSoftApIpv4Address(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                val looksLikeSoftAp = name.startsWith("ap") ||
                    name.startsWith("swlan") ||
                    name.startsWith("softap") ||
                    name == "wlan1" ||
                    name == "wlan2"
                if (!looksLikeSoftAp) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && addr.isSiteLocalAddress && !addr.isLoopbackAddress) {
                        return addr.hostAddress
                    }
                }
            }
            null
        }.getOrNull()
    }

    companion object {
        private const val WIFI_AP_STATE_ENABLED = 13
    }
}
