package com.kuma.motointercom

import java.nio.ByteBuffer

/**
 * Reusable, allocation-free voice evidence for VOX. Combines read-only band/periodicity/stability
 * features from [WindNoiseFilter] with post-filter zero-crossing frequency on the active PCM window.
 */
internal class VoxVoiceEvidence {
    var available: Boolean = false
        private set
    var lowBandShare: Double = 0.0
        private set
    var speechBandShare: Double = 0.0
        private set
    var voicePeriodicity: Double = 0.0
        private set
    var spectralStability: Double = 0.0
        private set
    var windStrength: Double = 0.0
        private set
    var zeroCrossingHz: Double = 0.0
        private set

    fun updateFrom(filter: WindNoiseFilter, buffer: ByteBuffer, rate: Int, channels: Int) {
        if (!filter.hasVoiceEvidence || rate !in MIN_SAMPLE_RATE..MAX_SAMPLE_RATE || channels !in 1..MAX_CHANNELS) {
            reset()
            return
        }
        val windowBytes = buffer.remaining()
        val frameBytes = channels * BYTES_PER_SAMPLE
        if (windowBytes < frameBytes * 2 || windowBytes % frameBytes != 0) {
            reset()
            return
        }
        val frames = windowBytes / frameBytes
        val windowStart = buffer.position()
        var crossings = 0
        var prevCh0 = readSample(buffer, windowStart, 0)
        var prevCh1 = if (channels == 2) readSample(buffer, windowStart, 1) else 0
        for (frame in 1 until frames) {
            val baseSample = frame * channels
            val curCh0 = readSample(buffer, windowStart, baseSample)
            if ((prevCh0 >= 0 && curCh0 < 0) || (prevCh0 < 0 && curCh0 >= 0)) crossings++
            prevCh0 = curCh0
            if (channels == 2) {
                val curCh1 = readSample(buffer, windowStart, baseSample + 1)
                if ((prevCh1 >= 0 && curCh1 < 0) || (prevCh1 < 0 && curCh1 >= 0)) crossings++
                prevCh1 = curCh1
            }
        }
        available = true
        lowBandShare = filter.currentLowBandShare
        speechBandShare = filter.currentSpeechBandShare
        voicePeriodicity = filter.currentVoicePeriodicity
        spectralStability = filter.currentSpectralStability
        windStrength = filter.currentStrength
        zeroCrossingHz = crossings * rate / (2.0 * (frames - 1) * channels)
    }

    fun reset() {
        available = false
        lowBandShare = 0.0
        speechBandShare = 0.0
        voicePeriodicity = 0.0
        spectralStability = 0.0
        windStrength = 0.0
        zeroCrossingHz = 0.0
    }

    internal fun rejectsAsWind(): Boolean {
        if (!available) return false
        val hasPeriodicVoice =
            voicePeriodicity >= MIN_VOICE_PERIODICITY &&
                speechBandShare >= MIN_PERIODIC_VOICE_SPEECH_SHARE
        val hasVoicedSpeechInWind =
            speechBandShare >= MIN_VOICED_IN_WIND_SPEECH_SHARE &&
                zeroCrossingHz in MIN_VOICED_ZCR_HZ..MAX_VOICED_ZCR_HZ
        val lacksSpeechBand = speechBandShare < MIN_SPEECH_BAND_SHARE && !hasVoicedSpeechInWind
        val lowFrequencyWind = lowBandShare >= MIN_LOW_BAND_SHARE && windStrength >= MIN_WIND_STRENGTH
        val stableWind = spectralStability >= MIN_SPECTRAL_STABILITY && windStrength >= STRONG_WIND_STRENGTH
        return !hasPeriodicVoice && lacksSpeechBand && (lowFrequencyWind || stableWind)
    }

    private fun readSample(buffer: ByteBuffer, windowStart: Int, sampleIndex: Int): Int {
        val byteIndex = windowStart + sampleIndex * BYTES_PER_SAMPLE
        return (((buffer.get(byteIndex + 1).toInt()) shl 8) or
            (buffer.get(byteIndex).toInt() and 0xff)).toShort().toInt()
    }

    private companion object {
        const val BYTES_PER_SAMPLE = 2
        const val MAX_CHANNELS = 2
        const val MIN_SAMPLE_RATE = 8_000
        const val MAX_SAMPLE_RATE = 96_000
        const val MIN_VOICE_PERIODICITY = 0.70
        const val MIN_PERIODIC_VOICE_SPEECH_SHARE = 0.20
        const val MIN_VOICED_IN_WIND_SPEECH_SHARE = 0.15
        const val MIN_VOICED_ZCR_HZ = 120.0
        const val MAX_VOICED_ZCR_HZ = 900.0
        const val MIN_SPEECH_BAND_SHARE = 0.30
        const val MIN_LOW_BAND_SHARE = 0.50
        const val MIN_WIND_STRENGTH = 0.20
        const val MIN_SPECTRAL_STABILITY = 0.45
        const val STRONG_WIND_STRENGTH = 0.55
    }
}
