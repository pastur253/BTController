package com.bluetoothcontroller.app.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.bluetoothcontroller.app.bluetooth.BluetoothController
import com.bluetoothcontroller.app.noisecontrol.NoiseControlManager
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class NoiseControlWidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val noiseManager = NoiseControlManager.getInstance(context)
        val btController = BluetoothController.getInstance(context)

        when (intent.action) {
            NoiseControlWidgetProvider.ACTION_SET_NOISE_MODE -> {
                val address = intent.getStringExtra(NoiseControlWidgetProvider.EXTRA_DEVICE_ADDRESS)
                val modeId = intent.getStringExtra(NoiseControlWidgetProvider.EXTRA_NOISE_MODE)
                val mode = NoiseControlMode.fromId(modeId)
                if (!address.isNullOrBlank() && mode != null) {
                    val pendingResult = goAsync()
                    val job = noiseManager.setMode(address, mode)
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            withTimeoutOrNull(8_000L) {
                                job.join()
                            }
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }
            }

            NoiseControlWidgetProvider.ACTION_REFRESH_NOISE_WIDGET -> {
                val address = intent.getStringExtra(NoiseControlWidgetProvider.EXTRA_DEVICE_ADDRESS)
                val pendingResult = goAsync()
                val job = if (!address.isNullOrBlank()) {
                    noiseManager.syncDevice(address)
                } else {
                    noiseManager.refreshDevices(syncConnected = true)
                }
                Toast.makeText(context, "Режимы обновлены", Toast.LENGTH_SHORT).show()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        withTimeoutOrNull(8_000L) {
                            job.join()
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            NoiseControlWidgetProvider.ACTION_CONNECT_NOISE_DEVICE -> {
                val address = intent.getStringExtra(NoiseControlWidgetProvider.EXTRA_DEVICE_ADDRESS)
                if (!address.isNullOrBlank()) {
                    val pendingResult = goAsync()
                    btController.connectDevice(address)
                    val job = noiseManager.refreshDevices(syncConnected = false)
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            withTimeoutOrNull(8_000L) {
                                job.join()
                            }
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }
            }
        }
    }
}
