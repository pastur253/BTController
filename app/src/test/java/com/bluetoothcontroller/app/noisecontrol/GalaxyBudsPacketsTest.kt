package com.bluetoothcontroller.app.noisecontrol

import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import com.bluetoothcontroller.app.noisecontrol.protocol.samsung.GalaxyBudsPackets
import com.bluetoothcontroller.app.noisecontrol.protocol.samsung.GalaxyBudsStreamParser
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

    @Test
    fun streamParser_handlesFragmentedReadsAndEmbeddedMarkers() {
        val frameWithMarkers = GalaxyBudsPackets.buildFrame(
            GalaxyBudsPackets.MSG_NOISE_CONTROLS_UPDATE,
            byteArrayOf(0x02, GalaxyBudsPackets.PREAMBLE, GalaxyBudsPackets.POSTAMBLE)
        )
        val secondFrame = GalaxyBudsPackets.buildFrame(
            GalaxyBudsPackets.MSG_NOISE_CONTROLS_UPDATE,
            byteArrayOf(0x01)
        )
        val stream = byteArrayOf(0x00, 0x11) + frameWithMarkers + secondFrame

        val parser = GalaxyBudsStreamParser()
        val modes = mutableListOf<NoiseControlMode?>()
        var offset = 0
        while (offset < stream.size) {
            val end = minOf(offset + 2, stream.size)
            val chunk = stream.copyOfRange(offset, end)
            for (frame in parser.feed(chunk)) {
                modes.add(GalaxyBudsPackets.parseNoiseControlUpdate(frame))
            }
            offset = end
        }

        assertEquals(listOf(NoiseControlMode.TRANSPARENCY, NoiseControlMode.ANC), modes)
    }

    @Test
    fun streamParser_resyncsAfterCorruptPreambleAndBadCrc() {
        val falsePreamble = byteArrayOf(GalaxyBudsPackets.PREAMBLE, 0x01, 0x00, 0x00)
        val corruptFrame = GalaxyBudsPackets.buildFrame(
            GalaxyBudsPackets.MSG_NOISE_CONTROLS_UPDATE,
            byteArrayOf(0x02)
        ).also { it[4] = 0x03 }
        val validFrame = GalaxyBudsPackets.buildFrame(
            GalaxyBudsPackets.MSG_NOISE_CONTROLS_UPDATE,
            byteArrayOf(0x00) // OFF
        )

        val parser = GalaxyBudsStreamParser()
        val frames = parser.feed(falsePreamble + corruptFrame + validFrame)
        assertEquals(1, frames.size)
        assertEquals(NoiseControlMode.OFF, GalaxyBudsPackets.parseNoiseControlUpdate(frames[0]))
    }
}
