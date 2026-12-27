package com.kuma.motointercom

import java.nio.ByteBuffer
import kotlin.math.exp

/**
 * Frame-causal soft gain guard for residual wind immediately before WebRTC APM.
 *
 * Wind evidence lowers the residual floor smoothly. After confirmed voice, an enabled AGC path
 * receives a lower residual target so its retained speech gain cannot raise the returning wind;
 * any voice evidence still restores unity gain immediately. State belongs to one capture producer,
 * format, and stream revision.
 */
internal class AgcWindFloorGuard {
    private var owner: Thread? = null
    private var sampleRate = 0
    private var channelCount = 0
    private var streamRevision = Long.MIN_VALUE
    private var gain = UNITY_GAIN
    private var voiceObserved = false
    private var consecutiveVoicedSamples = 0

    internal val currentGain: Double get() = gain

    fun process(
        buffer: ByteBuffer,
        evidence: VoxVoiceEvidence,
        rate: Int,
        channels: Int,
        revision: Long,
        sending: Boolean,
        agcEnabled: Boolean = true
    ) {
        if (!sending) {
            reset()
            return
        }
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

        val frames = windowBytes / frameBytes
        val rejectedAsWind = evidence.rejectsAsWind()
        val voiced = !rejectedAsWind && evidence.hasVoicedSpeech()
        if (!voiceObserved) {
            // Count elapsed audio per channel. Even one unusually long callback cannot arm the floor.
            val previous = consecutiveVoicedSamples
            consecutiveVoicedSamples = if (voiced) previous + frames else 0
            voiceObserved = previous > 0 && consecutiveVoicedSamples >= (rate * CONFIRM_VOICE_MS + 999) / 1_000
        }
        if (voiced || (!rejectedAsWind && evidence.hasHighBandVoiceOnset())) {
            // A voice onset must not inherit attenuation from the preceding wind floor.
            gain = UNITY_GAIN
            return
        }
        val windOnly = rejectedAsWind || evidence.isResidualWindWithoutVoice()
        if (!windOnly && gain == UNITY_GAIN) return

        val attackAlpha = 1.0 - exp(-1.0 / (rate * ATTACK_TIME_SECONDS))
        val releaseAlpha = 1.0 - exp(-1.0 / (rate * RELEASE_TIME_SECONDS))
        val windowStart = buffer.position()
        val targetGain = when {
            !windOnly -> UNITY_GAIN
            agcEnabled && voiceObserved -> POST_VOICE_AGC_WIND_GAIN
            else -> WIND_GAIN
        }
        for (frame in 0 until frames) {
            gain += (targetGain - gain) *
                (if (windOnly) attackAlpha else releaseAlpha)
            val baseSample = frame * channels
            for (channel in 0 until channels) {
                val sampleIndex = baseSample + channel
                val value = readSample(buffer, windowStart, sampleIndex)
                val output = (value * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                writeSample(buffer, windowStart, sampleIndex, output)
            }
        }
    }

    fun reset() {
        resetState()
        owner = null
        sampleRate = 0
        channelCount = 0
        streamRevision = Long.MIN_VALUE
    }

    private fun resetState() {
        gain = UNITY_GAIN
        voiceObserved = false
        consecutiveVoicedSamples = 0
    }

    private fun VoxVoiceEvidence.isResidualWindWithoutVoice(): Boolean {
        if (!available) return false
        val lowFrequencyResidual =
            windStrength >= MIN_RESIDUAL_WIND_STRENGTH &&
                lowBandShare >= MIN_RESIDUAL_LOW_BAND_SHARE &&
                speechBandShare < MIN_BOUNDED_VOICE_SPEECH_SHARE &&
                zeroCrossingHz < MAX_VOICED_ZERO_CROSSING_HZ
        val aperiodicAirflow =
            (voicePeriodicity < MIN_VOICE_PERIODICITY || isStrongHighCrossingAirflow()) &&
                zeroCrossingHz > MAX_VOICED_ZERO_CROSSING_HZ &&
                (windStrength >= MIN_AIRFLOW_WIND_STRENGTH ||
                    lowBandShare >= MIN_AIRFLOW_LOW_BAND_SHARE ||
                    spectralStability >= MIN_AIRFLOW_SPECTRAL_STABILITY)
        return lowFrequencyResidual || aperiodicAirflow
    }

    private fun VoxVoiceEvidence.hasVoicedSpeech(): Boolean {
        if (!available) return false
        val periodicVoice =
            voicePeriodicity >= MIN_VOICE_PERIODICITY &&
                speechBandShare >= MIN_PERIODIC_VOICE_SPEECH_SHARE &&
                !isStrongHighCrossingAirflow()
        val boundedSpeech =
            zeroCrossingHz in MIN_VOICED_ZERO_CROSSING_HZ..MAX_VOICED_ZERO_CROSSING_HZ &&
                speechBandShare >= MIN_BOUNDED_VOICE_SPEECH_SHARE &&
                !(windStrength >= STRONG_WIND_STRENGTH && lowBandShare >= STRONG_WIND_LOW_BAND_SHARE)
        return periodicVoice || boundedSpeech
    }

    // An unvoiced consonant is protected immediately but is weak evidence for sustained speech.
    private fun VoxVoiceEvidence.hasHighBandVoiceOnset(): Boolean =
        available && zeroCrossingHz > MAX_VOICED_ZERO_CROSSING_HZ &&
            speechBandShare >= MIN_HIGH_BAND_ONSET_SPEECH_SHARE &&
            lowBandShare < MAX_HIGH_BAND_ONSET_LOW_SHARE &&
            spectralStability < MAX_HIGH_BAND_ONSET_STABILITY &&
            windStrength < MIN_RESIDUAL_WIND_STRENGTH

    private fun VoxVoiceEvidence.isStrongHighCrossingAirflow(): Boolean =
        zeroCrossingHz > MAX_VOICED_ZERO_CROSSING_HZ &&
            windStrength >= STRONG_WIND_STRENGTH &&
            lowBandShare >= STRONG_WIND_LOW_BAND_SHARE

    private fun readSample(buffer: ByteBuffer, windowStart: Int, sampleIndex: Int): Int {
        val byteIndex = windowStart + sampleIndex * BYTES_PER_SAMPLE
        return (((buffer.get(byteIndex + 1).toInt()) shl 8) or
            (buffer.get(byteIndex).toInt() and 0xff)).toShort().toInt()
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
        const val UNITY_GAIN = 1.0
        const val WIND_GAIN = 0.18
        const val POST_VOICE_AGC_WIND_GAIN = 0.045
        const val CONFIRM_VOICE_MS = 40
        const val ATTACK_TIME_SECONDS = 0.020
        const val RELEASE_TIME_SECONDS = 0.040
        const val MIN_RESIDUAL_WIND_STRENGTH = 0.18
        const val MIN_RESIDUAL_LOW_BAND_SHARE = 0.35
        const val MIN_AIRFLOW_WIND_STRENGTH = 0.12
        const val MIN_AIRFLOW_LOW_BAND_SHARE = 0.20
        const val MIN_AIRFLOW_SPECTRAL_STABILITY = 0.30
        const val MIN_VOICE_PERIODICITY = 0.65
        const val MIN_PERIODIC_VOICE_SPEECH_SHARE = 0.15
        const val MIN_BOUNDED_VOICE_SPEECH_SHARE = 0.30
        const val MIN_VOICED_ZERO_CROSSING_HZ = 120.0
        const val MAX_VOICED_ZERO_CROSSING_HZ = 900.0
        const val STRONG_WIND_STRENGTH = 0.55
        const val STRONG_WIND_LOW_BAND_SHARE = 0.50
        const val MIN_HIGH_BAND_ONSET_SPEECH_SHARE = 0.65
        const val MAX_HIGH_BAND_ONSET_LOW_SHARE = 0.20
        const val MAX_HIGH_BAND_ONSET_STABILITY = 0.30
    }
}
