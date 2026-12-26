package com.jacky.teslahotspot

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.jacky.teslahotspot.ui.DashboardScreen
import com.jacky.teslahotspot.ui.MainViewModel
import com.jacky.teslahotspot.ui.TeslaHotspotTheme

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshPermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.refreshPermissions()

        setContent {
            TeslaHotspotTheme {
                DashboardScreen(
                    viewModel = viewModel,
                    onRequestPermissions = { requestRequiredPermissions() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshPermissions()
    }

    private fun requestRequiredPermissions() {
        viewModel.refreshPermissions()
        val state = viewModel.permissionState.value
        if (state.btOk && state.notifOk) {
            Toast.makeText(this, "藍牙與通知權限均已授權", Toast.LENGTH_SHORT).show()
            return
        }
        val perms = buildList {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        permissionLauncher.launch(perms.toTypedArray())
    }
}
