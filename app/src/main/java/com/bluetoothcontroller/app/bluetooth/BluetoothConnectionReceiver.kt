package com.bluetoothcontroller.app.bluetooth

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.bluetoothcontroller.app.noisecontrol.NoiseControlManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class BluetoothConnectionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val btController = BluetoothController.getInstance(context)
        val noiseManager = NoiseControlManager.getInstance(context)

        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        val address = device?.address

        var noiseJob: kotlinx.coroutines.Job? = null
        val refreshJob = when (intent.action) {
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                address?.let { btController.clearTransitionState(it) }
                noiseJob = noiseManager.onConnectionEvent(address, connected = false)
                btController.refreshDevices()
            }
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                address?.let { btController.clearTransitionState(it) }
                noiseJob = noiseManager.onConnectionEvent(address, connected = true)
                btController.refreshDevices()
            }
            "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED",
            "android.bluetooth.headset.profile.action.CONNECTION_STATE_CHANGED" -> {
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    noiseJob = noiseManager.onConnectionEvent(address, connected = true)
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    noiseJob = noiseManager.onConnectionEvent(address, connected = false)
                }
                btController.refreshDevices()
            }
            BluetoothDevice.ACTION_NAME_CHANGED,
            "android.bluetooth.device.action.ALIAS_CHANGED" -> {
                noiseJob = noiseManager.refreshDevices(syncConnected = false)
                btController.refreshDevices()
            }
            BluetoothDevice.ACTION_BOND_STATE_CHANGED,
            BluetoothAdapter.ACTION_STATE_CHANGED,
            BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED,
            Intent.ACTION_BOOT_COMPLETED -> {
                noiseJob = noiseManager.refreshDevices(syncConnected = false)
                btController.refreshDevices()
            }
            else -> null
        }

        if (refreshJob != null) {
            val pendingResult = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    withTimeoutOrNull(8_000L) {
                        refreshJob.join()
                        noiseJob?.join()
                    }
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }
}
