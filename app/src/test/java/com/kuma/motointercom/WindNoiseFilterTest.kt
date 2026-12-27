package com.kuma.motointercom

import java.nio.ByteBuffer
import java.util.Random
import java.util.concurrent.CountDownLatch
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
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

            assertTrue("rate=$rate attenuation=${measurement.attenuationDb}", measurement.attenuationDb <= -16.0)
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
        assertTrue("low voice retention=$fundamentalRetention", fundamentalRetention >= 0.866)
        assertTrue("voice harmonic retention=$harmonicRetention", harmonicRetention >= 0.980)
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

        val rmsRetention = sqrt(filteredSquares / rawSquares)
        assertTrue("gust RMS was not reduced: $rmsRetention", rmsRetention <= 0.45)
        println("WIND_METRIC gustRmsRetention=$rmsRetention rawPeak=$rawPeak filteredPeak=$filteredPeak")
        assertTrue("fixture must exercise a raw VOX false trigger", rawOpened)
        assertTrue("filtered gust opened VOX rawPeak=$rawPeak filteredPeak=$filteredPeak", !filteredOpened)
    }

    @Test fun strongRawGustQuantifiesVoxBoundary() {
        val rate = 48_000
        val filter = WindNoiseFilter()
        val baselineFilter = BaselineWindNoiseFilter()
        val rawGate = calibratedGate()
        val baselineGate = calibratedGate()
        val filteredGate = calibratedGate()
        val random = Random(907L)
        var gust = 0.0
        var rawOpenFrames = 0
        var baselineOpenFrames = 0
        var filteredOpenFrames = 0
        var rawSquares = 0.0
        var filteredSquares = 0.0
        var rawPeak = 0.0
        var filteredPeak = 0.0
        repeat(120) { frame ->
            val buffer = pcm(rate / 100) {
                gust = 0.995 * gust + (random.nextDouble() * 2.0 - 1.0) * 180.0
                gust.coerceIn(-8_000.0, 8_000.0)
            }
            val rawLevel = PcmTransmitGate.approximateLevel(buffer)
            rawSquares += squareSum(buffer)
            rawPeak = maxOf(rawPeak, rawLevel)
            if (rawGate.update(rawLevel, 1_000L + frame * 10L).state == VoxGate.State.OPEN) rawOpenFrames++
            val baseline = copyOf(buffer)
            baselineFilter.process(baseline, rate)
            if (baselineGate.update(PcmTransmitGate.approximateLevel(baseline),
                    1_000L + frame * 10L).state == VoxGate.State.OPEN) baselineOpenFrames++
            filter.process(buffer, rate, 1)
            val filteredLevel = PcmTransmitGate.approximateLevel(buffer)
            filteredSquares += squareSum(buffer)
            filteredPeak = maxOf(filteredPeak, filteredLevel)
            if (filteredGate.update(filteredLevel, 1_000L + frame * 10L).state == VoxGate.State.OPEN) {
                filteredOpenFrames++
            }
        }

        val rmsRetention = sqrt(filteredSquares / rawSquares)
        println(
            "WIND_METRIC strongGustRmsRetention=$rmsRetention rawPeak=$rawPeak filteredPeak=$filteredPeak " +
                "rawOpenFrames=$rawOpenFrames baselineOpenFrames=$baselineOpenFrames " +
                "filteredOpenFrames=$filteredOpenFrames"
        )
        assertTrue("strong gust fixture did not trigger raw VOX", rawOpenFrames > 0)
        assertTrue("strong gust attenuation=$rmsRetention", rmsRetention <= 0.40)
        assertTrue("fixture must expose the remaining strong-wind VOX boundary", filteredOpenFrames > 0)
        assertTrue(
            "VOX false opens did not improve: baseline=$baselineOpenFrames filtered=$filteredOpenFrames",
            filteredOpenFrames < baselineOpenFrames
        )
    }

    @Test fun harmonicLowMaleVoiceIsProtectedAndStillOpensVox() {
        val rate = 48_000
        val source = { index: Int ->
            2_200.0 * sin(2.0 * PI * 110.0 * index / rate) +
                4_200.0 * sin(2.0 * PI * 220.0 * index / rate) +
                3_000.0 * sin(2.0 * PI * 330.0 * index / rate) +
                1_500.0 * sin(2.0 * PI * 660.0 * index / rate)
        }
        val result = filteredSignal(rate, frames = 100, source = source)
        val fundamentalRetention = toneAmplitude(result.filtered, rate, 110.0) /
            toneAmplitude(result.original, rate, 110.0)
        val harmonicRetention = toneAmplitude(result.filtered, rate, 220.0) /
            toneAmplitude(result.original, rate, 220.0)
        val attenuationDb = 20.0 * log10(rms(result.filtered) / rms(result.original))
        val rawGate = calibratedGate()
        val filteredGate = calibratedGate()
        val voiceFilter = WindNoiseFilter()
        var rawOpened = false
        var filteredOpened = false
        repeat(40) { frame ->
            val raw = pcm(rate / 100) { offset -> source(frame * rate / 100 + offset) }
            val filtered = pcm(rate / 100) { offset -> source(frame * rate / 100 + offset) }
            voiceFilter.process(filtered, rate, 1)
            rawOpened = rawOpened ||
                rawGate.update(PcmTransmitGate.approximateLevel(raw), 1_000L + frame * 10L).state == VoxGate.State.OPEN
            filteredOpened = filteredOpened ||
                filteredGate.update(PcmTransmitGate.approximateLevel(filtered), 1_000L + frame * 10L).state == VoxGate.State.OPEN
        }
        println(
            "WIND_METRIC male110 attenuationDb=$attenuationDb fundamentalRetention=$fundamentalRetention " +
                "harmonic220Retention=$harmonicRetention rawOpened=$rawOpened filteredOpened=$filteredOpened"
        )

        assertTrue("110 Hz fundamental retention=$fundamentalRetention", fundamentalRetention >= 0.95)
        assertTrue("220 Hz harmonic retention=$harmonicRetention", harmonicRetention > 0.82)
        assertTrue("low male voice attenuation=$attenuationDb", attenuationDb > -2.0)
        assertTrue("raw low male voice did not open VOX", rawOpened)
        assertTrue("filtered low male voice did not open VOX", filteredOpened)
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

    @Test fun sameThreadRevisionChangeDropsPreviousAdaptiveHistory() {
        val rate = 48_000
        val filter = WindNoiseFilter()
        repeat(50) { frame ->
            filter.process(pcm(rate / 100) { offset ->
                9_000.0 * sin(2.0 * PI * 70.0 * (frame * rate / 100 + offset) / rate)
            }, rate, 1, revision = 41L)
        }
        assertTrue(filter.currentStrength > 0.5)

        val voice = pcm(rate / 100) { index -> 4_000.0 * sin(2.0 * PI * 600.0 * index / rate) }
        val expected = bytes(voice)
        filter.process(voice, rate, 1, revision = 42L)
        assertArrayEquals(expected, bytes(voice))
        assertEquals(0.0, filter.currentStrength, 0.0)
    }

    @Test fun voxClosedFramesKeepDetectionButDoNotLeakIirHistoryOnReopen() {
        val rate = 48_000
        val filter = WindNoiseFilter()
        repeat(50) { frame ->
            filter.process(pcm(rate / 100) { offset ->
                8_000.0 * sin(2.0 * PI * 65.0 * (frame * rate / 100 + offset) / rate)
            }, rate, 1)
            filter.resetFilterHistory()
        }
        val closedStrength = filter.currentStrength
        assertTrue(closedStrength > 0.5)

        val reopened = pcm(rate / 100) { index -> 8_000.0 * sin(2.0 * PI * 65.0 * index / rate) }
        val cleanHistory = WindNoiseFilter()
        repeat(50) { frame ->
            cleanHistory.process(pcm(rate / 100) { offset ->
                8_000.0 * sin(2.0 * PI * 65.0 * (frame * rate / 100 + offset) / rate)
            }, rate, 1)
            cleanHistory.resetFilterHistory()
        }
        val expected = pcm(rate / 100) { index -> 8_000.0 * sin(2.0 * PI * 65.0 * index / rate) }
        filter.process(reopened, rate, 1)
        cleanHistory.process(expected, rate, 1)

        assertArrayEquals(bytes(expected), bytes(reopened))
        assertTrue(filter.currentStrength >= closedStrength)
    }

    @Test fun bypassResetRestartsWithoutIirHistory() {
        val rate = 48_000
        val filter = WindNoiseFilter()
        repeat(40) { frame ->
            filter.process(pcm(rate / 100) { offset ->
                9_000.0 * sin(2.0 * PI * 70.0 * (frame * rate / 100 + offset) / rate)
            }, rate, 1)
        }
        filter.reset()
        val voice = pcm(rate / 100) { index -> 4_000.0 * sin(2.0 * PI * 700.0 * index / rate) }
        val expected = bytes(voice)
        filter.process(voice, rate, 1)
        assertArrayEquals(expected, bytes(voice))
    }

    @Test fun inactiveStrengthDoesNotRetainIirHistory() {
        val rate = 48_000
        val filter = WindNoiseFilter()
        val cleanHistory = WindNoiseFilter()
        repeat(40) { frame ->
            val first = pcm(rate / 100) { offset ->
                9_000.0 * sin(2.0 * PI * 70.0 * (frame * rate / 100 + offset) / rate)
            }
            val second = pcm(rate / 100) { offset ->
                9_000.0 * sin(2.0 * PI * 70.0 * (frame * rate / 100 + offset) / rate)
            }
            filter.process(first, rate, 1)
            cleanHistory.process(second, rate, 1)
        }
        repeat(60) { frame ->
            val first = pcm(rate / 100) { offset ->
                4_000.0 * sin(2.0 * PI * 900.0 * (frame * rate / 100 + offset) / rate)
            }
            val second = pcm(rate / 100) { offset ->
                4_000.0 * sin(2.0 * PI * 900.0 * (frame * rate / 100 + offset) / rate)
            }
            filter.process(first, rate, 1)
            cleanHistory.process(second, rate, 1)
            cleanHistory.resetFilterHistory()
        }
        assertTrue(filter.currentStrength < 0.01)

        val resumed = pcm(rate / 100) { index -> 9_000.0 * sin(2.0 * PI * 70.0 * index / rate) }
        val expected = pcm(rate / 100) { index -> 9_000.0 * sin(2.0 * PI * 70.0 * index / rate) }
        filter.process(resumed, rate, 1)
        cleanHistory.process(expected, rate, 1)
        assertArrayEquals(bytes(expected), bytes(resumed))
    }

    @Test fun capacityBeyondLimitOnlyProcessesValidPcmWindow() {
        val rate = 48_000
        val prefixBytes = 6
        val validSamples = rate / 100
        val validBytes = validSamples * 2
        val tailBytes = 18
        val filter = WindNoiseFilter()
        var lastBuffer: ByteBuffer? = null
        repeat(60) { frame ->
            val buffer = ByteBuffer.allocate(prefixBytes + validBytes + tailBytes)
            repeat(buffer.capacity()) { index -> buffer.put(index, (0x40 + index % 31).toByte()) }
            repeat(validSamples) { offset ->
                val value = (9_000.0 * sin(2.0 * PI * 70.0 * (frame * validSamples + offset) / rate)).toInt()
                buffer.put(prefixBytes + offset * 2, value.toByte())
                buffer.put(prefixBytes + offset * 2 + 1, (value shr 8).toByte())
            }
            buffer.position(prefixBytes)
            buffer.limit(prefixBytes + validBytes)
            val prefix = byteRange(buffer, 0, prefixBytes)
            val tail = byteRange(buffer, prefixBytes + validBytes, buffer.capacity())
            filter.process(buffer, rate, 1)
            assertArrayEquals(prefix, byteRange(buffer, 0, prefixBytes))
            assertArrayEquals(tail, byteRange(buffer, prefixBytes + validBytes, buffer.capacity()))
            assertEquals(prefixBytes, buffer.position())
            assertEquals(prefixBytes + validBytes, buffer.limit())
            lastBuffer = buffer
        }
        val processed = checkNotNull(lastBuffer)
        assertTrue(filter.currentStrength > 0.5)
        assertTrue(rms(shorts(processed, prefixBytes, validBytes)) < 4_500.0)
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

    private fun copyOf(buffer: ByteBuffer): ByteBuffer = ByteBuffer.allocate(buffer.capacity()).also { copy ->
        repeat(buffer.capacity()) { index -> copy.put(index, buffer.get(index)) }
        copy.position(buffer.position())
        copy.limit(buffer.limit())
    }

    private fun byteRange(buffer: ByteBuffer, from: Int, to: Int): ByteArray =
        buffer.duplicate().also { it.limit(it.capacity()) }.let { view ->
            ByteArray(to - from) { offset -> view.get(from + offset) }
        }

    private fun shorts(buffer: ByteBuffer): ShortArray = ShortArray(buffer.capacity() / 2) { index ->
        (((buffer.get(index * 2 + 1).toInt()) shl 8) or (buffer.get(index * 2).toInt() and 0xff)).toShort()
    }

    private fun shorts(buffer: ByteBuffer, start: Int, byteCount: Int): ShortArray =
        ShortArray(byteCount / 2) { index ->
            val byteIndex = start + index * 2
            (((buffer.get(byteIndex + 1).toInt()) shl 8) or (buffer.get(byteIndex).toInt() and 0xff)).toShort()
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

    /** Frozen 607c6af implementation used only to quantify the strong-gust regression target. */
    private class BaselineWindNoiseFilter {
        private var detector = 0.0
        private var previousInput1 = 0.0
        private var previousInput2 = 0.0
        private var previousOutput1 = 0.0
        private var previousOutput2 = 0.0
        private var strength = 0.0

        fun process(buffer: ByteBuffer, rate: Int) {
            val coefficient = 1.0 - exp(-2.0 * PI * 180.0 / rate)
            var totalEnergy = 0.0
            var lowEnergy = 0.0
            val samples = buffer.remaining() / 2
            repeat(samples) { index ->
                val value = sample(buffer, index).toDouble()
                val low = detector + coefficient * (value - detector)
                detector = low
                totalEnergy += value * value
                lowEnergy += low * low
            }
            if (totalEnergy <= samples) return
            val ratio = (lowEnergy / totalEnergy).coerceIn(0.0, 1.0)
            val target = (((ratio - 0.52) / (0.82 - 0.52)).coerceIn(0.0, 1.0)) * 0.90
            strength += (target - strength) * if (target > strength) 1.0 else 0.10
            if (strength < 0.01) return
            val k = tan(PI * 130.0 / rate)
            val norm = 1.0 / (1.0 + sqrt(2.0) * k + k * k)
            val b0 = norm
            val b1 = -2.0 * norm
            val b2 = norm
            val a1 = 2.0 * (k * k - 1.0) * norm
            val a2 = (1.0 - sqrt(2.0) * k + k * k) * norm
            repeat(samples) { index ->
                val value = sample(buffer, index).toDouble()
                val high = b0 * value + b1 * previousInput1 + b2 * previousInput2 -
                    a1 * previousOutput1 - a2 * previousOutput2
                previousInput2 = previousInput1
                previousInput1 = value
                previousOutput2 = previousOutput1
                previousOutput1 = high
                val output = (value + strength * (high - value)).toInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                buffer.put(index * 2, output.toByte())
                buffer.put(index * 2 + 1, (output shr 8).toByte())
            }
        }

        private fun sample(buffer: ByteBuffer, index: Int): Short =
            (((buffer.get(index * 2 + 1).toInt()) shl 8) or
                (buffer.get(index * 2).toInt() and 0xff)).toShort()
    }
}
