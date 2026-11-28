package com.kuma.motointercom.group

import com.kuma.motointercom.VoxRuntimeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupSpeakerActivityTest {
    @Test
    fun voxRequiresRecentEnergyAndMuteClearsTheCurrentSpeaker() {
        val speakers = GroupLocalSpeakerTracker(holdMs = 450)
        assertNull(speakers.updateContext("self", muted = false, vox = true, available = true, peerSessionActive = true, nowMs = 0))
        assertNull(speakers.onLocalAudioLevel(0.8f, 10))
        assertNull(speakers.onVoxStateChanged(VoxRuntimeState.OPEN, 20))
        assertEquals(setOf("self"), speakers.onLocalAudioLevel(0.8f, 30))
        assertNull(speakers.expireStale(479))
        assertEquals(emptySet<String>(), speakers.expireStale(480))
        assertEquals(setOf("self"), speakers.onLocalAudioLevel(0.8f, 500))
        assertEquals(emptySet<String>(), speakers.updateContext("self", muted = true, vox = true, available = true, peerSessionActive = true, nowMs = 510))
        assertNull(speakers.onLocalAudioLevel(0.8f, 520))
    }

    @Test
    fun freshCaptureCanLightTheIconAfterRouteRecoveryWithoutAnotherVoxTransition() {
        val speakers = GroupLocalSpeakerTracker()
        speakers.updateContext("self", muted = false, vox = true, available = true, peerSessionActive = true, nowMs = 0)
        speakers.onVoxStateChanged(VoxRuntimeState.OPEN, 10)
        assertEquals(setOf("self"), speakers.onLocalAudioLevel(0.8f, 20))
        assertEquals(emptySet<String>(), speakers.updateContext("self", muted = false, vox = true, available = false, peerSessionActive = true, nowMs = 30))
        assertNull(speakers.updateContext("self", muted = false, vox = true, available = true, peerSessionActive = true, nowMs = 40))
        assertEquals(setOf("self"), speakers.onLocalAudioLevel(0.8f, 50))
    }

    @Test
    fun decodedSilenceExpiresPeersAndUnblockingNeedsFreshSpeech() {
        val speakers = GroupLocalSpeakerTracker(holdMs = 450)
        speakers.updateContext("self", muted = false, vox = false, available = true, peerSessionActive = true, nowMs = 0)
        val silence = pcm16ApproximateDb(ByteArray(40))
        val voice = pcm16ApproximateDb(byteArrayOf(0, 16, 0, -16))
        assertEquals(0.0, silence, 0.0)
        assertTrue(voice > 60)
        assertEquals(setOf("peer"), speakers.onRemoteAudioDb("peer", voice, 10))
        assertNull(speakers.onRemoteAudioDb("peer", silence, 100))
        assertEquals(emptySet<String>(), speakers.onRemoteAudioDb("peer", silence, 460))
        assertEquals(setOf("peer"), speakers.onRemoteAudioDb("peer", voice, 500))
        assertEquals(emptySet<String>(), speakers.setPeerBlocked("peer", true, 510))
        assertNull(speakers.onRemoteAudioDb("peer", voice, 520))
        assertNull(speakers.setPeerBlocked("peer", false, 530))
        assertEquals(setOf("peer"), speakers.onRemoteAudioDb("peer", voice, 540))
    }
}
