package com.bluetoothcontroller.app.noisecontrol

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.util.Log
import com.bluetoothcontroller.app.bluetooth.BluetoothController
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlError
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlState
import com.bluetoothcontroller.app.noisecontrol.protocol.ProtocolRegistry
import com.bluetoothcontroller.app.noisecontrol.protocol.ProtocolResult
import com.bluetoothcontroller.app.widget.NoiseControlWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class NoiseControlManager private constructor(private val context: Context) {
    private val tag = "NoiseControlManager"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = NoiseControlPreferences(context)
    private val registry = ProtocolRegistry(context)
    private val refreshMutex = Mutex()

    private val _states = MutableStateFlow<Map<String, NoiseControlState>>(emptyMap())
    val states: StateFlow<Map<String, NoiseControlState>> = _states.asStateFlow()

    private val _widgetTargetAddress = MutableStateFlow<String?>(prefs.getWidgetTargetAddress())
    val widgetTargetAddress: StateFlow<String?> = _widgetTargetAddress.asStateFlow()

    @SuppressLint("MissingPermission")
    fun refreshDevices(syncConnected: Boolean = false): Job {
        return scope.launch {
            val addressesToSync = mutableListOf<String>()
            refreshMutex.withLock {
                val btController = BluetoothController.getInstance(context)
                val adapter = btController.bluetoothAdapter
                if (!btController.hasPermissions() || adapter == null || !adapter.isEnabled) {
                    _states.update { prev ->
                        prev.mapValues { (addr, state) ->
                            state.copy(
                                isConnected = false,
                                isBusy = false,
                                pendingMode = null,
                                error = NoiseControlError.NOT_CONNECTED,
                                errorDetail = null
                            ).also {
                                if (!btController.hasPermissions()) {
                                    registry.closeSession(addr)
                                }
                            }
                        }
                    }
                    return@withLock
                }

                val bonded: Set<BluetoothDevice> = try {
                    adapter.bondedDevices ?: emptySet()
                } catch (e: Exception) {
                    Log.d(tag, "Unable to read bonded devices: ${e.message}")
                    emptySet()
                }

                val prevMap = _states.value
                val nextMap = LinkedHashMap<String, NoiseControlState>()

                for (device in bonded) {
                    val address = device.address
                    val displayName = btController.getDeviceDisplayName(device)
                    val model = registry.resolveModel(device, displayName, prefs)
                    val isConnected = btController.isDeviceConnected(device)
                    val prev = prevMap[address]

                    if (model == null && prev?.model == null) {
                        continue
                    }

                    val effectiveModel = model ?: prev?.model
                    val state = NoiseControlState(
                        address = address,
                        deviceName = displayName,
                        model = effectiveModel,
                        isConnected = isConnected,
                        currentMode = prev?.currentMode ?: prefs.getLastKnownMode(address),
                        pendingMode = if (isConnected) prev?.pendingMode else null,
                        isBusy = if (isConnected) prev?.isBusy == true else false,
                        battery = prev?.battery,
                        error = if (isConnected) (prev?.error ?: NoiseControlError.NONE) else NoiseControlError.NOT_CONNECTED,
                        errorDetail = if (isConnected) prev?.errorDetail else null,
                        lastUpdatedMs = prev?.lastUpdatedMs ?: 0L
                    )
                    nextMap[address] = state

                    if (syncConnected && isConnected && effectiveModel != null) {
                        addressesToSync.add(address)
                    }
                }

                _states.value = nextMap
            }

            notifyWidget()

            if (syncConnected) {
                for (addr in addressesToSync) {
                    syncDevice(addr)
                }
            }
        }
    }

    fun syncDevice(address: String): Job {
        return scope.launch {
            val btController = BluetoothController.getInstance(context)
            if (!btController.hasPermissions()) {
                updateState(address) {
                    it.copy(
                        isBusy = false,
                        pendingMode = null,
                        error = NoiseControlError.PERMISSION_DENIED,
                        errorDetail = "Нет разрешений Bluetooth"
                    )
                }
                notifyWidget()
                return@launch
            }

            val device = try {
                btController.bluetoothAdapter?.getRemoteDevice(address)
            } catch (_: Throwable) {
                null
            } ?: return@launch

            if (!btController.isDeviceConnected(device)) {
                updateState(address) {
                    it.copy(
                        isConnected = false,
                        isBusy = false,
                        pendingMode = null,
                        error = NoiseControlError.NOT_CONNECTED,
                        errorDetail = null
                    )
                }
                notifyWidget()
                return@launch
            }

            val displayName = btController.getDeviceDisplayName(device)
            val model = registry.resolveModel(device, displayName, prefs)
                ?: run {
                    updateState(address) {
                        it.copy(
                            isBusy = false,
                            error = NoiseControlError.UNSUPPORTED_DEVICE,
                            errorDetail = "Модель наушников не определена"
                        )
                    }
                    notifyWidget()
                    return@launch
                }

            val protocolAdapter = registry.adapterFor(model) ?: return@launch

            updateState(address, fallbackName = displayName, fallbackModel = model) {
                it.copy(
                    isConnected = true,
                    isBusy = true,
                    model = model
                )
            }
            notifyWidget()

            val result = protocolAdapter.queryState(device, model)
            applyProtocolResult(address, displayName, model, requestedMode = null, result = result)
            notifyWidget()
        }
    }

    fun setMode(address: String, mode: NoiseControlMode): Job {
        return scope.launch {
            val btController = BluetoothController.getInstance(context)
            if (!btController.hasPermissions()) {
                updateState(address) {
                    it.copy(
                        isBusy = false,
                        pendingMode = null,
                        error = NoiseControlError.PERMISSION_DENIED,
                        errorDetail = "Нет разрешений Bluetooth"
                    )
                }
                notifyWidget()
                return@launch
            }

            val device = try {
                btController.bluetoothAdapter?.getRemoteDevice(address)
            } catch (_: Throwable) {
                null
            } ?: return@launch

            val displayName = btController.getDeviceDisplayName(device)
            if (!btController.isDeviceConnected(device)) {
                updateState(address, fallbackName = displayName) {
                    it.copy(
                        isConnected = false,
                        isBusy = false,
                        pendingMode = null,
                        error = NoiseControlError.NOT_CONNECTED,
                        errorDetail = null
                    )
                }
                notifyWidget()
                return@launch
            }

            val model = registry.resolveModel(device, displayName, prefs)
                ?: run {
                    updateState(address, fallbackName = displayName) {
                        it.copy(
                            isBusy = false,
                            pendingMode = null,
                            error = NoiseControlError.UNSUPPORTED_DEVICE,
                            errorDetail = "Модель наушников не определена"
                        )
                    }
                    notifyWidget()
                    return@launch
                }

            if (!model.supportedModes.contains(mode)) {
                updateState(address, fallbackName = displayName, fallbackModel = model) {
                    it.copy(
                        isBusy = false,
                        pendingMode = null,
                        error = NoiseControlError.UNSUPPORTED_DEVICE,
                        errorDetail = "Режим ${mode.labelRu} недоступен для ${model.displayName}"
                    )
                }
                notifyWidget()
                return@launch
            }

            val protocolAdapter = registry.adapterFor(model) ?: return@launch

            updateState(address, fallbackName = displayName, fallbackModel = model) {
                it.copy(
                    isConnected = true,
                    model = model,
                    isBusy = true,
                    pendingMode = mode,
                    error = NoiseControlError.NONE,
                    errorDetail = null
                )
            }
            notifyWidget()

            val result = protocolAdapter.setMode(device, model, mode)
            applyProtocolResult(address, displayName, model, requestedMode = mode, result = result)
            notifyWidget()
        }
    }

    private fun applyProtocolResult(
        address: String,
        displayName: String,
        fallbackModel: HeadphoneModel,
        requestedMode: NoiseControlMode?,
        result: ProtocolResult
    ) {
        val now = System.currentTimeMillis()
        when (result) {
            is ProtocolResult.Success -> {
                val resolvedModel = result.detectedModel?.also {
                    if (prefs.getManualModel(address) == null) {
                        prefs.saveDetectedModel(address, it)
                    }
                } ?: fallbackModel
                val resolvedMode = result.mode ?: requestedMode
                if (resolvedMode != null) {
                    prefs.saveLastKnownMode(address, resolvedMode)
                }
                updateState(address, fallbackName = displayName, fallbackModel = resolvedModel) {
                    it.copy(
                        isConnected = true,
                        model = prefs.getManualModel(address) ?: resolvedModel,
                        currentMode = resolvedMode ?: it.currentMode,
                        pendingMode = null,
                        isBusy = false,
                        battery = result.battery ?: it.battery,
                        error = NoiseControlError.NONE,
                        errorDetail = null,
                        lastUpdatedMs = now
                    )
                }
            }
            is ProtocolResult.Failure -> {
                val resolvedModel = result.detectedModel?.also {
                    if (prefs.getManualModel(address) == null) {
                        prefs.saveDetectedModel(address, it)
                    }
                } ?: fallbackModel
                updateState(address, fallbackName = displayName, fallbackModel = resolvedModel) {
                    it.copy(
                        isConnected = result.error != NoiseControlError.NOT_CONNECTED,
                        model = prefs.getManualModel(address) ?: resolvedModel,
                        pendingMode = null,
                        isBusy = false,
                        battery = result.battery ?: it.battery,
                        error = result.error,
                        errorDetail = result.detail,
                        lastUpdatedMs = now
                    )
                }
            }
        }
    }

    fun resolveWidgetState(): NoiseControlState? {
        val map = _states.value
        val target = _widgetTargetAddress.value
        if (!target.isNullOrBlank()) {
            map[target]?.let { return it }
            // Target may not yet be in memory (e.g., cold start of widget receiver)
            val btController = BluetoothController.getInstance(context)
            val device = try {
                if (btController.hasPermissions()) {
                    btController.bluetoothAdapter?.getRemoteDevice(target)
                } else null
            } catch (_: Throwable) {
                null
            }
            if (device != null) {
                val name = btController.getDeviceDisplayName(device)
                val model = registry.resolveModel(device, name, prefs)
                val connected = btController.isDeviceConnected(device)
                return NoiseControlState(
                    address = target,
                    deviceName = name,
                    model = model,
                    isConnected = connected,
                    currentMode = prefs.getLastKnownMode(target),
                    error = if (connected) NoiseControlError.NONE else NoiseControlError.NOT_CONNECTED
                )
            }
            return null
        }

        if (map.isEmpty()) {
            return resolveAutoStateColdStart()
        }

        return map.values.firstOrNull { it.isConnected && it.model != null }
            ?: map.values.firstOrNull { it.model != null }
    }

    @SuppressLint("MissingPermission")
    private fun resolveAutoStateColdStart(): NoiseControlState? {
        val btController = BluetoothController.getInstance(context)
        if (!btController.hasPermissions()) return null
        val bonded = try {
            btController.bluetoothAdapter?.bondedDevices ?: emptySet()
        } catch (_: Throwable) {
            return null
        }

        var firstSupportedDisconnected: NoiseControlState? = null
        for (device in bonded) {
            val name = btController.getDeviceDisplayName(device)
            val model = registry.resolveModel(device, name, prefs) ?: continue
            val connected = btController.isDeviceConnected(device)
            val state = NoiseControlState(
                address = device.address,
                deviceName = name,
                model = model,
                isConnected = connected,
                currentMode = prefs.getLastKnownMode(device.address),
                error = if (connected) NoiseControlError.NONE else NoiseControlError.NOT_CONNECTED
            )
            if (connected) return state
            if (firstSupportedDisconnected == null) firstSupportedDisconnected = state
        }
        return firstSupportedDisconnected
    }

    fun setManualModel(address: String, model: HeadphoneModel?) {
        prefs.setManualModel(address, model)
        if (model == null) {
            registry.closeSession(address)
            _states.update { it - address }
        } else {
            val existing = _states.value[address]
            val btController = BluetoothController.getInstance(context)
            val device = try {
                if (btController.hasPermissions()) btController.bluetoothAdapter?.getRemoteDevice(address) else null
            } catch (_: Throwable) {
                null
            }
            val name = existing?.deviceName
                ?: device?.let { btController.getDeviceDisplayName(it) }
                ?: address
            val connected = device?.let { btController.isDeviceConnected(it) } ?: false
            _states.update { current ->
                current + (address to (existing ?: NoiseControlState(address = address, deviceName = name)).copy(
                    deviceName = name,
                    model = model,
                    isConnected = connected,
                    error = if (connected) NoiseControlError.NONE else NoiseControlError.NOT_CONNECTED,
                    errorDetail = null
                ))
            }
        }
        refreshDevices(syncConnected = false)
    }

    fun setWidgetTargetAddress(address: String?) {
        prefs.setWidgetTargetAddress(address)
        _widgetTargetAddress.value = address
        notifyWidget()
    }

    fun onConnectionEvent(address: String?, connected: Boolean): Job {
        if (!connected && address != null) {
            registry.closeSession(address)
        }
        return refreshDevices(syncConnected = connected)
    }

    private fun updateState(
        address: String,
        fallbackName: String = address,
        fallbackModel: HeadphoneModel? = null,
        transform: (NoiseControlState) -> NoiseControlState
    ) {
        _states.update { current ->
            val base = current[address] ?: NoiseControlState(
                address = address,
                deviceName = fallbackName,
                model = fallbackModel
            )
            current + (address to transform(base))
        }
    }

    private fun notifyWidget() {
        try {
            NoiseControlWidgetProvider.updateAllWidgets(context)
        } catch (e: Exception) {
            Log.d(tag, "Failed to update noise control widgets: ${e.message}")
        }
    }

    companion object {
        @Volatile
        private var instance: NoiseControlManager? = null

        fun getInstance(context: Context): NoiseControlManager {
            return instance ?: synchronized(this) {
                instance ?: NoiseControlManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
