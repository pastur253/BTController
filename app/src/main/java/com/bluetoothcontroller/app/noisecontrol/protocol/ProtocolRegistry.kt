package com.bluetoothcontroller.app.noisecontrol.protocol

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.ParcelUuid
import com.bluetoothcontroller.app.noisecontrol.NoiseControlPreferences
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import com.bluetoothcontroller.app.noisecontrol.protocol.airpods.AirPodsProtocolAdapter
import com.bluetoothcontroller.app.noisecontrol.protocol.samsung.GalaxyBudsProtocolAdapter
import com.bluetoothcontroller.app.noisecontrol.protocol.sony.SonyProtocolAdapter

class ProtocolRegistry(context: Context) {
    private val adapters: List<HeadphoneProtocolAdapter> = listOf(
        AirPodsProtocolAdapter(context.applicationContext),
        SonyProtocolAdapter(),
        GalaxyBudsProtocolAdapter()
    )

    private val adapterMap: Map<String, HeadphoneProtocolAdapter> =
        adapters.associateBy { it.protocolId }

    @SuppressLint("MissingPermission")
    fun resolveModel(
        device: BluetoothDevice,
        displayName: String,
        prefs: NoiseControlPreferences
    ): HeadphoneModel? {
        val address = device.address
        prefs.getManualModel(address)?.let { return it }
        prefs.getDetectedModel(address)?.let { return it }

        val uuids: List<ParcelUuid> = try {
            device.uuids?.toList() ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }

        for (adapter in adapters) {
            val detected = adapter.detectModel(device, displayName, uuids)
            if (detected != null) return detected
        }
        return null
    }

    fun adapterFor(model: HeadphoneModel): HeadphoneProtocolAdapter? {
        return adapterMap[model.protocolId]
    }

    fun closeSession(address: String) {
        adapters.forEach { it.closeSession(address) }
    }
}
