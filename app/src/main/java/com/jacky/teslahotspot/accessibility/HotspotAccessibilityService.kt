package com.jacky.teslahotspot.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.PowerManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.jacky.teslahotspot.hotspot.HotspotStateDetector
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.lang.ref.WeakReference

class HotspotAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally empty: we only inspect Quick Settings on demand to save battery and respect privacy.
    }

    override fun onInterrupt() {
        // No continuous feedback to interrupt.
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instanceRef?.get() === this) {
            instanceRef = null
            _isConnected.value = false
        }
    }

    suspend fun toggleHotspotViaQuickSettings(
        targetEnabled: Boolean,
        stateDetector: HotspotStateDetector
    ): Result<Unit> = toggleMutex.withLock {
        val alreadyTarget = stateDetector.isHotspotEnabled()
        if (alreadyTarget == targetEnabled) {
            return@withLock Result.success(Unit)
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        val wakeLock = if (!pm.isInteractive) {
            pm.newWakeLock(
                PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "TeslaHotspot:QsWakeLock"
            ).apply { acquire(8_000L) }
        } else {
            null
        }

        try {
            if (wakeLock != null) {
                delay(400L)
            }

            val expanded = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            if (!expanded) {
                return@withLock Result.failure(IllegalStateException("無法展開控制中心（Quick Settings）"))
            }

            var clicked = false
            val deadlineMs = System.currentTimeMillis() + 2_800L
            while (System.currentTimeMillis() < deadlineMs && !clicked) {
                delay(250L)
                val tileNode = findHotspotTileNode()
                if (tileNode != null) {
                    val clickableNode = findClickableAncestor(tileNode) ?: tileNode
                    // Re-check current state right before clicking to avoid inverted toggle
                    if (stateDetector.isHotspotEnabled() == targetEnabled) {
                        clicked = true
                        break
                    }
                    clicked = clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (!clicked) {
                        clicked = tileNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                }
            }

            delay(850L)
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)

            if (!clicked) {
                return@withLock Result.failure(
                    IllegalStateException("在控制中心找不到「個人熱點 / Hotspot」磁貼，請確認已放在第一頁")
                )
            }

            // Wait up to 3.5s for SoftAP state to reflect the change
            val verifyDeadline = System.currentTimeMillis() + 3_500L
            while (System.currentTimeMillis() < verifyDeadline) {
                if (stateDetector.isHotspotEnabled() == targetEnabled) {
                    return@withLock Result.success(Unit)
                }
                delay(300L)
            }

            return@withLock Result.failure(
                IllegalStateException("已點擊控制中心磁貼，但熱點狀態未切換至目標狀態")
            )
        } finally {
            runCatching {
                if (wakeLock?.isHeld == true) {
                    wakeLock.release()
                }
            }
        }
    }

    private fun findHotspotTileNode(): AccessibilityNodeInfo? {
        val roots = buildList<AccessibilityNodeInfo> {
            windows?.forEach { window ->
                window.root?.let { add(it) }
            }
            rootInActiveWindow?.let { add(it) }
        }
        for (root in roots) {
            val found = searchNodeRecursive(root)
            if (found != null) return found
        }
        return null
    }

    private fun searchNodeRecursive(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (matchesHotspotKeyword(text) || matchesHotspotKeyword(desc)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val childMatch = searchNodeRecursive(node.getChild(i))
            if (childMatch != null) return childMatch
        }
        return null
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var current = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isClickable) return current
            current = current.parent
            depth++
        }
        return null
    }

    private fun matchesHotspotKeyword(value: String): Boolean {
        if (value.isEmpty()) return false
        val lower = value.lowercase()
        return HOTSPOT_KEYWORDS.any { lower.contains(it) }
    }

    companion object {
        private val HOTSPOT_KEYWORDS = listOf(
            "portable hotspot",
            "personal hotspot",
            "wi-fi hotspot",
            "mobile hotspot",
            "hotspot",
            "個人熱點",
            "行動熱點",
            "無線基地台",
            "個人基地台",
            "个人热点",
            "热点"
        )

        private val toggleMutex = Mutex()
        private var instanceRef: WeakReference<HotspotAccessibilityService>? = null

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        fun getInstance(): HotspotAccessibilityService? = instanceRef?.get()
    }
}
