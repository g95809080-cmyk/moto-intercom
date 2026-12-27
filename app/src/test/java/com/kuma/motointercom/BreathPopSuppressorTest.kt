package com.kuma.motointercom

import java.nio.ByteBuffer
import java.util.Random
import java.util.concurrent.CountDownLatch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BreathPopSuppressorTest {
    @Test fun breathBurst80To120MsIsAttenuatedByAtLeastSixDbAtCommonRates() {
        for (rate in listOf(8_000, 16_000, 44_100, 48_000)) {
            for (durationMs in listOf(80, 100, 120)) {
                val frameSamples = rate / 100
                val frames = durationMs / 10
                val totalSamples = frames * frameSamples
                val random = Random(4_200L + rate + durationMs)
                val alpha = 1.0 - exp(-2.0 * PI * 120.0 / rate)
                var lp1 = 0.0
                var lp2 = 0.0
                val suppressor = BreathPopSuppressor()
                var rawSquares = 0.0
                var filteredSquares = 0.0
                var rawPeak = 0.0
                var filteredPeak = 0.0

                repeat(frames) { frame ->
                    val buffer = pcm(frameSamples) { offset ->
                        val sampleIndex = frame * frameSamples + offset
                        val envelope = sin(PI * sampleIndex / totalSamples)
                        lp1 += alpha * ((random.nextDouble() * 2.0 - 1.0) * 26_000.0 - lp1)
                        lp2 += alpha * (lp1 - lp2)
                        lp2 * envelope * 2.4
                    }
                    rawSquares += squareSum(buffer)
                    rawPeak = maxOf(rawPeak, peakAbs(buffer))
                    suppressor.process(buffer, rate, 1)
                    filteredSquares += squareSum(buffer)
                    filteredPeak = maxOf(filteredPeak, peakAbs(buffer))
                }

                val rmsAttenuationDb = 20.0 * log10(sqrt(filteredSquares / rawSquares))
                val peakAttenuationDb = 20.0 * log10(filteredPeak / rawPeak)
                println(
                    "BREATH_METRIC breath rate=$rate durationMs=$durationMs " +
                        "rmsDb=$rmsAttenuationDb peakDb=$peakAttenuationDb endStrength=${suppressor.currentStrength}"
                )
                assertTrue(
                    "rate=$rate durationMs=$durationMs rmsDb=$rmsAttenuationDb",
                    rmsAttenuationDb <= -6.0
                )
            }
        }
    }

    @Test fun micPop20To40MsReducesPeakAndRmsWithFastAttack() {
        val rate = 48_000
        val frameSamples = rate / 100
        for ((durationMs, frequencyHz) in listOf(20 to 85.0, 30 to 65.0, 40 to 75.0)) {
            val frames = durationMs / 10
            val totalSamples = frames * frameSamples
            val suppressor = BreathPopSuppressor()
            var rawSquares = 0.0
            var filteredSquares = 0.0
            var rawPeak = 0.0
            var filteredPeak = 0.0
            var firstFrameStrength = 0.0

            repeat(frames) { frame ->
                val buffer = pcm(frameSamples) { offset ->
                    val sampleIndex = frame * frameSamples + offset
                    val timeSec = sampleIndex.toDouble() / rate
                    val envelope = sin(PI * sampleIndex / totalSamples) * exp(-timeSec * 30.0)
                    18_000.0 * sin(2.0 * PI * frequencyHz * timeSec) * envelope
                }
                rawSquares += squareSum(buffer)
                rawPeak = maxOf(rawPeak, peakAbs(buffer))
                suppressor.process(buffer, rate, 1)
                if (frame == 0) firstFrameStrength = suppressor.currentStrength
                filteredSquares += squareSum(buffer)
                filteredPeak = maxOf(filteredPeak, peakAbs(buffer))
            }

            val rmsAttenuationDb = 20.0 * log10(sqrt(filteredSquares / rawSquares))
            val peakAttenuationDb = 20.0 * log10(filteredPeak / rawPeak)
            println(
                "BREATH_METRIC micPop durationMs=$durationMs freqHz=$frequencyHz " +
                    "firstFrameStrength=$firstFrameStrength rmsDb=$rmsAttenuationDb peakDb=$peakAttenuationDb"
            )
            assertTrue("pop fast attack failed: firstFrameStrength=$firstFrameStrength", firstFrameStrength >= 0.60)
            assertTrue("pop rmsDb=$rmsAttenuationDb", rmsAttenuationDb <= -6.0)
            assertTrue("pop peakDb=$peakAttenuationDb", peakAttenuationDb <= -6.0)
        }
    }

    @Test fun recoveryAfterMicPopIsSmoothAndPreservesFollowingSpeech() {
        val rate = 48_000
        val frameSamples = rate / 100
        val popFrames = 3
        val speechFrames = 10
        val suppressor = BreathPopSuppressor()
        var popRawSquares = 0.0
        var popFilteredSquares = 0.0
        var speechRawSquares = 0.0
        var speechFilteredSquares = 0.0
        var speechRawPeak = 0.0
        var speechFilteredPeak = 0.0

        repeat(popFrames + speechFrames) { frame ->
            val buffer = pcm(frameSamples) { offset ->
                val sampleIndex = frame * frameSamples + offset
                val timeSec = sampleIndex.toDouble() / rate
                if (frame < popFrames) {
                    val envelope = sin(PI * sampleIndex / (popFrames * frameSamples))
                    16_000.0 * sin(2.0 * PI * 75.0 * timeSec) * envelope
                } else {
                    2_200.0 * sin(2.0 * PI * 110.0 * timeSec) +
                        4_200.0 * sin(2.0 * PI * 220.0 * timeSec) +
                        3_000.0 * sin(2.0 * PI * 330.0 * timeSec) +
                        1_500.0 * sin(2.0 * PI * 660.0 * timeSec)
                }
            }
            if (frame < popFrames) {
                popRawSquares += squareSum(buffer)
            } else {
                speechRawSquares += squareSum(buffer)
                speechRawPeak = maxOf(speechRawPeak, peakAbs(buffer))
            }
            suppressor.process(buffer, rate, 1)
            if (frame < popFrames) {
                popFilteredSquares += squareSum(buffer)
            } else {
                speechFilteredSquares += squareSum(buffer)
                speechFilteredPeak = maxOf(speechFilteredPeak, peakAbs(buffer))
            }
        }

        val popRmsDb = 20.0 * log10(sqrt(popFilteredSquares / popRawSquares))
        val speechRmsDb = 20.0 * log10(sqrt(speechFilteredSquares / speechRawSquares))
        println(
            "BREATH_METRIC popToSpeech popRmsDb=$popRmsDb speechRmsDb=$speechRmsDb " +
                "speechRawPeak=$speechRawPeak speechFilteredPeak=$speechFilteredPeak " +
                "endStrength=${suppressor.currentStrength}"
        )
        assertTrue("pop rmsDb=$popRmsDb", popRmsDb <= -6.0)
        assertTrue("following speech attenuation=$speechRmsDb", speechRmsDb >= -1.0)
        assertTrue(
            "recovery spike detected: rawPeak=$speechRawPeak filteredPeak=$speechFilteredPeak",
            speechFilteredPeak <= speechRawPeak * 1.15
        )
        assertEquals(0.0, suppressor.currentStrength, 1e-6)
    }

    @Test fun lowMaleBroadbandAndPlosiveSpeechArePreservedWithoutDelayingVox() {
        val rate = 48_000
        assertSpeechProtectedAndVoxNotDelayed("male110", rate, frames = 20) { index ->
            2_200.0 * sin(2.0 * PI * 110.0 * index / rate) +
                4_200.0 * sin(2.0 * PI * 220.0 * index / rate) +
                3_000.0 * sin(2.0 * PI * 330.0 * index / rate) +
                1_500.0 * sin(2.0 * PI * 660.0 * index / rate)
        }
        assertSpeechProtectedAndVoxNotDelayed("male110BassHeavy", rate, frames = 20) { index ->
            5_000.0 * sin(2.0 * PI * 110.0 * index / rate) +
                3_500.0 * sin(2.0 * PI * 220.0 * index / rate) +
                2_200.0 * sin(2.0 * PI * 330.0 * index / rate) +
                1_000.0 * sin(2.0 * PI * 660.0 * index / rate)
        }
        assertSpeechProtectedAndVoxNotDelayed("broadbandVoice", rate, frames = 20) { index ->
            4_500.0 * sin(2.0 * PI * 260.0 * index / rate) +
                3_500.0 * sin(2.0 * PI * 780.0 * index / rate) +
                2_000.0 * sin(2.0 * PI * 1_560.0 * index / rate)
        }

        val plosiveRandom = Random(17L)
        val plosiveSamples = DoubleArray(10 * (rate / 100)) { index ->
            val timeSec = index.toDouble() / rate
            if (index < 2 * (rate / 100)) {
                val envelope = sin(PI * index / (2.0 * (rate / 100)))
                envelope * (2_500.0 * sin(2.0 * PI * 100.0 * timeSec) + 5_000.0 * (plosiveRandom.nextDouble() * 2.0 - 1.0))
            } else {
                4_000.0 * sin(2.0 * PI * 220.0 * timeSec) +
                    3_200.0 * sin(2.0 * PI * 660.0 * timeSec) +
                    1_800.0 * sin(2.0 * PI * 1_320.0 * timeSec)
            }
        }
        assertSpeechProtectedAndVoxNotDelayed("shortPlosiveP", rate, frames = 10) { index -> plosiveSamples[index] }

        val mixedRandom = Random(29L)
        val mixedSamples = DoubleArray(10 * (rate / 100)) { index ->
            val timeSec = index.toDouble() / rate
            if (index < 2 * (rate / 100)) {
                val envelope = sin(PI * index / (2.0 * (rate / 100)))
                envelope * (
                    3_000.0 * sin(2.0 * PI * 120.0 * timeSec) +
                        2_800.0 * sin(2.0 * PI * 420.0 * timeSec) +
                        2_200.0 * (mixedRandom.nextDouble() * 2.0 - 1.0)
                    )
            } else {
                3_500.0 * sin(2.0 * PI * 160.0 * timeSec) +
                    3_500.0 * sin(2.0 * PI * 480.0 * timeSec) +
                    2_000.0 * sin(2.0 * PI * 1_200.0 * timeSec)
            }
        }
        assertSpeechProtectedAndVoxNotDelayed("mixedConsonantB", rate, frames = 10) { index -> mixedSamples[index] }
    }

    @Test fun insufficientEvidenceAndSilenceFallBackWithoutMutation() {
        val suppressor = BreathPopSuppressor()

        val shortWindow = pcm(48) { index -> 14_000.0 * sin(2.0 * PI * 70.0 * index / 48_000.0) }
        val expectedShort = bytes(shortWindow)
        suppressor.process(shortWindow, 48_000, 1)
        assertFalse(suppressor.hasEvidence)
        assertEquals(0.0, suppressor.currentStrength, 0.0)
        assertArrayEquals(expectedShort, bytes(shortWindow))

        val oddBytes = ByteBuffer.wrap(byteArrayOf(11, 22, 33))
        val expectedOdd = bytes(oddBytes)
        suppressor.process(oddBytes, 48_000, 1)
        assertFalse(suppressor.hasEvidence)
        assertArrayEquals(expectedOdd, bytes(oddBytes))

        val invalidRate = pcm(480) { 10_000.0 }
        val expectedInvalidRate = bytes(invalidRate)
        suppressor.process(invalidRate, 4_000, 1)
        assertFalse(suppressor.hasEvidence)
        assertArrayEquals(expectedInvalidRate, bytes(invalidRate))

        val silence = pcm(480) { 0.0 }
        suppressor.process(silence, 48_000, 1)
        assertFalse(suppressor.hasEvidence)
        assertEquals(0.0, squareSum(silence), 0.0)
    }

    @Test fun pcmWindowBoundariesAndSurroundingBytesRemainUntouched() {
        val rate = 48_000
        val frameSamples = rate / 100
        val backing = ByteArray(frameSamples * 2 + 24) { index -> ((index * 31 + 7) and 0xff).toByte() }
        val prefixBefore = backing.copyOfRange(0, 10)
        val suffixBefore = backing.copyOfRange(10 + frameSamples * 2, backing.size)
        val buffer = ByteBuffer.wrap(backing)
        buffer.position(10)
        buffer.limit(10 + frameSamples * 2)
        for (sampleIndex in 0 until frameSamples) {
            val value = (15_000.0 * sin(2.0 * PI * 70.0 * sampleIndex / rate)).toInt()
            val byteIndex = 10 + sampleIndex * 2
            buffer.put(byteIndex, value.toByte())
            buffer.put(byteIndex + 1, (value shr 8).toByte())
        }

        val suppressor = BreathPopSuppressor()
        suppressor.process(buffer, rate, 1)

        assertEquals(10, buffer.position())
        assertEquals(10 + frameSamples * 2, buffer.limit())
        assertArrayEquals(prefixBefore, backing.copyOfRange(0, 10))
        assertArrayEquals(suffixBefore, backing.copyOfRange(10 + frameSamples * 2, backing.size))
        assertTrue(suppressor.currentStrength > 0.5)
    }

    @Test fun stateResetsOnRevisionThreadChangeAndExplicitReset() {
        val rate = 48_000
        val frameSamples = rate / 100
        val suppressor = BreathPopSuppressor()

        repeat(3) { frame ->
            val pop = pcm(frameSamples) { offset ->
                val sampleIndex = frame * frameSamples + offset
                16_000.0 * sin(2.0 * PI * 70.0 * sampleIndex / rate)
            }
            suppressor.process(pop, rate, 1, revision = 1L)
        }
        assertTrue(suppressor.currentStrength > 0.8)

        val voiceRev2 = pcm(frameSamples) { index -> 5_000.0 * sin(2.0 * PI * 440.0 * index / rate) }
        val expectedVoice = bytes(voiceRev2)
        suppressor.process(voiceRev2, rate, 1, revision = 2L)
        assertEquals(0.0, suppressor.currentStrength, 0.0)
        assertArrayEquals(expectedVoice, bytes(voiceRev2))

        repeat(2) { frame ->
            val pop = pcm(frameSamples) { offset ->
                val sampleIndex = frame * frameSamples + offset
                16_000.0 * sin(2.0 * PI * 70.0 * sampleIndex / rate)
            }
            suppressor.process(pop, rate, 1, revision = 2L)
        }
        assertTrue(suppressor.currentStrength > 0.8)

        val latch = CountDownLatch(1)
        var workerStrength = -1.0
        var workerMatched = false
        val worker = Thread {
            val workerVoice = pcm(frameSamples) { index -> 5_000.0 * sin(2.0 * PI * 440.0 * index / rate) }
            val expected = bytes(workerVoice)
            suppressor.process(workerVoice, rate, 1, revision = 2L)
            workerStrength = suppressor.currentStrength
            workerMatched = expected.contentEquals(bytes(workerVoice))
            latch.countDown()
        }
        worker.start()
        latch.await()
        assertEquals(0.0, workerStrength, 0.0)
        assertTrue(workerMatched)

        suppressor.reset()
        assertEquals(0.0, suppressor.currentStrength, 0.0)
        assertFalse(suppressor.hasEvidence)
    }

    @Test fun stereoBreathIsAttenuatedAndVoxDisabledRemainsByteExact() {
        val rate = 48_000
        val framesPerCall = rate / 100
        val totalFrames = 10
        val suppressor = BreathPopSuppressor()
        var rawSquares = 0.0
        var filteredSquares = 0.0

        repeat(totalFrames) { block ->
            val buffer = pcm(framesPerCall * 2) { sampleIndex ->
                val frame = block * framesPerCall + (sampleIndex / 2)
                val channelPhase = if (sampleIndex % 2 == 0) 0.0 else 0.7
                val envelope = sin(PI * frame / (totalFrames * framesPerCall))
                15_000.0 * sin(2.0 * PI * 75.0 * frame / rate + channelPhase) * envelope
            }
            rawSquares += squareSum(buffer)
            suppressor.process(buffer, rate, 2)
            filteredSquares += squareSum(buffer)
        }
        val stereoRmsDb = 20.0 * log10(sqrt(filteredSquares / rawSquares))
        println("BREATH_METRIC stereoBreath rmsDb=$stereoRmsDb")
        assertTrue("stereo breath rmsDb=$stereoRmsDb", stereoRmsDb <= -6.0)

        val bypassGate = VoxGate(enabled = false, sensitivity = 50)
        val rawPop = pcm(framesPerCall) { index -> 16_000.0 * sin(2.0 * PI * 70.0 * index / rate) }
        val expectedRaw = bytes(rawPop)
        val decision = bypassGate.update(PcmTransmitGate.approximateLevel(rawPop), 1_000L)
        assertEquals(VoxGate.State.BYPASS, decision.state)
        assertEquals(1.0, decision.trackVolume, 0.0)
        assertArrayEquals(expectedRaw, bytes(rawPop))
    }

    private fun assertSpeechProtectedAndVoxNotDelayed(
        label: String,
        rate: Int,
        frames: Int,
        source: (Int) -> Double
    ) {
        val frameSamples = rate / 100
        val standaloneSuppressor = BreathPopSuppressor()
        val baselineWind = WindNoiseFilter()
        val baselineEvidence = VoxVoiceEvidence()
        val baselineGate = calibratedGate()
        val chainWind = WindNoiseFilter()
        val chainBreath = BreathPopSuppressor()
        val chainEvidence = VoxVoiceEvidence()
        val chainGate = calibratedGate()

        var rawSquares = 0.0
        var standaloneSquares = 0.0
        var baselineOpenFrame = -1
        var chainOpenFrame = -1

        repeat(frames) { frame ->
            val standaloneBuf = pcm(frameSamples) { offset -> source(frame * frameSamples + offset) }
            val baselineBuf = pcm(frameSamples) { offset -> source(frame * frameSamples + offset) }
            val chainBuf = pcm(frameSamples) { offset -> source(frame * frameSamples + offset) }

            rawSquares += squareSum(standaloneBuf)
            standaloneSuppressor.process(standaloneBuf, rate, 1)
            standaloneSquares += squareSum(standaloneBuf)

            val now = 1_000L + frame * 10L
            baselineWind.process(baselineBuf, rate, 1)
            baselineEvidence.updateFrom(baselineWind, baselineBuf, rate, 1)
            if (baselineOpenFrame < 0 &&
                baselineGate.update(PcmTransmitGate.approximateLevel(baselineBuf), now, baselineEvidence).state == VoxGate.State.OPEN) {
                baselineOpenFrame = frame
            }

            chainWind.process(chainBuf, rate, 1)
            chainBreath.process(chainBuf, rate, 1)
            chainEvidence.updateFrom(chainWind, chainBuf, rate, 1)
            if (chainOpenFrame < 0 &&
                chainGate.update(PcmTransmitGate.approximateLevel(chainBuf), now, chainEvidence).state == VoxGate.State.OPEN) {
                chainOpenFrame = frame
            }
        }

        val attenuationDb = 20.0 * log10(sqrt(standaloneSquares / rawSquares))
        println(
            "BREATH_METRIC speech label=$label attenuationDb=$attenuationDb " +
                "endStrength=${standaloneSuppressor.currentStrength} " +
                "baselineOpenFrame=$baselineOpenFrame chainOpenFrame=$chainOpenFrame"
        )
        assertTrue("$label attenuation=$attenuationDb", attenuationDb >= -1.0)
        assertEquals("$label should not engage breath suppressor", 0.0, standaloneSuppressor.currentStrength, 0.0)
        assertTrue("$label baseline did not open VOX", baselineOpenFrame >= 0)
        assertEquals("$label VOX open frame shifted", baselineOpenFrame, chainOpenFrame)
    }

    private fun calibratedGate(): VoxGate {
        val gate = VoxGate(enabled = true, sensitivity = 50)
        repeat(60) { frame ->
            gate.update(20.0, 200L + frame * 10L)
        }
        return gate
    }

    private fun pcm(samples: Int, generator: (Int) -> Double): ByteBuffer {
        val buffer = ByteBuffer.allocate(samples * 2)
        for (sampleIndex in 0 until samples) {
            val value = generator(sampleIndex).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buffer.put(sampleIndex * 2, value.toByte())
            buffer.put(sampleIndex * 2 + 1, (value shr 8).toByte())
        }
        return buffer
    }

    private fun bytes(buffer: ByteBuffer): ByteArray {
        val copy = ByteArray(buffer.remaining())
        for (index in copy.indices) {
            copy[index] = buffer.get(buffer.position() + index)
        }
        return copy
    }

    private fun squareSum(buffer: ByteBuffer): Double {
        var total = 0.0
        val start = buffer.position()
        val samples = buffer.remaining() / 2
        for (sampleIndex in 0 until samples) {
            val byteIndex = start + sampleIndex * 2
            val value = (((buffer.get(byteIndex + 1).toInt()) shl 8) or
                (buffer.get(byteIndex).toInt() and 0xff)).toShort().toDouble()
            total += value * value
        }
        return total
    }

    private fun peakAbs(buffer: ByteBuffer): Double {
        var peak = 0.0
        val start = buffer.position()
        val samples = buffer.remaining() / 2
        for (sampleIndex in 0 until samples) {
            val byteIndex = start + sampleIndex * 2
            val value = (((buffer.get(byteIndex + 1).toInt()) shl 8) or
                (buffer.get(byteIndex).toInt() and 0xff)).toShort().toDouble()
            peak = maxOf(peak, abs(value))
        }
        return peak
    }
}
