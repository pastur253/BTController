package com.bluetoothcontroller.app.noisecontrol.protocol.airpods

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import android.util.Log
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Constructor
import java.util.concurrent.ConcurrentHashMap

class AirPodsL2capTransport {
    private val tag = "AirPodsL2capTransport"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = ConcurrentHashMap<String, Session>()
    private val mutexes = ConcurrentHashMap<String, Mutex>()

    sealed class ConnectResult {
        data class Connected(val session: Session) : ConnectResult()
        data class Failed(val error: NoiseControlError, val detail: String) : ConnectResult()
    }

    class Session(
        val address: String,
        val socket: BluetoothSocket,
        val input: InputStream,
        val output: OutputStream,
        val strategyUsed: String,
        var idleJob: Job? = null
    ) {
        fun isAlive(): Boolean {
            return try {
                socket.isConnected
            } catch (_: Throwable) {
                false
            }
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

    private fun mutexFor(address: String): Mutex {
        return mutexes.getOrPut(address) { Mutex() }
    }

    suspend fun <T> withSession(
        device: BluetoothDevice,
        model: HeadphoneModel,
        block: suspend (Session) -> T,
        onError: suspend (NoiseControlError, String) -> T
    ): T {
        val address = device.address
        return mutexFor(address).withLock {
            val existing = sessions[address]
            val session = if (existing != null && existing.isAlive()) {
                resetIdleTimer(existing)
                existing
            } else {
                existing?.close()
                sessions.remove(address)
                when (val result = connect(device, model)) {
                    is ConnectResult.Connected -> {
                        sessions[address] = result.session
                        resetIdleTimer(result.session)
                        result.session
                    }
                    is ConnectResult.Failed -> {
                        return@withLock onError(result.error, result.detail)
                    }
                }
            }

            try {
                val res = block(session)
                resetIdleTimer(session)
                res
            } catch (t: Throwable) {
                session.close()
                sessions.remove(address)
                val detail = "${session.strategyUsed}: ${t.javaClass.simpleName}: ${t.message ?: "io error"}"
                onError(NoiseControlError.CONNECTION_FAILED, detail)
            }
        }
    }

    fun closeSession(address: String) {
        sessions.remove(address)?.close()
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

    @SuppressLint("MissingPermission")
    private suspend fun connect(device: BluetoothDevice, model: HeadphoneModel): ConnectResult =
        withContext(Dispatchers.IO) {
            val errors = mutableListOf<String>()

            val strategies: List<Pair<String, () -> BluetoothSocket?>> = listOf(
                "createL2capSocket" to { createViaMethod(device, "createL2capSocket") },
                "createInsecureL2capSocket" to { createViaMethod(device, "createInsecureL2capSocket") },
                "ctor(auth=true,uuid=null)" to { createViaCtor(device, auth = true, encrypt = true, uuid = null) },
                "ctor(auth=false,uuid=null)" to { createViaCtor(device, auth = false, encrypt = false, uuid = null) },
                "ctor(auth=true,uuid=AAP)" to { createViaCtor(device, auth = true, encrypt = true, uuid = ParcelUuid(AirPodsAapPackets.AAP_UUID)) }
            )

            var sawBlockedSignature = false

            for ((name, factory) in strategies) {
                val socket = try {
                    factory()
                } catch (t: Throwable) {
                    val unwrapped = t.cause ?: t
                    val msg = unwrapped.message ?: unwrapped.javaClass.simpleName
                    Log.d(tag, "L2CAP strategy [$name] creation failed: $msg")
                    if (isBlockedError(unwrapped)) sawBlockedSignature = true
                    errors.add("$name:create($msg)")
                    continue
                }

                if (socket == null) {
                    errors.add("$name:null")
                    continue
                }

                val connected = try {
                    withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
                        socket.connect()
                        true
                    } ?: false
                } catch (t: Throwable) {
                    val msg = t.message ?: t.javaClass.simpleName
                    Log.d(tag, "L2CAP strategy [$name] connect failed: $msg")
                    if (isBlockedError(t)) sawBlockedSignature = true
                    errors.add("$name:conn($msg)")
                    try {
                        socket.close()
                    } catch (_: Throwable) {
                    }
                    continue
                }

                if (!connected) {
                    errors.add("$name:timeout")
                    try {
                        socket.close()
                    } catch (_: Throwable) {
                    }
                    continue
                }

                return@withContext try {
                    val input = socket.inputStream
                    val output = socket.outputStream
                    performHandshake(output, model)
                    Log.i(tag, "AirPods AAP L2CAP connected via [$name]")
                    ConnectResult.Connected(
                        Session(
                            address = device.address,
                            socket = socket,
                            input = input,
                            output = output,
                            strategyUsed = name
                        )
                    )
                } catch (t: Throwable) {
                    try {
                        socket.close()
                    } catch (_: Throwable) {
                    }
                    val msg = t.message ?: t.javaClass.simpleName
                    errors.add("$name:handshake($msg)")
                    continue
                }
            }

            val summary = errors.take(3).joinToString(" | ")
            val errorType = if (sawBlockedSignature || errors.isNotEmpty()) {
                NoiseControlError.L2CAP_BLOCKED_BY_OS
            } else {
                NoiseControlError.CONNECTION_FAILED
            }
            ConnectResult.Failed(
                error = errorType,
                detail = summary.ifBlank { "Classic L2CAP PSM 0x1001 недоступен" }
            )
        }

    private suspend fun performHandshake(output: OutputStream, model: HeadphoneModel) {
        output.write(AirPodsAapPackets.HANDSHAKE)
        output.flush()
        delay(80)

        if (model == HeadphoneModel.AIRPODS_PRO_2 || model == HeadphoneModel.AIRPODS_4_ANC) {
            output.write(AirPodsAapPackets.ENABLE_FEATURES)
            output.flush()
            delay(80)
        }

        output.write(AirPodsAapPackets.REQUEST_NOTIFICATIONS)
        output.flush()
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
        private const val CONNECT_TIMEOUT_MS = 4_000L
        private const val IDLE_TIMEOUT_MS = 25_000L
    }
}
