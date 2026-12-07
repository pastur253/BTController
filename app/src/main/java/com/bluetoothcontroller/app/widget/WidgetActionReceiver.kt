package com.bluetoothcontroller.app.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.bluetoothcontroller.app.bluetooth.BluetoothController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class WidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val btController = BluetoothController.getInstance(context)

        when (intent.action) {
            BluetoothWidgetProvider.ACTION_TOGGLE_CONNECTION -> {
                val address = intent.getStringExtra(BluetoothWidgetProvider.EXTRA_DEVICE_ADDRESS)
                if (!address.isNullOrBlank()) {
                    val pendingResult = goAsync()
                    btController.toggleConnection(address)
                    val refreshJob = btController.refreshDevices()
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            withTimeoutOrNull(8_000L) {
                                refreshJob.join()
                            }
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }
            }

            BluetoothWidgetProvider.ACTION_REFRESH_WIDGET -> {
                val pendingResult = goAsync()
                val refreshJob = btController.refreshDevices()
                Toast.makeText(context, "Виджет обновлен", Toast.LENGTH_SHORT).show()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        withTimeoutOrNull(8_000L) {
                            refreshJob.join()
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }
}
