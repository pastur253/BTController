package com.bluetoothcontroller.app.noisecontrol

import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import com.bluetoothcontroller.app.noisecontrol.protocol.samsung.GalaxyBudsPackets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GalaxyBudsPacketsTest {

    @Test
    fun crc16Xmodem_matchesStandardVector() {
        val crc = GalaxyBudsPackets.crc16Xmodem("123456789".toByteArray(Charsets.US_ASCII))
        assertEquals(0x31C3, crc)
    }

    @Test
    fun buildAndParseSetNoiseControlPacket_roundTripsAllModes() {
        for (mode in NoiseControlMode.entries) {
            val bytes = GalaxyBudsPackets.buildSetNoiseControlPacket(mode)
            assertEquals(GalaxyBudsPackets.PREAMBLE, bytes.first())
            assertEquals(GalaxyBudsPackets.POSTAMBLE, bytes.last())

            val frame = GalaxyBudsPackets.parseFrame(bytes)
            assertNotNull(frame)
            assertEquals(GalaxyBudsPackets.MSG_SET_NOISE_CONTROLS, frame!!.msgId)
            assertEquals(1, frame.payload.size)
            assertEquals(mode, GalaxyBudsPackets.byteToMode(frame.payload[0]))
        }
    }

    @Test
    fun parseNoiseControlUpdate_parsesMessage77AndRejectsCorruptCrc() {
        val bytes = GalaxyBudsPackets.buildFrame(
            GalaxyBudsPackets.MSG_NOISE_CONTROLS_UPDATE,
            byteArrayOf(0x03)
        )
        val frame = GalaxyBudsPackets.parseFrame(bytes)
        assertNotNull(frame)
        assertEquals(NoiseControlMode.ADAPTIVE, GalaxyBudsPackets.parseNoiseControlUpdate(frame!!))

        val bad = bytes.copyOf()
        bad[4] = 0x01
        assertNull(GalaxyBudsPackets.parseFrame(bad))
    }
}
