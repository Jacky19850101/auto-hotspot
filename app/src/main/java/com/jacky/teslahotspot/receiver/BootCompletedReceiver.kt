package com.jacky.teslahotspot.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jacky.teslahotspot.service.TeslaMonitorForegroundService

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                runCatching {
                    val serviceIntent = Intent(context, TeslaMonitorForegroundService::class.java)
                    context.startForegroundService(serviceIntent)
                }
            }
        }
    }
}
