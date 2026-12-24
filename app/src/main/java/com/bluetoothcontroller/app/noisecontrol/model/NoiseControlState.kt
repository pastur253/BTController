package com.bluetoothcontroller.app.noisecontrol.model

data class HeadphoneBatteryInfo(
    val left: Int? = null,
    val right: Int? = null,
    val caseBattery: Int? = null,
    val single: Int? = null
) {
    fun formatShort(): String? {
        val parts = mutableListOf<String>()
        if (left != null) parts.add("L $left%")
        if (right != null) parts.add("R $right%")
        if (parts.isEmpty() && single != null) parts.add("$single%")
        if (caseBattery != null) parts.add("Кейс $caseBattery%")
        return if (parts.isEmpty()) null else parts.joinToString(" · ")
    }
}

enum class NoiseControlError {
    NONE,
    NOT_CONNECTED,
    UNSUPPORTED_DEVICE,
    L2CAP_BLOCKED_BY_OS,
    PERMISSION_DENIED,
    CONNECTION_FAILED,
    TIMEOUT
}

data class NoiseControlState(
    val address: String,
    val deviceName: String,
    val model: HeadphoneModel? = null,
    val isConnected: Boolean = false,
    val currentMode: NoiseControlMode? = null,
    val pendingMode: NoiseControlMode? = null,
    val isBusy: Boolean = false,
    val isMonitoring: Boolean = false,
    val battery: HeadphoneBatteryInfo? = null,
    val error: NoiseControlError = NoiseControlError.NONE,
    val errorDetail: String? = null,
    val lastUpdatedMs: Long = 0L
)
