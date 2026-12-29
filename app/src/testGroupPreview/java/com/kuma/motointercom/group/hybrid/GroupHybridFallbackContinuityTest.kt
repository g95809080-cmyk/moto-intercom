package com.kuma.motointercom.group.hybrid

import android.content.Context
import android.os.Looper
import com.kuma.motointercom.AudioControlSettings
import com.kuma.motointercom.AudioRouteSelection
import com.kuma.motointercom.group.*
import com.kuma.motointercom.group.cloud.*
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class GroupHybridFallbackContinuityTest {
    private val hostId = UUID.fromString("11111111-1111-4111-8111-111111111111").toString()
    private val hostRun = UUID.fromString("11111111-1111-4111-8111-111111111112").toString()
    private val peerOneId = UUID.fromString("22222222-2222-4222-8222-222222222221").toString()
    private val peerOneRun = UUID.fromString("22222222-2222-4222-8222-222222222222").toString()
    private val peerTwoId = UUID.fromString("33333333-3333-4333-8333-333333333331").toString()
    private val peerTwoRun = UUID.fromString("33333333-3333-4333-8333-333333333332").toString()
    private val peerThreeId = UUID.fromString("44444444-4444-4444-8444-444444444441").toString()
    private val peerThreeRun = UUID.fromString("44444444-4444-4444-8444-444444444442").toString()
    private val roomId = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa").toString()
    private val roomEpoch = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb").toString()

    @Test
    fun memberFallbackRequestsCloudOnFirstTickWithinSixSecondsAtEveryPhase() {
        val phases = listOf(0L, 1L, 137L, 333L, 500L, 777L, 998L, 999L)
        phases.forEachIndexed { index, phase ->
            val base = 1_000_000L + index * 20_000L
            val clock = VirtualClock(base + 10_000L + phase)
            val members = listOf(hostMember(), peerMember(1))
            val member = startMember(clock, members)
            val t0 = clock.now
            member.clearEffects()

            if (phase % 2L == 0L) {
                member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalNetworkLost(1L, member.attempt))
            } else {
                member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, member.requireChannel()))
            }
            assertTrue("phase=$phase must not request at T0", member.switchRequests().isEmpty())

            var at = nextGridAfter(t0)
            var guard = 0
            while (member.switchRequests().isEmpty() && guard++ < 10) {
                tickAt(clock, at, member)
                val switches = member.switchRequests()
                if (switches.isNotEmpty()) {
                    val delta = switches.single().atMs - t0
                    val request = switches.single().effect as GroupHybridEffect.SwitchTransport
                    assertTrue("phase=$phase requested too early at +${delta}ms", delta >= 5_000L)
                    assertTrue("phase=$phase requested too late at +${delta}ms", delta <= 6_000L)
                    assertEquals(GroupTransport.CLOUD, request.target)
                    assertEquals(1L, request.expectedTransportEpoch)
                    assertEquals("LOCAL_LINK_LOST", request.reason)
                    assertTrue(member.stopLocalRequests().isEmpty())
                    assertEquals(HybridMediaPhase.LOCAL_ACTIVE, member.orchestrator.currentMediaPhase)
                } else {
                    assertTrue("phase=$phase requested before T0+5s at $at", at < t0 + 5_000L)
                }
                at += 1_000L
            }

            assertEquals("phase=$phase must emit one request", 1, member.switchRequests().size)
            repeat(3) {
                tickAt(clock, at, member)
                at += 1_000L
                member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalNetworkLost(1L, member.attempt))
                member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, member.requireChannel()))
            }
            assertEquals("phase=$phase must dedupe in-flight request", 1, member.switchRequests().size)
            assertTrue(member.stopLocalRequests().isEmpty())
            assertEquals(HybridMediaPhase.LOCAL_ACTIVE, member.orchestrator.currentMediaPhase)
        }
    }

    @Test
    fun hostFallbackRequestsCloudOnFirstTickWithinEightSecondsAtEveryPhase() {
        val phases = listOf(0L, 1L, 137L, 333L, 500L, 777L, 998L, 999L)
        phases.forEachIndexed { index, phase ->
            val base = 2_000_000L + index * 20_000L
            val clock = VirtualClock(base)
            val members = listOf(hostMember(), peerMember(1))
            val host = startHost(clock, members)
            val channel = attachPeer(host, members[1])
            clock.now = base + 10_000L + phase
            val t0 = clock.now
            host.clearEffects()
            host.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, channel))
            assertTrue("phase=$phase must not request at T0", host.switchRequests().isEmpty())
            assertTrue(host.stopLocalRequests().isEmpty())

            var at = nextGridAfter(t0)
            var guard = 0
            while (host.switchRequests().isEmpty() && guard++ < 10) {
                tickAt(clock, at, host)
                val switches = host.switchRequests()
                if (switches.isNotEmpty()) {
                    val delta = switches.single().atMs - t0
                    val request = switches.single().effect as GroupHybridEffect.SwitchTransport
                    assertTrue("phase=$phase requested too early at +${delta}ms", delta >= 7_000L)
                    assertTrue("phase=$phase requested too late at +${delta}ms", delta <= 8_000L)
                    assertEquals(GroupTransport.CLOUD, request.target)
                    assertEquals(1L, request.expectedTransportEpoch)
                    assertEquals("LOCAL_LINK_LOST", request.reason)
                    assertTrue(host.stopLocalRequests().isEmpty())
                    assertEquals(HybridMediaPhase.LOCAL_ACTIVE, host.orchestrator.currentMediaPhase)
                } else {
                    assertTrue("phase=$phase requested before T0+7s at $at", at < t0 + 7_000L)
                }
                at += 1_000L
            }

            assertEquals("phase=$phase must emit one request", 1, host.switchRequests().size)
            repeat(3) {
                tickAt(clock, at, host)
                at += 1_000L
                host.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, channel))
            }
            assertEquals("phase=$phase must dedupe in-flight request", 1, host.switchRequests().size)
            assertTrue(host.stopLocalRequests().isEmpty())
            assertEquals(HybridMediaPhase.LOCAL_ACTIVE, host.orchestrator.currentMediaPhase)
        }
    }

    @Test
    fun fourMemberHostLosesOnePeerWithoutDrainingHealthyMediaBeforeConfirmation() {
        val members = listOf(hostMember(), peerMember(1), peerMember(2), peerMember(3))
        val clock = VirtualClock(3_000_000L)
        val host = startHost(clock, members)
        val channels = members.drop(1).map { attachPeer(host, it) }
        host.clearEffects()

        val t0 = 3_010_500L
        clock.now = t0
        host.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, channels[1]))

        val closedMedia = host.ledger.payloads<GroupHybridEffect.CloseLocalMedia>()
        assertTrue(closedMedia.any { it.lease.peer.deviceId == peerTwoId })
        assertTrue(closedMedia.none { it.lease.peer.deviceId == peerOneId })
        assertTrue(closedMedia.none { it.lease.peer.deviceId == peerThreeId })
        assertTrue(host.switchRequests().isEmpty())
        assertTrue(host.stopLocalRequests().isEmpty())
        assertTrue(host.ledger.payloads<GroupHybridEffect.CloseLocalChannel>().isEmpty())

        var at = nextGridAfter(t0)
        var guard = 0
        while (host.switchRequests().isEmpty() && guard++ < 10) {
            tickAt(clock, at, host)
            val switches = host.switchRequests()
            if (switches.isNotEmpty()) {
                val delta = switches.single().atMs - t0
                assertTrue("host requested at +${delta}ms", delta in 7_000L..8_000L)
            }
            at += 1_000L
        }
        assertEquals(1, host.switchRequests().size)
        assertEquals(GroupTransport.CLOUD, (host.switchRequests().single().effect as GroupHybridEffect.SwitchTransport).target)
        assertTrue(host.stopLocalRequests().isEmpty())
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, host.orchestrator.currentMediaPhase)

        repeat(2) {
            tickAt(clock, at, host)
            at += 1_000L
        }
        assertEquals(1, host.switchRequests().size)
        assertTrue(host.stopLocalRequests().isEmpty())

        val memberClock = VirtualClock(3_100_000L + 10_000L + 333L)
        val member = startMember(memberClock, members)
        val mt0 = memberClock.now
        member.clearEffects()
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, member.requireChannel()))
        var memberAt = nextGridAfter(mt0)
        var memberGuard = 0
        while (member.switchRequests().isEmpty() && memberGuard++ < 10) {
            tickAt(memberClock, memberAt, member)
            val switches = member.switchRequests()
            if (switches.isNotEmpty()) {
                val delta = switches.single().atMs - mt0
                assertTrue("four-member member request at +${delta}ms", delta in 5_000L..6_000L)
            }
            memberAt += 1_000L
        }
        assertEquals(1, member.switchRequests().size)
    }

    @Test
    fun memberFirstRequestPreemptsHostTimerWhenCloudSnapshotArrivesBeforeHostDeadline() {
        val base = 3_200_000L
        val clock = VirtualClock(base)
        val members = listOf(hostMember(), peerMember(1))
        val channel = UUID.randomUUID()
        val host = startHost(clock, members)
        attachPeer(host, members[1], channel)
        val member = startMember(clock, members, forcedChannel = channel)

        val t0 = base + 10_000L + 137L
        clock.now = t0
        host.clearEffects()
        member.clearEffects()
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, channel))
        clock.now = t0 + 200L
        host.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, channel))

        var at = nextGridAfter(t0)
        while (at < t0 + 6_500L) {
            tickAt(clock, at, host, member)
            at += 1_000L
        }

        val memberRequest = member.switchRequests().single()
        val memberDelta = memberRequest.atMs - t0
        assertTrue("member-first request at +${memberDelta}ms", memberDelta in 5_000L..6_000L)
        assertTrue("host must not request before the member-first snapshot", host.switchRequests().isEmpty())
        assertTrue(host.stopLocalRequests().isEmpty())
        assertTrue(member.stopLocalRequests().isEmpty())
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, host.orchestrator.currentMediaPhase)
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, member.orchestrator.currentMediaPhase)

        clock.now = t0 + 6_500L
        applyCloudSnapshot(host, revision = 2L, epoch = 2L)
        applyCloudSnapshot(member, revision = 2L, epoch = 2L)

        var postSnapshotAt = nextGridAfter(clock.now)
        while (postSnapshotAt <= t0 + 12_000L) {
            tickAt(clock, postSnapshotAt, host, member)
            postSnapshotAt += 1_000L
        }
        assertEquals(1, member.switchRequests().size)
        assertTrue(host.switchRequests().isEmpty())
        assertEquals(1, host.stopLocalRequests().size)
        assertEquals(1, member.stopLocalRequests().size)
        assertTrue(host.ledger.payloads<GroupHybridEffect.JoinRtc>().isEmpty())
        assertTrue(member.ledger.payloads<GroupHybridEffect.JoinRtc>().isEmpty())
    }

    @Test
    fun hostFirstRequestPreemptsMemberDeadlineWhenCloudSnapshotArrivesBeforeMemberDeadline() {
        val base = 3_400_000L
        val clock = VirtualClock(base)
        val members = listOf(hostMember(), peerMember(1))
        val channel = UUID.randomUUID()
        val host = startHost(clock, members)
        attachPeer(host, members[1], channel)
        val member = startMember(clock, members, forcedChannel = channel)

        val t0 = base + 10_000L + 500L
        clock.now = t0
        host.clearEffects()
        member.clearEffects()
        host.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, channel))
        clock.now = t0 + 3_000L
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, channel))

        var at = nextGridAfter(t0)
        var guard = 0
        while (host.switchRequests().isEmpty() && guard++ < 10) {
            tickAt(clock, at, host, member)
            if (host.switchRequests().isNotEmpty()) break
            at += 1_000L
        }

        val hostRequest = host.switchRequests().single()
        val hostDelta = hostRequest.atMs - t0
        assertTrue("host-first request at +${hostDelta}ms", hostDelta in 7_000L..8_000L)
        assertTrue("member must not request while host-first request is in flight", member.switchRequests().isEmpty())
        assertTrue(host.stopLocalRequests().isEmpty())
        assertTrue(member.stopLocalRequests().isEmpty())
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, host.orchestrator.currentMediaPhase)
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, member.orchestrator.currentMediaPhase)

        clock.now = hostRequest.atMs + 10L
        applyCloudSnapshot(host, revision = 2L, epoch = 2L)
        applyCloudSnapshot(member, revision = 2L, epoch = 2L)

        var postSnapshotAt = nextGridAfter(clock.now)
        while (postSnapshotAt <= t0 + 14_000L) {
            tickAt(clock, postSnapshotAt, host, member)
            postSnapshotAt += 1_000L
        }
        assertEquals(1, host.switchRequests().size)
        assertTrue(member.switchRequests().isEmpty())
        assertEquals(1, host.stopLocalRequests().size)
        assertEquals(1, member.stopLocalRequests().size)
        assertTrue(host.ledger.payloads<GroupHybridEffect.JoinRtc>().isEmpty())
        assertTrue(member.ledger.payloads<GroupHybridEffect.JoinRtc>().isEmpty())
    }

    @Test
    fun memberShortDisconnectRecoversInsideWindowAndRearmsNextDrop() {
        val base = 3_600_000L
        val clock = VirtualClock(base)
        val members = listOf(hostMember(), peerMember(1))
        val member = startMember(clock, members)
        val oldChannel = member.requireChannel()
        val t0 = base + 10_000L + 600L
        clock.now = t0
        member.clearEffects()
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, oldChannel))

        var at = nextGridAfter(t0)
        while (at <= t0 + 2_500L) {
            tickAt(clock, at, member)
            at += 1_000L
        }
        assertTrue(member.switchRequests().isEmpty())

        clock.now = t0 + 3_500L
        val recoveredChannel = UUID.randomUUID()
        member.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.LocalAuthenticated(1L, recoveredChannel, memberContext(member.endpoint))
        )
        member.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.LocalControl(1L, recoveredChannel, GroupControl.Roster(memberRoster(1L, members)))
        )
        member.clearEffects()

        var recoveredTick = nextGridAfter(clock.now)
        while (recoveredTick <= t0 + 9_000L) {
            tickAt(clock, recoveredTick, member)
            recoveredTick += 1_000L
        }
        assertTrue("recovered member must not request switch", member.switchRequests().isEmpty())
        assertTrue("recovered member must not keep rescuing", member.ledger.payloads<GroupHybridEffect.JoinLocalDirect>().isEmpty())
        assertTrue(member.ledger.payloads<GroupHybridEffect.ConnectLocalDirect>().isEmpty())

        clock.now = t0 + 9_500L
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, oldChannel))
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalNetworkLost(1L, UUID.randomUUID()))
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(99L, recoveredChannel))
        assertTrue(member.switchRequests().isEmpty())
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, member.orchestrator.currentMediaPhase)

        val t1 = base + 30_000L + 250L
        clock.now = t1
        member.clearEffects()
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, recoveredChannel))
        var nextTick = nextGridAfter(t1)
        var guard = 0
        while (member.switchRequests().isEmpty() && guard++ < 10) {
            tickAt(clock, nextTick, member)
            val switches = member.switchRequests()
            if (switches.isNotEmpty()) {
                val delta = switches.single().atMs - t1
                assertTrue("rearmed member request at +${delta}ms", delta in 5_000L..6_000L)
            }
            nextTick += 1_000L
        }
        assertEquals(1, member.switchRequests().size)
    }

    @Test
    fun hostPeerRecoveryCancelsGraceAndRearmsNextDrop() {
        val base = 3_800_000L
        val clock = VirtualClock(base)
        val members = listOf(hostMember(), peerMember(1))
        val host = startHost(clock, members)
        val firstChannel = attachPeer(host, members[1])
        val t0 = base + 10_000L + 700L
        clock.now = t0
        host.clearEffects()
        host.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, firstChannel))

        var at = nextGridAfter(t0)
        while (at <= t0 + 3_000L) {
            tickAt(clock, at, host)
            at += 1_000L
        }
        assertTrue(host.switchRequests().isEmpty())

        clock.now = t0 + 3_500L
        val recoveredChannel = attachPeer(host, members[1])
        host.clearEffects()
        var recoveredTick = nextGridAfter(clock.now)
        while (recoveredTick <= t0 + 9_000L) {
            tickAt(clock, recoveredTick, host)
            recoveredTick += 1_000L
        }
        assertTrue("recovered peer must cancel host grace", host.switchRequests().isEmpty())

        clock.now = t0 + 9_500L
        host.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, firstChannel))
        host.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(99L, recoveredChannel))
        assertTrue(host.switchRequests().isEmpty())
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, host.orchestrator.currentMediaPhase)

        val t1 = base + 30_000L + 300L
        clock.now = t1
        host.clearEffects()
        host.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, recoveredChannel))
        var nextTick = nextGridAfter(t1)
        var guard = 0
        while (host.switchRequests().isEmpty() && guard++ < 10) {
            tickAt(clock, nextTick, host)
            val switches = host.switchRequests()
            if (switches.isNotEmpty()) {
                val delta = switches.single().atMs - t1
                assertTrue("rearmed host request at +${delta}ms", delta in 7_000L..8_000L)
            }
            nextTick += 1_000L
        }
        assertEquals(1, host.switchRequests().size)
    }

    @Test
    fun memberCloudOutageSuppressesSwitchAndResumeReevaluatesCurrentRecoveryState() {
        val base = 4_000_000L
        val clock = VirtualClock(base)
        val members = listOf(hostMember(), peerMember(1))
        val member = startMember(clock, members)
        val t0 = base + 10_000L + 500L
        clock.now = t0
        member.clearEffects()
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalNetworkLost(1L, member.attempt))
        member.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.PollFailed(member.operation, GroupCloudException(0, "NETWORK_ERROR", "无公网"))
        )
        assertTrue(member.orchestrator.snapshot.cloudOffline)

        var at = nextGridAfter(t0)
        while (at < t0 + 9_000L) {
            tickAt(clock, at, member)
            at += 1_000L
        }
        assertTrue("offline member must not request cloud fallback", member.switchRequests().isEmpty())
        assertTrue("offline member rescue must continue beyond three attempts", member.ledger.payloads<GroupHybridEffect.JoinLocalDirect>().size >= 4)
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, member.orchestrator.currentMediaPhase)

        clock.now = t0 + 9_500L
        member.clearEffects()
        val resumedLocal = hybridSnapshot(
            revision = 2L,
            transport = GroupTransport.LOCAL,
            epoch = 1L,
            members = members,
            localCode = "123456",
            includePreset = true,
            cooldownUntilMs = 0L
        )
        member.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.Resumed(
                member.operation,
                CloudResumeResult(true, 2L, resumedLocal, null)
            )
        )
        assertFalse(member.orchestrator.snapshot.cloudOffline)
        val resumedRequest = member.switchRequests().single()
        assertEquals(GroupTransport.CLOUD, (resumedRequest.effect as GroupHybridEffect.SwitchTransport).target)
        assertEquals(t0 + 9_500L, resumedRequest.atMs)
        assertTrue(member.stopLocalRequests().isEmpty())

        repeat(2) {
            clock.now += 1_000L
            member.orchestrator.dispatch(GroupSessionEvent.Tick)
        }
        assertEquals(1, member.switchRequests().size)

        val recoveredBase = 4_200_000L
        val recoveredClock = VirtualClock(recoveredBase)
        val recoveredMember = startMember(recoveredClock, members)
        val rt0 = recoveredBase + 10_000L + 400L
        recoveredClock.now = rt0
        recoveredMember.clearEffects()
        recoveredMember.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, recoveredMember.requireChannel()))
        recoveredMember.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.PollFailed(recoveredMember.operation, GroupCloudException(0, "NETWORK_ERROR", "无公网"))
        )
        var recoveredAt = nextGridAfter(rt0)
        while (recoveredAt < rt0 + 6_000L) {
            tickAt(recoveredClock, recoveredAt, recoveredMember)
            recoveredAt += 1_000L
        }
        recoveredClock.now = rt0 + 6_500L
        val newChannel = UUID.randomUUID()
        recoveredMember.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.LocalAuthenticated(1L, newChannel, memberContext(recoveredMember.endpoint))
        )
        recoveredMember.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.LocalControl(1L, newChannel, GroupControl.Roster(memberRoster(1L, members)))
        )
        recoveredMember.clearEffects()
        recoveredClock.now = rt0 + 9_500L
        recoveredMember.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.Resumed(
                recoveredMember.operation,
                CloudResumeResult(true, 2L, resumedLocal, null)
            )
        )
        assertFalse(recoveredMember.orchestrator.snapshot.cloudOffline)
        assertTrue("local recovery must prevent switch after cloud resume", recoveredMember.switchRequests().isEmpty())
    }

    @Test
    fun hostCloudOutageSuppressesSwitchUntilResumeAndPeerIsStillMissing() {
        val base = 4_400_000L
        val clock = VirtualClock(base)
        val members = listOf(hostMember(), peerMember(1))
        val host = startHost(clock, members)
        val channel = attachPeer(host, members[1])
        val t0 = base + 10_000L + 300L
        clock.now = t0
        host.clearEffects()
        host.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, channel))
        host.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.PollFailed(host.operation, GroupCloudException(0, "NETWORK_ERROR", "无公网"))
        )
        assertTrue(host.orchestrator.snapshot.cloudOffline)

        var at = nextGridAfter(t0)
        while (at < t0 + 9_000L) {
            tickAt(clock, at, host)
            at += 1_000L
        }
        assertTrue("offline host must not request switch", host.switchRequests().isEmpty())
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, host.orchestrator.currentMediaPhase)

        clock.now = t0 + 9_500L
        host.clearEffects()
        val resumedLocal = hybridSnapshot(
            revision = 2L,
            transport = GroupTransport.LOCAL,
            epoch = 1L,
            members = members,
            localCode = "123456",
            includePreset = true,
            cooldownUntilMs = 0L
        )
        host.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.Resumed(
                host.operation,
                CloudResumeResult(true, 2L, resumedLocal, null)
            )
        )
        assertFalse(host.orchestrator.snapshot.cloudOffline)
        val request = host.switchRequests().single()
        assertEquals(GroupTransport.CLOUD, (request.effect as GroupHybridEffect.SwitchTransport).target)
        assertEquals(1L, (request.effect as GroupHybridEffect.SwitchTransport).expectedTransportEpoch)
        assertEquals(t0 + 9_500L, request.atMs)
        assertTrue(host.stopLocalRequests().isEmpty())

        val recoveredBase = 4_600_000L
        val recoveredClock = VirtualClock(recoveredBase)
        val recoveredHost = startHost(recoveredClock, members)
        val firstChannel = attachPeer(recoveredHost, members[1])
        val rt0 = recoveredBase + 10_000L + 300L
        recoveredClock.now = rt0
        recoveredHost.clearEffects()
        recoveredHost.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, firstChannel))
        recoveredHost.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.PollFailed(recoveredHost.operation, GroupCloudException(0, "NETWORK_ERROR", "无公网"))
        )
        recoveredClock.now = rt0 + 3_000L
        attachPeer(recoveredHost, members[1])
        recoveredHost.clearEffects()
        var recoveredAt = nextGridAfter(rt0)
        while (recoveredAt < rt0 + 9_000L) {
            tickAt(recoveredClock, recoveredAt, recoveredHost)
            recoveredAt += 1_000L
        }
        recoveredClock.now = rt0 + 9_500L
        recoveredHost.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.Resumed(
                recoveredHost.operation,
                CloudResumeResult(true, 2L, resumedLocal, null)
            )
        )
        assertFalse(recoveredHost.orchestrator.snapshot.cloudOffline)
        assertTrue("recovered host peer must cancel fallback on resume", recoveredHost.switchRequests().isEmpty())
    }

    @Test
    fun staleEpochCallbacksAndOldSessionCannotAffectNewSessionDeadline() {
        val base = 4_800_000L
        val clock = VirtualClock(base)
        val members = listOf(hostMember(), peerMember(1))
        val endpoint = GroupAuthEndpoint(peerOneId, peerOneRun)
        val ledger = EffectLedger()
        val orchestrator = newOrchestrator(clock, endpoint, "队员", ledger)
        val oldChannel = UUID.randomUUID()
        val oldSession = enterMemberSession(
            clock = clock,
            endpoint = endpoint,
            ledger = ledger,
            orchestrator = orchestrator,
            members = members,
            channel = oldChannel,
            epoch = 1L,
            revision = 1L,
            localCode = "123456",
            sessionToken = "sess-old",
            p2pSsid = "DIRECT-r1-old001",
            p2pPassphrase = "PassphraseOld1",
            revisionSeq = 1L,
            tokenExpiresAtMs = base + 3_600_000L
        )
        orchestrator.dispatch(GroupSessionEvent.Leave)
        assertEquals(GroupPhase.IDLE, orchestrator.snapshot.phase)
        assertTrue(ledger.payloads<GroupHybridEffect.LeaveRoom>().isNotEmpty())
        orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalTransportDisposed(1L))
        ledger.clear()

        val newChannel = UUID.randomUUID()
        val currentSession = enterMemberSession(
            clock = clock,
            endpoint = endpoint,
            ledger = ledger,
            orchestrator = orchestrator,
            members = members,
            channel = newChannel,
            epoch = 10L,
            revision = 1L,
            localCode = "654321",
            sessionToken = "sess-new",
            p2pSsid = "DIRECT-r1-new001",
            p2pPassphrase = "PassphraseNew1",
            revisionSeq = 1L,
            tokenExpiresAtMs = base + 3_600_000L
        )
        assertNotEquals(oldSession.operation, currentSession.operation)
        assertNotEquals(oldSession.attempt, currentSession.attempt)
        ledger.clear()

        val oldCloud = hybridSnapshot(
            revision = 99L,
            transport = GroupTransport.CLOUD,
            epoch = 2L,
            members = members,
            localCode = null,
            includePreset = false,
            rtcRoomId = "mcr-r10_e2_pub",
            cooldownUntilMs = clock.now + 15_000L
        )
        val oldToken = CloudRtcToken("app-r10", "mcr-r10_e2_pub", peerOneId, "001old", clock.now + 600_000L)
        orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, oldChannel))
        orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalNetworkLost(1L, oldSession.attempt))
        orchestrator.dispatchInternal(GroupHybridInternalEvent.SnapshotApplied(oldSession.operation, oldCloud, oldToken))
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.TransportSwitched(
                oldSession.operation,
                CloudTransportSwitchResult(true, oldCloud, oldToken)
            )
        )
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.ActionFailed(
                oldSession.operation,
                "switch_transport",
                GroupCloudException(0, "NETWORK_ERROR", "旧请求失败")
            )
        )
        orchestrator.dispatchInternal(GroupHybridInternalEvent.Rtc(GroupRtcEvent.Joined, 99L))
        assertTrue(ledger.payloads<GroupHybridEffect.SwitchTransport>().isEmpty())
        assertTrue(ledger.payloads<GroupHybridEffect.StopLocalTransportAndMedia>().isEmpty())
        assertTrue(ledger.payloads<GroupHybridEffect.CloseLocalChannel>().isEmpty())
        assertTrue(ledger.payloads<GroupHybridEffect.JoinRtc>().isEmpty())
        assertEquals(10L, orchestrator.snapshot.transportEpoch)
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, orchestrator.currentMediaPhase)

        val t1 = base + 10_000L + 700L
        clock.now = t1
        ledger.clear()
        orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(10L, newChannel))
        clock.now = t1 + 1_000L
        orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, oldChannel))
        orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalNetworkLost(1L, oldSession.attempt))
        orchestrator.dispatchInternal(GroupHybridInternalEvent.SnapshotApplied(oldSession.operation, oldCloud, oldToken))

        var at = nextGridAfter(t1)
        var guard = 0
        while (ledger.payloads<GroupHybridEffect.SwitchTransport>().isEmpty() && guard++ < 10) {
            tickAt(clock, at, currentSession)
            val switches = ledger.payloads<GroupHybridEffect.SwitchTransport>()
            if (switches.isNotEmpty()) {
                val delta = clock.now - t1
                assertTrue("new-session switch at +${delta}ms", delta in 5_000L..6_000L)
                assertEquals(10L, switches.single().expectedTransportEpoch)
            }
            at += 1_000L
        }
        assertEquals(1, ledger.payloads<GroupHybridEffect.SwitchTransport>().size)
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, orchestrator.currentMediaPhase)

        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.ActionFailed(
                oldSession.operation,
                "switch_transport",
                GroupCloudException(0, "NETWORK_ERROR", "旧会话请求失败")
            )
        )
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.TransportSwitched(
                oldSession.operation,
                CloudTransportSwitchResult(true, oldCloud, oldToken)
            )
        )
        clock.now += 1_000L
        orchestrator.dispatch(GroupSessionEvent.Tick)
        assertEquals("old action callbacks must not release the new in-flight guard", 1, ledger.payloads<GroupHybridEffect.SwitchTransport>().size)

        clock.now = t1 + 7_500L
        orchestrator.dispatchInternal(GroupHybridInternalEvent.SnapshotApplied(oldSession.operation, oldCloud, oldToken))
        assertTrue(ledger.payloads<GroupHybridEffect.StopLocalTransportAndMedia>().isEmpty())
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, orchestrator.currentMediaPhase)

        applyCloudSnapshot(currentSession, revision = 2L, epoch = 11L)
        val stop = ledger.payloads<GroupHybridEffect.StopLocalTransportAndMedia>()
        assertEquals(1, stop.size)
        assertTrue(stop.single().epoch == 10L)
        assertEquals(HybridMediaPhase.DRAINING_LOCAL, orchestrator.currentMediaPhase)
        assertTrue(ledger.payloads<GroupHybridEffect.JoinRtc>().isEmpty())
    }

    @Test
    fun delayedCloudSnapshotAndDelayedLocalReleasePreserveBarrierAndJoinRtcOnce() {
        val base = 5_000_000L
        val clock = VirtualClock(base)
        val members = listOf(hostMember(), peerMember(1))
        val member = startMember(clock, members)
        val t0 = base + 10_000L + 137L
        clock.now = t0
        member.clearEffects()
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, member.requireChannel()))

        var at = nextGridAfter(t0)
        var guard = 0
        while (member.switchRequests().isEmpty() && guard++ < 10) {
            tickAt(clock, at, member)
            at += 1_000L
        }
        val requestAt = member.switchRequests().single().atMs
        assertTrue(requestAt - t0 in 5_000L..6_000L)
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, member.orchestrator.currentMediaPhase)
        assertTrue(member.stopLocalRequests().isEmpty())
        assertTrue(member.ledger.payloads<GroupHybridEffect.JoinRtc>().isEmpty())

        clock.now = requestAt + 5_000L
        member.orchestrator.dispatch(GroupSessionEvent.Tick)
        assertEquals(1, member.switchRequests().size)
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, member.orchestrator.currentMediaPhase)
        assertTrue(member.stopLocalRequests().isEmpty())
        assertTrue(member.ledger.payloads<GroupHybridEffect.JoinRtc>().isEmpty())

        clock.now = requestAt + 6_500L
        applyCloudSnapshot(member, revision = 2L, epoch = 2L)
        assertEquals(1, member.stopLocalRequests().size)
        assertTrue(member.ledger.payloads<GroupHybridEffect.JoinRtc>().isEmpty())
        assertEquals(HybridMediaPhase.DRAINING_LOCAL, member.orchestrator.currentMediaPhase)
        assertTrue(member.orchestrator.snapshot.transportSwitching)

        clock.now = requestAt + 7_500L
        member.orchestrator.dispatch(GroupSessionEvent.Tick)
        clock.now = requestAt + 8_500L
        member.orchestrator.dispatch(GroupSessionEvent.Tick)
        applyCloudSnapshot(member, revision = 2L, epoch = 2L)
        assertEquals(1, member.stopLocalRequests().size)
        assertTrue(member.ledger.payloads<GroupHybridEffect.JoinRtc>().isEmpty())
        assertEquals(HybridMediaPhase.DRAINING_LOCAL, member.orchestrator.currentMediaPhase)

        clock.now = requestAt + 9_500L
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalTransportDisposed(1L))
        val joins = member.ledger.payloads<GroupHybridEffect.JoinRtc>()
        assertEquals(1, joins.size)
        assertEquals("mcr-r10_e2_pub", joins.single().token.rtcRoomId)
        assertEquals(HybridMediaPhase.CLOUD_ACTIVE, member.orchestrator.currentMediaPhase)
        assertEquals(requestAt + 6_500L, member.stopLocalRequests().single().atMs)
        assertEquals(requestAt + 9_500L, member.ledger.typed<GroupHybridEffect.JoinRtc>().single().atMs)

        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalTransportDisposed(1L))
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalTransportDisposed(2L))
        applyCloudSnapshot(member, revision = 2L, epoch = 2L)
        clock.now += 1_000L
        member.orchestrator.dispatch(GroupSessionEvent.Tick)
        assertEquals(1, member.ledger.payloads<GroupHybridEffect.JoinRtc>().size)
        assertEquals(HybridMediaPhase.CLOUD_ACTIVE, member.orchestrator.currentMediaPhase)
    }

    @Test
    fun localDisposeFailureKeepsBarrierBlockedAgainstLateSuccessAndStaleCallbacks() {
        val base = 5_200_000L
        val clock = VirtualClock(base)
        val members = listOf(hostMember(), peerMember(1))
        val member = startMember(clock, members)
        val t0 = base + 10_000L + 333L
        clock.now = t0
        member.clearEffects()
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, member.requireChannel()))

        var at = nextGridAfter(t0)
        var guard = 0
        while (member.switchRequests().isEmpty() && guard++ < 10) {
            tickAt(clock, at, member)
            at += 1_000L
        }
        val requestAt = member.switchRequests().single().atMs
        clock.now = requestAt + 5_000L
        applyCloudSnapshot(member, revision = 2L, epoch = 2L)
        assertEquals(HybridMediaPhase.DRAINING_LOCAL, member.orchestrator.currentMediaPhase)
        assertEquals(1, member.stopLocalRequests().size)
        assertTrue(member.ledger.payloads<GroupHybridEffect.JoinRtc>().isEmpty())

        member.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.LocalMediaDisposeFailed(1L, "本地语音资源释放失败")
        )
        assertEquals(HybridMediaPhase.BARRIER_FAILED, member.orchestrator.currentMediaPhase)
        assertEquals(GroupPhase.IDLE, member.orchestrator.snapshot.phase)
        assertEquals(GroupTerminalReason.FAILED, member.orchestrator.snapshot.terminalReason)
        assertTrue(member.ledger.payloads<GroupHybridEffect.JoinRtc>().isEmpty())
        assertTrue(member.ledger.payloads<GroupHybridEffect.Stop>().isNotEmpty())

        clock.now = requestAt + 9_000L
        val token = CloudRtcToken("app-r10", "mcr-r10_e2_pub", peerOneId, "001late", clock.now + 600_000L)
        val cloud = hybridSnapshot(
            revision = 2L,
            transport = GroupTransport.CLOUD,
            epoch = 2L,
            members = members,
            localCode = null,
            includePreset = false,
            rtcRoomId = "mcr-r10_e2_pub",
            cooldownUntilMs = clock.now + 15_000L
        )
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalTransportDisposed(1L))
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.SnapshotApplied(member.operation, cloud, token))
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.Rtc(GroupRtcEvent.Joined, 1L))
        member.orchestrator.dispatch(GroupSessionEvent.Tick)
        assertTrue(member.ledger.payloads<GroupHybridEffect.JoinRtc>().isEmpty())
        assertEquals(HybridMediaPhase.BARRIER_FAILED, member.orchestrator.currentMediaPhase)
        assertEquals(GroupPhase.IDLE, member.orchestrator.snapshot.phase)
    }

    @Test
    fun switchFailureSuppressesImmediateDuplicateAndAllowsOneRetry() {
        val base = 5_400_000L
        val clock = VirtualClock(base)
        val members = listOf(hostMember(), peerMember(1))
        val member = startMember(clock, members)
        val t0 = base + 10_000L + 999L
        clock.now = t0
        member.clearEffects()
        member.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalChannelClosed(1L, member.requireChannel()))

        var at = nextGridAfter(t0)
        var guard = 0
        while (member.switchRequests().isEmpty() && guard++ < 10) {
            tickAt(clock, at, member)
            at += 1_000L
        }
        assertEquals(1, member.switchRequests().size)

        clock.now = at
        member.orchestrator.dispatch(GroupSessionEvent.Tick)
        assertEquals("in-flight request must not duplicate", 1, member.switchRequests().size)

        member.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.ActionFailed(
                member.operation,
                "switch_transport",
                GroupCloudException(0, "NETWORK_ERROR", "临时失败")
            )
        )
        assertEquals("failure must not retrigger inside the same dispatch", 1, member.switchRequests().size)

        clock.now = at + 1_000L
        member.orchestrator.dispatch(GroupSessionEvent.Tick)
        assertEquals(2, member.switchRequests().size)
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, member.orchestrator.currentMediaPhase)
        assertTrue(member.stopLocalRequests().isEmpty())

        clock.now += 1_000L
        member.orchestrator.dispatch(GroupSessionEvent.Tick)
        assertEquals("retried request must also dedupe", 2, member.switchRequests().size)

        member.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.ActionFailed(
                member.operation,
                "switch_transport",
                GroupCloudException(409, "TRANSPORT_CONFLICT", "并发冲突")
            )
        )
        assertEquals(2, member.switchRequests().size)
        clock.now += 1_000L
        member.orchestrator.dispatch(GroupSessionEvent.Tick)
        assertEquals(3, member.switchRequests().size)
    }

    private data class TimedEffect(val atMs: Long, val effect: GroupHybridEffect)

    private class VirtualClock(var now: Long)

    private class EffectLedger {
        val records = mutableListOf<TimedEffect>()

        fun add(clock: VirtualClock, effect: GroupHybridEffect) {
            records += TimedEffect(clock.now, effect)
        }

        fun clear() {
            records.clear()
        }
    }

    private data class SessionFixture(
        val clock: VirtualClock,
        val endpoint: GroupAuthEndpoint,
        val ledger: EffectLedger,
        val orchestrator: GroupHybridSessionOrchestrator,
        val operation: UUID,
        val attempt: UUID,
        val channel: UUID?,
        val members: List<GroupMember>
    ) {
        fun clearEffects() = ledger.clear()

        fun requireChannel(): UUID = requireNotNull(channel)
    }

    private inline fun <reified T : GroupHybridEffect> EffectLedger.payloads(): List<T> =
        records.mapNotNull { it.effect as? T }

    private inline fun <reified T : GroupHybridEffect> EffectLedger.typed(): List<TimedEffect> =
        records.filter { it.effect is T }

    private fun SessionFixture.switchRequests(): List<TimedEffect> =
        ledger.typed<GroupHybridEffect.SwitchTransport>()

    private fun SessionFixture.stopLocalRequests(): List<TimedEffect> =
        ledger.typed<GroupHybridEffect.StopLocalTransportAndMedia>()

    private fun nextGridAfter(atMs: Long): Long = (atMs / 1_000L + 1L) * 1_000L

    private fun tickAt(clock: VirtualClock, atMs: Long, vararg sessions: SessionFixture) {
        clock.now = atMs
        sessions.forEach { it.orchestrator.dispatch(GroupSessionEvent.Tick) }
    }

    private fun newOrchestrator(
        clock: VirtualClock,
        endpoint: GroupAuthEndpoint,
        nickname: String,
        ledger: EffectLedger,
        supportsPreset: Boolean = true
    ): GroupHybridSessionOrchestrator = GroupHybridSessionOrchestrator(
        endpoint = endpoint,
        nickname = nickname,
        nowMs = { clock.now },
        assertWriter = {},
        effects = { ledger.add(clock, it) },
        diagnostics = GroupDiagnostics {},
        supportsFastP2p = { supportsPreset }
    )

    private fun startHost(
        clock: VirtualClock,
        members: List<GroupMember>,
        supportsPreset: Boolean = true
    ): SessionFixture {
        val ledger = EffectLedger()
        val endpoint = GroupAuthEndpoint(hostId, hostRun)
        val orchestrator = newOrchestrator(clock, endpoint, "队长", ledger, supportsPreset)
        orchestrator.dispatchInternal(GroupHybridInternalEvent.Start(GroupCloudStartRequest.Create("https://cloud.test", false, GroupMode.HYBRID)))
        val operation = ledger.payloads<GroupHybridEffect.CreateHybridRoom>().single().operation
        ledger.clear()
        val initial = hybridSnapshot(
            revision = 1L,
            transport = GroupTransport.LOCAL,
            epoch = 1L,
            members = members,
            localCode = "123456",
            includePreset = supportsPreset,
            cooldownUntilMs = 0L
        )
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.Created(
                operation,
                CloudAdmittedSession(
                    roomId = roomId,
                    sessionToken = "sess-host",
                    tokenExpiresAtMs = clock.now + 3_600_000L,
                    latestSeq = 1L,
                    snapshot = initial,
                    rtc = null
                )
            )
        )
        val attempt = ledger.payloads<GroupHybridEffect.StartLocalHostDirect>().singleOrNull()?.attempt
            ?: ledger.payloads<GroupHybridEffect.StartLocalHost>().single().attempt
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.LocalHostReady(1L, attempt, "192.168.49.1", 2437)
        )
        ledger.clear()
        return SessionFixture(clock, endpoint, ledger, orchestrator, operation, attempt, null, members)
    }

    private fun attachPeer(
        host: SessionFixture,
        member: GroupMember,
        channel: UUID = UUID.randomUUID()
    ): UUID {
        val context = GroupAuthContext(
            room = GroupRoomKey(roomId, hostRun),
            host = GroupAuthEndpoint(hostId, hostRun),
            client = GroupAuthEndpoint(member.lease.deviceId, member.lease.runtimeId),
            handshakeId = UUID.randomUUID().toString()
        )
        host.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalAuthenticated(1L, channel, context))
        host.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalControl(1L, channel, GroupControl.Join("队员")))
        return channel
    }

    private fun startMember(
        clock: VirtualClock,
        members: List<GroupMember>,
        forcedChannel: UUID = UUID.randomUUID()
    ): SessionFixture {
        val ledger = EffectLedger()
        val endpoint = GroupAuthEndpoint(peerOneId, peerOneRun)
        val orchestrator = newOrchestrator(clock, endpoint, "队员", ledger)
        return enterMemberSession(
            clock = clock,
            endpoint = endpoint,
            ledger = ledger,
            orchestrator = orchestrator,
            members = members,
            channel = forcedChannel,
            epoch = 1L,
            revision = 1L,
            localCode = "123456",
            sessionToken = "sess-peer",
            p2pSsid = "DIRECT-r1-host01",
            p2pPassphrase = "PassphraseR10",
            revisionSeq = 1L,
            tokenExpiresAtMs = clock.now + 3_600_000L
        )
    }

    private fun enterMemberSession(
        clock: VirtualClock,
        endpoint: GroupAuthEndpoint,
        ledger: EffectLedger,
        orchestrator: GroupHybridSessionOrchestrator,
        members: List<GroupMember>,
        channel: UUID,
        epoch: Long,
        revision: Long,
        localCode: String,
        sessionToken: String,
        p2pSsid: String,
        p2pPassphrase: String,
        revisionSeq: Long,
        tokenExpiresAtMs: Long
    ): SessionFixture {
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.Start(
                GroupCloudStartRequest.Join(
                    "https://cloud.test",
                    GroupCloudInviteCode("123456"),
                    GroupMode.HYBRID
                )
            )
        )
        val operation = ledger.payloads<GroupHybridEffect.SubmitJoin>().single().operation
        ledger.clear()
        val initial = hybridSnapshot(
            revision = revision,
            transport = GroupTransport.LOCAL,
            epoch = epoch,
            members = members,
            localCode = localCode,
            includePreset = true,
            p2pSsid = p2pSsid,
            p2pPassphrase = p2pPassphrase,
            cooldownUntilMs = 0L
        )
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.JoinSubmitted(
                operation,
                CloudJoinSubmission.Admitted(
                    CloudAdmittedSession(
                        roomId = roomId,
                        sessionToken = sessionToken,
                        tokenExpiresAtMs = tokenExpiresAtMs,
                        latestSeq = revisionSeq,
                        snapshot = initial,
                        rtc = null
                    )
                )
            )
        )
        val join = ledger.payloads<GroupHybridEffect.JoinLocalDirect>().single()
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.LocalNetworkReady(epoch, join.attempt, "192.168.49.1")
        )
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.LocalAuthenticated(epoch, channel, memberContext(endpoint))
        )
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.LocalControl(epoch, channel, GroupControl.Roster(memberRoster(epoch, members)))
        )
        ledger.clear()
        return SessionFixture(clock, endpoint, ledger, orchestrator, operation, join.attempt, channel, members)
    }

    private fun applyCloudSnapshot(
        fixture: SessionFixture,
        revision: Long,
        epoch: Long
    ): CloudRtcToken {
        val rtcRoomId = "mcr-r10_e${epoch}_pub"
        val cloud = hybridSnapshot(
            revision = revision,
            transport = GroupTransport.CLOUD,
            epoch = epoch,
            reason = "LOCAL_LINK_LOST",
            members = fixture.members,
            localCode = null,
            includePreset = false,
            rtcRoomId = rtcRoomId,
            cooldownUntilMs = fixture.clock.now + 15_000L
        )
        val token = CloudRtcToken(
            appId = "app-r10",
            rtcRoomId = rtcRoomId,
            rtcUserId = fixture.endpoint.deviceId,
            rtcToken = "001token-$rtcRoomId",
            expiresAtMs = fixture.clock.now + 600_000L
        )
        fixture.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.SnapshotApplied(fixture.operation, cloud, token)
        )
        return token
    }

    private fun hostMember(supportsFast: Boolean = true): GroupMember =
        GroupMember(
            lease = GroupMemberLease(hostId, hostRun, 1L, 1L),
            status = GroupMemberStatus.ADMITTED,
            role = GroupRole.OWNER,
            supportsFastP2p = supportsFast
        )

    private fun peerMember(index: Int, supportsFast: Boolean = true): GroupMember {
        val (deviceId, runtimeId, incarnation) = when (index) {
            1 -> Triple(peerOneId, peerOneRun, 2L)
            2 -> Triple(peerTwoId, peerTwoRun, 3L)
            3 -> Triple(peerThreeId, peerThreeRun, 4L)
            else -> error("unsupported peer index $index")
        }
        return GroupMember(
            lease = GroupMemberLease(deviceId, runtimeId, incarnation, 1L),
            status = GroupMemberStatus.ADMITTED,
            role = GroupRole.MEMBER,
            supportsFastP2p = supportsFast
        )
    }

    private fun memberContext(endpoint: GroupAuthEndpoint): GroupAuthContext =
        GroupAuthContext(
            room = GroupRoomKey(roomId, hostRun),
            host = GroupAuthEndpoint(hostId, hostRun),
            client = endpoint,
            handshakeId = UUID.randomUUID().toString()
        )

    private fun memberRoster(epoch: Long, members: List<GroupMember>): GroupRoster =
        GroupRoster(
            key = GroupRoomKey(roomId, hostRun),
            hostId = hostId,
            publication = epoch,
            ended = false,
            members = members,
            links = emptyList(),
            names = members.associate { it.lease.deviceId to if (it.lease.deviceId == hostId) "队长" else "队员" },
            riderIncludesFormation = true
        )

    private fun hybridSnapshot(
        revision: Long,
        transport: GroupTransport,
        epoch: Long,
        members: List<GroupMember>,
        reason: String = if (transport == GroupTransport.LOCAL) "INITIAL_LOCAL" else "LOCAL_LINK_LOST",
        localCode: String? = if (transport == GroupTransport.LOCAL) "123456" else null,
        includePreset: Boolean = transport == GroupTransport.LOCAL,
        p2pSsid: String? = if (includePreset) "DIRECT-r1-host01" else null,
        p2pPassphrase: String? = if (includePreset) "PassphraseR10" else null,
        rtcRoomId: String? = if (transport == GroupTransport.CLOUD) "mcr-r10_e${epoch}_pub" else null,
        cooldownUntilMs: Long = 0L
    ): GroupCloudSnapshotPayload {
        val local = transport == GroupTransport.LOCAL
        val transportPayload = GroupHybridTransportPayload(
            active = transport,
            epoch = epoch,
            reason = reason,
            localHostDeviceId = hostId,
            localRoomInstanceId = roomId,
            localCode = localCode,
            changedAtMs = 1_000L,
            cooldownUntilMs = cooldownUntilMs,
            localP2pSsid = p2pSsid,
            localP2pPassphrase = p2pPassphrase,
            localHostAddress = if (local) "192.168.49.1" else null,
            localFrequencyMhz = if (local && includePreset) 2437 else null
        )
        val view = GroupCloudRoomView(
            key = GroupRoomKey(roomId, roomEpoch),
            revision = revision,
            ownerId = hostId,
            ended = false,
            members = members,
            maxMembers = 4,
            mode = GroupMode.HYBRID,
            hostDeviceId = if (local) hostId else null,
            riderIncludesFormation = true,
            privateInvites = emptyList()
        )
        return GroupCloudSnapshotPayload(
            view = view,
            names = members.associate {
                it.lease.deviceId to when (it.lease.deviceId) {
                    hostId -> "队长"
                    peerOneId -> "头车"
                    peerTwoId -> "中车"
                    else -> "尾车"
                }
            },
            inviteCode = "123456",
            inviteExpiresAtMs = 999_999L,
            requireApproval = false,
            pendingRequests = emptyList(),
            removedIds = emptySet(),
            endedReason = null,
            rtcRoomId = rtcRoomId,
            hybridTransport = transportPayload
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GroupHybridFallbackMediaBarrierTest {
    private val hostId = UUID.fromString("55555555-5555-4555-8555-555555555551").toString()
    private val hostRun = UUID.fromString("55555555-5555-4555-8555-555555555552").toString()
    private val peerId = UUID.fromString("66666666-6666-4666-8666-666666666661").toString()
    private val peerRun = UUID.fromString("66666666-6666-4666-8666-666666666662").toString()
    private val roomId = UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc").toString()
    private val roomEpoch = UUID.fromString("dddddddd-dddd-4ddd-8ddd-dddddddddddd").toString()
    private lateinit var app: Context

    @Before
    fun setUp() {
        resetOwnership()
        app = RuntimeEnvironment.getApplication()
    }

    @After
    fun tearDown() {
        resetOwnership()
    }

    @Test
    fun delayedSnapshotAndDeferredLocalReleaseStartRtcOnlyOnceAfterFullQuiescence() {
        val now = System.currentTimeMillis()
        val harness = newHarness(now, AudioDisposalMode.DEFERRED_SUCCESS)
        establishLocalMedia(harness)
        harness.events.clear()

        harness.latestLocalDispatch!!.invoke(GroupSessionEvent.NetworkLost(harness.localHostAttempt!!))
        assertTrue(harness.api.switchEntered.await(3, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, harness.runtime.writer.currentMediaPhase)
        assertEquals(1, harness.activeLocalAudio.get())
        assertEquals(0, harness.activeCloudRtc.get())
        assertEquals(0, harness.localAudioCloseCalls)
        assertEquals(0, harness.networkStopCalls)
        assertEquals(0, harness.rtcJoinCalls)
        assertFalse(harness.runtime.snapshot.transportSwitching)
        assertEquals(GroupTransport.LOCAL, harness.runtime.snapshot.activeTransport)

        harness.api.allowSwitchReturn.countDown()
        awaitMain {
            harness.pendingAudioDispose != null && harness.pendingNetworkDone != null
        }
        assertEquals(HybridMediaPhase.DRAINING_LOCAL, harness.runtime.writer.currentMediaPhase)
        assertEquals(1, harness.activeLocalAudio.get())
        assertEquals(0, harness.activeCloudRtc.get())
        assertEquals(0, harness.rtcJoinCalls)
        assertTrue(harness.runtime.snapshot.transportSwitching)
        assertEquals(listOf("audio.close", "network.stop"), harness.events)

        harness.pendingNetworkDone!!.invoke()
        shadowOf(Looper.getMainLooper()).idle()
        harness.dispatch(GroupSessionEvent.Tick)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("network release alone must not start RTC", 0, harness.rtcJoinCalls)
        assertEquals("unreleased local audio must not start RTC", 0, harness.activeCloudRtc.get())
        assertEquals(1, harness.activeLocalAudio.get())
        assertEquals(HybridMediaPhase.DRAINING_LOCAL, harness.runtime.writer.currentMediaPhase)

        harness.pendingAudioDispose!!.invoke()
        awaitMain { harness.rtcJoinCalls == 1 }
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0, harness.activeLocalAudio.get())
        assertEquals(1, harness.activeCloudRtc.get())
        assertEquals(1, harness.rtcJoinCalls)
        assertEquals(HybridMediaPhase.CLOUD_ACTIVE, harness.runtime.writer.currentMediaPhase)
        assertEquals(GroupTransport.CLOUD, harness.runtime.snapshot.activeTransport)
        assertEquals(1, harness.maxConcurrent)
        assertEquals(
            listOf("audio.close", "network.stop", "network.done", "audio.disposed", "rtc.join"),
            harness.events
        )
        assertTrue("RTC must not start before the local release barrier", harness.networkReleasedBeforeRtcJoin)

        harness.pendingAudioDispose!!.invoke()
        harness.runtime.writer.dispatchInternal(GroupHybridInternalEvent.LocalTransportDisposed(1L))
        harness.runtime.writer.dispatchInternal(
            GroupHybridInternalEvent.SnapshotApplied(
                harness.runtime.snapshot.operation!!,
                harness.cloudSnapshot,
                harness.rtcToken
            )
        )
        harness.dispatch(GroupSessionEvent.Tick)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("duplicate release/snapshot callbacks must not start RTC twice", 1, harness.rtcJoinCalls)
        assertEquals(1, harness.activeCloudRtc.get())
        assertEquals(1, harness.maxConcurrent)

        harness.runtime.close()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(harness.released)
        assertFalse(GroupRuntimeOwnership.hasOwner())
    }

    @Test
    fun localMediaReleaseFailuresKeepBarrierClosedAndNeverStartRtc() {
        listOf(AudioDisposalMode.ASYNC_FAILURE, AudioDisposalMode.SYNC_FAILURE).forEach { mode ->
            resetOwnership()
            val now = System.currentTimeMillis()
            val harness = newHarness(now, mode)
            establishLocalMedia(harness)
            harness.events.clear()

            harness.runtime.writer.dispatchInternal(
                GroupHybridInternalEvent.SnapshotApplied(
                    harness.runtime.snapshot.operation!!,
                    harness.cloudSnapshot,
                    harness.rtcToken
                )
            )
            shadowOf(Looper.getMainLooper()).idle()

            if (mode == AudioDisposalMode.ASYNC_FAILURE) {
                assertEquals(HybridMediaPhase.DRAINING_LOCAL, harness.runtime.writer.currentMediaPhase)
                assertEquals(0, harness.rtcJoinCalls)
                harness.pendingAudioDispose!!.invoke()
            }

            awaitMain {
                harness.runtime.writer.currentMediaPhase == HybridMediaPhase.BARRIER_FAILED &&
                    harness.runtime.snapshot.phase == GroupPhase.IDLE
            }
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("mode=$mode must fail closed", 0, harness.rtcJoinCalls)
            assertEquals(0, harness.activeCloudRtc.get())
            assertEquals(HybridMediaPhase.BARRIER_FAILED, harness.runtime.writer.currentMediaPhase)
            assertEquals(GroupPhase.IDLE, harness.runtime.snapshot.phase)
            assertEquals(GroupTerminalReason.FAILED, harness.runtime.snapshot.terminalReason)
            assertTrue("mode=$mode must stop local network", harness.networkStopCalls >= 1)
            assertTrue("mode=$mode must complete service release", harness.released)
            assertTrue("mode=$mode must retain runtime ownership lock", GroupRuntimeOwnership.hasOwner())

            harness.runtime.writer.dispatchInternal(GroupHybridInternalEvent.LocalTransportDisposed(1L))
            harness.runtime.writer.dispatchInternal(GroupHybridInternalEvent.Rtc(GroupRtcEvent.Joined, 1L))
            harness.dispatch(GroupSessionEvent.Tick)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("late callbacks must not bypass a failed barrier", 0, harness.rtcJoinCalls)
            assertEquals(0, harness.activeCloudRtc.get())
            assertEquals(HybridMediaPhase.BARRIER_FAILED, harness.runtime.writer.currentMediaPhase)
        }
    }

    private enum class AudioDisposalMode {
        DEFERRED_SUCCESS,
        ASYNC_FAILURE,
        SYNC_FAILURE
    }

    private class RuntimeHarness(
        val runtime: GroupHybridRuntime,
        val api: RuntimeCloudApi,
        val localSnapshot: GroupCloudSnapshotPayload,
        val cloudSnapshot: GroupCloudSnapshotPayload,
        val rtcToken: CloudRtcToken,
        val events: MutableList<String>,
        val activeLocalAudio: AtomicInteger,
        val activeCloudRtc: AtomicInteger
    ) {
        var maxConcurrent: Int = 0
        var latestLocalDispatch: ((GroupSessionEvent) -> Unit)? = null
        var localHostAttempt: UUID? = null
        var pendingAudioDispose: (() -> Unit)? = null
        var pendingNetworkDone: (() -> Unit)? = null
        var localAudioCloseCalls: Int = 0
        var networkStopCalls: Int = 0
        var rtcJoinCalls: Int = 0
        var networkReleased: Boolean = false
        var networkReleasedBeforeRtcJoin: Boolean = false
        var released: Boolean = false

        fun dispatch(event: GroupSessionEvent) {
            runtime.dispatch(event)
        }

        fun checkNoDualAudio() {
            val local = activeLocalAudio.get()
            val cloud = activeCloudRtc.get()
            assertFalse("dual audio detected: local=$local cloud=$cloud", local > 0 && cloud > 0)
            maxConcurrent = maxOf(maxConcurrent, local + cloud)
        }
    }

    private class RuntimeCloudApi(
        private val localSnapshot: GroupCloudSnapshotPayload,
        private val cloudSnapshot: GroupCloudSnapshotPayload,
        private val rtcToken: CloudRtcToken,
        private val sessionExpiryMs: Long
    ) : GroupCloudApi {
        val switchEntered = CountDownLatch(1)
        val allowSwitchReturn = CountDownLatch(1)
        private val pollGate = CountDownLatch(1)
        @Volatile private var switched = false

        override fun createRoom(deviceId: String, runtimeId: String, nickname: String, requireApproval: Boolean) = error("unused")
        override fun createHybridRoom(deviceId: String, runtimeId: String, nickname: String, requireApproval: Boolean) =
            CloudAdmittedSession(roomId(), "tok-host", sessionExpiryMs, 1L, localSnapshot, null)

        override fun submitJoinRequest(inviteCode: GroupCloudInviteCode, deviceId: String, runtimeId: String, nickname: String) = error("unused")
        override fun pollJoinRequest(requestId: String, requestSecret: String, waitMs: Int) = error("unused")
        override fun cancelJoinRequest(requestId: String, requestSecret: String) = Unit
        override fun approveJoinRequest(token: String, roomId: String, requestId: String, expectedRevision: Long) = error("unused")
        override fun rejectJoinRequest(token: String, roomId: String, requestId: String, expectedRevision: Long) = error("unused")
        override fun rotateInvite(token: String, roomId: String, expectedRevision: Long) = error("unused")
        override fun setRequireApproval(token: String, roomId: String, requireApproval: Boolean, expectedRevision: Long) = error("unused")
        override fun transferOwner(token: String, roomId: String, targetDeviceId: String, alsoLeave: Boolean, expectedRevision: Long) = error("unused")
        override fun removeMember(token: String, roomId: String, targetDeviceId: String, expectedRevision: Long) = error("unused")
        override fun unblockMember(token: String, roomId: String, targetDeviceId: String, expectedRevision: Long) = error("unused")
        override fun leaveRoom(token: String, roomId: String) = true
        override fun endRoom(token: String, roomId: String, expectedRevision: Long) = Unit
        override fun resumeMember(token: String, roomId: String) = error("unused")
        override fun refreshRtcToken(token: String, roomId: String) = rtcToken
        override fun updateAudioAvailability(token: String, roomId: String, available: Boolean): GroupCloudSnapshotPayload =
            if (switched) cloudSnapshot else localSnapshot

        override fun pollEvents(token: String, roomId: String, afterSeq: Long, waitMs: Int): CloudEventBatch {
            try {
                pollGate.await(5, TimeUnit.MINUTES)
            } catch (_: InterruptedException) {
            }
            return CloudEventBatch(false, afterSeq, null, emptyList())
        }

        override fun ackEvents(token: String, roomId: String, sequence: Long) = Unit
        override fun reportLocalStatus(
            token: String,
            roomId: String,
            transportEpoch: Long,
            localReady: Boolean,
            localReachable: Boolean,
            localProbeActive: Boolean,
            localRssiDbm: Int?,
            localControlReady: Boolean,
            localHostAddress: String?,
            localFrequencyMhz: Int?,
            preconnectFailed: Boolean
        ): CloudLocalStatusResult = CloudLocalStatusResult(false, if (switched) cloudSnapshot else localSnapshot)

        override fun switchTransport(
            token: String,
            roomId: String,
            target: GroupTransport,
            reason: String,
            expectedRevision: Long?,
            expectedTransportEpoch: Long
        ): CloudTransportSwitchResult {
            switchEntered.countDown()
            try {
                allowSwitchReturn.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
            }
            switched = true
            return CloudTransportSwitchResult(true, cloudSnapshot, rtcToken)
        }

        override fun close() {
            pollGate.countDown()
        }

        private fun roomId(): String = localSnapshot.view.key.instanceId
    }

    private fun newHarness(now: Long, mode: AudioDisposalMode): RuntimeHarness {
        val members = listOf(hostMember(), peerMember())
        val localSnapshot = makeSnapshot(1L, GroupTransport.LOCAL, 1L, members, now)
        val cloudSnapshot = makeSnapshot(2L, GroupTransport.CLOUD, 2L, members, now, cooldownUntilMs = now + 15_000L)
        val token = CloudRtcToken(
            appId = "app-r10",
            rtcRoomId = cloudSnapshot.rtcRoomId!!,
            rtcUserId = hostId,
            rtcToken = "001token-runtime",
            expiresAtMs = now + 600_000L
        )
        val events = mutableListOf<String>()
        val activeLocalAudio = AtomicInteger(0)
        val activeCloudRtc = AtomicInteger(0)
        val api = RuntimeCloudApi(localSnapshot, cloudSnapshot, token, now + 3_600_000L)
        lateinit var harness: RuntimeHarness

        val runtime = GroupHybridRuntime(
            context = app,
            endpoint = GroupAuthEndpoint(hostId, hostRun),
            nickname = "队长",
            request = GroupCloudStartRequest.Create("https://cloud.test", false, GroupMode.HYBRID),
            initialRoute = AudioRouteSelection.EARPIECE,
            initialControls = AudioControlSettings(),
            onSnapshot = {},
            onAudioLabel = {},
            onReleased = { harness.released = true },
            pollApiFactory = { api },
            actionApiFactory = { api },
            localNetworkFactory = { _, dispatch ->
                harness.latestLocalDispatch = dispatch
                object : GroupNetworkEffects {
                    override fun search(effect: GroupSessionEffect.Search) = Unit
                    override fun host(attempt: UUID, descriptor: GroupDescriptor, code: GroupJoinCode) {
                        harness.localHostAttempt = attempt
                    }
                    override fun join(effect: GroupSessionEffect.JoinNetwork) = Unit
                    override fun connect(effect: GroupSessionEffect.ConnectControl) = Unit
                    override fun send(effect: GroupSessionEffect.Send) = Unit
                    override fun closeChannel(id: UUID) = Unit
                    override fun admit(id: UUID) = Unit
                    override fun stop(flush: Boolean, done: () -> Unit) {
                        harness.networkStopCalls += 1
                        harness.events += "network.stop"
                        if (mode == AudioDisposalMode.DEFERRED_SUCCESS) {
                            harness.pendingNetworkDone = {
                                harness.events += "network.done"
                                harness.networkReleased = true
                                done()
                            }
                        } else {
                            harness.events += "network.done"
                            harness.networkReleased = true
                            done()
                        }
                    }
                }
            },
            localAudioFactory = { _, _, lifetime ->
                activeLocalAudio.incrementAndGet()
                harness.events += "audio.create"
                harness.checkNoDualAudio()
                val releasedFlag = AtomicBoolean(false)
                object : GroupAudioEffects {
                    override fun open(lease: GroupMediaLease, offerer: Boolean) = harness.checkNoDualAudio()
                    override fun close(lease: GroupMediaLease) = Unit
                    override fun signal(lease: GroupMediaLease, message: GroupMessage) = Unit
                    override fun mute(value: Boolean) = Unit
                    override fun block(peer: String, value: Boolean) = Unit
                    override fun selectRoute(value: AudioRouteSelection) = Unit
                    override fun vox(value: Boolean) = Unit
                    override fun poll() = Unit
                    override fun close() {
                        harness.localAudioCloseCalls += 1
                        harness.events += "audio.close"
                        when (mode) {
                            AudioDisposalMode.DEFERRED_SUCCESS -> {
                                harness.pendingAudioDispose = {
                                    if (releasedFlag.compareAndSet(false, true)) {
                                        harness.events += "audio.disposed"
                                        activeLocalAudio.decrementAndGet()
                                        lifetime.disposed()
                                    }
                                }
                            }
                            AudioDisposalMode.ASYNC_FAILURE -> {
                                harness.pendingAudioDispose = {
                                    if (releasedFlag.compareAndSet(false, true)) {
                                        harness.events += "audio.disposeFailed"
                                        lifetime.disposeFailed(IllegalStateException("async local release failure"))
                                    }
                                }
                            }
                            AudioDisposalMode.SYNC_FAILURE -> throw IllegalStateException("sync local release failure")
                        }
                    }
                }
            },
            rtcMediaFactory = object : GroupRtcMediaFactory {
                override fun create(
                    context: Context,
                    onEvent: (GroupRtcEvent) -> Unit,
                    onRouteLabel: (String) -> Unit
                ): GroupRtcMedia = object : GroupRtcMedia {
                    override fun join(token: CloudRtcToken, startMuted: Boolean, route: AudioRouteSelection) {
                        assertEquals("local audio must be released before RTC", 0, activeLocalAudio.get())
                        harness.networkReleasedBeforeRtcJoin = harness.networkReleased
                        assertTrue("local network must be released before RTC", harness.networkReleased)
                        harness.events += "rtc.join"
                        harness.rtcJoinCalls += 1
                        activeCloudRtc.incrementAndGet()
                        harness.checkNoDualAudio()
                        onEvent(GroupRtcEvent.Joined)
                    }
                    override fun updateToken(token: CloudRtcToken) = true
                    override fun setLocalMuted(muted: Boolean) = Unit
                    override fun setAllowedRemoteUsers(userIds: Set<String>) = Unit
                    override fun selectRoute(route: AudioRouteSelection) = Unit
                    override fun close() {
                        activeCloudRtc.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
                    }
                }
            },
            proximityProbeFactory = object : GroupLocalProximityProbeFactory {
                override fun create(context: Context): GroupLocalProximityProbe =
                    object : GroupLocalProximityProbe {
                        override fun startBeacon(roomInstanceId: String, onStatus: (Boolean) -> Unit) = Unit
                        override fun startScan(roomInstanceId: String, targetWifiSsid: String?, onReport: (GroupProximityReport) -> Unit) = Unit
                        override fun close() = Unit
                    }
            },
            acquireKeepAlive = { Closeable {} }
        )
        harness = RuntimeHarness(
            runtime = runtime,
            api = api,
            localSnapshot = localSnapshot,
            cloudSnapshot = cloudSnapshot,
            rtcToken = token,
            events = events,
            activeLocalAudio = activeLocalAudio,
            activeCloudRtc = activeCloudRtc
        )
        return harness
    }

    private fun establishLocalMedia(harness: RuntimeHarness) {
        harness.runtime.start(null)
        val operation = harness.runtime.snapshot.operation!!
        harness.runtime.writer.dispatchInternal(
            GroupHybridInternalEvent.Created(
                operation,
                CloudAdmittedSession(
                    roomId = roomId,
                    sessionToken = "tok-host",
                    tokenExpiresAtMs = System.currentTimeMillis() + 3_600_000L,
                    latestSeq = 1L,
                    snapshot = harness.localSnapshot,
                    rtc = null
                )
            )
        )
        shadowOf(Looper.getMainLooper()).idle()
        val attempt = harness.localHostAttempt ?: error("local host did not start")
        val dispatch = harness.latestLocalDispatch ?: error("local network dispatch missing")
        dispatch(GroupSessionEvent.HostReady(attempt, "192.168.49.1", 2437))
        shadowOf(Looper.getMainLooper()).idle()

        val channel = UUID.randomUUID()
        val context = GroupAuthContext(
            room = GroupRoomKey(roomId, hostRun),
            host = GroupAuthEndpoint(hostId, hostRun),
            client = GroupAuthEndpoint(peerId, peerRun),
            handshakeId = UUID.randomUUID().toString()
        )
        dispatch(GroupSessionEvent.Authenticated(operation, channel, context, System.currentTimeMillis()))
        dispatch(GroupSessionEvent.Control(channel, GroupControl.Join("队员")))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, harness.runtime.writer.currentMediaPhase)
        assertEquals(1, harness.activeLocalAudio.get())
        assertEquals(0, harness.activeCloudRtc.get())
    }

    private fun makeSnapshot(
        revision: Long,
        transport: GroupTransport,
        epoch: Long,
        members: List<GroupMember>,
        now: Long,
        cooldownUntilMs: Long = 0L
    ): GroupCloudSnapshotPayload {
        val local = transport == GroupTransport.LOCAL
        val room = if (local) null else "mcr-r10_e${epoch}_pub"
        return GroupCloudSnapshotPayload(
            view = GroupCloudRoomView(
                key = GroupRoomKey(roomId, roomEpoch),
                revision = revision,
                ownerId = hostId,
                ended = false,
                members = members,
                maxMembers = 4,
                mode = GroupMode.HYBRID,
                hostDeviceId = if (local) hostId else null,
                riderIncludesFormation = true,
                privateInvites = emptyList()
            ),
            names = mapOf(hostId to "队长", peerId to "队员"),
            inviteCode = "123456",
            inviteExpiresAtMs = now + 600_000L,
            requireApproval = false,
            pendingRequests = emptyList(),
            removedIds = emptySet(),
            endedReason = null,
            rtcRoomId = room,
            hybridTransport = GroupHybridTransportPayload(
                active = transport,
                epoch = epoch,
                reason = if (local) "INITIAL_LOCAL" else "LOCAL_LINK_LOST",
                localHostDeviceId = hostId,
                localRoomInstanceId = roomId,
                localCode = if (local) "123456" else null,
                changedAtMs = now,
                cooldownUntilMs = cooldownUntilMs,
                localHostAddress = if (local) "192.168.49.1" else null
            )
        )
    }

    private fun hostMember(): GroupMember =
        GroupMember(
            lease = GroupMemberLease(hostId, hostRun, 1L, 1L),
            status = GroupMemberStatus.ADMITTED,
            role = GroupRole.OWNER
        )

    private fun peerMember(): GroupMember =
        GroupMember(
            lease = GroupMemberLease(peerId, peerRun, 2L, 1L),
            status = GroupMemberStatus.ADMITTED,
            role = GroupRole.MEMBER
        )

    private fun awaitMain(timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            if (System.nanoTime() >= deadline) {
                fail("timed out waiting for runtime condition")
            }
            Thread.sleep(10L)
        }
    }

    private fun resetOwnership() {
        val field = GroupRuntimeOwnership::class.java.getDeclaredField("owner").apply { isAccessible = true }
        field.set(GroupRuntimeOwnership, null)
    }
}
