package com.bluetoothcontroller.app.noisecontrol.protocol.sony

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlError
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import com.bluetoothcontroller.app.noisecontrol.protocol.HeadphoneEvent
import com.bluetoothcontroller.app.noisecontrol.protocol.HeadphoneProtocolAdapter
import com.bluetoothcontroller.app.noisecontrol.protocol.ProtocolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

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
        val writeMutex: Mutex = Mutex(),
        val events: MutableSharedFlow<NoiseControlMode> = MutableSharedFlow(extraBufferCapacity = 64),
        val activeMonitors: AtomicInteger = AtomicInteger(0),
        val closed: CompletableDeferred<Throwable?> = CompletableDeferred(),
        var seq: Byte = 0,
        var readerJob: Job? = null,
        var idleJob: Job? = null
    ) {
        @Volatile
        var latestMode: NoiseControlMode? = null

        private fun nextSeqLocked(): Byte {
            val current = seq
            seq = ((seq.toInt() + 1) and 0x01).toByte()
            return current
        }

        suspend fun sendCommand(payload: ByteArray) {
            writeMutex.withLock {
                val dataType = if (isV2) SonyMdrPackets.TYPE_DATA_MDR_V2 else SonyMdrPackets.TYPE_DATA_MDR
                val frame = SonyMdrPackets.buildFrame(dataType, nextSeqLocked(), payload)
                withContext(Dispatchers.IO) {
                    output.write(frame)
                    output.flush()
                }
            }
        }

        suspend fun sendAck(frameSeq: Byte) {
            writeMutex.withLock {
                val ack = SonyMdrPackets.buildAck(frameSeq)
                withContext(Dispatchers.IO) {
                    output.write(ack)
                    output.flush()
                }
            }
        }

        fun isAlive(): Boolean = !closed.isCompleted && try {
            socket.isConnected
        } catch (_: Throwable) {
            false
        }

        fun beginMonitoring() {
            activeMonitors.incrementAndGet()
            idleJob?.cancel()
            idleJob = null
        }

        fun close() {
            idleJob?.cancel()
            idleJob = null
            try {
                socket.close()
            } catch (_: Throwable) {
            }
            readerJob?.cancel()
            readerJob = null
            closed.complete(null)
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
    ): ProtocolResult {
        val session = getOrOpenSession(device)
            ?: return ProtocolResult.Failure(
                error = NoiseControlError.CONNECTION_FAILED,
                detail = "Не удалось открыть RFCOMM Sony MDR"
            )

        return try {
            val payload = if (session.isV2) {
                SonyMdrPackets.buildNcAsmGetV2()
            } else {
                SonyMdrPackets.buildNcAsmGetV1()
            }
            val mode = coroutineScope {
                val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeoutOrNull(READ_TIMEOUT_MS) {
                        session.events.firstOrNull()
                    }
                }
                session.sendCommand(payload)
                waiter.await()
            }
            touchSession(session)
            ProtocolResult.Success(mode = mode ?: session.latestMode, detectedModel = model)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            invalidateSession(session)
            ProtocolResult.Failure(
                error = NoiseControlError.CONNECTION_FAILED,
                detail = t.message ?: t.javaClass.simpleName
            )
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
        val session = getOrOpenSession(device)
            ?: return ProtocolResult.Failure(
                error = NoiseControlError.CONNECTION_FAILED,
                detail = "Не удалось открыть RFCOMM Sony MDR"
            )

        return try {
            val payload = if (session.isV2) {
                SonyMdrPackets.buildNcAsmSetV2(mode)
            } else {
                SonyMdrPackets.buildNcAsmSetV1(mode)
            }
            val reportedMode = coroutineScope {
                val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeoutOrNull(READ_TIMEOUT_MS) {
                        session.events.firstOrNull()
                    }
                }
                session.sendCommand(payload)
                waiter.await()
            }
            touchSession(session)
            ProtocolResult.Success(mode = reportedMode ?: mode, detectedModel = model)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            invalidateSession(session)
            ProtocolResult.Failure(
                error = NoiseControlError.CONNECTION_FAILED,
                detail = t.message ?: t.javaClass.simpleName
            )
        }
    }

    override suspend fun monitorDevice(
        device: BluetoothDevice,
        model: HeadphoneModel,
        onConnected: () -> Unit,
        onEvent: (HeadphoneEvent) -> Unit
    ): ProtocolResult.Failure {
        val session = getOrOpenSession(device)
            ?: return ProtocolResult.Failure(
                error = NoiseControlError.CONNECTION_FAILED,
                detail = "Не удалось открыть RFCOMM Sony MDR"
            )

        session.beginMonitoring()
        try {
            onConnected()

            session.latestMode?.let { initialMode ->
                onEvent(HeadphoneEvent(address = device.address, mode = initialMode, detectedModel = model))
            }

            val cause = coroutineScope {
                val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    session.events.collect { mode ->
                        onEvent(HeadphoneEvent(address = device.address, mode = mode, detectedModel = model))
                    }
                }
                try {
                    val getPayload = if (session.isV2) {
                        SonyMdrPackets.buildNcAsmGetV2()
                    } else {
                        SonyMdrPackets.buildNcAsmGetV1()
                    }
                    try {
                        session.sendCommand(getPayload)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        invalidateSession(session)
                        return@coroutineScope t
                    }
                    session.closed.await()
                } finally {
                    collector.cancel()
                }
            }

            return ProtocolResult.Failure(
                error = NoiseControlError.CONNECTION_FAILED,
                detail = cause?.message ?: "Sony MDR session closed"
            )
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            endMonitoring(session)
        }
    }

    override fun closeSession(address: String) {
        sessions.remove(address)?.close()
    }

    private suspend fun getOrOpenSession(device: BluetoothDevice): Session? {
        val address = device.address
        val mutex = mutexes.getOrPut(address) { Mutex() }
        return mutex.withLock {
            val existing = sessions[address]
            if (existing != null && existing.isAlive()) {
                if (existing.activeMonitors.get() == 0) {
                    resetIdleTimer(existing)
                }
                return@withLock existing
            }
            existing?.close()
            sessions.remove(address)
            val opened = openSession(device) ?: return@withLock null
            sessions[address] = opened
            startReader(opened)
            if (opened.activeMonitors.get() == 0) {
                resetIdleTimer(opened)
            }
            opened
        }
    }

    private fun startReader(session: Session) {
        session.readerJob = scope.launch {
            val parser = SonyMdrStreamParser()
            val buffer = ByteArray(512)
            var failure: Throwable? = null
            try {
                while (true) {
                    val count = session.input.read(buffer)
                    if (count == -1) break
                    if (count > 0) {
                        val frames = parser.feed(buffer, count)
                        for (frame in frames) {
                            if (frame.dataType != SonyMdrPackets.TYPE_ACK) {
                                try {
                                    session.sendAck(frame.seq)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                }
                                val mode = SonyMdrPackets.parseNcAsmPayload(frame.payload)
                                if (mode != null) {
                                    session.latestMode = mode
                                    session.events.tryEmit(mode)
                                }
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                failure = t
            } finally {
                sessions.remove(session.address, session)
                session.idleJob?.cancel()
                session.idleJob = null
                try {
                    session.socket.close()
                } catch (_: Throwable) {
                }
                session.closed.complete(failure)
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
            } catch (ce: CancellationException) {
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
                throw ce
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

    private fun touchSession(session: Session) {
        if (session.activeMonitors.get() == 0 && session.isAlive()) {
            resetIdleTimer(session)
        }
    }

    private fun endMonitoring(session: Session) {
        val remaining = session.activeMonitors.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0 && session.isAlive()) {
            resetIdleTimer(session)
        }
    }

    private fun invalidateSession(session: Session) {
        sessions.remove(session.address, session)
        session.close()
    }

    private fun resetIdleTimer(session: Session) {
        session.idleJob?.cancel()
        session.idleJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            val mutex = mutexes[session.address]
            if (mutex != null) {
                mutex.withLock {
                    if (sessions[session.address] === session && session.activeMonitors.get() == 0) {
                        session.close()
                        sessions.remove(session.address, session)
                    }
                }
            } else if (session.activeMonitors.get() == 0) {
                session.close()
                sessions.remove(session.address, session)
            }
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 4_000L
        private const val READ_TIMEOUT_MS = 1_200L
        private const val IDLE_TIMEOUT_MS = 25_000L
    }
}
