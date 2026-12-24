package com.bluetoothcontroller.app.noisecontrol

import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import com.bluetoothcontroller.app.noisecontrol.protocol.airpods.AirPodsBleDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AirPodsBleDetectorTest {

    private fun makePacket(
        modelHigh: Int,
        modelLow: Int,
        status: Int,
        budsByte: Int,
        caseByte: Int
    ): ByteArray {
        val data = ByteArray(16)
        data[0] = 0x07
        data[1] = 0x19
        data[2] = 0x01
        data[3] = modelHigh.toByte()
        data[4] = modelLow.toByte()
        data[5] = status.toByte()
        data[6] = budsByte.toByte()
        data[7] = caseByte.toByte()
        return data
    }

    @Test
    fun parseAppleManufacturerData_detectsAirPodsPro2Variants() {
        val lightning = AirPodsBleDetector.parseAppleManufacturerData(
            makePacket(0x14, 0x20, status = 0x20, budsByte = 0x89, caseByte = 0x05)
        )
        assertNotNull(lightning)
        assertEquals(HeadphoneModel.AIRPODS_PRO_2, lightning!!.model)
        assertEquals(80, lightning.battery.left)
        assertEquals(90, lightning.battery.right)
        assertEquals(50, lightning.battery.caseBattery)

        // Flipped bit (bit 5 == 0) swaps left/right
        val usbcFlipped = AirPodsBleDetector.parseAppleManufacturerData(
            makePacket(0x24, 0x20, status = 0x00, budsByte = 0x89, caseByte = 0x0F)
        )
        assertNotNull(usbcFlipped)
        assertEquals(HeadphoneModel.AIRPODS_PRO_2, usbcFlipped!!.model)
        assertEquals(90, usbcFlipped.battery.left)
        assertEquals(80, usbcFlipped.battery.right)
        assertNull(usbcFlipped.battery.caseBattery)
    }

    @Test
    fun parseAppleManufacturerData_detectsOtherSupportedModels() {
        assertEquals(
            HeadphoneModel.AIRPODS_PRO_1,
            AirPodsBleDetector.parseAppleManufacturerData(makePacket(0x0E, 0x20, 0x20, 0xAA, 0x07))?.model
        )
        assertEquals(
            HeadphoneModel.AIRPODS_4_ANC,
            AirPodsBleDetector.parseAppleManufacturerData(makePacket(0x1B, 0x20, 0x20, 0x76, 0x04))?.model
        )
        val max = AirPodsBleDetector.parseAppleManufacturerData(makePacket(0x0A, 0x20, 0x20, 0x9F, 0x0F))
        assertNotNull(max)
        assertEquals(HeadphoneModel.AIRPODS_MAX, max!!.model)
        assertEquals(90, max.battery.single)
    }

    @Test
    fun parseAppleManufacturerData_rejectsInvalidPackets() {
        assertNull(AirPodsBleDetector.parseAppleManufacturerData(ByteArray(10)))
        val wrongType = makePacket(0x14, 0x20, 0x20, 0x88, 0x05).also { it[0] = 0x10 }
        assertNull(AirPodsBleDetector.parseAppleManufacturerData(wrongType))
        assertNull(AirPodsBleDetector.parseAppleManufacturerData(makePacket(0x99, 0x99, 0x20, 0x88, 0x05)))
    }
}
