package com.bluetoothcontroller.app.noisecontrol

import android.content.Context
import android.content.SharedPreferences
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode

class NoiseControlPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getWidgetTargetAddress(): String? {
        return prefs.getString(KEY_WIDGET_TARGET_ADDRESS, null)?.takeIf { it.isNotBlank() }
    }

    fun setWidgetTargetAddress(address: String?) {
        prefs.edit().apply {
            if (address.isNullOrBlank()) {
                remove(KEY_WIDGET_TARGET_ADDRESS)
            } else {
                putString(KEY_WIDGET_TARGET_ADDRESS, address)
            }
        }.apply()
    }

    fun getManualModel(address: String): HeadphoneModel? {
        return HeadphoneModel.fromId(prefs.getString(KEY_MANUAL_MODEL_PREFIX + address, null))
    }

    fun setManualModel(address: String, model: HeadphoneModel?) {
        prefs.edit().apply {
            if (model == null) {
                remove(KEY_MANUAL_MODEL_PREFIX + address)
            } else {
                putString(KEY_MANUAL_MODEL_PREFIX + address, model.id)
            }
        }.apply()
    }

    fun getDetectedModel(address: String): HeadphoneModel? {
        return HeadphoneModel.fromId(prefs.getString(KEY_DETECTED_MODEL_PREFIX + address, null))
    }

    fun saveDetectedModel(address: String, model: HeadphoneModel) {
        prefs.edit().putString(KEY_DETECTED_MODEL_PREFIX + address, model.id).apply()
    }

    fun getLastKnownMode(address: String): NoiseControlMode? {
        return NoiseControlMode.fromId(prefs.getString(KEY_LAST_MODE_PREFIX + address, null))
    }

    fun saveLastKnownMode(address: String, mode: NoiseControlMode) {
        prefs.edit().putString(KEY_LAST_MODE_PREFIX + address, mode.id).apply()
    }

    fun isBackgroundMonitoringEnabled(): Boolean {
        return prefs.getBoolean(KEY_BACKGROUND_MONITORING_ENABLED, true)
    }

    fun setBackgroundMonitoringEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BACKGROUND_MONITORING_ENABLED, enabled).apply()
    }

    companion object {
        private const val PREFS_NAME = "bt_noise_control_prefs"
        private const val KEY_WIDGET_TARGET_ADDRESS = "noise_widget_target_address"
        private const val KEY_MANUAL_MODEL_PREFIX = "manual_model_"
        private const val KEY_DETECTED_MODEL_PREFIX = "detected_model_"
        private const val KEY_LAST_MODE_PREFIX = "last_mode_"
        private const val KEY_BACKGROUND_MONITORING_ENABLED = "background_monitoring_enabled"
    }
}
