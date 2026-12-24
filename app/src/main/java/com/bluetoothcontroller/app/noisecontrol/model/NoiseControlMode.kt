package com.bluetoothcontroller.app.noisecontrol.model

enum class NoiseControlMode(
    val id: String,
    val labelRu: String,
    val shortLabelRu: String
) {
    OFF("off", "Выкл", "Выкл"),
    ANC("anc", "Шумоподавление", "Шумодав"),
    TRANSPARENCY("transparency", "Прозрачность", "Прозрачн."),
    ADAPTIVE("adaptive", "Адаптивный", "Адаптив");

    companion object {
        fun fromId(id: String?): NoiseControlMode? {
            if (id.isNullOrBlank()) return null
            return entries.firstOrNull { it.id == id }
        }
    }
}
