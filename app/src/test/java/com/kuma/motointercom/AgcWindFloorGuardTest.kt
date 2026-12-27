package com.kuma.motointercom

import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgcWindFloorGuardTest {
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
