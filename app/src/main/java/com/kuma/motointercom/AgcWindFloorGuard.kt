package com.kuma.motointercom

import java.nio.ByteBuffer
import kotlin.math.exp

/**
 * Frame-causal soft gain guard for residual wind immediately before WebRTC APM.
 *
 * Wind evidence lowers the residual floor smoothly, while any voice evidence restores unity gain
 * immediately. State belongs to one capture producer, format, and stream revision.
 */
internal class AgcWindFloorGuard {
    private var owner: Thread? = null
    private var sampleRate = 0
    private var channelCount = 0
    private var streamRevision = Long.MIN_VALUE
    private var gain = UNITY_GAIN

    internal val currentGain: Double get() = gain

    fun process(
        buffer: ByteBuffer,
        evidence: VoxVoiceEvidence,
        rate: Int,
        channels: Int,
        revision: Long,
        sending: Boolean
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

        val rejectedAsWind = evidence.rejectsAsWind()
        val voicePresent = !rejectedAsWind && evidence.hasVoiceFeatures()
        if (voicePresent) {
            // A voice onset must not inherit attenuation from the preceding wind floor.
            gain = UNITY_GAIN
            return
        }
        val windOnly = rejectedAsWind || evidence.isResidualWindWithoutVoice()
        if (!windOnly && gain == UNITY_GAIN) return

        val attackAlpha = 1.0 - exp(-1.0 / (rate * ATTACK_TIME_SECONDS))
        val windowStart = buffer.position()
        val frames = windowBytes / frameBytes
        for (frame in 0 until frames) {
            if (windOnly) gain += (WIND_GAIN - gain) * attackAlpha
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
    }

    private fun VoxVoiceEvidence.isResidualWindWithoutVoice(): Boolean {
        if (!available || windStrength < MIN_RESIDUAL_WIND_STRENGTH) return false
        val periodicVoice =
            voicePeriodicity >= MIN_VOICE_PERIODICITY &&
                speechBandShare >= MIN_PERIODIC_VOICE_SPEECH_SHARE
        return !periodicVoice &&
            lowBandShare >= MIN_RESIDUAL_LOW_BAND_SHARE &&
            speechBandShare < MAX_RESIDUAL_SPEECH_BAND_SHARE &&
            zeroCrossingHz < MAX_RESIDUAL_ZERO_CROSSING_HZ
    }

    private fun VoxVoiceEvidence.hasVoiceFeatures(): Boolean =
        available && (
            speechBandShare >= MAX_RESIDUAL_SPEECH_BAND_SHARE ||
                zeroCrossingHz >= MAX_RESIDUAL_ZERO_CROSSING_HZ ||
                (voicePeriodicity >= MIN_VOICE_PERIODICITY &&
                    speechBandShare >= MIN_PERIODIC_VOICE_SPEECH_SHARE)
            )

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
        const val ATTACK_TIME_SECONDS = 0.020
        const val MIN_RESIDUAL_WIND_STRENGTH = 0.18
        const val MIN_RESIDUAL_LOW_BAND_SHARE = 0.35
        const val MAX_RESIDUAL_SPEECH_BAND_SHARE = 0.30
        const val MAX_RESIDUAL_ZERO_CROSSING_HZ = 700.0
        const val MIN_VOICE_PERIODICITY = 0.65
        const val MIN_PERIODIC_VOICE_SPEECH_SHARE = 0.15
    }
}
