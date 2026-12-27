package com.kuma.motointercom.group.cloud

import com.ss.bytertc.engine.type.AnsMode
import java.util.Locale

internal enum class VolcGroupRtcAnsMode {
    DISABLE,
    LOW,
    MEDIUM,
    HIGH,
    AUTOMATIC;

    fun toSdkMode(): AnsMode = when (this) {
        DISABLE -> AnsMode.ANS_MODE_DISABLE
        LOW -> AnsMode.ANS_MODE_LOW
        MEDIUM -> AnsMode.ANS_MODE_MEDIUM
        HIGH -> AnsMode.ANS_MODE_HIGH
        AUTOMATIC -> AnsMode.ANS_MODE_AUTOMATIC
    }

    companion object {
        val DEFAULT = AUTOMATIC

        fun parse(configuredValue: String?): VolcGroupRtcAnsMode {
            if (configuredValue.isNullOrBlank()) return DEFAULT
            val normalized = configuredValue.trim().uppercase(Locale.ROOT)
            return entries.firstOrNull { it.name == normalized }
                ?: throw IllegalArgumentException(
                    "Unsupported VolcEngine RTC ANS mode '$configuredValue'; " +
                        "expected ${entries.joinToString { it.name }}"
                )
        }
    }
}

internal fun configureVolcGroupRtcAns(
    configuredValue: String?,
    setAnsMode: (AnsMode) -> Int
): VolcGroupRtcAnsMode {
    val mode = VolcGroupRtcAnsMode.parse(configuredValue)
    val result = setAnsMode(mode.toSdkMode())
    check(result == 0) { "RTCEngine.setAnsMode(${mode.name}) failed with code $result" }
    return mode
}
