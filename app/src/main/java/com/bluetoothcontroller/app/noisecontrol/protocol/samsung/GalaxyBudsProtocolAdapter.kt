package com.bluetoothcontroller.app.noisecontrol.protocol.samsung

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlError
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import com.bluetoothcontroller.app.noisecontrol.protocol.HeadphoneProtocolAdapter
import com.bluetoothcontroller.app.noisecontrol.protocol.ProtocolResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class GalaxyBudsProtocolAdapter : HeadphoneProtocolAdapter {
    override val protocolId: String = HeadphoneModel.PROTOCOL_SAMSUNG_BUDS

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = ConcurrentHashMap<String, Session>()
    private val mutexes = ConcurrentHashMap<String, Mutex>()

    private class Session(
        val address: String,
        val socket: BluetoothSocket,
        val input: InputStream,
        val output: OutputStream,
        var idleJob: Job? = null
    ) {
        fun isAlive(): Boolean = try {
            socket.isConnected
        } catch (_: Throwable) {
            false
        }

        fun close() {
            idleJob?.cancel()
            idleJob = null
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    override fun detectModel(
        device: BluetoothDevice,
        displayName: String,
        uuids: List<ParcelUuid>
    ): HeadphoneModel? {
        val lower = displayName.lowercase()
        val hasBudsUuid = uuids.any {
            it.uuid == GalaxyBudsPackets.UUID_BUDS_LEGACY ||
                it.uuid == GalaxyBudsPackets.UUID_BUDS_MODERN
        }
        val matchesName = lower.contains("galaxy buds") || lower.contains("buds pro") ||
            lower.contains("buds2") || lower.contains("buds 2") ||
            lower.contains("buds3") || lower.contains("buds 3") ||
            lower.contains("buds fe")

        if (!hasBudsUuid && !matchesName) return null

        return if (lower.contains("buds3 pro") || lower.contains("buds 3 pro")) {
            HeadphoneModel.GALAXY_BUDS_3_PRO
        } else {
            HeadphoneModel.GALAXY_BUDS_SERIES
        }
    }

    override suspend fun queryState(
        device: BluetoothDevice,
        model: HeadphoneModel
    ): ProtocolResult = withSession(device) { session ->
        val mode = readNoiseMode(session.input, READ_TIMEOUT_MS)
        ProtocolResult.Success(mode = mode, detectedModel = model)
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
        return withSession(device) { session ->
            val packet = GalaxyBudsPackets.buildSetNoiseControlPacket(mode)
            withContext(Dispatchers.IO) {
                session.output.write(packet)
                session.output.flush()
            }
            val reportedMode = readNoiseMode(session.input, READ_TIMEOUT_MS)
            ProtocolResult.Success(mode = reportedMode ?: mode, detectedModel = model)
        }
    }

    override fun closeSession(address: String) {
        sessions.remove(address)?.close()
    }

    @SuppressLint("MissingPermission")
    private suspend fun withSession(
        device: BluetoothDevice,
        block: suspend (Session) -> ProtocolResult
    ): ProtocolResult {
        val address = device.address
        val mutex = mutexes.getOrPut(address) { Mutex() }
        return mutex.withLock {
            val existing = sessions[address]
            val session = if (existing != null && existing.isAlive()) {
                resetIdleTimer(existing)
                existing
            } else {
                existing?.close()
                sessions.remove(address)
                val opened = openSession(device)
                    ?: return@withLock ProtocolResult.Failure(
                        error = NoiseControlError.CONNECTION_FAILED,
                        detail = "Не удалось открыть RFCOMM Galaxy Buds"
                    )
                sessions[address] = opened
                resetIdleTimer(opened)
                opened
            }

            try {
                val res = block(session)
                resetIdleTimer(session)
                res
            } catch (t: Throwable) {
                session.close()
                sessions.remove(address)
                ProtocolResult.Failure(
                    error = NoiseControlError.CONNECTION_FAILED,
                    detail = t.message ?: t.javaClass.simpleName
                )
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun openSession(device: BluetoothDevice): Session? = withContext(Dispatchers.IO) {
        val uuids = try {
            device.uuids?.map { it.uuid } ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        val candidates: List<UUID> = buildList {
            if (uuids.contains(GalaxyBudsPackets.UUID_BUDS_MODERN)) add(GalaxyBudsPackets.UUID_BUDS_MODERN)
            if (uuids.contains(GalaxyBudsPackets.UUID_BUDS_LEGACY)) add(GalaxyBudsPackets.UUID_BUDS_LEGACY)
            if (uuids.contains(GalaxyBudsPackets.UUID_SPP)) add(GalaxyBudsPackets.UUID_SPP)
            if (isEmpty()) {
                add(GalaxyBudsPackets.UUID_BUDS_MODERN)
                add(GalaxyBudsPackets.UUID_BUDS_LEGACY)
                add(GalaxyBudsPackets.UUID_SPP)
            }
        }

        for (uuid in candidates) {
            val socket = try {
                device.createRfcommSocketToServiceRecord(uuid)
            } catch (_: Throwable) {
                try {
                    device.createInsecureRfcommSocketToServiceRecord(uuid)
                } catch (_: Throwable) {
                    null
                }
            } ?: continue

            val watchdog = scope.launch {
                delay(CONNECT_TIMEOUT_MS)
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
            }
            val connected = try {
                socket.connect()
                true
            } catch (_: Throwable) {
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
                false
            } finally {
                watchdog.cancel()
            }
            if (connected) {
                return@withContext Session(
                    address = device.address,
                    socket = socket,
                    input = socket.inputStream,
                    output = socket.outputStream
                )
            }
        }
        null
    }

    private suspend fun readNoiseMode(input: InputStream, timeoutMs: Long): NoiseControlMode? =
        withContext(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + timeoutMs
            val accumulator = ByteArrayOutputStream()
            var inFrame = false

            while (System.currentTimeMillis() < deadline) {
                try {
                    val available = input.available()
                    if (available > 0) {
                        val b = input.read()
                        if (b == -1) break
                        val byte = b.toByte()
                        if (byte == GalaxyBudsPackets.PREAMBLE) {
                            accumulator.reset()
                            accumulator.write(b)
                            inFrame = true
                        } else if (inFrame) {
                            accumulator.write(b)
                            if (byte == GalaxyBudsPackets.POSTAMBLE) {
                                inFrame = false
                                val frame = GalaxyBudsPackets.parseFrame(accumulator.toByteArray())
                                if (frame != null) {
                                    val mode = GalaxyBudsPackets.parseNoiseControlUpdate(frame)
                                    if (mode != null) return@withContext mode
                                }
                            }
                        }
                    } else {
                        delay(30)
                    }
                } catch (_: Throwable) {
                    break
                }
            }
            null
        }

    private fun resetIdleTimer(session: Session) {
        session.idleJob?.cancel()
        session.idleJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            val mutex = mutexes[session.address]
            if (mutex != null) {
                mutex.withLock {
                    if (sessions[session.address] === session) {
                        session.close()
                        sessions.remove(session.address)
                    }
                }
            } else {
                session.close()
                sessions.remove(session.address)
            }
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 4_000L
        private const val READ_TIMEOUT_MS = 1_000L
        private const val IDLE_TIMEOUT_MS = 25_000L
    }
}
