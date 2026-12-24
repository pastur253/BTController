package com.bluetoothcontroller.app.noisecontrol.protocol.samsung

import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import java.util.UUID

data class GalaxyBudsFrame(
    val msgId: Byte,
    val payload: ByteArray
)

class GalaxyBudsStreamParser {
    private var buffer = ByteArray(256)
    private var size = 0

    fun feed(bytes: ByteArray, length: Int = bytes.size): List<GalaxyBudsFrame> {
        val safeLen = length.coerceIn(0, bytes.size)
        if (safeLen == 0) return emptyList()

        append(bytes, safeLen)
        val frames = mutableListOf<GalaxyBudsFrame>()

        while (size > 0) {
            val preambleIndex = indexOfPreamble()
            if (preambleIndex == -1) {
                size = 0
                break
            }
            if (preambleIndex > 0) {
                dropFront(preambleIndex)
            }
            if (size < 3) break

            val header = (buffer[1].toInt() and 0xFF) or ((buffer[2].toInt() and 0xFF) shl 8)
            val bodyLen = header and 0x03FF
            if (bodyLen < 3 || bodyLen > MAX_BODY_LEN) {
                dropFront(1)
                continue
            }

            val totalLen = 4 + bodyLen
            if (size < totalLen) break

            if (buffer[totalLen - 1] == GalaxyBudsPackets.POSTAMBLE) {
                val frame = GalaxyBudsPackets.parseFrame(buffer.copyOfRange(0, totalLen))
                if (frame != null) {
                    frames.add(frame)
                    dropFront(totalLen)
                    continue
                }
            }

            // Resync from next byte after false preamble or corrupt frame
            dropFront(1)
        }

        return frames
    }

    fun reset() {
        size = 0
    }

    private fun append(bytes: ByteArray, length: Int) {
        if (length >= MAX_BUFFER_SIZE) {
            val start = length - MAX_BUFFER_SIZE
            ensureCapacity(MAX_BUFFER_SIZE)
            System.arraycopy(bytes, start, buffer, 0, MAX_BUFFER_SIZE)
            size = MAX_BUFFER_SIZE
            return
        }

        if (size + length > MAX_BUFFER_SIZE) {
            val overflow = (size + length) - MAX_BUFFER_SIZE
            dropFront(overflow)
        }

        ensureCapacity(size + length)
        System.arraycopy(bytes, 0, buffer, size, length)
        size += length
    }

    private fun ensureCapacity(required: Int) {
        if (required <= buffer.size) return
        var newCapacity = buffer.size.coerceAtLeast(256)
        while (newCapacity < required) {
            newCapacity *= 2
        }
        buffer = buffer.copyOf(minOf(newCapacity, MAX_BUFFER_SIZE))
    }

    private fun indexOfPreamble(): Int {
        for (i in 0 until size) {
            if (buffer[i] == GalaxyBudsPackets.PREAMBLE) return i
        }
        return -1
    }

    private fun dropFront(count: Int) {
        if (count <= 0) return
        if (count >= size) {
            size = 0
            return
        }
        System.arraycopy(buffer, count, buffer, 0, size - count)
        size -= count
    }

    companion object {
        private const val MAX_BODY_LEN = 1024
        private const val MAX_BUFFER_SIZE = 8192
    }
}

object GalaxyBudsPackets {
    val UUID_BUDS_LEGACY: UUID = UUID.fromString("00001102-0000-1000-8000-00805f9b34fd")
    val UUID_BUDS_MODERN: UUID = UUID.fromString("2e73a4ad-332d-41fc-90e2-16bef06523f2")
    val UUID_SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")

    const val PREAMBLE: Byte = 0xFD.toByte()
    const val POSTAMBLE: Byte = 0xDD.toByte()

    const val MSG_NOISE_CONTROLS_UPDATE: Byte = 0x77
    const val MSG_SET_NOISE_CONTROLS: Byte = 0x78

    fun crc16Xmodem(data: ByteArray): Int {
        var crc = 0x0000
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 8)
            for (bit in 0 until 8) {
                crc = if ((crc and 0x8000) != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc and 0xFFFF
    }

    fun buildFrame(msgId: Byte, payload: ByteArray): ByteArray {
        val bodyLen = 1 + payload.size + 2 // msgId + payload + crc16
        val crcInput = ByteArray(1 + payload.size)
        crcInput[0] = msgId
        System.arraycopy(payload, 0, crcInput, 1, payload.size)
        val crc = crc16Xmodem(crcInput)

        val frame = ByteArray(1 + 2 + bodyLen + 1)
        frame[0] = PREAMBLE
        frame[1] = (bodyLen and 0xFF).toByte()
        frame[2] = ((bodyLen ushr 8) and 0x03).toByte()
        frame[3] = msgId
        System.arraycopy(payload, 0, frame, 4, payload.size)
        val crcOffset = 4 + payload.size
        frame[crcOffset] = (crc and 0xFF).toByte()
        frame[crcOffset + 1] = ((crc ushr 8) and 0xFF).toByte()
        frame[frame.size - 1] = POSTAMBLE
        return frame
    }

    fun parseFrame(raw: ByteArray): GalaxyBudsFrame? {
        if (raw.size < 7) return null
        if (raw.first() != PREAMBLE || raw.last() != POSTAMBLE) return null

        val header = (raw[1].toInt() and 0xFF) or ((raw[2].toInt() and 0xFF) shl 8)
        val bodyLen = header and 0x03FF
        if (bodyLen < 3 || 1 + 2 + bodyLen + 1 != raw.size) return null

        val msgId = raw[3]
        val payloadLen = bodyLen - 3
        val payload = raw.copyOfRange(4, 4 + payloadLen)

        val crcOffset = 4 + payloadLen
        val receivedCrc = (raw[crcOffset].toInt() and 0xFF) or
            ((raw[crcOffset + 1].toInt() and 0xFF) shl 8)

        val crcInput = ByteArray(1 + payloadLen)
        crcInput[0] = msgId
        System.arraycopy(payload, 0, crcInput, 1, payloadLen)
        if (crc16Xmodem(crcInput) != receivedCrc) return null

        return GalaxyBudsFrame(msgId = msgId, payload = payload)
    }

    fun modeToByte(mode: NoiseControlMode): Byte = when (mode) {
        NoiseControlMode.OFF -> 0x00
        NoiseControlMode.ANC -> 0x01
        NoiseControlMode.TRANSPARENCY -> 0x02
        NoiseControlMode.ADAPTIVE -> 0x03
    }

    fun byteToMode(value: Byte): NoiseControlMode? = when (value.toInt() and 0xFF) {
        0x00 -> NoiseControlMode.OFF
        0x01 -> NoiseControlMode.ANC
        0x02 -> NoiseControlMode.TRANSPARENCY
        0x03 -> NoiseControlMode.ADAPTIVE
        else -> null
    }

    fun buildSetNoiseControlPacket(mode: NoiseControlMode): ByteArray {
        return buildFrame(MSG_SET_NOISE_CONTROLS, byteArrayOf(modeToByte(mode)))
    }

    fun parseNoiseControlUpdate(frame: GalaxyBudsFrame): NoiseControlMode? {
        if (frame.msgId != MSG_NOISE_CONTROLS_UPDATE || frame.payload.isEmpty()) return null
        return byteToMode(frame.payload[0])
    }
}
