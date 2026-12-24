package com.bluetoothcontroller.app.noisecontrol.model

enum class HeadphoneBrand(val displayName: String) {
    APPLE("Apple"),
    SONY("Sony"),
    SAMSUNG("Samsung")
}

enum class HeadphoneModel(
    val id: String,
    val brand: HeadphoneBrand,
    val displayName: String,
    val supportedModes: List<NoiseControlMode>,
    val protocolId: String
) {
    AIRPODS_PRO_2(
        id = "airpods_pro_2",
        brand = HeadphoneBrand.APPLE,
        displayName = "AirPods Pro 2",
        supportedModes = listOf(
            NoiseControlMode.OFF,
            NoiseControlMode.ANC,
            NoiseControlMode.TRANSPARENCY,
            NoiseControlMode.ADAPTIVE
        ),
        protocolId = "airpods_aap"
    ),
    AIRPODS_PRO_1(
        id = "airpods_pro_1",
        brand = HeadphoneBrand.APPLE,
        displayName = "AirPods Pro",
        supportedModes = listOf(
            NoiseControlMode.OFF,
            NoiseControlMode.ANC,
            NoiseControlMode.TRANSPARENCY
        ),
        protocolId = "airpods_aap"
    ),
    AIRPODS_4_ANC(
        id = "airpods_4_anc",
        brand = HeadphoneBrand.APPLE,
        displayName = "AirPods 4 (ANC)",
        supportedModes = listOf(
            NoiseControlMode.OFF,
            NoiseControlMode.ANC,
            NoiseControlMode.TRANSPARENCY,
            NoiseControlMode.ADAPTIVE
        ),
        protocolId = "airpods_aap"
    ),
    AIRPODS_MAX(
        id = "airpods_max",
        brand = HeadphoneBrand.APPLE,
        displayName = "AirPods Max",
        supportedModes = listOf(
            NoiseControlMode.OFF,
            NoiseControlMode.ANC,
            NoiseControlMode.TRANSPARENCY
        ),
        protocolId = "airpods_aap"
    ),
    SONY_WH_XM(
        id = "sony_wh_xm",
        brand = HeadphoneBrand.SONY,
        displayName = "Sony WH-1000XM",
        supportedModes = listOf(
            NoiseControlMode.OFF,
            NoiseControlMode.ANC,
            NoiseControlMode.TRANSPARENCY
        ),
        protocolId = "sony_mdr"
    ),
    SONY_WF_XM(
        id = "sony_wf_xm",
        brand = HeadphoneBrand.SONY,
        displayName = "Sony WF-1000XM / LinkBuds",
        supportedModes = listOf(
            NoiseControlMode.OFF,
            NoiseControlMode.ANC,
            NoiseControlMode.TRANSPARENCY
        ),
        protocolId = "sony_mdr"
    ),
    GALAXY_BUDS_3_PRO(
        id = "galaxy_buds_3_pro",
        brand = HeadphoneBrand.SAMSUNG,
        displayName = "Galaxy Buds3 Pro",
        supportedModes = listOf(
            NoiseControlMode.OFF,
            NoiseControlMode.ANC,
            NoiseControlMode.TRANSPARENCY,
            NoiseControlMode.ADAPTIVE
        ),
        protocolId = "samsung_buds"
    ),
    GALAXY_BUDS_SERIES(
        id = "galaxy_buds_series",
        brand = HeadphoneBrand.SAMSUNG,
        displayName = "Galaxy Buds (Pro/2/FE)",
        supportedModes = listOf(
            NoiseControlMode.OFF,
            NoiseControlMode.ANC,
            NoiseControlMode.TRANSPARENCY
        ),
        protocolId = "samsung_buds"
    );

    companion object {
        const val PROTOCOL_AIRPODS_AAP = "airpods_aap"
        const val PROTOCOL_SONY_MDR = "sony_mdr"
        const val PROTOCOL_SAMSUNG_BUDS = "samsung_buds"

        fun fromId(id: String?): HeadphoneModel? {
            if (id.isNullOrBlank()) return null
            return entries.firstOrNull { it.id == id }
        }
    }
}
