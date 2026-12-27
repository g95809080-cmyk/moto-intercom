package com.kuma.motointercom

import java.nio.ByteBuffer
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoxVoiceEvidenceTest {
    @Test fun unavailableEvidenceFallsBackToOriginalLevelGate() {
        val oldGate = calibratedGate()
        val evidenceGate = calibratedGate()
        val unavailable = VoxVoiceEvidence()

        for (frame in 0 until 8) {
            val now = 1_000L + frame * 10L
            val old = oldGate.update(60.0, now)
            val withEvidence = evidenceGate.update(60.0, now, unavailable)
            assertEquals(old, withEvidence)
        }
        assertEquals(VoxGate.State.OPEN, evidenceGate.currentState())
    }

    @Test fun shortWindowAndResetFallBackToOriginalLevelGate() {
        val filter = WindNoiseFilter()
        val evidence = VoxVoiceEvidence()
        val shortBuffer = pcm(48) { 4_000.0 }
        filter.process(shortBuffer, 48_000, 1)
        evidence.updateFrom(filter, shortBuffer, 48_000, 1)
        assertFalse(evidence.available)

        val oldGate = calibratedGate()
        val evidenceGate = calibratedGate()
        repeat(8) { frame ->
            val now = 1_000L + frame * 10L
            assertEquals(oldGate.update(60.0, now), evidenceGate.update(60.0, now, evidence))
        }
        assertEquals(VoxGate.State.OPEN, evidenceGate.currentState())

        val windBuffer = pcm(480) { 6_000.0 * sin(2.0 * PI * 70.0 * it / 48_000.0) }
        repeat(4) {
            windBuffer.rewind()
            filter.process(windBuffer, 48_000, 1)
        }
        evidence.updateFrom(filter, windBuffer, 48_000, 1)
        assertTrue(evidence.available)
        assertEquals(0, windBuffer.position())
        assertEquals(960, windBuffer.limit())
        evidence.reset()
        assertFalse(evidence.available)
    }

    @Test fun bypassKeepsTrackOpenRegardlessOfWindEvidence() {
        val filter = WindNoiseFilter()
        val evidence = VoxVoiceEvidence()
        val gate = VoxGate(enabled = false, sensitivity = 50)
        repeat(6) { frame ->
            val buffer = pcm(480) { offset ->
                val index = frame * 480 + offset
                6_000.0 * sin(2.0 * PI * 70.0 * index / 48_000.0)
            }
            filter.process(buffer, 48_000, 1)
            evidence.updateFrom(filter, buffer, 48_000, 1)
            val decision = gate.update(65.0, 1_000L + frame * 10L, evidence)
            assertEquals(VoxGate.State.BYPASS, decision.state)
            assertEquals(1.0, decision.trackVolume, 0.0)
        }
    }

    @Test fun normalGustDoesNotOpenCalibratedVoxWithEvidence() {
        val rate = 48_000
        val filter = WindNoiseFilter()
        val evidence = VoxVoiceEvidence()
        val gate = calibratedGate()
        val random = Random(71L)
        var gust = 0.0
        var openFrames = 0

        repeat(100) { frame ->
            val buffer = pcm(rate / 100) {
                gust = 0.992 * gust + (random.nextDouble() * 2.0 - 1.0) * 24.0
                gust.coerceIn(-1_000.0, 1_000.0)
            }
            filter.process(buffer, rate, 1)
            evidence.updateFrom(filter, buffer, rate, 1)
            val level = PcmTransmitGate.approximateLevel(buffer)
            if (gate.update(level, 1_000L + frame * 10L, evidence).state == VoxGate.State.OPEN) {
                openFrames++
            }
        }
        println("VOX_METRIC normalGust evidenceOpenFrames=$openFrames")
        assertEquals(0, openFrames)
    }

    @Test fun strongGustFalseOpenFramesFallByAtLeastEightyPercent() {
        val rate = 48_000
        val filter = WindNoiseFilter()
        val evidence = VoxVoiceEvidence()
        val oldGate = calibratedGate()
        val evidenceGate = calibratedGate()
        val random = Random(907L)
        var gust = 0.0
        var oldOpenFrames = 0
        var evidenceOpenFrames = 0

        repeat(120) { frame ->
            val buffer = pcm(rate / 100) {
                gust = 0.995 * gust + (random.nextDouble() * 2.0 - 1.0) * 180.0
                gust.coerceIn(-8_000.0, 8_000.0)
            }
            filter.process(buffer, rate, 1)
            evidence.updateFrom(filter, buffer, rate, 1)
            val level = PcmTransmitGate.approximateLevel(buffer)
            val now = 1_000L + frame * 10L
            if (oldGate.update(level, now).state == VoxGate.State.OPEN) oldOpenFrames++
            if (evidenceGate.update(level, now, evidence).state == VoxGate.State.OPEN) evidenceOpenFrames++
        }

        println("VOX_METRIC strongGust oldOpenFrames=$oldOpenFrames evidenceOpenFrames=$evidenceOpenFrames")
        assertEquals("frozen V2 fixture changed", 114, oldOpenFrames)
        assertTrue("strong gust false opens=$evidenceOpenFrames", evidenceOpenFrames <= 23)
    }

    @Test fun lowMaleBroadbandShortAndRumbleMixedSpeechOpenWithinOriginalAttackDelay() {
        val rate = 48_000
        assertOpensByFrame("harmonic 110 Hz male", rate) { index ->
            2_200.0 * sin(2.0 * PI * 110.0 * index / rate) +
                4_200.0 * sin(2.0 * PI * 220.0 * index / rate) +
                3_000.0 * sin(2.0 * PI * 330.0 * index / rate) +
                1_500.0 * sin(2.0 * PI * 660.0 * index / rate)
        }
        assertOpensByFrame("broadband voice", rate) { index ->
            4_500.0 * sin(2.0 * PI * 260.0 * index / rate) +
                3_500.0 * sin(2.0 * PI * 780.0 * index / rate) +
                2_000.0 * sin(2.0 * PI * 1_560.0 * index / rate)
        }
        // Four 10 ms frames are the shortest fixture that can satisfy the existing 25 ms attack.
        assertOpensByFrame("short speech", rate, frames = 4) { index ->
            5_000.0 * sin(2.0 * PI * 180.0 * index / rate) +
                4_000.0 * sin(2.0 * PI * 540.0 * index / rate) +
                2_000.0 * sin(2.0 * PI * 1_080.0 * index / rate)
        }
        assertOpensByFrame("voice in rumble", rate, frames = 8) { index ->
            8_000.0 * sin(2.0 * PI * 70.0 * index / rate) +
                2_800.0 * sin(2.0 * PI * 190.0 * index / rate) +
                2_200.0 * sin(2.0 * PI * 380.0 * index / rate) +
                1_400.0 * sin(2.0 * PI * 760.0 * index / rate)
        }
    }

    private fun assertOpensByFrame(
        label: String,
        rate: Int,
        frames: Int = 8,
        source: (Int) -> Double
    ) {
        val filter = WindNoiseFilter()
        val evidence = VoxVoiceEvidence()
        val gate = calibratedGate()
        var openedAt = -1
        repeat(frames) { frame ->
            val buffer = pcm(rate / 100) { offset -> source(frame * rate / 100 + offset) }
            filter.process(buffer, rate, 1)
            evidence.updateFrom(filter, buffer, rate, 1)
            val decision = gate.update(
                PcmTransmitGate.approximateLevel(buffer),
                1_000L + frame * 10L,
                evidence
            )
            if (decision.state == VoxGate.State.OPEN && openedAt < 0) openedAt = frame
        }
        println("VOX_METRIC speech=$label openedAtFrame=$openedAt")
        assertTrue("$label did not open", openedAt >= 0)
        assertTrue("$label added attack delay: frame=$openedAt", openedAt <= 3)
    }

    private fun calibratedGate(): VoxGate = VoxGate(true, sensitivity = 50).apply {
        repeat(70) { update(24.0, it * 10L) }
    }

    private fun pcm(samples: Int, source: (Int) -> Double): ByteBuffer =
        ByteBuffer.allocate(samples * 2).apply {
            repeat(samples) {
                val value = source(it).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                put((value and 0xff).toByte())
                put((value shr 8).toByte())
            }
            flip()
        }
}
