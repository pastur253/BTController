package com.bluetoothcontroller.app.noisecontrol.protocol.sony

import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import java.io.ByteArrayOutputStream
import java.util.UUID

data class SonyMdrFrame(
    val dataType: Byte,
    val seq: Byte,
    val payload: ByteArray
)

class SonyMdrStreamParser {
    private val accumulator = ByteArrayOutputStream()
    private var inFrame = false

    fun feed(bytes: ByteArray, length: Int = bytes.size): List<SonyMdrFrame> {
        val safeLen = length.coerceIn(0, bytes.size)
        val frames = mutableListOf<SonyMdrFrame>()

        for (i in 0 until safeLen) {
            val b = bytes[i]
            if (b == SonyMdrPackets.START_BYTE) {
                accumulator.reset()
                accumulator.write(b.toInt() and 0xFF)
                inFrame = true
            } else if (inFrame) {
                accumulator.write(b.toInt() and 0xFF)
                if (accumulator.size() > MAX_FRAME_SIZE) {
                    reset()
                    continue
                }
                if (b == SonyMdrPackets.END_BYTE) {
                    inFrame = false
                    val raw = accumulator.toByteArray()
                    accumulator.reset()
                    val frame = SonyMdrPackets.parseFrame(raw)
                    if (frame != null) {
                        frames.add(frame)
                    }
                }
            }
        }

        return frames
    }

    fun reset() {
        accumulator.reset()
        inFrame = false
    }

    companion object {
        private const val MAX_FRAME_SIZE = 4096
    }
}

object SonyMdrPackets {
    val UUID_MDR_V1: UUID = UUID.fromString("96cc203e-5068-46ad-b32d-e316f5e069ba")
    val UUID_MDR_V2: UUID = UUID.fromString("956c7b26-d49a-4ba8-b03f-b17d393cb6e2")

    const val START_BYTE: Byte = 0x3E
    const val END_BYTE: Byte = 0x3C
    const val ESCAPE_BYTE: Byte = 0x3D

    const val TYPE_ACK: Byte = 0x01
    const val TYPE_DATA_MDR: Byte = 0x0C
    const val TYPE_DATA_MDR_V2: Byte = 0x0E

    private const val CMD_NCASM_GET: Byte = 0x66
    private const val CMD_NCASM_RET: Byte = 0x67
    private const val CMD_NCASM_SET: Byte = 0x68
    private const val CMD_NCASM_NOTIFY: Byte = 0x69

    private const val NCASM_INQUIRED_TYPE_V1: Byte = 0x02
    private const val NCASM_INQUIRED_TYPE_V2: Byte = 0x17

    fun escape(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size + 4)
        for (b in data) {
            if (b == END_BYTE || b == ESCAPE_BYTE || b == START_BYTE) {
                out.write(ESCAPE_BYTE.toInt())
                out.write((b.toInt() - 0x10) and 0xFF)
            } else {
                out.write(b.toInt() and 0xFF)
            }
        }
        return out.toByteArray()
    }

    fun unescape(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        var i = 0
        while (i < data.size) {
            val b = data[i]
            if (b == ESCAPE_BYTE && i + 1 < data.size) {
                i++
                out.write((data[i].toInt() + 0x10) and 0xFF)
            } else {
                out.write(b.toInt() and 0xFF)
            }
            i++
        }
        return out.toByteArray()
    }

    fun checksum(data: ByteArray): Byte {
        var sum = 0
        for (b in data) {
            sum = (sum + (b.toInt() and 0xFF)) and 0xFF
        }
        return sum.toByte()
    }

    fun buildFrame(dataType: Byte, seq: Byte, payload: ByteArray): ByteArray {
        val len = payload.size
        val body = ByteArray(6 + len)
        body[0] = dataType
        body[1] = seq
        body[2] = ((len ushr 24) and 0xFF).toByte()
        body[3] = ((len ushr 16) and 0xFF).toByte()
        body[4] = ((len ushr 8) and 0xFF).toByte()
        body[5] = (len and 0xFF).toByte()
        System.arraycopy(payload, 0, body, 6, len)

        val bodyWithChecksum = body + checksum(body)
        val escaped = escape(bodyWithChecksum)

        val frame = ByteArray(escaped.size + 2)
        frame[0] = START_BYTE
        System.arraycopy(escaped, 0, frame, 1, escaped.size)
        frame[frame.size - 1] = END_BYTE
        return frame
    }

    fun parseFrame(raw: ByteArray): SonyMdrFrame? {
        if (raw.size < 9) return null
        if (raw.first() != START_BYTE || raw.last() != END_BYTE) return null

        val innerEscaped = raw.copyOfRange(1, raw.size - 1)
        val inner = unescape(innerEscaped)
        if (inner.size < 7) return null

        val body = inner.copyOfRange(0, inner.size - 1)
        val expectedChecksum = inner.last()
        if (checksum(body) != expectedChecksum) return null

        val dataType = body[0]
        val seq = body[1]
        val len = ((body[2].toInt() and 0xFF) shl 24) or
            ((body[3].toInt() and 0xFF) shl 16) or
            ((body[4].toInt() and 0xFF) shl 8) or
            (body[5].toInt() and 0xFF)

        if (len < 0 || 6 + len != body.size) return null
        val payload = body.copyOfRange(6, 6 + len)
        return SonyMdrFrame(dataType = dataType, seq = seq, payload = payload)
    }

    fun buildAck(seq: Byte): ByteArray {
        val ackSeq = (seq.toInt() xor 1).toByte()
        return buildFrame(TYPE_ACK, ackSeq, ByteArray(0))
    }

    fun buildNcAsmGetV1(): ByteArray = byteArrayOf(CMD_NCASM_GET, NCASM_INQUIRED_TYPE_V1)

    fun buildNcAsmGetV2(): ByteArray = byteArrayOf(CMD_NCASM_GET, NCASM_INQUIRED_TYPE_V2)

    fun buildNcAsmSetV1(mode: NoiseControlMode): ByteArray {
        val effect: Byte = if (mode == NoiseControlMode.OFF) 0x00 else 0x01
        val ncAsmValue: Byte = when (mode) {
            NoiseControlMode.OFF -> 0x00
            NoiseControlMode.ANC -> 0x02
            NoiseControlMode.TRANSPARENCY -> 0x01
            NoiseControlMode.ADAPTIVE -> 0x01
        }
        val asmLevel: Byte = if (mode == NoiseControlMode.TRANSPARENCY) 0x14 else 0x00
        return byteArrayOf(
            CMD_NCASM_SET,
            NCASM_INQUIRED_TYPE_V1,
            effect,
            0x02,
            ncAsmValue,
            0x01,
            0x00,
            asmLevel
        )
    }

    fun buildNcAsmSetV2(mode: NoiseControlMode): ByteArray {
        val value: Byte = if (mode == NoiseControlMode.OFF) 0x00 else 0x01
        val ncAsmMode: Byte = when (mode) {
            NoiseControlMode.OFF -> 0x00
            NoiseControlMode.ANC -> 0x00
            NoiseControlMode.TRANSPARENCY -> 0x01
            NoiseControlMode.ADAPTIVE -> 0x01
        }
        val asmLevel: Byte = if (mode == NoiseControlMode.TRANSPARENCY) 0x14 else 0x00
        return byteArrayOf(
            CMD_NCASM_SET,
            NCASM_INQUIRED_TYPE_V2,
            value,
            ncAsmMode,
            0x00,
            asmLevel
        )
    }

    fun parseNcAsmPayload(payload: ByteArray): NoiseControlMode? {
        if (payload.size < 4) return null
        val cmd = payload[0]
        if (cmd != CMD_NCASM_RET && cmd != CMD_NCASM_NOTIFY) return null

        return when (payload[1]) {
            NCASM_INQUIRED_TYPE_V1 -> {
                if (payload.size < 5) return null
                val effect = payload[2].toInt() and 0xFF
                if (effect == 0) return NoiseControlMode.OFF
                when (payload[4].toInt() and 0xFF) {
                    0x02 -> NoiseControlMode.ANC
                    0x01 -> NoiseControlMode.TRANSPARENCY
                    0x00 -> NoiseControlMode.OFF
                    else -> null
                }
            }
            NCASM_INQUIRED_TYPE_V2 -> {
                val value = payload[2].toInt() and 0xFF
                if (value == 0) return NoiseControlMode.OFF
                when (payload[3].toInt() and 0xFF) {
                    0x00 -> NoiseControlMode.ANC
                    0x01 -> NoiseControlMode.TRANSPARENCY
                    else -> null
                }
            }
            else -> null
        }
    }
}
