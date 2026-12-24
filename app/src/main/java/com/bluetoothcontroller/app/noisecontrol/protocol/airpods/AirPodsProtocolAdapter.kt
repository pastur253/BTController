package com.bluetoothcontroller.app.noisecontrol.protocol.airpods

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.ParcelUuid
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneBatteryInfo
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlError
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import com.bluetoothcontroller.app.noisecontrol.protocol.HeadphoneEvent
import com.bluetoothcontroller.app.noisecontrol.protocol.HeadphoneProtocolAdapter
import com.bluetoothcontroller.app.noisecontrol.protocol.ProtocolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
        val sessionResult = transport.getOrOpenSession(device, model)
        return when (sessionResult) {
            is AirPodsL2capTransport.ConnectResult.Failed -> {
                val bleInfo = if (sessionResult.error == NoiseControlError.L2CAP_BLOCKED_BY_OS) {
                    AirPodsBleDetector.scanOnce(context)
                } else null
                ProtocolResult.Failure(
                    error = sessionResult.error,
                    detail = sessionResult.detail,
                    battery = bleInfo?.battery,
                    detectedModel = bleInfo?.model
                )
            }
            is AirPodsL2capTransport.ConnectResult.Connected -> {
                val session = sessionResult.session
                try {
                    val events = coroutineScope {
                        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                            awaitModeAndBattery(session, READ_WINDOW_MS)
                        }
                        if (sessionResult.isReused) {
                            session.write(AirPodsAapPackets.REQUEST_NOTIFICATIONS)
                        }
                        waiter.await()
                    }
                    transport.touchSession(session)
                    ProtocolResult.Success(
                        mode = events.first ?: session.latestMode,
                        battery = events.second ?: session.latestBattery,
                        detectedModel = model
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    transport.invalidateSession(session)
                    ProtocolResult.Failure(
                        error = NoiseControlError.CONNECTION_FAILED,
                        detail = "${session.strategyUsed}: ${t.javaClass.simpleName}: ${t.message ?: "io error"}"
                    )
                }
            }
        }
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

        val sessionResult = transport.getOrOpenSession(device, model)
        return when (sessionResult) {
            is AirPodsL2capTransport.ConnectResult.Failed -> {
                val bleInfo = if (sessionResult.error == NoiseControlError.L2CAP_BLOCKED_BY_OS) {
                    AirPodsBleDetector.scanOnce(context, timeoutMs = 1500L)
                } else null
                ProtocolResult.Failure(
                    error = sessionResult.error,
                    detail = sessionResult.detail,
                    battery = bleInfo?.battery,
                    detectedModel = bleInfo?.model
                )
            }
            is AirPodsL2capTransport.ConnectResult.Connected -> {
                val session = sessionResult.session
                try {
                    val packet = AirPodsAapPackets.buildSetListeningModePacket(mode)
                    val confirmedEvent = coroutineScope {
                        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                            withTimeoutOrNull(READ_WINDOW_MS) {
                                session.events.firstOrNull { it.mode != null }
                            }
                        }
                        session.write(packet)
                        waiter.await()
                    }
                    transport.touchSession(session)
                    ProtocolResult.Success(
                        mode = confirmedEvent?.mode ?: mode,
                        battery = confirmedEvent?.battery ?: session.latestBattery,
                        detectedModel = model
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    transport.invalidateSession(session)
                    ProtocolResult.Failure(
                        error = NoiseControlError.CONNECTION_FAILED,
                        detail = "${session.strategyUsed}: ${t.javaClass.simpleName}: ${t.message ?: "io error"}"
                    )
                }
            }
        }
    }

    override suspend fun monitorDevice(
        device: BluetoothDevice,
        model: HeadphoneModel,
        onConnected: () -> Unit,
        onEvent: (HeadphoneEvent) -> Unit
    ): ProtocolResult.Failure {
        val sessionResult = transport.getOrOpenSession(device, model)
        if (sessionResult is AirPodsL2capTransport.ConnectResult.Failed) {
            val bleInfo = if (sessionResult.error == NoiseControlError.L2CAP_BLOCKED_BY_OS) {
                AirPodsBleDetector.scanOnce(context, timeoutMs = 1500L)
            } else null
            return ProtocolResult.Failure(
                error = sessionResult.error,
                detail = sessionResult.detail,
                battery = bleInfo?.battery,
                detectedModel = bleInfo?.model
            )
        }

        val session = (sessionResult as AirPodsL2capTransport.ConnectResult.Connected).session
        session.beginMonitoring()
        try {
            onConnected()

            val initialMode = session.latestMode
            val initialBattery = session.latestBattery
            if (initialMode != null || initialBattery != null) {
                onEvent(
                    HeadphoneEvent(
                        address = device.address,
                        mode = initialMode,
                        battery = initialBattery,
                        detectedModel = model
                    )
                )
            }

            val cause = coroutineScope {
                val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    session.events.collect { evt ->
                        onEvent(
                            HeadphoneEvent(
                                address = device.address,
                                mode = evt.mode,
                                battery = evt.battery,
                                detectedModel = model
                            )
                        )
                    }
                }
                try {
                    session.closed.await()
                } finally {
                    collector.cancel()
                }
            }

            return ProtocolResult.Failure(
                error = NoiseControlError.CONNECTION_FAILED,
                detail = cause?.message ?: "L2CAP session closed"
            )
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            transport.endMonitoring(session)
        }
    }

    override fun closeSession(address: String) {
        transport.closeSession(address)
    }

    private suspend fun awaitModeAndBattery(
        session: AirPodsL2capTransport.Session,
        windowMs: Long
    ): Pair<NoiseControlMode?, HeadphoneBatteryInfo?> {
        var mode: NoiseControlMode? = null
        var battery: HeadphoneBatteryInfo? = null
        withTimeoutOrNull(windowMs) {
            session.events.collect { evt ->
                if (evt.mode != null) mode = evt.mode
                if (evt.battery != null) battery = evt.battery
                if (mode != null && battery != null) {
                    throw StopCollectingSignal()
                }
            }
        }
        return mode to battery
    }

    private class StopCollectingSignal : CancellationException()

    companion object {
        private const val READ_WINDOW_MS = 1_200L
    }
}
