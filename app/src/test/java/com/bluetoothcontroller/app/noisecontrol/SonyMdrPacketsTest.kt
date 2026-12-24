package com.bluetoothcontroller.app.noisecontrol

import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import com.bluetoothcontroller.app.noisecontrol.protocol.sony.SonyMdrPackets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SonyMdrPacketsTest {

    @Test
    fun escapeAndUnescape_roundTripSpecialBytes() {
        val original = byteArrayOf(0x01, 0x3C, 0x3D, 0x3E, 0x55)
        val escaped = SonyMdrPackets.escape(original)
        assertArrayEquals(
            byteArrayOf(0x01, 0x3D, 0x2C, 0x3D, 0x2D, 0x3D, 0x2E, 0x55),
            escaped
        )
        assertArrayEquals(original, SonyMdrPackets.unescape(escaped))
    }

    @Test
    fun buildAndParseFrame_roundTripsWithEscapedPayloadAndChecksum() {
        val payload = byteArrayOf(0x68, 0x17, 0x3C, 0x3D, 0x3E)
        val frameBytes = SonyMdrPackets.buildFrame(SonyMdrPackets.TYPE_DATA_MDR_V2, seq = 0, payload = payload)
        assertEquals(SonyMdrPackets.START_BYTE, frameBytes.first())
        assertEquals(SonyMdrPackets.END_BYTE, frameBytes.last())

        val parsed = SonyMdrPackets.parseFrame(frameBytes)
        assertNotNull(parsed)
        assertEquals(SonyMdrPackets.TYPE_DATA_MDR_V2, parsed!!.dataType)
        assertEquals(0.toByte(), parsed.seq)
        assertArrayEquals(payload, parsed.payload)

        // Corrupt checksum byte fails parsing
        val corrupted = frameBytes.copyOf()
        corrupted[corrupted.size - 2] = (corrupted[corrupted.size - 2].toInt() xor 0xFF).toByte()
        assertNull(SonyMdrPackets.parseFrame(corrupted))
    }

    @Test
    fun buildAck_togglesSequenceBit() {
        val ackFor0 = SonyMdrPackets.parseFrame(SonyMdrPackets.buildAck(0))
        val ackFor1 = SonyMdrPackets.parseFrame(SonyMdrPackets.buildAck(1))
        assertEquals(SonyMdrPackets.TYPE_ACK, ackFor0?.dataType)
        assertEquals(1.toByte(), ackFor0?.seq)
        assertEquals(0.toByte(), ackFor1?.seq)
    }

    @Test
    fun ncAsmV1AndV2_encodeAndParseModes() {
        assertEquals(
            NoiseControlMode.OFF,
            SonyMdrPackets.parseNcAsmPayload(byteArrayOf(0x67, 0x02, 0x00, 0x02, 0x00))
        )
        assertEquals(
            NoiseControlMode.ANC,
            SonyMdrPackets.parseNcAsmPayload(byteArrayOf(0x69, 0x02, 0x01, 0x02, 0x02))
        )
        assertEquals(
            NoiseControlMode.TRANSPARENCY,
            SonyMdrPackets.parseNcAsmPayload(byteArrayOf(0x67, 0x02, 0x01, 0x02, 0x01))
        )

        assertEquals(
            NoiseControlMode.OFF,
            SonyMdrPackets.parseNcAsmPayload(byteArrayOf(0x67, 0x17, 0x00, 0x00, 0x00, 0x00))
        )
        assertEquals(
            NoiseControlMode.ANC,
            SonyMdrPackets.parseNcAsmPayload(byteArrayOf(0x69, 0x17, 0x01, 0x00, 0x00, 0x00))
        )
        assertEquals(
            NoiseControlMode.TRANSPARENCY,
            SonyMdrPackets.parseNcAsmPayload(byteArrayOf(0x67, 0x17, 0x01, 0x01, 0x00, 0x14))
        )

        assertEquals(0x68.toByte(), SonyMdrPackets.buildNcAsmSetV1(NoiseControlMode.ANC)[0])
        assertEquals(0x68.toByte(), SonyMdrPackets.buildNcAsmSetV2(NoiseControlMode.TRANSPARENCY)[0])
    }
}
