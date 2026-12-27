package com.kuma.motointercom

import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Allocation-free adaptive low-frequency suppressor for captured PCM16 audio.
 *
 * A low-pass detector estimates how much of each frame is concentrated below the
 * speech band. Only low-frequency-dominant frames receive the complementary
 * high-pass blend, so ordinary broadband speech remains effectively unchanged.
 */
internal class WindNoiseFilter {
    private val detector = DoubleArray(MAX_CHANNELS)
    private val previousInput1 = DoubleArray(MAX_CHANNELS)
    private val previousInput2 = DoubleArray(MAX_CHANNELS)
    private val previousOutput1 = DoubleArray(MAX_CHANNELS)
    private val previousOutput2 = DoubleArray(MAX_CHANNELS)
    private var owner: Thread? = null
    private var sampleRate = 0
    private var channelCount = 0
    private var streamRevision = Long.MIN_VALUE
    private var strength = 0.0

    internal val currentStrength: Double get() = strength

    fun process(buffer: ByteBuffer, rate: Int, channels: Int, revision: Long = 0L) {
        val windowBytes = buffer.remaining()
        if (rate !in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE || channels !in 1..MAX_CHANNELS ||
            windowBytes < channels * BYTES_PER_SAMPLE || windowBytes % (channels * BYTES_PER_SAMPLE) != 0) {
            reset()
            return
        }

        val thread = Thread.currentThread()
        if (owner !== thread || sampleRate != rate || channelCount != channels || streamRevision != revision) {
            resetState()
            owner = thread
            sampleRate = rate
            channelCount = channels
            streamRevision = revision
        }

        val coefficient = 1.0 - exp(-2.0 * PI * DETECTOR_CUTOFF_HZ / rate)
        var totalEnergy = 0.0
        var lowEnergy = 0.0
        val windowStart = buffer.position()
        val samples = windowBytes / BYTES_PER_SAMPLE
        for (sampleIndex in 0 until samples) {
            val channel = sampleIndex % channels
            val value = readSample(buffer, windowStart, sampleIndex).toDouble()
            val low = detector[channel] + coefficient * (value - detector[channel])
            detector[channel] = low
            totalEnergy += value * value
            lowEnergy += low * low
        }

        if (totalEnergy <= SILENCE_ENERGY_PER_SAMPLE * samples) {
            resetState()
            owner = thread
            sampleRate = rate
            channelCount = channels
            streamRevision = revision
            return
        }

        val lowFrequencyRatio = (lowEnergy / totalEnergy).coerceIn(0.0, 1.0)
        val target = ((lowFrequencyRatio - DOMINANCE_START) /
            (DOMINANCE_FULL - DOMINANCE_START)).coerceIn(0.0, 1.0) * MAX_STRENGTH
        val smoothing = if (target > strength) ATTACK else RELEASE
        strength += (target - strength) * smoothing
        if (strength < MIN_ACTIVE_STRENGTH) {
            resetFilterHistory()
            return
        }

        val k = tan(PI * REJECTION_CUTOFF_HZ / rate)
        val norm = 1.0 / (1.0 + sqrt(2.0) * k + k * k)
        val b0 = norm
        val b1 = -2.0 * norm
        val b2 = norm
        val a1 = 2.0 * (k * k - 1.0) * norm
        val a2 = (1.0 - sqrt(2.0) * k + k * k) * norm
        for (sampleIndex in 0 until samples) {
            val channel = sampleIndex % channels
            val value = readSample(buffer, windowStart, sampleIndex).toDouble()
            val high = b0 * value + b1 * previousInput1[channel] + b2 * previousInput2[channel] -
                a1 * previousOutput1[channel] - a2 * previousOutput2[channel]
            previousInput2[channel] = previousInput1[channel]
            previousInput1[channel] = value
            previousOutput2[channel] = previousOutput1[channel]
            previousOutput1[channel] = high
            val output = value + strength * (high - value)
            writeSample(
                buffer,
                windowStart,
                sampleIndex,
                output.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            )
        }
    }

    fun resetFilterHistory() {
        previousInput1.fill(0.0)
        previousInput2.fill(0.0)
        previousOutput1.fill(0.0)
        previousOutput2.fill(0.0)
    }

    fun reset() {
        resetState()
        owner = null
        sampleRate = 0
        channelCount = 0
        streamRevision = Long.MIN_VALUE
    }

    private fun resetState() {
        detector.fill(0.0)
        resetFilterHistory()
        strength = 0.0
    }

    private fun readSample(buffer: ByteBuffer, windowStart: Int, sampleIndex: Int): Short {
        val byteIndex = windowStart + sampleIndex * BYTES_PER_SAMPLE
        return (((buffer.get(byteIndex + 1).toInt()) shl 8) or
            (buffer.get(byteIndex).toInt() and 0xff)).toShort()
    }

    private fun writeSample(buffer: ByteBuffer, windowStart: Int, sampleIndex: Int, value: Int) {
        val byteIndex = windowStart + sampleIndex * BYTES_PER_SAMPLE
        buffer.put(byteIndex, value.toByte())
        buffer.put(byteIndex + 1, (value shr 8).toByte())
    }

    private companion object {
        const val BYTES_PER_SAMPLE = 2
        const val MAX_CHANNELS = 2
        const val MIN_SAMPLE_RATE = 8_000
        const val MAX_SAMPLE_RATE = 96_000
        const val DETECTOR_CUTOFF_HZ = 180.0
        const val REJECTION_CUTOFF_HZ = 130.0
        const val DOMINANCE_START = 0.52
        const val DOMINANCE_FULL = 0.82
        const val MAX_STRENGTH = 0.90
        const val ATTACK = 1.0
        const val RELEASE = 0.10
        const val MIN_ACTIVE_STRENGTH = 0.01
        const val SILENCE_ENERGY_PER_SAMPLE = 1.0
    }
}
