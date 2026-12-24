package com.bluetoothcontroller.app.noisecontrol.protocol.samsung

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
        val writeMutex: Mutex = Mutex(),
        val events: MutableSharedFlow<NoiseControlMode> = MutableSharedFlow(extraBufferCapacity = 64),
        val activeMonitors: AtomicInteger = AtomicInteger(0),
        val closed: CompletableDeferred<Throwable?> = CompletableDeferred(),
        var readerJob: Job? = null,
        var idleJob: Job? = null
    ) {
        @Volatile
        var latestMode: NoiseControlMode? = null

        suspend fun write(packet: ByteArray) {
            writeMutex.withLock {
                withContext(Dispatchers.IO) {
                    output.write(packet)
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
    ): ProtocolResult {
        val (session, isReused) = getOrOpenSession(device)
            ?: return ProtocolResult.Failure(
                error = NoiseControlError.CONNECTION_FAILED,
                detail = "Не удалось открыть RFCOMM Galaxy Buds"
            )

        return try {
            val mode = if (!isReused || session.latestMode == null) {
                withTimeoutOrNull(READ_TIMEOUT_MS) {
                    session.events.firstOrNull()
                } ?: session.latestMode
            } else {
                session.latestMode
            }
            touchSession(session)
            ProtocolResult.Success(mode = mode, detectedModel = model)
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
        val (session, _) = getOrOpenSession(device)
            ?: return ProtocolResult.Failure(
                error = NoiseControlError.CONNECTION_FAILED,
                detail = "Не удалось открыть RFCOMM Galaxy Buds"
            )

        return try {
            val packet = GalaxyBudsPackets.buildSetNoiseControlPacket(mode)
            val reportedMode = coroutineScope {
                val waiter = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeoutOrNull(READ_TIMEOUT_MS) {
                        session.events.firstOrNull()
                    }
                }
                session.write(packet)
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
        val (session, _) = getOrOpenSession(device)
            ?: return ProtocolResult.Failure(
                error = NoiseControlError.CONNECTION_FAILED,
                detail = "Не удалось открыть RFCOMM Galaxy Buds"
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
                    session.closed.await()
                } finally {
                    collector.cancel()
                }
            }

            return ProtocolResult.Failure(
                error = NoiseControlError.CONNECTION_FAILED,
                detail = cause?.message ?: "Galaxy Buds session closed"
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

    private suspend fun getOrOpenSession(device: BluetoothDevice): Pair<Session, Boolean>? {
        val address = device.address
        val mutex = mutexes.getOrPut(address) { Mutex() }
        return mutex.withLock {
            val existing = sessions[address]
            if (existing != null && existing.isAlive()) {
                if (existing.activeMonitors.get() == 0) {
                    resetIdleTimer(existing)
                }
                return@withLock existing to true
            }
            existing?.close()
            sessions.remove(address)
            val opened = openSession(device) ?: return@withLock null
            sessions[address] = opened
            startReader(opened)
            if (opened.activeMonitors.get() == 0) {
                resetIdleTimer(opened)
            }
            opened to false
        }
    }

    private fun startReader(session: Session) {
        session.readerJob = scope.launch {
            val parser = GalaxyBudsStreamParser()
            val buffer = ByteArray(512)
            var failure: Throwable? = null
            try {
                while (true) {
                    val count = session.input.read(buffer)
                    if (count == -1) break
                    if (count > 0) {
                        val frames = parser.feed(buffer, count)
                        for (frame in frames) {
                            val mode = GalaxyBudsPackets.parseNoiseControlUpdate(frame)
                            if (mode != null) {
                                session.latestMode = mode
                                session.events.tryEmit(mode)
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
                    output = socket.outputStream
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
        private const val READ_TIMEOUT_MS = 1_000L
        private const val IDLE_TIMEOUT_MS = 25_000L
    }
}
