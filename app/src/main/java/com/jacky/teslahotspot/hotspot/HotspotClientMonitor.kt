package com.jacky.teslahotspot.hotspot

import com.jacky.teslahotspot.shizuku.ShizukuHotspotController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.InetAddress

class HotspotClientMonitor(
    private val shizukuController: ShizukuHotspotController,
    private val stateDetector: HotspotStateDetector
) {
    /**
     * Returns connected Wi-Fi hotspot client count:
     * 1) Preferred: exact count from Shizuku TetheringEventCallback#onClientsChanged
     * 2) Fallback: concurrent /24 subnet reachability sweep on SoftAP interface
     */
    suspend fun getConnectedClientCount(isHotspotOn: Boolean): Int {
        if (!isHotspotOn) return 0

        shizukuController.getConnectedWifiClientCount()?.let { exactCount ->
            return exactCount
        }

        val gatewayIp = stateDetector.findSoftApIpv4Address() ?: return 0
        val parts = gatewayIp.split(".")
        if (parts.size != 4) return 0
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
        val selfOctet = parts[3].toIntOrNull()

        return withContext(Dispatchers.IO) {
            val semaphore = Semaphore(32)
            coroutineScope {
                (2..254)
                    .filter { it != selfOctet }
                    .map { octet ->
                        async {
                            semaphore.withPermit {
                                val target = "$prefix.$octet"
                                runCatching {
                                    InetAddress.getByName(target).isReachable(450)
                                }.getOrDefault(false)
                            }
                        }
                    }
                    .awaitAll()
                    .count { it }
            }
        }
    }
}
