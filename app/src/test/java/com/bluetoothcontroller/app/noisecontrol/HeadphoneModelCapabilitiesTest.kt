package com.bluetoothcontroller.app.noisecontrol

import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadphoneModelCapabilitiesTest {

    @Test
    fun fourModeModels_includeAdaptive() {
        val fourModeModels = listOf(
            HeadphoneModel.AIRPODS_PRO_2,
            HeadphoneModel.AIRPODS_4_ANC,
            HeadphoneModel.GALAXY_BUDS_3_PRO
        )
        for (model in fourModeModels) {
            assertEquals(4, model.supportedModes.size)
            assertTrue(model.supportedModes.contains(NoiseControlMode.ADAPTIVE))
        }
    }

    @Test
    fun threeModeModels_excludeAdaptive() {
        val threeModeModels = listOf(
            HeadphoneModel.AIRPODS_PRO_1,
            HeadphoneModel.AIRPODS_MAX,
            HeadphoneModel.SONY_WH_XM,
            HeadphoneModel.SONY_WF_XM,
            HeadphoneModel.GALAXY_BUDS_SERIES
        )
        for (model in threeModeModels) {
            assertEquals(3, model.supportedModes.size)
            assertFalse(model.supportedModes.contains(NoiseControlMode.ADAPTIVE))
        }
    }

    @Test
    fun modelAndModeLookupById_roundTrips() {
        for (model in HeadphoneModel.entries) {
            assertEquals(model, HeadphoneModel.fromId(model.id))
        }
        for (mode in NoiseControlMode.entries) {
            assertEquals(mode, NoiseControlMode.fromId(mode.id))
        }
    }
}
