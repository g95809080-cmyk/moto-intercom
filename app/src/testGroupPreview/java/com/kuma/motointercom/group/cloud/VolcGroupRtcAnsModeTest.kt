package com.kuma.motointercom.group.cloud

import com.ss.bytertc.engine.type.AnsMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VolcGroupRtcAnsModeTest {
    @Test
    fun `default is automatic for absent or blank configuration`() {
        assertEquals(VolcGroupRtcAnsMode.AUTOMATIC, VolcGroupRtcAnsMode.parse(null))
        assertEquals(VolcGroupRtcAnsMode.AUTOMATIC, VolcGroupRtcAnsMode.parse("  "))
    }

    @Test
    fun `all supported names map to the matching sdk enum`() {
        val expected = mapOf(
            "DISABLE" to AnsMode.ANS_MODE_DISABLE,
            "LOW" to AnsMode.ANS_MODE_LOW,
            "MEDIUM" to AnsMode.ANS_MODE_MEDIUM,
            "HIGH" to AnsMode.ANS_MODE_HIGH,
            "AUTOMATIC" to AnsMode.ANS_MODE_AUTOMATIC
        )

        expected.forEach { (configured, sdkMode) ->
            val parsed = VolcGroupRtcAnsMode.parse(" ${configured.lowercase()} ")
            assertEquals(configured, parsed.name)
            assertEquals(sdkMode, parsed.toSdkMode())
        }
    }

    @Test
    fun `invalid name is rejected before sdk call`() {
        var called = false

        assertThrows(IllegalArgumentException::class.java) {
            configureVolcGroupRtcAns("MAXIMUM") {
                called = true
                0
            }
        }
        assertEquals(false, called)
    }

    @Test
    fun `nonzero sdk result fails explicitly`() {
        val failure = assertThrows(IllegalStateException::class.java) {
            configureVolcGroupRtcAns("HIGH") { -2 }
        }

        assertEquals("RTCEngine.setAnsMode(HIGH) failed with code -2", failure.message)
    }
}
