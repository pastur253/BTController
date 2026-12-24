package com.bluetoothcontroller.app.noisecontrol.protocol.sony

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

class SonyProtocolAdapter : HeadphoneProtocolAdapter {
    override val protocolId: String = HeadphoneModel.PROTOCOL_SONY_MDR

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = ConcurrentHashMap<String, Session>()
    private val mutexes = ConcurrentHashMap<String, Mutex>()

    private class Session(
        val address: String,
        val socket: BluetoothSocket,
        val input: InputStream,
        val output: OutputStream,
        val isV2: Boolean,
        var seq: Byte = 0,
        var idleJob: Job? = null
    ) {
        fun nextSeq(): Byte {
            val current = seq
            seq = ((seq.toInt() + 1) and 0x01).toByte()
            return current
        }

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
        val hasV1 = uuids.any { it.uuid == SonyMdrPackets.UUID_MDR_V1 }
        val hasV2 = uuids.any { it.uuid == SonyMdrPackets.UUID_MDR_V2 }
        val lower = displayName.lowercase()
        val matchesName = lower.contains("wh-1000xm") ||
            lower.contains("wf-1000xm") ||
            lower.contains("linkbuds") ||
            lower.contains("ult wear")

        if (!hasV1 && !hasV2 && !matchesName) return null

        return if (lower.contains("wf-") || lower.contains("linkbuds")) {
            HeadphoneModel.SONY_WF_XM
        } else {
            HeadphoneModel.SONY_WH_XM
        }
    }

    override suspend fun queryState(
        device: BluetoothDevice,
        model: HeadphoneModel
    ): ProtocolResult = withSession(device) { session ->
        val payload = if (session.isV2) {
            SonyMdrPackets.buildNcAsmGetV2()
        } else {
            SonyMdrPackets.buildNcAsmGetV1()
        }
        val dataType = if (session.isV2) SonyMdrPackets.TYPE_DATA_MDR_V2 else SonyMdrPackets.TYPE_DATA_MDR
        val frame = SonyMdrPackets.buildFrame(dataType, session.nextSeq(), payload)
        withContext(Dispatchers.IO) {
            session.output.write(frame)
            session.output.flush()
        }
        val mode = readMode(session, READ_TIMEOUT_MS)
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
            val payload = if (session.isV2) {
                SonyMdrPackets.buildNcAsmSetV2(mode)
            } else {
                SonyMdrPackets.buildNcAsmSetV1(mode)
            }
            val dataType = if (session.isV2) SonyMdrPackets.TYPE_DATA_MDR_V2 else SonyMdrPackets.TYPE_DATA_MDR
            val frame = SonyMdrPackets.buildFrame(dataType, session.nextSeq(), payload)
            withContext(Dispatchers.IO) {
                session.output.write(frame)
                session.output.flush()
            }
            val reportedMode = readMode(session, READ_TIMEOUT_MS)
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
                        detail = "Не удалось открыть RFCOMM Sony MDR"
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
        val candidates: List<Pair<UUID, Boolean>> = buildList {
            if (uuids.contains(SonyMdrPackets.UUID_MDR_V2)) add(SonyMdrPackets.UUID_MDR_V2 to true)
            if (uuids.contains(SonyMdrPackets.UUID_MDR_V1)) add(SonyMdrPackets.UUID_MDR_V1 to false)
            if (isEmpty()) {
                add(SonyMdrPackets.UUID_MDR_V2 to true)
                add(SonyMdrPackets.UUID_MDR_V1 to false)
            }
        }

        for ((uuid, isV2) in candidates) {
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
                    output = socket.outputStream,
                    isV2 = isV2
                )
            }
        }
        null
    }

    private suspend fun readMode(session: Session, timeoutMs: Long): NoiseControlMode? =
        withContext(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + timeoutMs
            val accumulator = ByteArrayOutputStream()
            var inFrame = false

            while (System.currentTimeMillis() < deadline) {
                try {
                    val available = session.input.available()
                    if (available > 0) {
                        val b = session.input.read()
                        if (b == -1) break
                        val byte = b.toByte()
                        if (byte == SonyMdrPackets.START_BYTE) {
                            accumulator.reset()
                            accumulator.write(b)
                            inFrame = true
                        } else if (inFrame) {
                            accumulator.write(b)
                            if (byte == SonyMdrPackets.END_BYTE) {
                                inFrame = false
                                val frame = SonyMdrPackets.parseFrame(accumulator.toByteArray())
                                if (frame != null && frame.dataType != SonyMdrPackets.TYPE_ACK) {
                                    // Acknowledge data frames from headphones
                                    try {
                                        val ack = SonyMdrPackets.buildAck(frame.seq)
                                        session.output.write(ack)
                                        session.output.flush()
                                    } catch (_: Throwable) {
                                    }
                                    val mode = SonyMdrPackets.parseNcAsmPayload(frame.payload)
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
        private const val READ_TIMEOUT_MS = 1_200L
        private const val IDLE_TIMEOUT_MS = 25_000L
    }
}
