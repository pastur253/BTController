package com.bluetoothcontroller.app.noisecontrol.protocol.airpods

import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneBatteryInfo
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import java.util.UUID

data class AapParsedEvent(
    val mode: NoiseControlMode? = null,
    val battery: HeadphoneBatteryInfo? = null
)

object AirPodsAapPackets {
    const val AAP_PSM = 0x1001
    val AAP_UUID: UUID = UUID.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a")

    val HANDSHAKE: ByteArray = byteArrayOf(
        0x00, 0x00, 0x04, 0x00,
        0x01, 0x00, 0x02, 0x00,
        0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00
    )

    val ENABLE_FEATURES: ByteArray = byteArrayOf(
        0x04, 0x00, 0x04, 0x00,
        0x4D, 0x00, 0xFF.toByte(), 0x00,
        0x00, 0x00, 0x00, 0x00,
        0x00, 0x00
    )

    val REQUEST_NOTIFICATIONS: ByteArray = byteArrayOf(
        0x04, 0x00, 0x04, 0x00,
        0x0F, 0x00, 0xFF.toByte(), 0xFF.toByte(),
        0xFF.toByte(), 0xFF.toByte()
    )

    private val LISTENING_MODE_PREFIX: ByteArray = byteArrayOf(
        0x04, 0x00, 0x04, 0x00, 0x09, 0x00, 0x0D
    )

    private val BATTERY_PREFIX: ByteArray = byteArrayOf(
        0x04, 0x00, 0x04, 0x00, 0x04, 0x00, 0x04, 0x00
    )

    fun modeToByte(mode: NoiseControlMode): Byte = when (mode) {
        NoiseControlMode.OFF -> 0x01
        NoiseControlMode.ANC -> 0x02
        NoiseControlMode.TRANSPARENCY -> 0x03
        NoiseControlMode.ADAPTIVE -> 0x04
    }

    fun byteToMode(value: Byte): NoiseControlMode? = when (value.toInt() and 0xFF) {
        0x01 -> NoiseControlMode.OFF
        0x02 -> NoiseControlMode.ANC
        0x03 -> NoiseControlMode.TRANSPARENCY
        0x04 -> NoiseControlMode.ADAPTIVE
        else -> null
    }

    fun buildSetListeningModePacket(mode: NoiseControlMode): ByteArray {
        return byteArrayOf(
            0x04, 0x00, 0x04, 0x00,
            0x09, 0x00, 0x0D, modeToByte(mode),
            0x00, 0x00, 0x00
        )
    }

    fun parsePacket(data: ByteArray): AapParsedEvent? {
        return parsePackets(data, data.size).firstOrNull()
    }

    fun parsePackets(data: ByteArray, length: Int = data.size): List<AapParsedEvent> {
        val safeLen = length.coerceIn(0, data.size)
        val events = mutableListOf<AapParsedEvent>()
        var i = 0

        while (i < safeLen) {
            if (matchesAt(data, i, LISTENING_MODE_PREFIX, safeLen) && i + 7 < safeLen) {
                val mode = byteToMode(data[i + 7])
                if (mode != null) {
                    events.add(AapParsedEvent(mode = mode))
                }
                i += 8
                continue
            }

            if (matchesAt(data, i, BATTERY_PREFIX, safeLen) && i + 8 < safeLen) {
                val count = data[i + 8].toInt() and 0xFF
                var left: Int? = null
                var right: Int? = null
                var caseBattery: Int? = null
                var single: Int? = null

                for (entry in 0 until count) {
                    val offset = i + 9 + entry * 5
                    if (offset + 4 >= safeLen) break
                    val type = data[offset].toInt() and 0xFF
                    val levelRaw = data[offset + 2].toInt() and 0xFF
                    val level = if (levelRaw in 0..100) levelRaw else null
                    when (type) {
                        0x01 -> single = level
                        0x02 -> right = level
                        0x04 -> left = level
                        0x08 -> caseBattery = level
                    }
                }

                if (left != null || right != null || caseBattery != null || single != null) {
                    events.add(
                        AapParsedEvent(
                            battery = HeadphoneBatteryInfo(
                                left = left,
                                right = right,
                                caseBattery = caseBattery,
                                single = single
                            )
                        )
                    )
                }
                val advance = 9 + count * 5
                i += if (advance > 0) minOf(advance, safeLen - i) else 1
                continue
            }

            i++
        }

        return events
    }

    private fun matchesAt(data: ByteArray, offset: Int, prefix: ByteArray, length: Int): Boolean {
        if (offset < 0 || offset + prefix.size > length) return false
        for (i in prefix.indices) {
            if (data[offset + i] != prefix[i]) return false
        }
        return true
    }
}
