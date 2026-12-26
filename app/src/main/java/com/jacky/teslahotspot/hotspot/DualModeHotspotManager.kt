package com.jacky.teslahotspot.hotspot

import com.jacky.teslahotspot.accessibility.HotspotAccessibilityService
import com.jacky.teslahotspot.domain.ToggleMethod
import com.jacky.teslahotspot.shizuku.ShizukuHotspotController

class DualModeHotspotManager(
    private val shizukuController: ShizukuHotspotController,
    private val stateDetector: HotspotStateDetector
) {
    fun currentPreferredMethod(): ToggleMethod {
        val shizukuStatus = shizukuController.refreshStatus()
        return when {
            shizukuStatus.running && shizukuStatus.permissionGranted -> ToggleMethod.SHIZUKU
            HotspotAccessibilityService.getInstance() != null -> ToggleMethod.ACCESSIBILITY
            else -> ToggleMethod.NONE
        }
    }

    suspend fun setHotspotEnabled(enable: Boolean): Result<ToggleMethod> {
        val shizukuStatus = shizukuController.refreshStatus()
        if (shizukuStatus.running && shizukuStatus.permissionGranted) {
            val shizukuResult = shizukuController.setHotspotEnabled(enable)
            if (shizukuResult.getOrDefault(false)) {
                return Result.success(ToggleMethod.SHIZUKU)
            }
        }

        val accessibility = HotspotAccessibilityService.getInstance()
            ?: return Result.failure(
                IllegalStateException("Shizuku 未授權且無障礙備援服務未開啟，無法自動切換基地台")
            )

        return accessibility.toggleHotspotViaQuickSettings(enable, stateDetector)
            .map { ToggleMethod.ACCESSIBILITY }
    }
}
