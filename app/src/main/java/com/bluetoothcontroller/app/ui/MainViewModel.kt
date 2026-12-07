package com.bluetoothcontroller.app.ui

import android.app.Activity
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.bluetoothcontroller.app.bluetooth.BluetoothController
import com.bluetoothcontroller.app.data.BluetoothDeviceModel
import com.bluetoothcontroller.app.update.ReleaseInfo
import com.bluetoothcontroller.app.update.UpdateInstaller
import com.bluetoothcontroller.app.update.UpdateManager
import com.bluetoothcontroller.app.update.UpdateState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val btController = BluetoothController.getInstance(application)
    private val updateManager = UpdateManager.getInstance(application)

    private val _hasPermissions = MutableStateFlow(btController.hasPermissions())
    val hasPermissions: StateFlow<Boolean> = _hasPermissions.asStateFlow()

    private val _canInstallPackages = MutableStateFlow(updateManager.canRequestPackageInstalls())
    val canInstallPackages: StateFlow<Boolean> = _canInstallPackages.asStateFlow()

    val widgetDevices: StateFlow<List<BluetoothDeviceModel>> = btController.widgetDevices
    val pairedDevices: StateFlow<List<BluetoothDeviceModel>> = btController.pairedDevices
    val discoveredDevices: StateFlow<List<BluetoothDeviceModel>> = btController.discoveredDevices
    val isScanning: StateFlow<Boolean> = btController.isScanning
    val isBluetoothEnabled: StateFlow<Boolean> = btController.isBluetoothEnabled

    // Auto-update states and operations
    val updateState: StateFlow<UpdateState> = updateManager.updateState
    val currentVersionName: String = updateManager.checker.getCurrentVersionName()
    val isAutoCheckEnabled: StateFlow<Boolean> = updateManager.autoCheckEnabled

    fun updatePermissionsState() {
        val granted = btController.hasPermissions()
        _hasPermissions.value = granted
        if (granted) {
            btController.initProfiles()
            refresh()
        }
    }

    fun updateInstallPermissionState() {
        _canInstallPackages.value = updateManager.canRequestPackageInstalls()
    }

    fun refresh() {
        btController.refreshDevices()
    }

    fun toggleWidgetDevice(device: BluetoothDeviceModel) {
        if (device.isInWidget) {
            btController.removeDeviceFromWidget(device.address)
        } else {
            btController.addDeviceToWidget(device.address, device.name)
        }
    }

    fun removeWidgetDevice(address: String) {
        btController.removeDeviceFromWidget(address)
    }

    fun addWidgetDevice(address: String, name: String) {
        btController.addDeviceToWidget(address, name)
    }

    fun moveWidgetDeviceUp(address: String) {
        btController.moveWidgetDeviceUp(address)
    }

    fun moveWidgetDeviceDown(address: String) {
        btController.moveWidgetDeviceDown(address)
    }

    fun reorderWidgetDevices(addresses: List<String>) {
        btController.reorderWidgetDevices(addresses)
    }

    fun toggleConnection(address: String) {
        btController.toggleConnection(address)
    }

    fun startScan() {
        btController.startDiscovery()
    }

    fun stopScan() {
        btController.stopDiscovery()
    }

    fun pairDevice(address: String) {
        btController.pairDevice(address)
    }

    // Auto-update methods
    fun setAutoCheckEnabled(enabled: Boolean) {
        updateManager.setAutoCheckEnabled(enabled)
    }

    fun checkForUpdates(isManual: Boolean = false) {
        updateManager.checkForUpdates(isManual = isManual)
    }

    fun startUpdateDownload(releaseInfo: ReleaseInfo) {
        updateManager.startDownload(releaseInfo)
    }

    fun cancelUpdateDownload() {
        updateManager.cancelDownload()
    }

    fun installUpdate(apkFile: File): UpdateInstaller.InstallResult {
        return updateManager.installApk(apkFile)
    }

    fun canRequestPackageInstalls(): Boolean {
        return updateManager.canRequestPackageInstalls()
    }

    fun requestInstallPermission(activity: Activity) {
        updateManager.requestInstallPermission(activity)
    }

    fun dismissUpdate(ignoreVersion: Boolean = false) {
        updateManager.dismissUpdate(ignoreVersion)
    }

    // BluetoothController is a process-wide singleton shared with widgets and receivers;
    // do not tear down its proxies/receivers when MainActivity/ViewModel is cleared.
}
