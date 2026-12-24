package com.bluetoothcontroller.app.noisecontrol.protocol.airpods

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneBatteryInfo
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

data class AirPodsBleInfo(
    val model: HeadphoneModel,
    val battery: HeadphoneBatteryInfo
)

object AirPodsBleDetector {
    private const val TAG = "AirPodsBleDetector"
    const val APPLE_MANUFACTURER_ID = 0x004C
    private const val PROXIMITY_PAIRING_TYPE: Byte = 0x07

    fun parseAppleManufacturerData(data: ByteArray): AirPodsBleInfo? {
        if (data.size < 15) return null
        if (data[0] != PROXIMITY_PAIRING_TYPE) return null

        val modelId = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
        val model = when (modelId) {
            0x1420, 0x2420 -> HeadphoneModel.AIRPODS_PRO_2
            0x0E20 -> HeadphoneModel.AIRPODS_PRO_1
            0x1B20 -> HeadphoneModel.AIRPODS_4_ANC
            0x0A20, 0x1F20 -> HeadphoneModel.AIRPODS_MAX
            else -> return null
        }

        val status = data[5].toInt() and 0xFF
        val flipped = (status and 0x20) == 0

        val rawLeft = (data[6].toInt() ushr 4) and 0x0F
        val rawRight = data[6].toInt() and 0x0F
        val rawCase = data[7].toInt() and 0x0F

        val decodedLeft = nibbleToPercent(rawLeft)
        val decodedRight = nibbleToPercent(rawRight)
        val decodedCase = nibbleToPercent(rawCase)

        val battery = if (model == HeadphoneModel.AIRPODS_MAX) {
            HeadphoneBatteryInfo(single = decodedLeft ?: decodedRight)
        } else {
            val left = if (flipped) decodedRight else decodedLeft
            val right = if (flipped) decodedLeft else decodedRight
            HeadphoneBatteryInfo(
                left = left,
                right = right,
                caseBattery = decodedCase
            )
        }

        return AirPodsBleInfo(model = model, battery = battery)
    }

    private fun nibbleToPercent(nibble: Int): Int? {
        return if (nibble in 0..10) nibble * 10 else null
    }

    @SuppressLint("MissingPermission")
    suspend fun scanOnce(context: Context, timeoutMs: Long = 3_000L): AirPodsBleInfo? {
        if (!hasScanPermission(context)) {
            Log.w(TAG, "Missing BLE scan permission")
            return null
        }
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: return null
        val adapter = manager.adapter ?: return null
        if (!adapter.isEnabled) return null
        val scanner = adapter.bluetoothLeScanner ?: return null

        val filter = ScanFilter.Builder()
            .setManufacturerData(
                APPLE_MANUFACTURER_ID,
                byteArrayOf(PROXIMITY_PAIRING_TYPE),
                byteArrayOf(0xFF.toByte())
            )
            .build()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                var resumed = false
                val callback = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        if (resumed) return
                        val data = result.scanRecord?.getManufacturerSpecificData(APPLE_MANUFACTURER_ID)
                            ?: return
                        val prefixHex = data.take(5).joinToString(" ") { "%02X".format(it) }
                        val info = parseAppleManufacturerData(data)
                        if (info == null) {
                            Log.d(TAG, "Apple 0x004C packet ignored (len=${data.size}, prefix=$prefixHex)")
                            return
                        }
                        Log.i(TAG, "Detected ${info.model.displayName} via BLE (len=${data.size}, prefix=$prefixHex, battery=${info.battery.formatShort()})")
                        resumed = true
                        try {
                            scanner.stopScan(this)
                        } catch (_: Throwable) {
                        }
                        if (cont.isActive) cont.resume(info)
                    }

                    override fun onScanFailed(errorCode: Int) {
                        if (resumed) return
                        resumed = true
                        Log.d(TAG, "BLE scan failed: $errorCode")
                        if (cont.isActive) cont.resume(null)
                    }
                }

                cont.invokeOnCancellation {
                    try {
                        scanner.stopScan(callback)
                    } catch (_: Throwable) {
                    }
                }

                try {
                    scanner.startScan(listOf(filter), settings, callback)
                } catch (t: Throwable) {
                    Log.d(TAG, "Unable to start BLE scan: ${t.message}")
                    if (!resumed && cont.isActive) {
                        resumed = true
                        cont.resume(null)
                    }
                }
            }
        }
    }

    private fun hasScanPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }
}
