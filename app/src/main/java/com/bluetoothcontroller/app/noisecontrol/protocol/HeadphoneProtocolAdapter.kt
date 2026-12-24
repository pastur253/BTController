package com.bluetoothcontroller.app.noisecontrol.protocol

import android.bluetooth.BluetoothDevice
import android.os.ParcelUuid
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneBatteryInfo
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlError
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode

sealed class ProtocolResult {
    data class Success(
        val mode: NoiseControlMode? = null,
        val battery: HeadphoneBatteryInfo? = null,
        val detectedModel: HeadphoneModel? = null
    ) : ProtocolResult()

    data class Failure(
        val error: NoiseControlError,
        val detail: String? = null,
        val battery: HeadphoneBatteryInfo? = null,
        val detectedModel: HeadphoneModel? = null
    ) : ProtocolResult()
}

data class HeadphoneEvent(
    val address: String,
    val mode: NoiseControlMode? = null,
    val battery: HeadphoneBatteryInfo? = null,
    val detectedModel: HeadphoneModel? = null
)

interface HeadphoneProtocolAdapter {
    val protocolId: String

    fun detectModel(
        device: BluetoothDevice,
        displayName: String,
        uuids: List<ParcelUuid>
    ): HeadphoneModel?

    suspend fun queryState(
        device: BluetoothDevice,
        model: HeadphoneModel
    ): ProtocolResult

    suspend fun setMode(
        device: BluetoothDevice,
        model: HeadphoneModel,
        mode: NoiseControlMode
    ): ProtocolResult

    suspend fun monitorDevice(
        device: BluetoothDevice,
        model: HeadphoneModel,
        onConnected: () -> Unit = {},
        onEvent: (HeadphoneEvent) -> Unit
    ): ProtocolResult.Failure

    fun closeSession(address: String)
}
