package com.jacky.teslahotspot.hotspot

import android.content.Context
import android.os.PowerManager
import com.jacky.teslahotspot.accessibility.HotspotAccessibilityService
import com.jacky.teslahotspot.domain.ToggleMethod
import com.jacky.teslahotspot.shizuku.ShizukuHotspotController
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class DualModeHotspotManager(
    private val context: Context,
    private val shizukuController: ShizukuHotspotController,
    private val stateDetector: HotspotStateDetector
) {
    private val toggleMutex = Mutex()

    fun currentPreferredMethod(): ToggleMethod {
        val shizukuStatus = shizukuController.refreshStatus()
        return when {
            shizukuStatus.running && shizukuStatus.permissionGranted -> ToggleMethod.SHIZUKU
            HotspotAccessibilityService.getInstance() != null -> ToggleMethod.ACCESSIBILITY
            else -> ToggleMethod.NONE
        }
    }

    suspend fun setHotspotEnabled(
        enable: Boolean,
        preventControlCenterWhenScreenOn: Boolean = true
    ): Result<ToggleMethod> = toggleMutex.withLock {
        val shizukuStatus = shizukuController.refreshStatus()
        var shizukuFailureReason: String? = null

        if (shizukuStatus.running && shizukuStatus.permissionGranted) {
            val shizukuResult = shizukuController.setHotspotEnabled(enable)
            if (shizukuResult.getOrDefault(false)) {
                return@withLock Result.success(ToggleMethod.SHIZUKU)
            }
            val refreshed = shizukuController.refreshStatus()
            shizukuFailureReason = shizukuResult.exceptionOrNull()?.message ?: refreshed.diagnostics
        } else {
            shizukuFailureReason = shizukuStatus.diagnostics
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val isScreenOn = pm.isInteractive
        if (preventControlCenterWhenScreenOn && isScreenOn) {
            val message = if (shizukuStatus.running && shizukuStatus.permissionGranted) {
                "Shizuku 切換失敗（$shizukuFailureReason），已避免在螢幕亮起時展開控制中心"
            } else {
                "Shizuku 未就緒（$shizukuFailureReason），已避免在螢幕亮起時展開控制中心"
            }
            return@withLock Result.failure(IllegalStateException(message))
        }

        val accessibility = HotspotAccessibilityService.getInstance()
            ?: return@withLock Result.failure(
                IllegalStateException("Shizuku 不可用（$shizukuFailureReason），且無障礙備援服務未開啟")
            )

        return@withLock accessibility.toggleHotspotViaQuickSettings(enable, stateDetector)
            .map { ToggleMethod.ACCESSIBILITY }
    }
}
