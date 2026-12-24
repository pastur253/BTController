package com.bluetoothcontroller.app.noisecontrol.protocol.airpods

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import android.util.Log
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneBatteryInfo
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlError
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Constructor
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AirPodsL2capTransport {
    private val tag = "AirPodsL2capTransport"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = ConcurrentHashMap<String, Session>()
    private val mutexes = ConcurrentHashMap<String, Mutex>()

    sealed class ConnectResult {
        data class Connected(val session: Session, val isReused: Boolean) : ConnectResult()
        data class Failed(val error: NoiseControlError, val detail: String) : ConnectResult()
    }

    class Session(
        val address: String,
        val socket: BluetoothSocket,
        val input: InputStream,
        val output: OutputStream,
        val strategyUsed: String,
        val writeMutex: Mutex = Mutex(),
        val events: MutableSharedFlow<AapParsedEvent> = MutableSharedFlow(extraBufferCapacity = 64),
        val activeMonitors: AtomicInteger = AtomicInteger(0),
        val closed: CompletableDeferred<Throwable?> = CompletableDeferred(),
        var readerJob: Job? = null,
        var idleJob: Job? = null
    ) {
        @Volatile
        var latestMode: NoiseControlMode? = null

        @Volatile
        var latestBattery: HeadphoneBatteryInfo? = null

        fun isAlive(): Boolean {
            return !closed.isCompleted && try {
                socket.isConnected
            } catch (_: Throwable) {
                false
            }
        }

        suspend fun write(packet: ByteArray) {
            writeMutex.withLock {
                withContext(Dispatchers.IO) {
                    output.write(packet)
                    output.flush()
                }
            }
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

    private fun mutexFor(address: String): Mutex {
        return mutexes.getOrPut(address) { Mutex() }
    }

    suspend fun getOrOpenSession(
        device: BluetoothDevice,
        model: HeadphoneModel
    ): ConnectResult {
        val address = device.address
        return mutexFor(address).withLock {
            val existing = sessions[address]
            if (existing != null && existing.isAlive()) {
                if (existing.activeMonitors.get() == 0) {
                    resetIdleTimer(existing)
                }
                return@withLock ConnectResult.Connected(existing, isReused = true)
            }

            existing?.close()
            sessions.remove(address)

            when (val result = connect(device, model)) {
                is ConnectResult.Connected -> {
                    sessions[address] = result.session
                    if (result.session.activeMonitors.get() == 0) {
                        resetIdleTimer(result.session)
                    }
                    result
                }
                is ConnectResult.Failed -> result
            }
        }
    }

    fun touchSession(session: Session) {
        if (session.activeMonitors.get() == 0 && session.isAlive()) {
            resetIdleTimer(session)
        }
    }

    fun endMonitoring(session: Session) {
        val remaining = session.activeMonitors.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0 && session.isAlive()) {
            resetIdleTimer(session)
        }
    }

    fun invalidateSession(session: Session) {
        sessions.remove(session.address, session)
        session.close()
    }

    fun closeSession(address: String) {
        sessions.remove(address)?.close()
    }

    private fun startReader(session: Session) {
        session.readerJob = scope.launch {
            val buffer = ByteArray(512)
            var failure: Throwable? = null
            try {
                while (true) {
                    val count = session.input.read(buffer)
                    if (count == -1) break
                    if (count > 0) {
                        val parsed = AirPodsAapPackets.parsePackets(buffer, count)
                        for (evt in parsed) {
                            if (evt.mode != null) session.latestMode = evt.mode
                            if (evt.battery != null) session.latestBattery = evt.battery
                            session.events.tryEmit(evt)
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

    @SuppressLint("MissingPermission")
    private suspend fun connect(device: BluetoothDevice, model: HeadphoneModel): ConnectResult =
        withContext(Dispatchers.IO) {
            val errors = mutableListOf<String>()

            val strategies: List<Pair<String, () -> BluetoothSocket?>> = listOf(
                "createL2capSocket" to {
                    try {
                        createViaMethod(device, "createL2capSocket")
                    } catch (_: NoSuchMethodException) {
                        createViaCtor(device, auth = true, encrypt = true, uuid = null)
                    }
                },
                "createInsecureL2capSocket" to {
                    try {
                        createViaMethod(device, "createInsecureL2capSocket")
                    } catch (_: NoSuchMethodException) {
                        createViaCtor(device, auth = false, encrypt = false, uuid = null)
                    }
                },
                "ctor(auth=true,uuid=AAP)" to {
                    createViaCtor(device, auth = true, encrypt = true, uuid = ParcelUuid(AirPodsAapPackets.AAP_UUID))
                },
                "ctor(auth=false,uuid=AAP)" to {
                    createViaCtor(device, auth = false, encrypt = false, uuid = ParcelUuid(AirPodsAapPackets.AAP_UUID))
                }
            )

            var sawBlockedSignature = false

            for ((name, factory) in strategies) {
                val socket = try {
                    factory()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    val unwrapped = t.cause ?: t
                    val msg = unwrapped.message ?: unwrapped.javaClass.simpleName
                    Log.w(tag, "L2CAP strategy [$name] creation failed: $msg")
                    if (isBlockedError(unwrapped)) sawBlockedSignature = true
                    errors.add("$name:create($msg)")
                    continue
                }

                if (socket == null) {
                    Log.w(tag, "L2CAP strategy [$name] returned null socket")
                    errors.add("$name:null")
                    continue
                }

                val (connected, connectError) = connectSocketWithTimeout(socket, CONNECT_TIMEOUT_MS)
                if (!connected) {
                    val msg = connectError ?: "failed"
                    Log.w(tag, "L2CAP strategy [$name] connect failed: $msg")
                    if (msg.contains("timeout") || msg.contains("permission") ||
                        msg.contains("read failed") || msg.contains("connection refused") ||
                        msg.contains("socket might closed") || msg.contains("invalid") ||
                        msg.contains("psm") || msg.contains("not allowed") || msg.contains("l2cap")
                    ) {
                        sawBlockedSignature = true
                    }
                    errors.add("$name:$msg")
                    continue
                }

                var session: Session? = null
                return@withContext try {
                    val input = socket.inputStream
                    val output = socket.outputStream
                    session = Session(
                        address = device.address,
                        socket = socket,
                        input = input,
                        output = output,
                        strategyUsed = name
                    )
                    // Start reader BEFORE handshake so initial notifications are captured
                    startReader(session)
                    performHandshake(session, model)
                    Log.i(tag, "AirPods AAP L2CAP connected via [$name]")
                    ConnectResult.Connected(session, isReused = false)
                } catch (ce: CancellationException) {
                    session?.close()
                    try {
                        socket.close()
                    } catch (_: Throwable) {
                    }
                    throw ce
                } catch (t: Throwable) {
                    session?.close()
                    try {
                        socket.close()
                    } catch (_: Throwable) {
                    }
                    val msg = t.message ?: t.javaClass.simpleName
                    Log.w(tag, "L2CAP strategy [$name] handshake failed: $msg")
                    errors.add("$name:handshake($msg)")
                    continue
                }
            }

            val summary = errors.joinToString(" | ")
            val errorType = if (sawBlockedSignature || errors.isNotEmpty()) {
                NoiseControlError.L2CAP_BLOCKED_BY_OS
            } else {
                NoiseControlError.CONNECTION_FAILED
            }
            Log.w(tag, "All L2CAP strategies failed: $summary")
            ConnectResult.Failed(
                error = errorType,
                detail = summary.ifBlank { "Classic L2CAP PSM 0x1001 недоступен" }
            )
        }

    @SuppressLint("MissingPermission")
    private suspend fun connectSocketWithTimeout(
        socket: BluetoothSocket,
        timeoutMs: Long
    ): Pair<Boolean, String?> = withContext(Dispatchers.IO) {
        val timedOut = AtomicBoolean(false)
        val watchdog = scope.launch {
            delay(timeoutMs)
            timedOut.set(true)
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
        try {
            socket.connect()
            true to null
        } catch (ce: CancellationException) {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
            throw ce
        } catch (t: Throwable) {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
            if (timedOut.get()) {
                false to "timeout(${timeoutMs}ms)"
            } else {
                false to (t.message ?: t.javaClass.simpleName)
            }
        } finally {
            watchdog.cancel()
        }
    }

    private suspend fun performHandshake(session: Session, model: HeadphoneModel) {
        session.write(AirPodsAapPackets.HANDSHAKE)
        delay(80)

        if (model == HeadphoneModel.AIRPODS_PRO_2 || model == HeadphoneModel.AIRPODS_4_ANC) {
            session.write(AirPodsAapPackets.ENABLE_FEATURES)
            delay(80)
        }

        session.write(AirPodsAapPackets.REQUEST_NOTIFICATIONS)
        delay(80)
    }

    private fun createViaMethod(device: BluetoothDevice, methodName: String): BluetoothSocket? {
        val method = device.javaClass.getDeclaredMethod(methodName, Int::class.javaPrimitiveType)
        method.isAccessible = true
        return method.invoke(device, AirPodsAapPackets.AAP_PSM) as? BluetoothSocket
    }

    private fun createViaCtor(
        device: BluetoothDevice,
        auth: Boolean,
        encrypt: Boolean,
        uuid: ParcelUuid?
    ): BluetoothSocket {
        val ctor: Constructor<BluetoothSocket> = BluetoothSocket::class.java.getDeclaredConstructor(
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            BluetoothDevice::class.java,
            Int::class.javaPrimitiveType,
            ParcelUuid::class.java
        )
        ctor.isAccessible = true
        return ctor.newInstance(
            TYPE_L2CAP,
            -1,
            auth,
            encrypt,
            device,
            AirPodsAapPackets.AAP_PSM,
            uuid
        )
    }

    private fun isBlockedError(t: Throwable): Boolean {
        if (t is SecurityException || t is NoSuchMethodException) return true
        val msg = (t.message ?: "").lowercase()
        return msg.contains("permission") ||
            msg.contains("read failed") ||
            msg.contains("connection refused") ||
            msg.contains("socket might closed") ||
            msg.contains("invalid") ||
            msg.contains("psm") ||
            msg.contains("not allowed") ||
            msg.contains("l2cap")
    }

    companion object {
        private const val TYPE_L2CAP = 3 // BluetoothSocket.TYPE_L2CAP
        private const val CONNECT_TIMEOUT_MS = 2_500L
        private const val IDLE_TIMEOUT_MS = 25_000L
    }
}
