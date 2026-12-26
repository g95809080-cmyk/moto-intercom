package com.kuma.motointercom

import java.nio.ByteBuffer
import java.util.Random
import java.util.concurrent.CountDownLatch
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WindNoiseFilterTest {
    @Test fun lowFrequencyDominanceIsAttenuatedAtCommonCaptureRates() {
        for (rate in listOf(8_000, 16_000, 44_100, 48_000)) {
            val measurement = steadyMeasurement(rate) { index ->
                9_000.0 * sin(2.0 * PI * 70.0 * index / rate)
            }
            println("WIND_METRIC rate=$rate rumbleAttenuationDb=${measurement.attenuationDb} strength=${measurement.strength}")

            assertTrue("rate=$rate attenuation=${measurement.attenuationDb}", measurement.attenuationDb <= -7.0)
            assertTrue("rate=$rate strength=${measurement.strength}", measurement.strength >= 0.55)
        }
    }

    @Test fun lowVoiceInRumbleRetainsSpeechWhileRumbleFalls() {
        val rate = 48_000
        val source = { index: Int ->
            8_000.0 * sin(2.0 * PI * 70.0 * index / rate) +
                2_800.0 * sin(2.0 * PI * 190.0 * index / rate) +
                2_200.0 * sin(2.0 * PI * 380.0 * index / rate) +
                1_400.0 * sin(2.0 * PI * 760.0 * index / rate)
        }
        val result = filteredSignal(rate, frames = 100, source = source)
        val original = result.original
        val filtered = result.filtered
        val rumbleRetention = toneAmplitude(filtered, rate, 70.0) / toneAmplitude(original, rate, 70.0)
        val fundamentalRetention = toneAmplitude(filtered, rate, 190.0) / toneAmplitude(original, rate, 190.0)
        val harmonicRetention = toneAmplitude(filtered, rate, 380.0) / toneAmplitude(original, rate, 380.0)
        println("WIND_METRIC mixed rumbleRetention=$rumbleRetention fundamental190Retention=$fundamentalRetention harmonic380Retention=$harmonicRetention")

        assertTrue("rumble retention=$rumbleRetention", rumbleRetention < 0.50)
        assertTrue("low voice retention=$fundamentalRetention", fundamentalRetention > 0.55)
        assertTrue("voice harmonic retention=$harmonicRetention", harmonicRetention > 0.78)
    }

    @Test fun broadbandVoiceIsByteExactPassThrough() {
        val rate = 48_000
        val filter = WindNoiseFilter()
        repeat(40) { frame ->
            val buffer = pcm(rate / 100) { offset ->
                val index = frame * (rate / 100) + offset
                4_500.0 * sin(2.0 * PI * 260.0 * index / rate) +
                    3_500.0 * sin(2.0 * PI * 780.0 * index / rate) +
                    2_000.0 * sin(2.0 * PI * 1_560.0 * index / rate)
            }
            val expected = bytes(buffer)
            val position = buffer.position()
            val limit = buffer.limit()
            filter.process(buffer, rate, 1)
            assertArrayEquals(expected, bytes(buffer))
            assertEquals(position, buffer.position())
            assertEquals(limit, buffer.limit())
        }
        assertEquals(0.0, filter.currentStrength, 0.0)
    }

    @Test fun gustEnergyDropsWithoutOpeningCalibratedVox() {
        val rate = 48_000
        val filter = WindNoiseFilter()
        val rawGate = calibratedGate()
        val filteredGate = calibratedGate()
        var rawOpened = false
        var filteredOpened = false
        var rawSquares = 0.0
        var filteredSquares = 0.0
        var rawPeak = 0.0
        var filteredPeak = 0.0
        val random = Random(71L)
        var gust = 0.0
        repeat(100) { frame ->
            val buffer = pcm(rate / 100) {
                gust = 0.992 * gust + (random.nextDouble() * 2.0 - 1.0) * 24.0
                gust.coerceIn(-1_000.0, 1_000.0)
            }
            rawSquares += squareSum(buffer)
            val rawLevel = PcmTransmitGate.approximateLevel(buffer)
            rawPeak = maxOf(rawPeak, rawLevel)
            filter.process(buffer, rate, 1)
            filteredSquares += squareSum(buffer)
            val filteredLevel = PcmTransmitGate.approximateLevel(buffer)
            filteredPeak = maxOf(filteredPeak, filteredLevel)
            val now = 1_000L + frame * 10L
            rawOpened = rawOpened || rawGate.update(rawLevel, now).state == VoxGate.State.OPEN
            filteredOpened = filteredOpened || filteredGate.update(filteredLevel, now).state == VoxGate.State.OPEN
        }

        assertTrue("gust RMS was not reduced", sqrt(filteredSquares / rawSquares) < 0.58)
        println("WIND_METRIC gustRmsRetention=${sqrt(filteredSquares / rawSquares)} rawPeak=$rawPeak filteredPeak=$filteredPeak")
        assertTrue("fixture must exercise a raw VOX false trigger", rawOpened)
        assertTrue("filtered gust opened VOX rawPeak=$rawPeak filteredPeak=$filteredPeak", !filteredOpened)
    }

    @Test fun silenceResetRecoversWithoutTransientOrStateLeak() {
        val rate = 48_000
        val filter = WindNoiseFilter()
        repeat(50) { frame ->
            filter.process(pcm(rate / 100) { offset ->
                10_000.0 * sin(2.0 * PI * 65.0 * (frame * rate / 100 + offset) / rate)
            }, rate, 1)
        }
        assertTrue(filter.currentStrength > 0.5)
        val silence = pcm(rate / 100) { 0.0 }
        filter.process(silence, rate, 1)
        assertEquals(0.0, filter.currentStrength, 0.0)
        assertEquals(0.0, squareSum(silence), 0.0)

        val voice = pcm(rate / 100) { index -> 5_000.0 * sin(2.0 * PI * 440.0 * index / rate) }
        val expected = bytes(voice)
        filter.process(voice, rate, 1)
        assertArrayEquals(expected, bytes(voice))
    }

    @Test fun captureThreadChangeDropsPreviousAdaptiveHistory() {
        val rate = 48_000
        val filter = WindNoiseFilter()
        repeat(50) { frame ->
            filter.process(pcm(rate / 100) { offset ->
                9_000.0 * sin(2.0 * PI * 70.0 * (frame * rate / 100 + offset) / rate)
            }, rate, 1)
        }
        assertTrue(filter.currentStrength > 0.5)

        val voice = pcm(rate / 100) { index -> 4_000.0 * sin(2.0 * PI * 600.0 * index / rate) }
        val expected = bytes(voice)
        val finished = CountDownLatch(1)
        Thread {
            filter.process(voice, rate, 1)
            finished.countDown()
        }.start()
        finished.await()
        assertArrayEquals(expected, bytes(voice))
        assertEquals(0.0, filter.currentStrength, 0.0)
    }

    @Test fun unsupportedAndEmptyBoundariesRemainUntouched() {
        for (case in listOf(
            Triple(pcm(10) { 1234.0 }, 7_999, 1),
            Triple(pcm(12) { -2345.0 }, 48_000, 3),
            Triple(ByteBuffer.allocate(0), 48_000, 1)
        )) {
            val expected = bytes(case.first)
            WindNoiseFilter().process(case.first, case.second, case.third)
            assertArrayEquals(expected, bytes(case.first))
        }
    }

    private fun calibratedGate(): VoxGate = VoxGate(true, sensitivity = 50).apply {
        repeat(70) { update(24.0, it * 10L) }
    }

    private fun steadyMeasurement(rate: Int, source: (Int) -> Double): Measurement {
        val result = filteredSignal(rate, 80, source)
        return Measurement(
            attenuationDb = 20.0 * log10(rms(result.filtered) / rms(result.original)),
            strength = result.strength
        )
    }

    private fun filteredSignal(rate: Int, frames: Int, source: (Int) -> Double): FilteredSignal {
        val filter = WindNoiseFilter()
        val frameSamples = rate / 100
        val measuredFrames = minOf(10, frames)
        val original = ShortArray(frameSamples * measuredFrames)
        val filtered = ShortArray(frameSamples * measuredFrames)
        repeat(frames) { frame ->
            val buffer = pcm(frameSamples) { offset -> source(frame * frameSamples + offset) }
            val measuredIndex = frame - (frames - measuredFrames)
            if (measuredIndex >= 0) {
                shorts(buffer).copyInto(original, measuredIndex * frameSamples)
            }
            filter.process(buffer, rate, 1)
            if (measuredIndex >= 0) {
                shorts(buffer).copyInto(filtered, measuredIndex * frameSamples)
            }
        }
        return FilteredSignal(original, filtered, filter.currentStrength)
    }

    private fun pcm(samples: Int, source: (Int) -> Double): ByteBuffer = ByteBuffer.allocate(samples * 2).also { buffer ->
        repeat(samples) { index ->
            val value = source(index).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buffer.put(index * 2, value.toByte())
            buffer.put(index * 2 + 1, (value shr 8).toByte())
        }
    }

    private fun bytes(buffer: ByteBuffer): ByteArray = ByteArray(buffer.capacity()) { buffer.get(it) }

    private fun shorts(buffer: ByteBuffer): ShortArray = ShortArray(buffer.capacity() / 2) { index ->
        (((buffer.get(index * 2 + 1).toInt()) shl 8) or (buffer.get(index * 2).toInt() and 0xff)).toShort()
    }

    private fun squareSum(buffer: ByteBuffer): Double = shorts(buffer).sumOf { it.toDouble() * it.toDouble() }
    private fun rms(signal: ShortArray): Double = sqrt(signal.sumOf { it.toDouble() * it.toDouble() } / signal.size)

    private fun toneAmplitude(signal: ShortArray, rate: Int, frequency: Double): Double {
        var sine = 0.0
        var cosine = 0.0
        signal.forEachIndexed { index, value ->
            val phase = 2.0 * PI * frequency * index / rate
            sine += value * sin(phase)
            cosine += value * kotlin.math.cos(phase)
        }
        return 2.0 * sqrt(sine * sine + cosine * cosine) / signal.size
    }

    private data class Measurement(val attenuationDb: Double, val strength: Double)
    private data class FilteredSignal(val original: ShortArray, val filtered: ShortArray, val strength: Double)
}
