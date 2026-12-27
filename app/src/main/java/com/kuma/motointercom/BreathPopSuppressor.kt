package com.kuma.motointercom

import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Allocation-free, frame-causal breath and mic-pop suppressor for captured PCM16 audio.
 *
 * Detects short-term, low-frequency aperiodic airflow bursts (80-120 ms breath bursts and
 * 20-40 ms plosive mic pops) while preserving harmonic low-male speech, broadband speech,
 * and short/mixed speech consonants. Falls back to byte-exact passthrough when evidence
 * is insufficient or speech features dominate.
 */
internal class BreathPopSuppressor {
    private val lowBandState = DoubleArray(MAX_CHANNELS)
    private val speechBandState = DoubleArray(MAX_CHANNELS)
    private val periodicHistory = DoubleArray(MAX_CHANNELS * PERIOD_HISTORY_SAMPLES)
    private val periodicIndex = IntArray(MAX_CHANNELS)
    private val periodicSamples = IntArray(MAX_CHANNELS)
    private val voiceLags = IntArray(VOICE_LAG_COUNT)
    private val voiceProducts = DoubleArray(VOICE_LAG_COUNT)
    private val voiceCurrentEnergy = DoubleArray(VOICE_LAG_COUNT)
    private val voiceDelayedEnergy = DoubleArray(VOICE_LAG_COUNT)
    private val voicePairCounts = IntArray(VOICE_LAG_COUNT)
    private val firstInput1 = DoubleArray(MAX_CHANNELS)
    private val firstInput2 = DoubleArray(MAX_CHANNELS)
    private val firstOutput1 = DoubleArray(MAX_CHANNELS)
    private val firstOutput2 = DoubleArray(MAX_CHANNELS)
    private val secondInput1 = DoubleArray(MAX_CHANNELS)
    private val secondInput2 = DoubleArray(MAX_CHANNELS)
    private val secondOutput1 = DoubleArray(MAX_CHANNELS)
    private val secondOutput2 = DoubleArray(MAX_CHANNELS)

    private var owner: Thread? = null
    private var sampleRate = 0
    private var channelCount = 0
    private var streamRevision = Long.MIN_VALUE
    private var sampleSuppression = 0.0
    private var evidenceAvailable = false

    internal val currentStrength: Double get() = sampleSuppression
    internal val hasEvidence: Boolean get() = evidenceAvailable

    fun process(buffer: ByteBuffer, rate: Int, channels: Int, revision: Long = 0L) {
        val windowBytes = buffer.remaining()
        val frameBytes = channels * BYTES_PER_SAMPLE
        if (rate !in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE || channels !in 1..MAX_CHANNELS ||
            windowBytes < frameBytes || windowBytes % frameBytes != 0) {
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

        val samples = windowBytes / BYTES_PER_SAMPLE
        val frames = samples / channels
        if (frames < rate / MIN_EVIDENCE_WINDOW_DIVISOR || frames < 2) {
            evidenceAvailable = false
            if (sampleSuppression < MIN_ACTIVE_STRENGTH) {
                sampleSuppression = 0.0
                resetFilterHistory()
            }
            return
        }

        val lowCoefficient = 1.0 - exp(-2.0 * PI * LOW_BAND_CUTOFF_HZ / rate)
        val speechCoefficient = 1.0 - exp(-2.0 * PI * SPEECH_BAND_CUTOFF_HZ / rate)
        voiceLags[0] = (rate / VOICE_LAG_HZ_0).toInt().coerceIn(1, PERIOD_HISTORY_SAMPLES - 1)
        voiceLags[1] = (rate / VOICE_LAG_HZ_1).toInt().coerceIn(1, PERIOD_HISTORY_SAMPLES - 1)
        voiceLags[2] = (rate / VOICE_LAG_HZ_2).toInt().coerceIn(1, PERIOD_HISTORY_SAMPLES - 1)
        voiceLags[3] = (rate / VOICE_LAG_HZ_3).toInt().coerceIn(1, PERIOD_HISTORY_SAMPLES - 1)
        voiceProducts.fill(0.0)
        voiceCurrentEnergy.fill(0.0)
        voiceDelayedEnergy.fill(0.0)
        voicePairCounts.fill(0)

        var totalEnergy = 0.0
        var lowEnergy = 0.0
        var midEnergy = 0.0
        var highEnergy = 0.0
        var crossings = 0
        val windowStart = buffer.position()
        var previousCh0 = readSample(buffer, windowStart, 0).toInt()
        var previousCh1 = if (channels == 2) readSample(buffer, windowStart, 1).toInt() else 0

        for (sampleIndex in 0 until samples) {
            val channel = sampleIndex % channels
            val rawSample = readSample(buffer, windowStart, sampleIndex).toInt()
            if (sampleIndex >= channels) {
                if (channel == 0) {
                    if ((previousCh0 >= 0 && rawSample < 0) || (previousCh0 < 0 && rawSample >= 0)) crossings++
                    previousCh0 = rawSample
                } else {
                    if ((previousCh1 >= 0 && rawSample < 0) || (previousCh1 < 0 && rawSample >= 0)) crossings++
                    previousCh1 = rawSample
                }
            }

            val value = rawSample.toDouble()
            val low = lowBandState[channel] + lowCoefficient * (value - lowBandState[channel])
            val speech = speechBandState[channel] + speechCoefficient * (value - speechBandState[channel])
            lowBandState[channel] = low
            speechBandState[channel] = speech
            val mid = speech - low
            val high = value - speech
            totalEnergy += value * value
            lowEnergy += low * low
            midEnergy += mid * mid
            highEnergy += high * high

            val historyBase = channel * PERIOD_HISTORY_SAMPLES
            val writeIndex = periodicIndex[channel]
            val available = periodicSamples[channel]
            for (lagIndex in 0 until VOICE_LAG_COUNT) {
                val lag = voiceLags[lagIndex]
                if (available >= lag) {
                    val delayed = periodicHistory[historyBase + wrapHistoryIndex(writeIndex - lag)]
                    voiceProducts[lagIndex] += value * delayed
                    voiceCurrentEnergy[lagIndex] += value * value
                    voiceDelayedEnergy[lagIndex] += delayed * delayed
                    voicePairCounts[lagIndex]++
                }
            }
            periodicHistory[historyBase + writeIndex] = value
            periodicIndex[channel] = if (writeIndex + 1 == PERIOD_HISTORY_SAMPLES) 0 else writeIndex + 1
            if (available < PERIOD_HISTORY_SAMPLES) periodicSamples[channel] = available + 1
        }

        if (totalEnergy <= SILENCE_ENERGY_PER_SAMPLE * samples) {
            evidenceAvailable = false
            sampleSuppression = 0.0
            resetFilterHistory()
            return
        }

        val bandEnergy = lowEnergy + midEnergy + highEnergy
        val lowShare = (lowEnergy / bandEnergy).coerceIn(0.0, 1.0)
        val midShare = (midEnergy / bandEnergy).coerceIn(0.0, 1.0)
        val highShare = (highEnergy / bandEnergy).coerceIn(0.0, 1.0)
        val speechShare = midShare + highShare
        val zeroCrossingHz = crossings * rate / (2.0 * (frames - 1) * channels)

        var voicePeriodicity = 0.0
        for (lagIndex in 0 until VOICE_LAG_COUNT) {
            val correlation = normalizedCorrelation(
                voiceProducts[lagIndex],
                voiceCurrentEnergy[lagIndex],
                voiceDelayedEnergy[lagIndex],
                voicePairCounts[lagIndex]
            )
            if (correlation > voicePeriodicity) voicePeriodicity = correlation
        }

        evidenceAvailable = true
        val lowDominance = unitRange(lowShare, LOW_DOMINANCE_START, LOW_DOMINANCE_FULL)
        val lowToHighContrast = unitRange(
            lowEnergy / (highEnergy + SILENCE_ENERGY_PER_SAMPLE * samples),
            LOW_HIGH_CONTRAST_START,
            LOW_HIGH_CONTRAST_FULL
        )
        val lowZcrScore = 1.0 - unitRange(zeroCrossingHz, ZCR_LOW_FULL_HZ, ZCR_PROTECT_HZ)
        val voiceProtection = unitRange(voicePeriodicity, VOICE_PERIODICITY_START, VOICE_PERIODICITY_FULL) *
            unitRange(speechShare, VOICE_BAND_SHARE_START, VOICE_BAND_SHARE_FULL)
        val highBurstProtection = unitRange(highShare, HIGH_BURST_PROTECT_START, HIGH_BURST_PROTECT_FULL)
        val confidence = (
            lowDominance *
                lowToHighContrast *
                lowZcrScore *
                (1.0 - voiceProtection) *
                (1.0 - highBurstProtection)
            ).coerceIn(0.0, 1.0)
        val targetSuppression = unitRange(confidence, CONFIDENCE_START, CONFIDENCE_FULL)

        if (targetSuppression < MIN_ACTIVE_STRENGTH && sampleSuppression < MIN_ACTIVE_STRENGTH) {
            sampleSuppression = 0.0
            resetFilterHistory()
            return
        }

        val speechPresent =
            speechShare >= SPEECH_PRESENT_SHARE ||
                zeroCrossingHz >= SPEECH_PRESENT_ZCR_HZ ||
                voiceProtection >= SPEECH_PRESENT_VOICE_PROTECTION
        val tanCoeff = tan(PI * SUPPRESSION_HPF_CUTOFF_HZ / rate)
        val norm = 1.0 / (1.0 + sqrt(2.0) * tanCoeff + tanCoeff * tanCoeff)
        val b0 = norm
        val b1 = -2.0 * norm
        val b2 = norm
        val a1 = 2.0 * (tanCoeff * tanCoeff - 1.0) * norm
        val a2 = (1.0 - sqrt(2.0) * tanCoeff + tanCoeff * tanCoeff) * norm

        val attackAlpha = 1.0 - exp(-1.0 / (rate * ATTACK_TIME_SECONDS))
        val releaseTimeSeconds = if (speechPresent) SPEECH_RELEASE_TIME_SECONDS else QUIET_RELEASE_TIME_SECONDS
        val releaseAlpha = 1.0 - exp(-1.0 / (rate * releaseTimeSeconds))
        val pureAirflowFactor = (1.0 - unitRange(speechShare, RESIDUAL_SPEECH_START, RESIDUAL_SPEECH_FULL)) *
            (1.0 - highBurstProtection)

        for (frame in 0 until frames) {
            val alpha = if (targetSuppression > sampleSuppression) attackAlpha else releaseAlpha
            sampleSuppression += (targetSuppression - sampleSuppression) * alpha
            val residualAttenuation = sampleSuppression * pureAirflowFactor * MAX_RESIDUAL_SUPPRESSION
            val residualGain = 1.0 - residualAttenuation
            val baseSample = frame * channels
            for (channel in 0 until channels) {
                val sampleIndex = baseSample + channel
                val value = readSample(buffer, windowStart, sampleIndex).toDouble()
                val first = b0 * value + b1 * firstInput1[channel] + b2 * firstInput2[channel] -
                    a1 * firstOutput1[channel] - a2 * firstOutput2[channel]
                firstInput2[channel] = firstInput1[channel]
                firstInput1[channel] = value
                firstOutput2[channel] = firstOutput1[channel]
                firstOutput1[channel] = first
                val second = b0 * first + b1 * secondInput1[channel] + b2 * secondInput2[channel] -
                    a1 * secondOutput1[channel] - a2 * secondOutput2[channel]
                secondInput2[channel] = secondInput1[channel]
                secondInput1[channel] = first
                secondOutput2[channel] = secondOutput1[channel]
                secondOutput1[channel] = second
                val splitOutput = value + sampleSuppression * (second - value)
                val output = splitOutput * residualGain
                writeSample(
                    buffer,
                    windowStart,
                    sampleIndex,
                    output.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                )
            }
        }

        if (targetSuppression < MIN_ACTIVE_STRENGTH && sampleSuppression < MIN_ACTIVE_STRENGTH) {
            sampleSuppression = 0.0
            resetFilterHistory()
        }
    }

    fun resetFilterHistory() {
        firstInput1.fill(0.0)
        firstInput2.fill(0.0)
        firstOutput1.fill(0.0)
        firstOutput2.fill(0.0)
        secondInput1.fill(0.0)
        secondInput2.fill(0.0)
        secondOutput1.fill(0.0)
        secondOutput2.fill(0.0)
    }

    fun reset() {
        resetState()
        owner = null
        sampleRate = 0
        channelCount = 0
        streamRevision = Long.MIN_VALUE
    }

    private fun resetState() {
        lowBandState.fill(0.0)
        speechBandState.fill(0.0)
        periodicHistory.fill(0.0)
        periodicIndex.fill(0)
        periodicSamples.fill(0)
        sampleSuppression = 0.0
        evidenceAvailable = false
        resetFilterHistory()
    }

    private fun normalizedCorrelation(product: Double, current: Double, delayed: Double, pairs: Int): Double {
        if (pairs == 0 || current <= 0.0 || delayed <= 0.0) return 0.0
        return (product / sqrt(current * delayed)).coerceIn(-1.0, 1.0)
    }

    private fun unitRange(value: Double, start: Double, full: Double): Double =
        ((value - start) / (full - start)).coerceIn(0.0, 1.0)

    private fun wrapHistoryIndex(index: Int): Int = if (index < 0) index + PERIOD_HISTORY_SAMPLES else index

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
        const val PERIOD_HISTORY_SAMPLES = 1_600
        const val MIN_EVIDENCE_WINDOW_DIVISOR = 200
        const val SILENCE_ENERGY_PER_SAMPLE = 1.0
        const val LOW_BAND_CUTOFF_HZ = 180.0
        const val SPEECH_BAND_CUTOFF_HZ = 1_200.0
        const val SUPPRESSION_HPF_CUTOFF_HZ = 180.0
        const val VOICE_LAG_COUNT = 4
        const val VOICE_LAG_HZ_0 = 95.0
        const val VOICE_LAG_HZ_1 = 110.0
        const val VOICE_LAG_HZ_2 = 135.0
        const val VOICE_LAG_HZ_3 = 165.0
        const val LOW_DOMINANCE_START = 0.52
        const val LOW_DOMINANCE_FULL = 0.78
        const val LOW_HIGH_CONTRAST_START = 3.0
        const val LOW_HIGH_CONTRAST_FULL = 14.0
        const val ZCR_LOW_FULL_HZ = 220.0
        const val ZCR_PROTECT_HZ = 420.0
        const val VOICE_PERIODICITY_START = 0.70
        const val VOICE_PERIODICITY_FULL = 0.92
        const val VOICE_BAND_SHARE_START = 0.18
        const val VOICE_BAND_SHARE_FULL = 0.40
        const val HIGH_BURST_PROTECT_START = 0.08
        const val HIGH_BURST_PROTECT_FULL = 0.18
        const val CONFIDENCE_START = 0.25
        const val CONFIDENCE_FULL = 0.60
        const val SPEECH_PRESENT_SHARE = 0.35
        const val SPEECH_PRESENT_ZCR_HZ = 380.0
        const val SPEECH_PRESENT_VOICE_PROTECTION = 0.40
        const val ATTACK_TIME_SECONDS = 0.0015
        const val SPEECH_RELEASE_TIME_SECONDS = 0.005
        const val QUIET_RELEASE_TIME_SECONDS = 0.025
        const val RESIDUAL_SPEECH_START = 0.12
        const val RESIDUAL_SPEECH_FULL = 0.32
        const val MAX_RESIDUAL_SUPPRESSION = 0.45
        const val MIN_ACTIVE_STRENGTH = 0.01
    }
}
