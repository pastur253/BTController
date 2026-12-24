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
import com.bluetoothcontroller.app.noisecontrol.protocol.HeadphoneEvent
import com.bluetoothcontroller.app.noisecontrol.protocol.ProtocolRegistry
import com.bluetoothcontroller.app.noisecontrol.protocol.ProtocolResult
import com.bluetoothcontroller.app.widget.NoiseControlWidgetProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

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

    private val _backgroundMonitoringEnabled = MutableStateFlow(prefs.isBackgroundMonitoringEnabled())
    val backgroundMonitoringEnabled: StateFlow<Boolean> = _backgroundMonitoringEnabled.asStateFlow()

    private val appInForeground = AtomicBoolean(false)
    private val monitorJobs = ConcurrentHashMap<String, Job>()
    private val monitorModels = ConcurrentHashMap<String, HeadphoneModel>()
    private val nonRetryableBlocked = ConcurrentHashMap.newKeySet<String>()

    fun setAppInForeground(inForeground: Boolean) {
        appInForeground.set(inForeground)
        reconcileMonitoring()
    }

    fun setBackgroundMonitoringEnabled(enabled: Boolean) {
        prefs.setBackgroundMonitoringEnabled(enabled)
        _backgroundMonitoringEnabled.value = enabled
        reconcileMonitoring()
    }

    @SuppressLint("MissingPermission")
    fun reconcileMonitoring() {
        val btController = BluetoothController.getInstance(context)
        val adapter = btController.bluetoothAdapter
        if (!btController.hasPermissions() || adapter == null || !adapter.isEnabled) {
            stopAllMonitors(closeSessions = true)
            NoiseControlMonitorService.stop(context)
            return
        }

        val shouldMonitor = appInForeground.get() || _backgroundMonitoringEnabled.value
        if (!shouldMonitor) {
            stopAllMonitors(closeSessions = false)
            NoiseControlMonitorService.stop(context)
            return
        }

        val eligible = _states.value.entries
            .mapNotNull { (addr, state) ->
                val model = state.model
                if (state.isConnected && model != null && !nonRetryableBlocked.contains(addr)) {
                    addr to model
                } else {
                    null
                }
            }
            .toMap()

        // Stop monitors that are no longer eligible or whose model changed
        val currentAddresses = monitorJobs.keys.toList()
        for (addr in currentAddresses) {
            val targetModel = eligible[addr]
            if (targetModel == null) {
                cancelMonitor(addr, closeSession = false)
            } else if (monitorModels[addr] != targetModel) {
                cancelMonitor(addr, closeSession = true)
            }
        }

        // Start monitors for newly eligible devices
        for ((addr, model) in eligible) {
            val existingJob = monitorJobs[addr]
            if (existingJob == null || !existingJob.isActive) {
                startMonitorLoop(addr, model)
            }
        }

        if (_backgroundMonitoringEnabled.value && eligible.isNotEmpty()) {
            NoiseControlMonitorService.startIfAllowed(context)
        } else {
            NoiseControlMonitorService.stop(context)
        }
    }

    private fun stopAllMonitors(closeSessions: Boolean) {
        val addresses = monitorJobs.keys.toList()
        for (addr in addresses) {
            cancelMonitor(addr, closeSession = closeSessions)
        }
        if (closeSessions) {
            for (addr in _states.value.keys) {
                registry.closeSession(addr)
            }
        }
        _states.update { current ->
            if (current.values.none { it.isMonitoring }) {
                current
            } else {
                current.mapValues { (_, state) ->
                    if (state.isMonitoring) state.copy(isMonitoring = false) else state
                }
            }
        }
    }

    private fun cancelMonitor(address: String, closeSession: Boolean) {
        monitorJobs.remove(address)?.cancel()
        monitorModels.remove(address)
        if (closeSession) {
            registry.closeSession(address)
        }
        _states.update { current ->
            val existing = current[address] ?: return@update current
            if (!existing.isMonitoring) current else current + (address to existing.copy(isMonitoring = false))
        }
    }

    private fun startMonitorLoop(address: String, model: HeadphoneModel) {
        monitorModels[address] = model
        val job = scope.launch {
            var backoffMs = MONITOR_BACKOFF_INITIAL_MS
            try {
                while (isActive) {
                    val btController = BluetoothController.getInstance(context)
                    val adapter = btController.bluetoothAdapter
                    if (!btController.hasPermissions() || adapter == null || !adapter.isEnabled) {
                        break
                    }
                    if (!appInForeground.get() && !_backgroundMonitoringEnabled.value) {
                        break
                    }

                    val device = try {
                        adapter.getRemoteDevice(address)
                    } catch (_: Throwable) {
                        null
                    } ?: break

                    if (!btController.isDeviceConnected(device)) {
                        updateState(address) {
                            it.copy(
                                isConnected = false,
                                isMonitoring = false,
                                pendingMode = null,
                                isBusy = false,
                                error = NoiseControlError.NOT_CONNECTED,
                                errorDetail = null
                            )
                        }
                        notifyWidget()
                        break
                    }

                    val protocolAdapter = registry.adapterFor(model) ?: break
                    var connectedAtMs = 0L

                    val failure = protocolAdapter.monitorDevice(
                        device = device,
                        model = model,
                        onConnected = {
                            connectedAtMs = System.currentTimeMillis()
                            updateState(address, fallbackModel = model) {
                                it.copy(
                                    isConnected = true,
                                    isMonitoring = true,
                                    model = prefs.getManualModel(address) ?: it.model ?: model,
                                    error = NoiseControlError.NONE,
                                    errorDetail = null
                                )
                            }
                        },
                        onEvent = { event ->
                            handleHeadphoneEvent(event)
                        }
                    )

                    updateState(address) {
                        it.copy(isMonitoring = false)
                    }

                    if (failure.error == NoiseControlError.L2CAP_BLOCKED_BY_OS ||
                        failure.error == NoiseControlError.UNSUPPORTED_DEVICE ||
                        failure.error == NoiseControlError.PERMISSION_DENIED
                    ) {
                        nonRetryableBlocked.add(address)
                        val displayName = btController.getDeviceDisplayName(device)
                        applyProtocolResult(address, displayName, model, requestedMode = null, result = failure)
                        notifyWidget()
                        break
                    }

                    if (!btController.isDeviceConnected(device) || btController.bluetoothAdapter?.isEnabled != true) {
                        updateState(address) {
                            it.copy(
                                isConnected = false,
                                isMonitoring = false,
                                pendingMode = null,
                                isBusy = false,
                                error = NoiseControlError.NOT_CONNECTED,
                                errorDetail = null
                            )
                        }
                        notifyWidget()
                        break
                    }

                    if (connectedAtMs > 0L && System.currentTimeMillis() - connectedAtMs >= MONITOR_STABLE_SESSION_MS) {
                        backoffMs = MONITOR_BACKOFF_INITIAL_MS
                    }

                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(MONITOR_BACKOFF_MAX_MS)
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                val selfJob = coroutineContext[Job]
                if (monitorJobs[address] === selfJob) {
                    monitorJobs.remove(address)
                    monitorModels.remove(address)
                }
                _states.update { current ->
                    val existing = current[address] ?: return@update current
                    if (!existing.isMonitoring) current else current + (address to existing.copy(isMonitoring = false))
                }
                reconcileMonitoring()
            }
        }
        monitorJobs[address] = job
    }

    internal fun handleHeadphoneEvent(event: HeadphoneEvent) {
        val address = event.address
        val manualModel = prefs.getManualModel(address)
        val detected = event.detectedModel
        if (detected != null && manualModel == null) {
            prefs.saveDetectedModel(address, detected)
        }
        if (event.mode != null) {
            prefs.saveLastKnownMode(address, event.mode)
        }

        val now = System.currentTimeMillis()
        var shouldNotifyWidget = false

        _states.update { current ->
            val base = current[address] ?: return@update current
            val nextModel = manualModel ?: detected ?: base.model
            val nextMode = event.mode ?: base.currentMode
            val nextBattery = event.battery ?: base.battery
            val clearsPending = event.mode != null && base.isBusy && base.pendingMode == event.mode
            val nextIsBusy = if (clearsPending) false else base.isBusy
            val nextPendingMode = if (clearsPending) null else base.pendingMode

            val updated = base.copy(
                isConnected = true,
                model = nextModel,
                currentMode = nextMode,
                pendingMode = nextPendingMode,
                isBusy = nextIsBusy,
                battery = nextBattery,
                error = NoiseControlError.NONE,
                errorDetail = null,
                lastUpdatedMs = now
            )

            shouldNotifyWidget =
                base.currentMode != updated.currentMode ||
                    base.battery != updated.battery ||
                    base.model != updated.model ||
                    base.error != updated.error ||
                    base.isConnected != updated.isConnected ||
                    base.isBusy != updated.isBusy ||
                    base.pendingMode != updated.pendingMode

            current + (address to updated)
        }

        if (shouldNotifyWidget) {
            notifyWidget()
        }
    }

    @SuppressLint("MissingPermission")
    fun refreshDevices(syncConnected: Boolean = false): Job {
        return scope.launch {
            val addressesToSync = mutableListOf<String>()
            var shouldStopAll = false

            refreshMutex.withLock {
                val btController = BluetoothController.getInstance(context)
                val adapter = btController.bluetoothAdapter
                if (!btController.hasPermissions() || adapter == null || !adapter.isEnabled) {
                    shouldStopAll = true
                    _states.update { prev ->
                        prev.mapValues { (addr, state) ->
                            state.copy(
                                isConnected = false,
                                isBusy = false,
                                isMonitoring = false,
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

                    if (!isConnected) {
                        nonRetryableBlocked.remove(address)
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
                        isMonitoring = if (isConnected) prev?.isMonitoring == true else false,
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

            if (shouldStopAll) {
                stopAllMonitors(closeSessions = true)
                NoiseControlMonitorService.stop(context)
            } else {
                reconcileMonitoring()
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
            nonRetryableBlocked.remove(address)
            val btController = BluetoothController.getInstance(context)
            if (!btController.hasPermissions()) {
                updateState(address) {
                    it.copy(
                        isBusy = false,
                        isMonitoring = false,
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
                        isMonitoring = false,
                        pendingMode = null,
                        error = NoiseControlError.NOT_CONNECTED,
                        errorDetail = null
                    )
                }
                notifyWidget()
                reconcileMonitoring()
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
            if (result is ProtocolResult.Success) {
                reconcileMonitoring()
            }
            notifyWidget()
        }
    }

    fun setMode(address: String, mode: NoiseControlMode): Job {
        return scope.launch {
            nonRetryableBlocked.remove(address)
            val btController = BluetoothController.getInstance(context)
            if (!btController.hasPermissions()) {
                updateState(address) {
                    it.copy(
                        isBusy = false,
                        isMonitoring = false,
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
                        isMonitoring = false,
                        pendingMode = null,
                        error = NoiseControlError.NOT_CONNECTED,
                        errorDetail = null
                    )
                }
                notifyWidget()
                reconcileMonitoring()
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
            if (result is ProtocolResult.Success) {
                reconcileMonitoring()
            }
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
        nonRetryableBlocked.remove(address)
        cancelMonitor(address, closeSession = true)
        prefs.setManualModel(address, model)
        if (model == null) {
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
                    isMonitoring = false,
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
        if (address != null) {
            nonRetryableBlocked.remove(address)
        }
        if (!connected && address != null) {
            cancelMonitor(address, closeSession = true)
        }
        val shouldOneShotSync = connected && !appInForeground.get() && !_backgroundMonitoringEnabled.value
        return refreshDevices(syncConnected = shouldOneShotSync)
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
        private const val MONITOR_BACKOFF_INITIAL_MS = 2_000L
        private const val MONITOR_BACKOFF_MAX_MS = 30_000L
        private const val MONITOR_STABLE_SESSION_MS = 10_000L

        @Volatile
        private var instance: NoiseControlManager? = null

        fun getInstance(context: Context): NoiseControlManager {
            return instance ?: synchronized(this) {
                instance ?: NoiseControlManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
