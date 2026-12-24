package com.bluetoothcontroller.app.noisecontrol

import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import com.bluetoothcontroller.app.noisecontrol.protocol.airpods.AirPodsAapPackets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AirPodsAapPacketsTest {

    @Test
    fun buildSetListeningModePacket_encodesAllFourModes() {
        assertArrayEquals(
            byteArrayOf(0x04, 0x00, 0x04, 0x00, 0x09, 0x00, 0x0D, 0x01, 0x00, 0x00, 0x00),
            AirPodsAapPackets.buildSetListeningModePacket(NoiseControlMode.OFF)
        )
        assertArrayEquals(
            byteArrayOf(0x04, 0x00, 0x04, 0x00, 0x09, 0x00, 0x0D, 0x02, 0x00, 0x00, 0x00),
            AirPodsAapPackets.buildSetListeningModePacket(NoiseControlMode.ANC)
        )
        assertArrayEquals(
            byteArrayOf(0x04, 0x00, 0x04, 0x00, 0x09, 0x00, 0x0D, 0x03, 0x00, 0x00, 0x00),
            AirPodsAapPackets.buildSetListeningModePacket(NoiseControlMode.TRANSPARENCY)
        )
        assertArrayEquals(
            byteArrayOf(0x04, 0x00, 0x04, 0x00, 0x09, 0x00, 0x0D, 0x04, 0x00, 0x00, 0x00),
            AirPodsAapPackets.buildSetListeningModePacket(NoiseControlMode.ADAPTIVE)
        )
    }

    @Test
    fun parsePacket_parsesListeningModeNotifications() {
        for (mode in NoiseControlMode.entries) {
            val packet = AirPodsAapPackets.buildSetListeningModePacket(mode)
            val parsed = AirPodsAapPackets.parsePacket(packet)
            assertNotNull(parsed)
            assertEquals(mode, parsed!!.mode)
            assertNull(parsed.battery)
        }
    }

    @Test
    fun parsePacket_parsesMultiComponentBatteryWithDisconnectedComponent() {
        val packet = byteArrayOf(
            0x04, 0x00, 0x04, 0x00, 0x04, 0x00, 0x04, 0x00,
            0x03, // count = 3
            0x04, 0x00, 85, 0x01, 0x00,       // Left 85%
            0x02, 0x00, 90, 0x01, 0x00,       // Right 90%
            0x08, 0x00, 127, 0x04, 0x00       // Case disconnected (127 -> null)
        )
        val parsed = AirPodsAapPackets.parsePacket(packet)
        assertNotNull(parsed)
        assertNull(parsed!!.mode)
        assertEquals(85, parsed.battery?.left)
        assertEquals(90, parsed.battery?.right)
        assertNull(parsed.battery?.caseBattery)
        assertEquals("L 85% · R 90%", parsed.battery?.formatShort())
    }

    @Test
    fun parsePacket_returnsNullForUnknownOrShortPacket() {
        assertNull(AirPodsAapPackets.parsePacket(byteArrayOf(0x01, 0x02)))
        assertNull(
            AirPodsAapPackets.parsePacket(
                byteArrayOf(0x04, 0x00, 0x04, 0x00, 0x09, 0x00, 0x0D, 0x99.toByte())
            )
        )
    }

    @Test
    fun parsePackets_handlesConcatenatedModeAndBatteryAndLeadingNoise() {
        val noise = byteArrayOf(0xAA.toByte(), 0xBB.toByte())
        val modePacket = AirPodsAapPackets.buildSetListeningModePacket(NoiseControlMode.TRANSPARENCY)
        val batteryPacket = byteArrayOf(
            0x04, 0x00, 0x04, 0x00, 0x04, 0x00, 0x04, 0x00,
            0x02,
            0x04, 0x00, 70, 0x01, 0x00,
            0x02, 0x00, 75, 0x01, 0x00
        )
        val secondModePacket = AirPodsAapPackets.buildSetListeningModePacket(NoiseControlMode.ADAPTIVE)
        val combined = noise + modePacket + batteryPacket + secondModePacket

        val events = AirPodsAapPackets.parsePackets(combined)
        assertEquals(3, events.size)
        assertEquals(NoiseControlMode.TRANSPARENCY, events[0].mode)
        assertEquals(70, events[1].battery?.left)
        assertEquals(75, events[1].battery?.right)
        assertEquals(NoiseControlMode.ADAPTIVE, events[2].mode)
    }

    @Test
    fun parsePackets_respectsLengthParameter() {
        val first = AirPodsAapPackets.buildSetListeningModePacket(NoiseControlMode.ANC)
        val second = AirPodsAapPackets.buildSetListeningModePacket(NoiseControlMode.OFF)
        val combined = first + second

        val events = AirPodsAapPackets.parsePackets(combined, first.size)
        assertEquals(1, events.size)
        assertEquals(NoiseControlMode.ANC, events[0].mode)
    }
}
