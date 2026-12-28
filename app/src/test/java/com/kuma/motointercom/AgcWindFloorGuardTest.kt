package com.kuma.motointercom

import java.nio.ByteBuffer
import java.util.Random
import java.util.concurrent.CountDownLatch
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgcWindFloorGuardTest {
    @Test fun turbulentWindBroadbandAirflowAndPeriodicBreathPopsStayDucked() {
        val rate = 48_000
        val frameSamples = rate / 100
        val source = WindBreathSource(rate)
        val legacy = AgcWindFloorGuard()
        val filter = WindNoiseFilter()
        val suppressor = BreathPopSuppressor()
        val evidence = VoxVoiceEvidence()
        val guard = AgcWindFloorGuard()
        var beforeSquares = 0.0
        var afterSquares = 0.0
        var legacySquares = 0.0
        var maxSettledGain = 0.0

        repeat(400) { frame ->
            val buffer = pcm(frameSamples) { source.nextSample() }
            filter.process(buffer, rate, 1, 41L)
            suppressor.process(buffer, rate, 1, 41L)
            evidence.updateFrom(filter, buffer, rate, 1)
            val reference = copyOf(buffer)
            legacy.process(reference, evidence, rate, 1, 41L, sending = true, agcEnabled = false)
            if (frame >= 80) beforeSquares += squareSum(buffer)
            guard.process(buffer, evidence, rate, 1, 41L, sending = true)
            if (frame >= 80) {
                legacySquares += squareSum(reference)
                afterSquares += squareSum(buffer)
                maxSettledGain = maxOf(maxSettledGain, guard.currentGain)
            }
        }

        val attenuationDb = 10.0 * log10(afterSquares / beforeSquares)
        assertTrue("wind+airflow+breath attenuation=$attenuationDb dB", attenuationDb <= -10.0)
        val agcReductionDb = 10.0 * log10(afterSquares / legacySquares)
        assertTrue("pre-voice AGC wind reduction=$agcReductionDb dB", agcReductionDb <= -6.0)
        assertTrue("periodic breath pop restored gain to $maxSettledGain", maxSettledGain <= 0.30)
        assertTrue("pre-voice AGC wind never reached deep target: ${guard.currentGain}", guard.currentGain < 0.06)
        assertTrue("soft guard unexpectedly hard-muted", afterSquares > 0.0)
    }

    @Test fun residualWindReceivesMoreThanTenDbSoftAttenuation() {
        val rate = 48_000
        val filter = WindNoiseFilter()
        val evidence = VoxVoiceEvidence()
        val guard = AgcWindFloorGuard()
        var beforeSquares = 0.0
        var afterSquares = 0.0

        repeat(120) { frame ->
            val buffer = pcm(rate / 100) { offset ->
                8_000.0 * sin(2.0 * PI * 70.0 * (frame * rate / 100 + offset) / rate)
            }
            filter.process(buffer, rate, 1, 7L)
            evidence.updateFrom(filter, buffer, rate, 1)
            if (frame >= 100) beforeSquares += squareSum(buffer)
            guard.process(buffer, evidence, rate, 1, 7L, sending = true)
            if (frame >= 100) afterSquares += squareSum(buffer)
        }

        val attenuationDb = 10.0 * log10(afterSquares / beforeSquares)
        assertTrue("residual wind attenuation=$attenuationDb dB", attenuationDb <= -10.0)
        assertTrue("soft guard unexpectedly hard-muted", afterSquares > 0.0)
    }

    @Test fun lowMaleBroadbandShortAndMixedVoiceRestoreUnityWithoutDelay() {
        val rate = 48_000
        val guard = trainedGuard(rate)
        val signals = listOf<(Int) -> Double>(
            { index ->
                2_200.0 * sin(2.0 * PI * 110.0 * index / rate) +
                    4_200.0 * sin(2.0 * PI * 220.0 * index / rate) +
                    2_600.0 * sin(2.0 * PI * 440.0 * index / rate)
            },
            { index ->
                3_200.0 * sin(2.0 * PI * 220.0 * index / rate) +
                    2_800.0 * sin(2.0 * PI * 910.0 * index / rate) +
                    2_100.0 * sin(2.0 * PI * 1_730.0 * index / rate)
            },
            { index -> if (index < rate / 400) 6_000.0 * sin(2.0 * PI * 1_400.0 * index / rate) else 0.0 },
            { index ->
                2_000.0 * sin(2.0 * PI * 70.0 * index / rate) +
                    3_800.0 * sin(2.0 * PI * 220.0 * index / rate) +
                    2_500.0 * sin(2.0 * PI * 880.0 * index / rate)
            }
        )

        signals.forEachIndexed { signalIndex, source ->
            val filter = WindNoiseFilter()
            val evidence = VoxVoiceEvidence()
            val buffer = pcm(rate / 100, source)
            filter.process(buffer, rate, 1, 19L)
            evidence.updateFrom(filter, buffer, rate, 1)
            val expected = bytes(buffer)
            val beforeRms = rms(buffer)
            guard.process(buffer, evidence, rate, 1, 19L, sending = true)
            val attenuationDb = 20.0 * log10(rms(buffer) / beforeRms)
            assertFalse("voice fixture $signalIndex rejected as wind", evidence.rejectsAsWind())
            assertTrue("voice fixture $signalIndex attenuation=$attenuationDb dB", attenuationDb >= -1.0)
            assertArrayEquals("voice fixture $signalIndex was not immediately unity-gain", expected, bytes(buffer))
        }
    }

    @Test fun unavailableEvidenceSmoothlyReleasesAPreviouslyDuckedGain() {
        val rate = 48_000
        val guard = trainedGuard(rate)
        val unavailable = VoxVoiceEvidence()
        val first = pcm(rate / 100) { 2_000.0 }

        guard.process(first, unavailable, rate, 1, 19L, sending = true)
        val firstReleasedGain = guard.currentGain
        assertTrue("neutral frame did not begin releasing gain", firstReleasedGain > 0.25)
        assertTrue("neutral frame jumped straight to unity", firstReleasedGain < 1.0)

        repeat(20) {
            val buffer = pcm(rate / 100) { 2_000.0 }
            guard.process(buffer, unavailable, rate, 1, 19L, sending = true)
        }
        assertTrue("neutral evidence left gain stuck at ${guard.currentGain}", guard.currentGain > 0.99)
    }

    @Test fun postVoiceAgcResidualIsAtLeastSixDbBelowR7PathWithoutTouchingVoice() {
        val rate = 48_000
        val revision = 73L
        val legacyFilter = WindNoiseFilter()
        val protectedFilter = WindNoiseFilter()
        val legacyEvidence = VoxVoiceEvidence()
        val protectedEvidence = VoxVoiceEvidence()
        val legacy = AgcWindFloorGuard()
        val protected = AgcWindFloorGuard()

        var firstRevisedGain = 0.0
        repeat(100) { frame ->
            val legacyWind = pcm(rate / 100) { offset ->
                8_000.0 * sin(2.0 * PI * 70.0 * (frame * rate / 100 + offset) / rate)
            }
            val protectedWind = copyOf(legacyWind)
            legacyFilter.process(legacyWind, rate, 1, revision)
            protectedFilter.process(protectedWind, rate, 1, revision)
            legacyEvidence.updateFrom(legacyFilter, legacyWind, rate, 1)
            protectedEvidence.updateFrom(protectedFilter, protectedWind, rate, 1)
            legacy.process(legacyWind, legacyEvidence, rate, 1, revision, sending = true, agcEnabled = false)
            protected.process(protectedWind, protectedEvidence, rate, 1, revision, sending = true, agcEnabled = true)
        }

        val lightVoice = pcm(rate / 100) { index ->
            380.0 * sin(2.0 * PI * 180.0 * index / rate) +
                520.0 * sin(2.0 * PI * 360.0 * index / rate) +
                310.0 * sin(2.0 * PI * 720.0 * index / rate)
        }
        val protectedVoice = copyOf(lightVoice)
        legacyFilter.process(lightVoice, rate, 1, revision)
        protectedFilter.process(protectedVoice, rate, 1, revision)
        legacyEvidence.updateFrom(legacyFilter, lightVoice, rate, 1)
        protectedEvidence.updateFrom(protectedFilter, protectedVoice, rate, 1)
        val expectedVoice = bytes(protectedVoice)
        protected.process(protectedVoice, protectedEvidence, rate, 1, revision, sending = true, agcEnabled = true)
        legacy.process(lightVoice, legacyEvidence, rate, 1, revision, sending = true, agcEnabled = false)
        assertArrayEquals("light voice onset inherited residual attenuation", expectedVoice, bytes(protectedVoice))

        // A protected onset clears the wind streak. Sustained wind then re-arms from current
        // evidence without depending on a stream-long "voice observed" latch.
        repeat(40) { frame ->
            val wind = pcm(rate / 100) { offset ->
                8_000.0 * sin(2.0 * PI * 70.0 * (frame * rate / 100 + offset) / rate)
            }
            val reference = copyOf(wind)
            legacyFilter.process(reference, rate, 1, revision)
            protectedFilter.process(wind, rate, 1, revision)
            legacyEvidence.updateFrom(legacyFilter, reference, rate, 1)
            protectedEvidence.updateFrom(protectedFilter, wind, rate, 1)
            legacy.process(reference, legacyEvidence, rate, 1, revision, sending = true, agcEnabled = false)
            protected.process(wind, protectedEvidence, rate, 1, revision, sending = true)
            if (frame == 0) {
                assertTrue("single wind frame armed deep suppression", protected.currentGain > 0.045)
            }
        }
        repeat(20) { frame ->
            val voice = pcm(rate / 100) { offset ->
                val phase = 2.0 * PI * 180.0 * (frame * rate / 100 + offset) / rate
                380.0 * sin(phase) + 520.0 * sin(2 * phase) + 310.0 * sin(4 * phase)
            }
            val reference = copyOf(voice)
            legacyFilter.process(reference, rate, 1, revision)
            protectedFilter.process(voice, rate, 1, revision)
            legacyEvidence.updateFrom(legacyFilter, reference, rate, 1)
            protectedEvidence.updateFrom(protectedFilter, voice, rate, 1)
            legacy.process(reference, legacyEvidence, rate, 1, revision, sending = true, agcEnabled = false)
            protected.process(voice, protectedEvidence, rate, 1, revision, sending = true)
            assertArrayEquals("sustained light speech changed at frame $frame", bytes(reference), bytes(voice))
        }

        var legacySquares = 0.0
        var protectedSquares = 0.0
        repeat(80) { frame ->
            val legacyWind = pcm(rate / 100) { offset ->
                8_000.0 * sin(2.0 * PI * 70.0 * (frame * rate / 100 + offset) / rate)
            }
            val protectedWind = copyOf(legacyWind)
            legacyFilter.process(legacyWind, rate, 1, revision)
            protectedFilter.process(protectedWind, rate, 1, revision)
            legacyEvidence.updateFrom(legacyFilter, legacyWind, rate, 1)
            protectedEvidence.updateFrom(protectedFilter, protectedWind, rate, 1)
            legacy.process(legacyWind, legacyEvidence, rate, 1, revision, sending = true, agcEnabled = false)
            protected.process(protectedWind, protectedEvidence, rate, 1, revision, sending = true, agcEnabled = true)
            if (frame >= 40) {
                legacySquares += squareSum(legacyWind)
                protectedSquares += squareSum(protectedWind)
            }
        }

        val deltaDb = 10.0 * log10(protectedSquares / legacySquares)
        assertTrue("post-voice protected residual delta=$deltaDb dB", deltaDb <= -6.0)
        assertTrue("post-voice protected residual was hard-muted", protectedSquares > 0.0)
        assertTrue("protected residual never reached the deeper target: ${protected.currentGain}", protected.currentGain < 0.06)

        val returningLightVoice = pcm(rate / 100) { index ->
            380.0 * sin(2.0 * PI * 180.0 * index / rate) +
                520.0 * sin(2.0 * PI * 360.0 * index / rate) +
                310.0 * sin(2.0 * PI * 720.0 * index / rate)
        }
        protectedFilter.process(returningLightVoice, rate, 1, revision)
        protectedEvidence.updateFrom(protectedFilter, returningLightVoice, rate, 1)
        val expectedReturningVoice = bytes(returningLightVoice)
        protected.process(
            returningLightVoice,
            protectedEvidence,
            rate,
            1,
            revision,
            sending = true,
            agcEnabled = true
        )
        assertArrayEquals(
            "returning light voice did not recover from the 0.045x residual target on its first frame",
            expectedReturningVoice,
            bytes(returningLightVoice)
        )

        repeat(100) { frame ->
            val revisedWind = pcm(rate / 100) { offset ->
                8_000.0 * sin(2.0 * PI * 70.0 * (frame * rate / 100 + offset) / rate)
            }
            protectedFilter.process(revisedWind, rate, 1, revision + 1)
            protectedEvidence.updateFrom(protectedFilter, revisedWind, rate, 1)
            protected.process(
                revisedWind,
                protectedEvidence,
                rate,
                1,
                revision + 1,
                sending = true,
                agcEnabled = true
            )
            if (frame == 0) firstRevisedGain = protected.currentGain
        }
        assertTrue(
            "revision reset leaked an armed wind streak into first gain=$firstRevisedGain",
            firstRevisedGain > 0.20
        )
        assertTrue(
            "current revised wind did not independently reach deep gain=${protected.currentGain}",
            protected.currentGain < 0.06
        )
    }

    @Test fun speechLikeInterferenceCannotLockDeepSuppressionOrDamageFollowingVoice() {
        val rate = 48_000
        val revision = 91L
        val interference = listOf<(Int) -> Double>(
            { index -> 5_000.0 * sin(2.0 * PI * 55.0 * index / rate) },
            { index -> 4_000.0 * sin(2.0 * PI * 1_900.0 * index / rate) },
            { index -> if (index % 29 < 11) 3_500.0 else -3_500.0 },
            { index ->
                val phase = index % (rate / 5)
                if (phase < rate / 100) 6_000.0 * sin(PI * phase / (rate / 100.0)) else 0.0
            }
        )

        interference.forEachIndexed { fixture, source ->
            val guard = AgcWindFloorGuard()
            val filter = WindNoiseFilter()
            val evidence = VoxVoiceEvidence()
            repeat(80) { frame ->
                val buffer = pcm(rate / 100) { offset -> source(frame * rate / 100 + offset) }
                filter.process(buffer, rate, 1, revision + fixture)
                evidence.updateFrom(filter, buffer, rate, 1)
                guard.process(buffer, evidence, rate, 1, revision + fixture, sending = true)
            }

            val voice = pcm(rate / 100) { index ->
                900.0 * sin(2.0 * PI * 110.0 * index / rate) +
                    2_800.0 * sin(2.0 * PI * 220.0 * index / rate) +
                    1_900.0 * sin(2.0 * PI * 440.0 * index / rate)
            }
            filter.process(voice, rate, 1, revision + fixture)
            evidence.updateFrom(filter, voice, rate, 1)
            val expected = bytes(voice)
            guard.process(voice, evidence, rate, 1, revision + fixture, sending = true)
            assertFalse("fixture $fixture made following voice look like wind", evidence.rejectsAsWind())
            assertArrayEquals("fixture $fixture locked attenuation onto following voice", expected, bytes(voice))
            assertEquals("fixture $fixture did not recover unity", 1.0, guard.currentGain, 0.0)
        }
    }

    @Test fun bypassClosedWindowThreadAndRevisionResetAreByteExactAndIsolated() {
        val rate = 48_000
        val unavailable = VoxVoiceEvidence()

        val bypassed = windowedVoice(rate)
        val expectedBypassed = bytes(bypassed)
        val bypassGuard = trainedGuard(rate)
        bypassGuard.process(bypassed, unavailable, rate, 1, 31L, sending = false)
        assertArrayEquals(expectedBypassed, bytes(bypassed))
        assertEquals(1.0, bypassGuard.currentGain, 0.0)

        val revised = windowedVoice(rate)
        val revisedExpected = bytes(revised)
        val revisionGuard = trainedGuard(rate)
        revisionGuard.process(revised, unavailable, rate, 1, 32L, sending = true)
        assertArrayEquals(revisedExpected, bytes(revised))
        assertEquals(1.0, revisionGuard.currentGain, 0.0)

        val rateChanged = windowedVoice(rate)
        val rateChangedExpected = bytes(rateChanged)
        val rateGuard = trainedGuard(rate)
        rateGuard.process(rateChanged, unavailable, 16_000, 1, 19L, sending = true)
        assertArrayEquals(rateChangedExpected, bytes(rateChanged))
        assertEquals(1.0, rateGuard.currentGain, 0.0)

        val channelsChanged = windowedVoice(rate)
        val channelsChangedExpected = bytes(channelsChanged)
        val channelGuard = trainedGuard(rate)
        channelGuard.process(channelsChanged, unavailable, rate, 2, 19L, sending = true)
        assertArrayEquals(channelsChangedExpected, bytes(channelsChanged))
        assertEquals(1.0, channelGuard.currentGain, 0.0)

        val threaded = windowedVoice(rate)
        val threadedExpected = bytes(threaded)
        val threadGuard = trainedGuard(rate)
        val done = CountDownLatch(1)
        Thread {
            threadGuard.process(threaded, unavailable, rate, 1, 19L, sending = true)
            done.countDown()
        }.start()
        done.await()
        assertArrayEquals(threadedExpected, bytes(threaded))
        assertEquals(1.0, threadGuard.currentGain, 0.0)

        val prefix = byteRange(threaded, 0, threaded.position())
        val tail = byteRange(threaded, threaded.limit(), threaded.capacity())
        assertArrayEquals(prefix, byteRange(threaded, 0, threaded.position()))
        assertArrayEquals(tail, byteRange(threaded, threaded.limit(), threaded.capacity()))
    }

    private fun trainedGuard(rate: Int): AgcWindFloorGuard {
        val filter = WindNoiseFilter()
        val evidence = VoxVoiceEvidence()
        val guard = AgcWindFloorGuard()
        repeat(100) { frame ->
            val buffer = pcm(rate / 100) { offset ->
                8_000.0 * sin(2.0 * PI * 70.0 * (frame * rate / 100 + offset) / rate)
            }
            filter.process(buffer, rate, 1, 19L)
            evidence.updateFrom(filter, buffer, rate, 1)
            guard.process(buffer, evidence, rate, 1, 19L, sending = true)
        }
        assertTrue(guard.currentGain < 0.25)
        return guard
    }

    private class WindBreathSource(private val rate: Int) {
        private val windRandom = Random(20260601L)
        private val breathRandom = Random(20260602L)
        private var sampleIndex = 0L
        private var windLp1 = 0.0
        private var windLp2 = 0.0
        private var breathLp = 0.0
        private val windAlpha = 1.0 - exp(-2.0 * PI * 110.0 / rate)
        private val breathAlpha = 1.0 - exp(-2.0 * PI * 140.0 / rate)

        fun nextSample(): Double {
            val t = sampleIndex++.toDouble() / rate
            val whiteWind = windRandom.nextDouble() * 2.0 - 1.0
            windLp1 += windAlpha * (whiteWind - windLp1)
            windLp2 += windAlpha * (windLp1 - windLp2)
            val gustMod = 0.80 + 0.20 * sin(2.0 * PI * 0.65 * t)
            val wind = gustMod * (windLp2 * 8_500.0 + whiteWind * 140.0)

            val cyclePosition = t % 0.40
            val breath = if (cyclePosition < 0.06) {
                val envelope = sin(PI * cyclePosition / 0.06)
                val whiteBreath = breathRandom.nextDouble() * 2.0 - 1.0
                breathLp += breathAlpha * (whiteBreath - breathLp)
                envelope * breathLp * 6_000.0
            } else {
                breathLp *= 0.92
                0.0
            }
            return wind + breath
        }
    }

    private fun windowedVoice(rate: Int): ByteBuffer {
        val prefix = 8
        val validBytes = rate / 100 * 2
        val buffer = ByteBuffer.allocate(prefix + validBytes + 12)
        repeat(buffer.capacity()) { buffer.put(it, (0x31 + it % 23).toByte()) }
        repeat(rate / 100) { index ->
            val value = (4_000.0 * sin(2.0 * PI * 440.0 * index / rate)).toInt()
            buffer.put(prefix + index * 2, value.toByte())
            buffer.put(prefix + index * 2 + 1, (value shr 8).toByte())
        }
        buffer.position(prefix)
        buffer.limit(prefix + validBytes)
        return buffer
    }

    private fun pcm(samples: Int, source: (Int) -> Double): ByteBuffer =
        ByteBuffer.allocate(samples * 2).also { buffer ->
            repeat(samples) { index ->
                val value = source(index).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                buffer.put(index * 2, value.toByte())
                buffer.put(index * 2 + 1, (value shr 8).toByte())
            }
        }

    private fun copyOf(buffer: ByteBuffer): ByteBuffer =
        ByteBuffer.wrap(bytes(buffer)).order(buffer.order())

    private fun bytes(buffer: ByteBuffer): ByteArray = buffer.duplicate().also {
        it.limit(it.capacity())
    }.let { view -> ByteArray(view.capacity()) { view.get(it) } }

    private fun byteRange(buffer: ByteBuffer, from: Int, to: Int): ByteArray =
        buffer.duplicate().also { it.limit(it.capacity()) }.let { view ->
            ByteArray(to - from) { offset -> view.get(from + offset) }
        }

    private fun squareSum(buffer: ByteBuffer): Double {
        var sum = 0.0
        var byteIndex = buffer.position()
        while (byteIndex < buffer.limit()) {
            val value = (((buffer.get(byteIndex + 1).toInt()) shl 8) or
                (buffer.get(byteIndex).toInt() and 0xff)).toShort().toDouble()
            sum += value * value
            byteIndex += 2
        }
        return sum
    }

    private fun rms(buffer: ByteBuffer): Double = sqrt(squareSum(buffer) / (buffer.remaining() / 2))
}
