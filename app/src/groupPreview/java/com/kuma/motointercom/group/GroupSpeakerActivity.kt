package com.kuma.motointercom.group

import com.kuma.motointercom.VoxRuntimeState
import kotlin.math.log10
import kotlin.math.sqrt

internal fun pcm16ApproximateDb(data: ByteArray): Double {
    val totalSamples = data.size / 2
    if (totalSamples == 0) return 0.0
    var squares = 0.0
    for (index in 0 until totalSamples) {
        val offset = index * 2
        val sample = (data[offset + 1].toInt() shl 8) or (data[offset].toInt() and 0xff)
        val value = sample.toDouble()
        squares += value * value
    }
    val rms = sqrt(squares / totalSamples)
    return if (rms == 0.0) 0.0 else (20.0 * log10(rms / Short.MAX_VALUE) + 90.0).coerceAtLeast(0.0)
}

internal class GroupLocalSpeakerTracker(
    private val holdMs: Long = DEFAULT_HOLD_MS
) {
    private var selfDeviceId: String? = null
    private var selfMuted = false
    private var voxEnabled = true
    private var audioAvailable = false
    private var hasPeerSessions = false
    private var voxState: VoxRuntimeState = VoxRuntimeState.IDLE
    private val blockedPeers = mutableSetOf<String>()
    private val lastVoiceAtMs = mutableMapOf<String, Long>()
    private var lastEmitted: Set<String> = emptySet()

    fun updateContext(
        selfId: String?,
        muted: Boolean,
        vox: Boolean,
        available: Boolean,
        peerSessionActive: Boolean,
        nowMs: Long
    ): Set<String>? {
        if (selfDeviceId != selfId || !available || !peerSessionActive) lastVoiceAtMs.clear()
        if (selfMuted != muted || voxEnabled != vox) {
            voxState = VoxRuntimeState.IDLE
            selfDeviceId?.let(lastVoiceAtMs::remove)
        }
        selfDeviceId = selfId
        selfMuted = muted
        voxEnabled = vox
        audioAvailable = available
        hasPeerSessions = peerSessionActive
        return computeChanged(nowMs)
    }

    fun onVoxStateChanged(state: VoxRuntimeState, nowMs: Long): Set<String>? {
        voxState = state
        if (voxEnabled && !voxAllowsSpeech()) selfDeviceId?.let(lastVoiceAtMs::remove)
        return computeChanged(nowMs)
    }

    fun onLocalAudioLevel(normalizedLevel: Float, nowMs: Long): Set<String>? {
        val selfId = selfDeviceId ?: return null
        if (selfMuted || !audioAvailable || !hasPeerSessions || (voxEnabled && !voxAllowsSpeech())) return null
        val db = normalizedLevel.toDouble() * PCM_DB_SCALE
        return observe(selfId, db, openDb = if (voxEnabled) SELF_CLOSE_DB else SELF_OPEN_DB, closeDb = SELF_CLOSE_DB, nowMs)
    }

    fun onRemoteAudioDb(peerId: String, db: Double, nowMs: Long): Set<String>? {
        if (!audioAvailable || !hasPeerSessions || peerId in blockedPeers) return null
        return observe(peerId, db, openDb = REMOTE_OPEN_DB, closeDb = REMOTE_CLOSE_DB, nowMs)
    }

    fun setPeerBlocked(peerId: String, blocked: Boolean, nowMs: Long): Set<String>? {
        if (blocked) {
            blockedPeers.add(peerId)
            lastVoiceAtMs.remove(peerId)
        } else {
            blockedPeers.remove(peerId)
        }
        return computeChanged(nowMs)
    }

    fun removePeer(peerId: String, nowMs: Long): Set<String>? {
        lastVoiceAtMs.remove(peerId)
        return computeChanged(nowMs)
    }

    fun expireStale(nowMs: Long): Set<String>? = computeChanged(nowMs)

    fun hasActiveSpeakers(): Boolean = lastEmitted.isNotEmpty()

    private fun voxAllowsSpeech() = voxState == VoxRuntimeState.OPEN || voxState == VoxRuntimeState.HANGOVER

    private fun observe(id: String, db: Double, openDb: Double, closeDb: Double, nowMs: Long): Set<String>? {
        val previous = lastVoiceAtMs[id]
        val threshold = if (previous != null && nowMs - previous < holdMs) closeDb else openDb
        if (db >= threshold) lastVoiceAtMs[id] = maxOf(nowMs, previous ?: nowMs)
        return computeChanged(nowMs)
    }

    private fun computeChanged(nowMs: Long): Set<String>? {
        lastVoiceAtMs.values.removeAll { nowMs - it >= holdMs }
        if (lastVoiceAtMs.keys == lastEmitted) return null
        val next = lastVoiceAtMs.keys.toSet()
        lastEmitted = next
        return next
    }

    companion object {
        const val DEFAULT_HOLD_MS = 450L
        private const val SELF_OPEN_DB = 46.0
        private const val SELF_CLOSE_DB = 40.0
        private const val REMOTE_OPEN_DB = 42.0
        private const val REMOTE_CLOSE_DB = 36.0
        private const val PCM_DB_SCALE = 90.0
    }
}
