package com.kuma.motointercom.group.hybrid

import com.kuma.motointercom.group.*
import com.kuma.motointercom.group.cloud.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class GroupHybridMediaRecoveryTest {
    private val hostId = UUID.fromString("11111111-1111-4111-8111-111111111111").toString()
    private val hostRun = UUID.fromString("11111111-1111-4111-8111-111111111112").toString()
    private val peerId = UUID.fromString("22222222-2222-4222-8222-222222222221").toString()
    private val peerRun = UUID.fromString("22222222-2222-4222-8222-222222222222").toString()
    private val roomId = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa").toString()
    private val roomEpoch = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb").toString()

    private class Clock(var now: Long = 100_000L)

    private data class Fixture(
        val clock: Clock,
        val effects: MutableList<GroupHybridEffect>,
        val orchestrator: GroupHybridSessionOrchestrator,
        val op: UUID,
        val members: List<GroupMember>,
        val snapshot: GroupCloudSnapshotPayload,
        val channel: UUID,
        val lease: GroupMediaLease
    )

    private fun hybridSnapshot(
        revision: Long,
        activeTransport: GroupTransport,
        epoch: Long,
        reason: String = "INITIAL_LOCAL",
        members: List<GroupMember>,
        localCode: String? = if (activeTransport == GroupTransport.LOCAL) "123456" else null,
        rtcRoomId: String? = if (activeTransport == GroupTransport.CLOUD) "mcr-r5_pub" else null,
        cooldownUntilMs: Long = 0L,
        localP2pSsid: String? = "DIRECT-mc-recovery",
        localP2pPassphrase: String? = "PassphraseRecovery1",
        localHostAddress: String? = "192.168.49.1",
        localFrequencyMhz: Int? = 2437
    ): GroupCloudSnapshotPayload {
        val transport = GroupHybridTransportPayload(
            active = activeTransport,
            epoch = epoch,
            reason = reason,
            localHostDeviceId = hostId,
            localRoomInstanceId = roomId,
            localCode = localCode,
            changedAtMs = 1_000L,
            cooldownUntilMs = cooldownUntilMs,
            localP2pSsid = localP2pSsid,
            localP2pPassphrase = localP2pPassphrase,
            localHostAddress = localHostAddress,
            localFrequencyMhz = localFrequencyMhz
        )
        val view = GroupCloudRoomView(
            key = GroupRoomKey(roomId, roomEpoch),
            revision = revision,
            ownerId = hostId,
            ended = false,
            members = members,
            maxMembers = 4,
            mode = GroupMode.HYBRID,
            hostDeviceId = if (activeTransport == GroupTransport.LOCAL) hostId else null,
            riderIncludesFormation = true
        )
        val names = members.associate {
            it.lease.deviceId to when (it.lease.deviceId) {
                hostId -> "队长"
                else -> "队员"
            }
        }
        return GroupCloudSnapshotPayload(
            view = view,
            names = names,
            inviteCode = "123456",
            inviteExpiresAtMs = 999_999L,
            requireApproval = false,
            pendingRequests = emptyList(),
            removedIds = emptySet(),
            endedReason = null,
            rtcRoomId = rtcRoomId,
            hybridTransport = transport
        )
    }

    private fun hostMember(): GroupMember =
        GroupMember(GroupMemberLease(hostId, hostRun, 1, 1), role = GroupRole.OWNER, supportsFastP2p = true)

    private fun peerMember(): GroupMember =
        GroupMember(GroupMemberLease(peerId, peerRun, 2, 1), supportsFastP2p = true)

    private fun peerAuthContext(): GroupAuthContext =
        GroupAuthContext(
            GroupRoomKey(roomId, hostRun),
            GroupAuthEndpoint(hostId, hostRun),
            GroupAuthEndpoint(peerId, peerRun),
            UUID.randomUUID().toString()
        )

    private fun rosterWithLink(generation: Long, members: List<GroupMember>): GroupRoster {
        val link = GroupLink(GroupLinkLease(GroupPair.of(hostId, peerId), 1L, 2L, generation))
        return GroupRoster(
            key = GroupRoomKey(roomId, hostRun),
            hostId = hostId,
            publication = generation,
            ended = false,
            members = members,
            links = listOf(link),
            names = members.associate { it.lease.deviceId to if (it.lease.deviceId == hostId) "队长" else "队员" }
        )
    }

    private fun establishHost(clock: Clock): Fixture {
        val effects = mutableListOf<GroupHybridEffect>()
        val members = listOf(hostMember(), peerMember())
        val snapshot = hybridSnapshot(1L, GroupTransport.LOCAL, 1L, members = members)
        val orchestrator = GroupHybridSessionOrchestrator(
            endpoint = GroupAuthEndpoint(hostId, hostRun),
            nickname = "队长",
            nowMs = { clock.now },
            assertWriter = {},
            effects = { effects += it },
            diagnostics = GroupDiagnostics {},
            supportsFastP2p = { true }
        )
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.Start(GroupCloudStartRequest.Create("https://cloud.test", false, GroupMode.HYBRID))
        )
        val op = effects.filterIsInstance<GroupHybridEffect.CreateHybridRoom>().single().operation
        effects.clear()
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.Created(
                op,
                CloudAdmittedSession(roomId, "sess-host", clock.now + 3_600_000L, 1L, snapshot, null)
            )
        )
        val attempt = effects.filterIsInstance<GroupHybridEffect.StartLocalHostDirect>().single().attempt
        effects.clear()
        orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalHostReady(1L, attempt))
        val channel = UUID.randomUUID()
        orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalAuthenticated(1L, channel, peerAuthContext()))
        orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalControl(1L, channel, GroupControl.Join("队员")))
        val lease = effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        effects.clear()
        return Fixture(clock, effects, orchestrator, op, members, snapshot, channel, lease)
    }

    private fun establishMember(clock: Clock): Fixture {
        val effects = mutableListOf<GroupHybridEffect>()
        val members = listOf(hostMember(), peerMember())
        val snapshot = hybridSnapshot(1L, GroupTransport.LOCAL, 1L, members = members)
        val orchestrator = GroupHybridSessionOrchestrator(
            endpoint = GroupAuthEndpoint(peerId, peerRun),
            nickname = "队员",
            nowMs = { clock.now },
            assertWriter = {},
            effects = { effects += it },
            diagnostics = GroupDiagnostics {},
            supportsFastP2p = { true }
        )
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.Start(
                GroupCloudStartRequest.Join("https://cloud.test", GroupCloudInviteCode("123456"), GroupMode.HYBRID)
            )
        )
        val op = effects.filterIsInstance<GroupHybridEffect.SubmitJoin>().single().operation
        effects.clear()
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.JoinSubmitted(
                op,
                CloudJoinSubmission.Admitted(
                    CloudAdmittedSession(roomId, "sess-peer", clock.now + 3_600_000L, 1L, snapshot, null)
                )
            )
        )
        effects.clear()
        val channel = UUID.randomUUID()
        orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalAuthenticated(1L, channel, peerAuthContext()))
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.LocalControl(1L, channel, GroupControl.Roster(rosterWithLink(1L, members)))
        )
        val lease = effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        effects.clear()
        return Fixture(clock, effects, orchestrator, op, members, snapshot, channel, lease)
    }

    private fun Fixture.fail(lease: GroupMediaLease, epoch: Long = 1L) {
        orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalMediaFailed(epoch, lease))
    }

    private fun Fixture.applyMemberRoster(generation: Long) {
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.LocalControl(1L, channel, GroupControl.Roster(rosterWithLink(generation, members)))
        )
    }

    private fun Fixture.pollOffline() {
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.PollFailed(op, GroupCloudException(0, "NETWORK_ERROR", "无公网"))
        )
        assertTrue(orchestrator.snapshot.cloudOffline)
    }

    private fun Fixture.pollRecovered(latestSeq: Long = 1L) {
        orchestrator.dispatchInternal(
            GroupHybridInternalEvent.BatchReceived(
                op,
                CloudEventBatch(resync = false, latestSeq = latestSeq, snapshot = null, events = emptyList())
            )
        )
        assertFalse(orchestrator.snapshot.cloudOffline)
    }

    private fun Fixture.sendRestartLink(link: GroupLinkLease, sequence: Long) {
        val frame = GroupFrame(
            GroupRoomKey(roomId, hostRun),
            members[1].lease,
            members[0].lease,
            sequence,
            GroupMessage.RestartLink(link)
        )
        orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalControl(1L, channel, GroupControl.Signal(frame)))
    }

    private fun List<GroupHybridEffect>.restartLinkSignals(): List<GroupControl.Signal> =
        filterIsInstance<GroupHybridEffect.SendLocal>()
            .map { it.build(1L) }
            .filterIsInstance<GroupControl.Signal>()
            .filter { it.frame.message is GroupMessage.RestartLink }

    private fun List<GroupHybridEffect>.switches(): List<GroupHybridEffect.SwitchTransport> =
        filterIsInstance<GroupHybridEffect.SwitchTransport>()

    @Test
    fun hostThirdCurrentLeaseFailureEscalatesOnceToCloudWithoutDrainingLocalMedia() {
        val clock = Clock(100_000L)
        val fixture = establishHost(clock)
        val firstLease = fixture.lease

        fixture.effects.clear()
        fixture.fail(firstLease)
        val secondLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        assertNotEquals(firstLease.link, secondLease.link)
        assertTrue("first failure must restart in place", fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        clock.now += 2_000L
        fixture.effects.clear()
        fixture.fail(secondLease)
        val thirdLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        assertNotEquals(secondLease.link, thirdLease.link)
        assertTrue("second failure must restart in place", fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        clock.now += 1_000L
        fixture.effects.clear()
        fixture.fail(thirdLease)
        assertTrue("exhausted budget must not restart in place", fixture.effects.none {
            it is GroupHybridEffect.OpenLocalMedia || it is GroupHybridEffect.CloseLocalMedia
        })
        assertTrue("requesting fallback must not preemptively drain healthy local media", fixture.effects.none {
            it is GroupHybridEffect.StopLocalTransportAndMedia
        })
        val switch = fixture.effects.switches().single()
        assertEquals(GroupTransport.CLOUD, switch.target)
        assertEquals("LOCAL_LINK_LOST", switch.reason)
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, fixture.orchestrator.currentMediaPhase)
        assertFalse(fixture.orchestrator.snapshot.cloudOffline)

        fixture.effects.clear()
        fixture.fail(thirdLease)
        fixture.orchestrator.dispatch(GroupSessionEvent.Tick)
        assertTrue("same-epoch in-flight escalation must be deduped", fixture.effects.none {
            it is GroupHybridEffect.SwitchTransport || it is GroupHybridEffect.OpenLocalMedia
        })

        val cloudSnapshot = hybridSnapshot(
            revision = 2L,
            activeTransport = GroupTransport.CLOUD,
            epoch = 2L,
            reason = "LOCAL_LINK_LOST",
            members = fixture.members,
            cooldownUntilMs = clock.now + 15_000L
        )
        fixture.effects.clear()
        fixture.orchestrator.dispatchInternal(GroupHybridInternalEvent.SnapshotApplied(fixture.op, cloudSnapshot, null))
        assertTrue(fixture.effects.any { it is GroupHybridEffect.StopLocalTransportAndMedia && it.epoch == 1L })
        assertEquals(HybridMediaPhase.DRAINING_LOCAL, fixture.orchestrator.currentMediaPhase)
    }

    @Test
    fun hostCloudOfflineHoldsExhaustionThenEscalatesOnceAfterPollRecovers() {
        val clock = Clock(110_000L)
        val fixture = establishHost(clock)
        fixture.effects.clear()
        fixture.pollOffline()

        fixture.effects.clear()
        fixture.fail(fixture.lease)
        val secondLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        assertTrue("offline still permits the first local restart", fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        fixture.effects.clear()
        fixture.fail(secondLease)
        val thirdLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        assertTrue("offline still permits the second local restart", fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        fixture.effects.clear()
        fixture.fail(thirdLease)
        assertTrue("offline must not switch to cloud", fixture.effects.none {
            it is GroupHybridEffect.SwitchTransport || it is GroupHybridEffect.OpenLocalMedia
        })
        assertTrue("offline exhaustion must not drain local media", fixture.effects.none {
            it is GroupHybridEffect.StopLocalTransportAndMedia
        })
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, fixture.orchestrator.currentMediaPhase)

        fixture.effects.clear()
        fixture.fail(thirdLease)
        fixture.orchestrator.dispatch(GroupSessionEvent.Tick)
        assertTrue("offline exhaustion must not loop restarts or switch", fixture.effects.none {
            it is GroupHybridEffect.SwitchTransport || it is GroupHybridEffect.OpenLocalMedia
        })
        assertTrue(fixture.orchestrator.snapshot.cloudOffline)

        fixture.effects.clear()
        fixture.pollRecovered()
        val switch = fixture.effects.switches().single()
        assertEquals(GroupTransport.CLOUD, switch.target)
        assertEquals("LOCAL_LINK_LOST", switch.reason)
        assertTrue(fixture.effects.none { it is GroupHybridEffect.StopLocalTransportAndMedia })
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, fixture.orchestrator.currentMediaPhase)

        fixture.effects.clear()
        fixture.pollRecovered(latestSeq = 2L)
        fixture.orchestrator.dispatch(GroupSessionEvent.Tick)
        fixture.fail(thirdLease)
        assertTrue("recovered cloud must not duplicate same-epoch escalation", fixture.effects.none {
            it is GroupHybridEffect.SwitchTransport
        })
    }

    @Test
    fun hostMediaHealthRecoveryBeforeCloudReturnsClearsExhaustionAndRearmsBudget() {
        val clock = Clock(115_000L)
        val fixture = establishHost(clock)
        fixture.effects.clear()
        fixture.pollOffline()

        fixture.effects.clear()
        fixture.fail(fixture.lease)
        val secondLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        fixture.effects.clear()
        fixture.fail(secondLease)
        val thirdLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        fixture.effects.clear()
        fixture.fail(thirdLease)
        assertTrue(fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        fixture.effects.clear()
        fixture.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalAudioAvailable(1L, true))
        fixture.effects.clear()
        fixture.pollRecovered()
        assertTrue("recovered media before cloud recovery must not trigger fallback", fixture.effects.none {
            it is GroupHybridEffect.SwitchTransport
        })

        fixture.effects.clear()
        fixture.fail(thirdLease)
        val fourthLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        assertTrue("budget must restart from the first failure after recovery", fixture.effects.none {
            it is GroupHybridEffect.SwitchTransport
        })

        fixture.effects.clear()
        fixture.fail(fourthLease)
        val fifthLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        assertTrue(fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        fixture.effects.clear()
        fixture.fail(fifthLease)
        val switch = fixture.effects.switches().single()
        assertEquals(GroupTransport.CLOUD, switch.target)
        assertEquals("LOCAL_LINK_LOST", switch.reason)
    }

    @Test
    fun hostVoiceEvidenceBeforeCloudReturnsClearsExhaustion() {
        val clock = Clock(118_000L)
        val fixture = establishHost(clock)
        fixture.effects.clear()
        fixture.pollOffline()

        fixture.effects.clear()
        fixture.fail(fixture.lease)
        val secondLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        fixture.effects.clear()
        fixture.fail(secondLease)
        val thirdLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        fixture.effects.clear()
        fixture.fail(thirdLease)
        assertTrue(fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        val evidence = GroupVoiceEvidence(
            lease = thirdLease,
            connected = true,
            remoteTrack = true,
            audioIoEnabled = true,
            routeReady = true,
            previousSent = 0L,
            previousReceived = 0L,
            sent = 1L,
            received = 1L,
            observedAtMs = clock.now
        )
        fixture.effects.clear()
        fixture.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalVoiceEvidence(1L, evidence))
        fixture.effects.clear()
        fixture.pollRecovered()
        assertTrue("re-established media evidence must clear exhaustion before cloud recovery", fixture.effects.none {
            it is GroupHybridEffect.SwitchTransport
        })
    }

    @Test
    fun hostStaleLeaseOldEpochAndForgedLeaseDoNotConsumeBudgetOrEscalate() {
        val clock = Clock(120_000L)
        val fixture = establishHost(clock)
        val firstLease = fixture.lease

        fixture.effects.clear()
        fixture.fail(firstLease)
        val secondLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease

        fixture.effects.clear()
        fixture.fail(firstLease)
        assertTrue("old generation lease must be ignored", fixture.effects.none {
            it is GroupHybridEffect.OpenLocalMedia || it is GroupHybridEffect.SwitchTransport
        })

        fixture.effects.clear()
        fixture.fail(secondLease, epoch = 0L)
        assertTrue("old epoch must be ignored", fixture.effects.none {
            it is GroupHybridEffect.OpenLocalMedia || it is GroupHybridEffect.SwitchTransport
        })

        val forgedGeneration = secondLease.copy(link = secondLease.link.copy(generation = secondLease.link.generation + 100L))
        fixture.effects.clear()
        fixture.fail(forgedGeneration)
        assertTrue("non-current pair lease must be ignored", fixture.effects.none {
            it is GroupHybridEffect.OpenLocalMedia || it is GroupHybridEffect.SwitchTransport
        })

        val forgedLocal = secondLease.copy(local = fixture.members[1].lease)
        fixture.effects.clear()
        fixture.fail(forgedLocal)
        assertTrue("lease with wrong local member must be ignored", fixture.effects.none {
            it is GroupHybridEffect.OpenLocalMedia || it is GroupHybridEffect.SwitchTransport
        })

        fixture.effects.clear()
        fixture.fail(secondLease)
        val thirdLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        assertTrue("stale failures must not consume budget", fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        fixture.effects.clear()
        fixture.fail(thirdLease)
        val switch = fixture.effects.switches().single()
        assertEquals(GroupTransport.CLOUD, switch.target)
        assertEquals("LOCAL_LINK_LOST", switch.reason)
    }

    @Test
    fun hostNewChannelClearsExhaustionAndStaleOldChannelFailureIsIgnored() {
        val clock = Clock(125_000L)
        val fixture = establishHost(clock)
        fixture.effects.clear()
        fixture.pollOffline()

        fixture.effects.clear()
        fixture.fail(fixture.lease)
        val secondLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        fixture.effects.clear()
        fixture.fail(secondLease)
        val thirdLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        fixture.effects.clear()
        fixture.fail(thirdLease)
        assertTrue(fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        val newChannel = UUID.randomUUID()
        fixture.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalAuthenticated(1L, newChannel, peerAuthContext()))
        fixture.effects.clear()
        fixture.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalControl(1L, newChannel, GroupControl.Join("队员")))
        val newLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        assertNotEquals(thirdLease.link, newLease.link)

        fixture.effects.clear()
        fixture.fail(thirdLease)
        assertTrue("old channel lease must be ignored after channel change", fixture.effects.none {
            it is GroupHybridEffect.OpenLocalMedia || it is GroupHybridEffect.SwitchTransport
        })

        fixture.effects.clear()
        fixture.pollRecovered()
        assertTrue("new channel must clear exhaustion before cloud recovery", fixture.effects.none {
            it is GroupHybridEffect.SwitchTransport
        })

        fixture.effects.clear()
        fixture.fail(newLease)
        assertTrue("new channel must clear the restart budget", fixture.effects.any { it is GroupHybridEffect.OpenLocalMedia })
        assertTrue(fixture.effects.none { it is GroupHybridEffect.SwitchTransport })
    }

    @Test
    fun hostNewLocalEpochClearsExhaustionBeforeCloudRecovery() {
        val clock = Clock(128_000L)
        val fixture = establishHost(clock)
        fixture.effects.clear()
        fixture.pollOffline()

        fixture.effects.clear()
        fixture.fail(fixture.lease)
        val secondLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        fixture.effects.clear()
        fixture.fail(secondLease)
        val thirdLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        fixture.effects.clear()
        fixture.fail(thirdLease)
        assertTrue(fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        val epochTwo = hybridSnapshot(2L, GroupTransport.LOCAL, 2L, "LOCAL_RECOVERED", members = fixture.members)
        fixture.effects.clear()
        fixture.orchestrator.dispatchInternal(GroupHybridInternalEvent.SnapshotApplied(fixture.op, epochTwo))
        assertTrue(fixture.effects.any { it is GroupHybridEffect.StopLocalTransportAndMedia && it.epoch == 1L })
        fixture.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalTransportDisposed(1L))
        fixture.effects.clear()
        fixture.pollRecovered()
        assertTrue("new local epoch must clear exhaustion before cloud recovery", fixture.effects.none {
            it is GroupHybridEffect.SwitchTransport
        })
    }

    @Test
    fun hostMemberRestartLinkSignalsEscalateAfterBudgetExhausted() {
        val clock = Clock(130_000L)
        val fixture = establishHost(clock)
        var sequence = 0L

        fixture.effects.clear()
        fixture.sendRestartLink(fixture.lease.link, ++sequence)
        val secondLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        assertTrue(fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        fixture.effects.clear()
        fixture.sendRestartLink(fixture.lease.link, ++sequence)
        assertTrue("stale restart link must be ignored", fixture.effects.none {
            it is GroupHybridEffect.OpenLocalMedia || it is GroupHybridEffect.SwitchTransport
        })

        fixture.effects.clear()
        fixture.sendRestartLink(secondLease.link, ++sequence)
        val thirdLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        assertTrue(fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        fixture.effects.clear()
        fixture.sendRestartLink(thirdLease.link, ++sequence)
        assertTrue("exhausted host must not restart for the member", fixture.effects.none {
            it is GroupHybridEffect.OpenLocalMedia
        })
        val switch = fixture.effects.switches().single()
        assertEquals(GroupTransport.CLOUD, switch.target)
        assertEquals("LOCAL_LINK_LOST", switch.reason)
        assertTrue(fixture.effects.none { it is GroupHybridEffect.StopLocalTransportAndMedia })

        fixture.effects.clear()
        fixture.sendRestartLink(thirdLease.link, ++sequence)
        fixture.orchestrator.dispatch(GroupSessionEvent.Tick)
        assertTrue("repeated exhausted restart link must be deduped", fixture.effects.none {
            it is GroupHybridEffect.SwitchTransport || it is GroupHybridEffect.OpenLocalMedia
        })
    }

    @Test
    fun clientThirdCurrentLeaseFailureEscalatesOnceToCloudWithoutDrainingLocalMedia() {
        val clock = Clock(140_000L)
        val fixture = establishMember(clock)

        fixture.effects.clear()
        fixture.fail(fixture.lease)
        assertEquals(1, fixture.effects.restartLinkSignals().size)
        assertTrue("first failure must stay local", fixture.effects.none {
            it is GroupHybridEffect.SwitchTransport || it is GroupHybridEffect.OpenLocalMedia
        })

        clock.now += 2_000L
        fixture.effects.clear()
        fixture.applyMemberRoster(2L)
        val secondLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease

        fixture.effects.clear()
        fixture.fail(secondLease)
        assertEquals(1, fixture.effects.restartLinkSignals().size)
        assertTrue(fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        clock.now += 1_000L
        fixture.effects.clear()
        fixture.applyMemberRoster(3L)
        val thirdLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease

        fixture.effects.clear()
        fixture.fail(thirdLease)
        assertTrue("exhausted client must not send another restart", fixture.effects.restartLinkSignals().isEmpty())
        assertTrue("exhausted client must not restart media", fixture.effects.none {
            it is GroupHybridEffect.OpenLocalMedia || it is GroupHybridEffect.CloseLocalMedia
        })
        assertTrue("requesting fallback must not preemptively drain healthy local media", fixture.effects.none {
            it is GroupHybridEffect.StopLocalTransportAndMedia
        })
        val switch = fixture.effects.switches().single()
        assertEquals(GroupTransport.CLOUD, switch.target)
        assertEquals("LOCAL_LINK_LOST", switch.reason)
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, fixture.orchestrator.currentMediaPhase)
        assertFalse(fixture.orchestrator.snapshot.cloudOffline)

        fixture.effects.clear()
        fixture.fail(thirdLease)
        fixture.orchestrator.dispatch(GroupSessionEvent.Tick)
        assertTrue(
            "same-epoch in-flight escalation must be deduped",
            fixture.effects.none { it is GroupHybridEffect.SwitchTransport } &&
                fixture.effects.restartLinkSignals().isEmpty()
        )
    }

    @Test
    fun clientCloudOfflineHoldsExhaustionAndMediaRecoveryBeforeResumeClearsAndRearmsBudget() {
        val clock = Clock(150_000L)
        val fixture = establishMember(clock)
        fixture.effects.clear()
        fixture.pollOffline()

        fixture.effects.clear()
        fixture.fail(fixture.lease)
        assertEquals(1, fixture.effects.restartLinkSignals().size)
        fixture.effects.clear()
        fixture.applyMemberRoster(2L)
        val secondLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease

        fixture.effects.clear()
        fixture.fail(secondLease)
        assertEquals(1, fixture.effects.restartLinkSignals().size)
        fixture.effects.clear()
        fixture.applyMemberRoster(3L)
        val thirdLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease

        fixture.effects.clear()
        fixture.fail(thirdLease)
        assertTrue(
            "offline client must not request fallback",
            fixture.effects.none { it is GroupHybridEffect.SwitchTransport } &&
                fixture.effects.restartLinkSignals().isEmpty()
        )
        fixture.effects.clear()
        fixture.fail(thirdLease)
        fixture.orchestrator.dispatch(GroupSessionEvent.Tick)
        assertTrue(
            "offline exhaustion must not loop restarts or switch",
            fixture.effects.none { it is GroupHybridEffect.SwitchTransport } &&
                fixture.effects.restartLinkSignals().isEmpty()
        )

        fixture.effects.clear()
        fixture.orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalAudioAvailable(1L, true))
        fixture.effects.clear()
        fixture.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.Resumed(
                fixture.op,
                CloudResumeResult(true, 1L, fixture.snapshot, null)
            )
        )
        assertFalse(fixture.orchestrator.snapshot.cloudOffline)
        assertTrue("recovered client media must not trigger fallback on resume", fixture.effects.none {
            it is GroupHybridEffect.SwitchTransport
        })

        fixture.effects.clear()
        fixture.fail(thirdLease)
        assertEquals("budget must restart from the first failure after recovery", 1, fixture.effects.restartLinkSignals().size)
        assertTrue(fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        fixture.effects.clear()
        fixture.applyMemberRoster(4L)
        val fourthLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        fixture.effects.clear()
        fixture.fail(fourthLease)
        assertEquals(1, fixture.effects.restartLinkSignals().size)
        assertTrue(fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        fixture.effects.clear()
        fixture.applyMemberRoster(5L)
        val fifthLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        fixture.effects.clear()
        fixture.fail(fifthLease)
        val switch = fixture.effects.switches().single()
        assertEquals(GroupTransport.CLOUD, switch.target)
        assertEquals("LOCAL_LINK_LOST", switch.reason)
    }

    @Test
    fun clientCloudOfflineExhaustionEscalatesOnceAfterResume() {
        val clock = Clock(155_000L)
        val fixture = establishMember(clock)
        fixture.effects.clear()
        fixture.pollOffline()

        fixture.effects.clear()
        fixture.fail(fixture.lease)
        assertEquals(1, fixture.effects.restartLinkSignals().size)
        fixture.effects.clear()
        fixture.applyMemberRoster(2L)
        val secondLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        fixture.effects.clear()
        fixture.fail(secondLease)
        assertEquals(1, fixture.effects.restartLinkSignals().size)
        assertTrue(fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        fixture.effects.clear()
        fixture.applyMemberRoster(3L)
        val thirdLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        fixture.effects.clear()
        fixture.fail(thirdLease)
        assertTrue(
            "offline client exhaustion must stay silent",
            fixture.effects.none { it is GroupHybridEffect.SwitchTransport } &&
                fixture.effects.restartLinkSignals().isEmpty()
        )

        fixture.effects.clear()
        fixture.orchestrator.dispatchInternal(
            GroupHybridInternalEvent.Resumed(
                fixture.op,
                CloudResumeResult(true, 1L, fixture.snapshot, null)
            )
        )
        assertFalse(fixture.orchestrator.snapshot.cloudOffline)
        val switch = fixture.effects.switches().single()
        assertEquals(GroupTransport.CLOUD, switch.target)
        assertEquals("LOCAL_LINK_LOST", switch.reason)
        assertTrue(fixture.effects.none { it is GroupHybridEffect.StopLocalTransportAndMedia })
        assertEquals(HybridMediaPhase.LOCAL_ACTIVE, fixture.orchestrator.currentMediaPhase)

        fixture.effects.clear()
        fixture.fail(thirdLease)
        fixture.orchestrator.dispatch(GroupSessionEvent.Tick)
        assertTrue("recovered client must not duplicate same-epoch escalation", fixture.effects.none {
            it is GroupHybridEffect.SwitchTransport
        })
    }

    @Test
    fun clientDuplicateStaleLeaseAndOldEpochFailuresDoNotConsumeBudget() {
        val clock = Clock(160_000L)
        val fixture = establishMember(clock)
        val firstLease = fixture.lease

        fixture.effects.clear()
        fixture.fail(firstLease)
        assertEquals(1, fixture.effects.restartLinkSignals().size)

        fixture.effects.clear()
        fixture.fail(firstLease)
        assertTrue(
            "duplicate late failure for the same lease must be ignored",
            fixture.effects.none { it is GroupHybridEffect.SwitchTransport } &&
                fixture.effects.restartLinkSignals().isEmpty()
        )

        fixture.effects.clear()
        fixture.fail(firstLease, epoch = 0L)
        assertTrue(
            "old epoch must be ignored",
            fixture.effects.none { it is GroupHybridEffect.SwitchTransport } &&
                fixture.effects.restartLinkSignals().isEmpty()
        )

        fixture.effects.clear()
        fixture.applyMemberRoster(2L)
        val secondLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease

        fixture.effects.clear()
        fixture.fail(firstLease)
        assertTrue(
            "old generation lease must be ignored",
            fixture.effects.none { it is GroupHybridEffect.SwitchTransport } &&
                fixture.effects.restartLinkSignals().isEmpty()
        )

        fixture.effects.clear()
        fixture.fail(secondLease)
        assertEquals("stale failures must not consume budget", 1, fixture.effects.restartLinkSignals().size)
        assertTrue(fixture.effects.none { it is GroupHybridEffect.SwitchTransport })

        fixture.effects.clear()
        fixture.applyMemberRoster(3L)
        val thirdLease = fixture.effects.filterIsInstance<GroupHybridEffect.OpenLocalMedia>().single().lease
        fixture.effects.clear()
        fixture.fail(thirdLease)
        val switch = fixture.effects.switches().single()
        assertEquals(GroupTransport.CLOUD, switch.target)
        assertEquals("LOCAL_LINK_LOST", switch.reason)
    }
}
