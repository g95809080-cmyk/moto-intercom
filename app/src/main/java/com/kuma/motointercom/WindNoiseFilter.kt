package com.kuma.motointercom

import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Allocation-free, frame-causal wind suppressor for captured PCM16 audio.
 *
 * The detector combines low/mid/high-band energy, delayed correlation around
 * rumble and low-male fundamentals, and frame-to-frame spectral stability.
 * Wind confidence controls a two-stage high-pass blend; clean speech remains
 * byte exact because the IIR is not run while confidence is inactive.
 */
internal class WindNoiseFilter {
    private val lowBandState = DoubleArray(MAX_CHANNELS)
    private val speechBandState = DoubleArray(MAX_CHANNELS)
    private val periodicHistory = DoubleArray(MAX_CHANNELS * PERIOD_HISTORY_SAMPLES)
    private val periodicIndex = IntArray(MAX_CHANNELS)
    private val periodicSamples = IntArray(MAX_CHANNELS)
    private val previousInput1 = DoubleArray(MAX_CHANNELS)
    private val previousInput2 = DoubleArray(MAX_CHANNELS)
    private val previousOutput1 = DoubleArray(MAX_CHANNELS)
    private val previousOutput2 = DoubleArray(MAX_CHANNELS)
    private val secondInput1 = DoubleArray(MAX_CHANNELS)
    private val secondInput2 = DoubleArray(MAX_CHANNELS)
    private val secondOutput1 = DoubleArray(MAX_CHANNELS)
    private val secondOutput2 = DoubleArray(MAX_CHANNELS)

    private var previousLowShare = 0.0
    private var previousMidShare = 0.0
    private var previousHighShare = 0.0
    private var hasPreviousSpectrum = false
    private var owner: Thread? = null
    private var sampleRate = 0
    private var channelCount = 0
    private var streamRevision = Long.MIN_VALUE
    private var strength = 0.0
    private var evidenceAvailable = false
    private var evidenceLowShare = 0.0
    private var evidenceSpeechShare = 0.0
    private var evidenceVoicePeriodicity = 0.0
    private var evidenceSpectralStability = 0.0

    internal val currentStrength: Double get() = strength
    internal val hasVoiceEvidence: Boolean get() = evidenceAvailable
    internal val currentLowBandShare: Double get() = evidenceLowShare
    internal val currentSpeechBandShare: Double get() = evidenceSpeechShare
    internal val currentVoicePeriodicity: Double get() = evidenceVoicePeriodicity
    internal val currentSpectralStability: Double get() = evidenceSpectralStability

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

        val lowCoefficient = 1.0 - exp(-2.0 * PI * LOW_BAND_CUTOFF_HZ / rate)
        val speechCoefficient = 1.0 - exp(-2.0 * PI * SPEECH_BAND_CUTOFF_HZ / rate)
        val rumbleLag = (rate / RUMBLE_PERIOD_HZ).toInt().coerceAtMost(PERIOD_HISTORY_SAMPLES - 1)
        val voiceLag = (rate / LOW_VOICE_PERIOD_HZ).toInt().coerceAtMost(PERIOD_HISTORY_SAMPLES - 1)
        var totalEnergy = 0.0
        var lowEnergy = 0.0
        var midEnergy = 0.0
        var highEnergy = 0.0
        var currentForRumble = 0.0
        var delayedRumble = 0.0
        var productRumble = 0.0
        var currentForVoice = 0.0
        var delayedVoice = 0.0
        var productVoice = 0.0
        var rumblePairs = 0
        var voicePairs = 0
        val windowStart = buffer.position()
        val samples = windowBytes / BYTES_PER_SAMPLE
        for (sampleIndex in 0 until samples) {
            val channel = sampleIndex % channels
            val value = readSample(buffer, windowStart, sampleIndex).toDouble()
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
            if (available >= rumbleLag) {
                val delayed = periodicHistory[historyBase + wrapHistoryIndex(writeIndex - rumbleLag)]
                productRumble += value * delayed
                currentForRumble += value * value
                delayedRumble += delayed * delayed
                rumblePairs++
            }
            if (available >= voiceLag) {
                val delayed = periodicHistory[historyBase + wrapHistoryIndex(writeIndex - voiceLag)]
                productVoice += value * delayed
                currentForVoice += value * value
                delayedVoice += delayed * delayed
                voicePairs++
            }
            periodicHistory[historyBase + writeIndex] = value
            periodicIndex[channel] = if (writeIndex + 1 == PERIOD_HISTORY_SAMPLES) 0 else writeIndex + 1
            if (available < PERIOD_HISTORY_SAMPLES) periodicSamples[channel] = available + 1
        }

        if (totalEnergy <= SILENCE_ENERGY_PER_SAMPLE * samples) {
            resetState()
            owner = thread
            sampleRate = rate
            channelCount = channels
            streamRevision = revision
            return
        }

        val bandEnergy = lowEnergy + midEnergy + highEnergy
        val lowShare = (lowEnergy / bandEnergy).coerceIn(0.0, 1.0)
        val midShare = (midEnergy / bandEnergy).coerceIn(0.0, 1.0)
        val highShare = (highEnergy / bandEnergy).coerceIn(0.0, 1.0)
        val spectralFlux = if (hasPreviousSpectrum) {
            (abs(lowShare - previousLowShare) + abs(midShare - previousMidShare) +
                abs(highShare - previousHighShare)).coerceIn(0.0, 1.0)
        } else 1.0
        previousLowShare = lowShare
        previousMidShare = midShare
        previousHighShare = highShare
        hasPreviousSpectrum = true

        val rumblePeriodicity = normalizedCorrelation(productRumble, currentForRumble, delayedRumble, rumblePairs)
        val voicePeriodicity = normalizedCorrelation(productVoice, currentForVoice, delayedVoice, voicePairs)
        val lowDominance = unitRange(lowShare, LOW_DOMINANCE_START, LOW_DOMINANCE_FULL)
        val lowToHighContrast = unitRange(
            lowEnergy / (highEnergy + SILENCE_ENERGY_PER_SAMPLE * samples),
            LOW_HIGH_CONTRAST_START,
            LOW_HIGH_CONTRAST_FULL
        )
        val spectralStability = 1.0 - unitRange(spectralFlux, SPECTRAL_FLUX_STABLE, SPECTRAL_FLUX_UNSTABLE)
        val rumbleStructure = unitRange(rumblePeriodicity, RUMBLE_PERIODICITY_START, RUMBLE_PERIODICITY_FULL)
        val voiceProtection = unitRange(voicePeriodicity, VOICE_PERIODICITY_START, VOICE_PERIODICITY_FULL) *
            unitRange(midShare + highShare, VOICE_BAND_SHARE_START, VOICE_BAND_SHARE_FULL)
        evidenceAvailable = samples / channels >= rate / MIN_EVIDENCE_WINDOW_DIVISOR
        evidenceLowShare = lowShare
        evidenceSpeechShare = midShare + highShare
        evidenceVoicePeriodicity = voicePeriodicity
        evidenceSpectralStability = spectralStability
        val featureSupport = 0.55 + 0.25 * spectralStability + 0.20 * rumbleStructure
        val confidence = (lowDominance * lowToHighContrast * featureSupport * (1.0 - voiceProtection))
            .coerceIn(0.0, 1.0)
        val target = unitRange(confidence, CONFIDENCE_START, CONFIDENCE_FULL)
        val smoothing = if (target > strength) ATTACK else RELEASE
        strength += (target - strength) * smoothing
        if (strength < MIN_ACTIVE_STRENGTH) {
            strength = 0.0
            resetFilterHistory()
            return
        }

        // Stable tonal rumble only needs the narrow low-frequency split. Aperiodic
        // gusts spread across the speech floor, so also lower that frame's residual
        // band. The speech-band protection keeps harmonic speech out of it.
        val speechBandProtection = unitRange(
            midShare + highShare,
            GUST_SPEECH_BAND_SHARE_START,
            GUST_SPEECH_BAND_SHARE_FULL
        )
        val gustFactor = (1.0 - rumbleStructure) * (1.0 - speechBandProtection)
        val gustSuppression = strength * gustFactor * gustFactor
        val cutoff = TONAL_REJECTION_CUTOFF_HZ
        val k = tan(PI * cutoff / rate)
        val norm = 1.0 / (1.0 + sqrt(2.0) * k + k * k)
        val b0 = norm
        val b1 = -2.0 * norm
        val b2 = norm
        val a1 = 2.0 * (k * k - 1.0) * norm
        val a2 = (1.0 - sqrt(2.0) * k + k * k) * norm
        for (sampleIndex in 0 until samples) {
            val channel = sampleIndex % channels
            val value = readSample(buffer, windowStart, sampleIndex).toDouble()
            val first = b0 * value + b1 * previousInput1[channel] + b2 * previousInput2[channel] -
                a1 * previousOutput1[channel] - a2 * previousOutput2[channel]
            previousInput2[channel] = previousInput1[channel]
            previousInput1[channel] = value
            previousOutput2[channel] = previousOutput1[channel]
            previousOutput1[channel] = first
            val second = b0 * first + b1 * secondInput1[channel] + b2 * secondInput2[channel] -
                a1 * secondOutput1[channel] - a2 * secondOutput2[channel]
            secondInput2[channel] = secondInput1[channel]
            secondInput1[channel] = first
            secondOutput2[channel] = secondOutput1[channel]
            secondOutput1[channel] = second
            val splitOutput = value + strength * (second - value)
            val output = splitOutput * (1.0 - MAX_GUST_BAND_SUPPRESSION * gustSuppression)
            writeSample(buffer, windowStart, sampleIndex,
                output.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()))
        }
    }

    fun resetFilterHistory() {
        previousInput1.fill(0.0)
        previousInput2.fill(0.0)
        previousOutput1.fill(0.0)
        previousOutput2.fill(0.0)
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
        previousLowShare = 0.0
        previousMidShare = 0.0
        previousHighShare = 0.0
        hasPreviousSpectrum = false
        evidenceAvailable = false
        evidenceLowShare = 0.0
        evidenceSpeechShare = 0.0
        evidenceVoicePeriodicity = 0.0
        evidenceSpectralStability = 0.0
        resetFilterHistory()
        strength = 0.0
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
        const val LOW_BAND_CUTOFF_HZ = 150.0
        const val SPEECH_BAND_CUTOFF_HZ = 700.0
        const val RUMBLE_PERIOD_HZ = 70.0
        const val LOW_VOICE_PERIOD_HZ = 110.0
        const val LOW_DOMINANCE_START = 0.42
        const val LOW_DOMINANCE_FULL = 0.72
        const val LOW_HIGH_CONTRAST_START = 2.0
        const val LOW_HIGH_CONTRAST_FULL = 8.0
        const val SPECTRAL_FLUX_STABLE = 0.02
        const val SPECTRAL_FLUX_UNSTABLE = 0.24
        const val RUMBLE_PERIODICITY_START = 0.35
        const val RUMBLE_PERIODICITY_FULL = 0.88
        const val VOICE_PERIODICITY_START = 0.72
        const val VOICE_PERIODICITY_FULL = 0.94
        const val VOICE_BAND_SHARE_START = 0.20
        const val VOICE_BAND_SHARE_FULL = 0.42
        const val CONFIDENCE_START = 0.22
        const val CONFIDENCE_FULL = 0.58
        const val TONAL_REJECTION_CUTOFF_HZ = 114.0
        const val MAX_GUST_BAND_SUPPRESSION = 0.90
        const val GUST_SPEECH_BAND_SHARE_START = 0.08
        const val GUST_SPEECH_BAND_SHARE_FULL = 0.29
        const val ATTACK = 1.0
        const val RELEASE = 0.18
        const val MIN_ACTIVE_STRENGTH = 0.01
        const val SILENCE_ENERGY_PER_SAMPLE = 1.0
        const val MIN_EVIDENCE_WINDOW_DIVISOR = 200
    }
}
