package com.bluetoothcontroller.app.noisecontrol.protocol.airpods

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.ParcelUuid
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneBatteryInfo
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlError
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import com.bluetoothcontroller.app.noisecontrol.protocol.HeadphoneProtocolAdapter
import com.bluetoothcontroller.app.noisecontrol.protocol.ProtocolResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class AirPodsProtocolAdapter(
    private val context: Context,
    private val transport: AirPodsL2capTransport = AirPodsL2capTransport()
) : HeadphoneProtocolAdapter {

    override val protocolId: String = HeadphoneModel.PROTOCOL_AIRPODS_AAP

    override fun detectModel(
        device: BluetoothDevice,
        displayName: String,
        uuids: List<ParcelUuid>
    ): HeadphoneModel? {
        val hasAapUuid = uuids.any { it.uuid == AirPodsAapPackets.AAP_UUID }
        val lower = displayName.lowercase()
        val looksLikeAirPods = lower.contains("airpods")

        if (!hasAapUuid && !looksLikeAirPods) return null

        return when {
            lower.contains("max") -> HeadphoneModel.AIRPODS_MAX
            lower.contains("airpods 4") || lower.contains("airpods4") -> HeadphoneModel.AIRPODS_4_ANC
            lower.contains("pro 2") || lower.contains("pro2") -> HeadphoneModel.AIRPODS_PRO_2
            lower.contains("pro") -> HeadphoneModel.AIRPODS_PRO_2
            else -> HeadphoneModel.AIRPODS_PRO_2
        }
    }

    override suspend fun queryState(
        device: BluetoothDevice,
        model: HeadphoneModel
    ): ProtocolResult {
        var bleInfo: AirPodsBleInfo? = null

        val result = transport.withSession(
            device = device,
            model = model,
            block = { session ->
                val events = readAvailableEvents(session.input, READ_WINDOW_MS)
                ProtocolResult.Success(
                    mode = events.first,
                    battery = events.second,
                    detectedModel = model
                )
            },
            onError = { error, detail ->
                if (error == NoiseControlError.L2CAP_BLOCKED_BY_OS) {
                    bleInfo = AirPodsBleDetector.scanOnce(context)
                }
                ProtocolResult.Failure(
                    error = error,
                    detail = detail,
                    battery = bleInfo?.battery,
                    detectedModel = bleInfo?.model
                )
            }
        )

        return result
    }

    override suspend fun setMode(
        device: BluetoothDevice,
        model: HeadphoneModel,
        mode: NoiseControlMode
    ): ProtocolResult {
        if (!model.supportedModes.contains(mode)) {
            return ProtocolResult.Failure(
                error = NoiseControlError.UNSUPPORTED_DEVICE,
                detail = "Режим ${mode.labelRu} не поддерживается для ${model.displayName}"
            )
        }

        return transport.withSession(
            device = device,
            model = model,
            block = { session ->
                val packet = AirPodsAapPackets.buildSetListeningModePacket(mode)
                withContext(Dispatchers.IO) {
                    session.output.write(packet)
                    session.output.flush()
                }
                val events = readAvailableEvents(session.input, READ_WINDOW_MS)
                ProtocolResult.Success(
                    mode = events.first ?: mode,
                    battery = events.second,
                    detectedModel = model
                )
            },
            onError = { error, detail ->
                val bleInfo = if (error == NoiseControlError.L2CAP_BLOCKED_BY_OS) {
                    AirPodsBleDetector.scanOnce(context, timeoutMs = 1500L)
                } else null
                ProtocolResult.Failure(
                    error = error,
                    detail = detail,
                    battery = bleInfo?.battery,
                    detectedModel = bleInfo?.model
                )
            }
        )
    }

    override fun closeSession(address: String) {
        transport.closeSession(address)
    }

    private suspend fun readAvailableEvents(
        input: java.io.InputStream,
        windowMs: Long
    ): Pair<NoiseControlMode?, HeadphoneBatteryInfo?> = withContext(Dispatchers.IO) {
        var mode: NoiseControlMode? = null
        var battery: HeadphoneBatteryInfo? = null
        val buffer = ByteArray(256)
        val deadline = System.currentTimeMillis() + windowMs

        while (System.currentTimeMillis() < deadline) {
            try {
                val available = input.available()
                if (available > 0) {
                    val count = input.read(buffer, 0, minOf(available, buffer.size))
                    if (count > 0) {
                        val parsed = AirPodsAapPackets.parsePacket(buffer.copyOf(count))
                        if (parsed != null) {
                            if (parsed.mode != null) mode = parsed.mode
                            if (parsed.battery != null) battery = parsed.battery
                            if (mode != null && battery != null) break
                        }
                    }
                } else {
                    delay(40)
                }
            } catch (_: Throwable) {
                break
            }
        }
        mode to battery
    }

    companion object {
        private const val READ_WINDOW_MS = 1_200L
    }
}
