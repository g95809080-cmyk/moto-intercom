package com.kuma.motointercom.group.hybrid

import com.kuma.motointercom.group.*
import com.kuma.motointercom.group.cloud.*
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class GroupHybridMemberAdmissionTest {
    private val hostId = UUID.fromString("11111111-1111-4111-8111-111111111111").toString()
    private val hostRun = UUID.fromString("11111111-1111-4111-8111-111111111112").toString()
    private val peerId = UUID.fromString("22222222-2222-4222-8222-222222222221").toString()
    private val peerRun = UUID.fromString("22222222-2222-4222-8222-222222222222").toString()
    private val roomId = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa").toString()
    private val roomEpoch = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb").toString()

    @Test
    fun localMemberAdmitsRealLoopbackChannelAfterAuthorizedRosterAndSurvivesPastDeadline() {
        val clock = AtomicLong(0)
        val pair = newLoopbackPair(clock, memberAuthContext())
        val effects = mutableListOf<GroupHybridEffect>()
        val admitted = AtomicInteger(0)
        val orchestrator = GroupHybridSessionOrchestrator(
            endpoint = GroupAuthEndpoint(peerId, peerRun),
            nickname = "队员",
            nowMs = clock::get,
            assertWriter = {},
            effects = { effect ->
                effects += effect
                when (effect) {
                    is GroupHybridEffect.SendLocal -> if (effect.channel == pair.member.id) {
                        pair.member.sendControl(effect.build(1L))
                    }
                    is GroupHybridEffect.AdmitLocalChannel -> if (effect.channel == pair.member.id && effect.epoch == 1L) {
                        admitted.incrementAndGet()
                        pair.member.markAdmitted()
                    }
                    is GroupHybridEffect.CloseLocalChannel -> if (effect.channel == pair.member.id) pair.member.close()
                    else -> Unit
                }
            },
            diagnostics = GroupDiagnostics {}
        )
        try {
            val members = listOf(hostMember(), peerMember())
            val snapshot = hybridSnapshot(
                revision = 1L,
                activeTransport = GroupTransport.LOCAL,
                epoch = 1L,
                members = members,
                localCode = "123456",
                rtcRoomId = null,
                localP2pSsid = "DIRECT-mc-r1101",
                localP2pPassphrase = "PassphraseR11",
                localHostAddress = "192.168.49.1"
            )
            orchestrator.dispatchInternal(GroupCloudStartRequestStart())
            val op = effects.filterIsInstance<GroupHybridEffect.SubmitJoin>().single().operation
            effects.clear()
            orchestrator.dispatchInternal(
                GroupHybridInternalEvent.JoinSubmitted(
                    op,
                    CloudJoinSubmission.Admitted(CloudAdmittedSession(roomId, "sess-peer", clock.get() + 3_600_000L, 1L, snapshot, null))
                )
            )
            val joinDirect = effects.filterIsInstance<GroupHybridEffect.JoinLocalDirect>().single()
            effects.clear()
            orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalNetworkReady(1L, joinDirect.attempt, "192.168.49.1"))
            assertTrue(effects.any { it is GroupHybridEffect.ConnectLocalDirect })

            effects.clear()
            orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalAuthenticated(1L, pair.member.id, memberAuthContext()))
            val join = awaitControl(pair.hostInbox) { it is GroupControl.Join } as GroupControl.Join
            assertEquals("队员", join.nickname)
            assertEquals("TCP authentication alone must not admit the local member", 0, admitted.get())
            assertTrue(effects.none { it is GroupHybridEffect.AdmitLocalChannel })

            val forged = sendAndAwaitControl(
                pair.host,
                pair.memberInbox,
                GroupControl.Roster(roster(GroupMemberStatus.WAITING))
            ) as GroupControl.Roster
            orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalControl(1L, pair.member.id, forged))
            assertEquals("An unauthorized roster must not admit the local member", 0, admitted.get())

            pair.host.markAdmitted()
            val authorized = sendAndAwaitControl(pair.host, pair.memberInbox, GroupControl.Roster(roster())) as GroupControl.Roster
            orchestrator.dispatchInternal(GroupHybridInternalEvent.LocalControl(1L, pair.member.id, authorized))
            assertEquals("The host-authorized roster must admit the local member", 1, admitted.get())
            assertTrue(effects.any { it is GroupHybridEffect.AdmitLocalChannel && it.channel == pair.member.id })

            exchangePastAdmissionDeadline(clock, pair)
            assertFalse("The admitted local member channel must stay open past 10s", pair.member.isClosed)
            assertFalse("The admitted host channel must stay open past 10s", pair.host.isClosed)
            assertEquals(1, pair.memberClosed.count)
            assertEquals(1, pair.hostClosed.count)
        } finally {
            pair.close()
        }
    }

    @Test
    fun preconnectMemberAdmitsRealLoopbackChannelAfterAuthorizedRosterAndSurvivesPastDeadline() {
        val clock = AtomicLong(0)
        val pair = newLoopbackPair(clock, memberAuthContext())
        val effects = mutableListOf<GroupHybridEffect>()
        val admitted = AtomicInteger(0)
        val orchestrator = GroupHybridSessionOrchestrator(
            endpoint = GroupAuthEndpoint(peerId, peerRun),
            nickname = "队员",
            nowMs = clock::get,
            assertWriter = {},
            effects = { effect ->
                effects += effect
                when (effect) {
                    is GroupHybridEffect.SendPreconnect -> if (effect.channel == pair.member.id) {
                        pair.member.sendControl(effect.build(1L))
                    }
                    is GroupHybridEffect.AdmitPreconnectChannel -> if (effect.channel == pair.member.id && effect.epoch == 2L) {
                        admitted.incrementAndGet()
                        pair.member.markAdmitted()
                    }
                    is GroupHybridEffect.ClosePreconnectChannel -> if (effect.channel == pair.member.id) pair.member.close()
                    else -> Unit
                }
            },
            diagnostics = GroupDiagnostics {}
        )
        try {
            val members = listOf(hostMember(), peerMember())
            val cloudProbing = hybridSnapshot(
                revision = 1L,
                activeTransport = GroupTransport.CLOUD,
                epoch = 2L,
                reason = "LOCAL_LINK_LOST",
                members = members,
                localCode = null,
                rtcRoomId = "mcr-r5_e2_pub",
                localP2pSsid = "DIRECT-mc-ssid0001",
                recoveryStage = GroupHybridRecoveryStage.PROBING
            )
            orchestrator.dispatchInternal(GroupCloudStartRequestStart())
            val op = effects.filterIsInstance<GroupHybridEffect.SubmitJoin>().single().operation
            effects.clear()
            orchestrator.dispatchInternal(
                GroupHybridInternalEvent.JoinSubmitted(
                    op,
                    CloudJoinSubmission.Admitted(
                        CloudAdmittedSession(
                            roomId,
                            "sess-peer",
                            clock.get() + 3_600_000L,
                            1L,
                            cloudProbing,
                            tokenFor("mcr-r5_e2_pub", peerId, clock.get())
                        )
                    )
                )
            )
            val rtcJoin = effects.filterIsInstance<GroupHybridEffect.JoinRtc>().single()
            orchestrator.dispatchInternal(GroupHybridInternalEvent.Rtc(GroupRtcEvent.Joined, rtcJoin.attemptId))
            val preconnectSnapshot = hybridSnapshot(
                revision = 2L,
                activeTransport = GroupTransport.CLOUD,
                epoch = 2L,
                reason = "LOCAL_LINK_LOST",
                members = members,
                localCode = "112233",
                rtcRoomId = "mcr-r5_e2_pub",
                localP2pSsid = "DIRECT-mc-ssid0001",
                localP2pPassphrase = "PassphraseTest11",
                localHostAddress = "192.168.49.1",
                recoveryStage = GroupHybridRecoveryStage.PRECONNECTING
            )
            effects.clear()
            orchestrator.dispatchInternal(GroupHybridInternalEvent.SnapshotApplied(op, preconnectSnapshot))
            val joinPreconnect = effects.filterIsInstance<GroupHybridEffect.JoinPreconnectDirect>().single()
            effects.clear()
            orchestrator.dispatchInternal(
                GroupHybridInternalEvent.PreconnectNetworkReady(2L, joinPreconnect.attempt, "192.168.49.1")
            )
            assertTrue(effects.any { it is GroupHybridEffect.ConnectPreconnectDirect })

            effects.clear()
            orchestrator.dispatchInternal(GroupHybridInternalEvent.PreconnectAuthenticated(2L, pair.member.id, memberAuthContext()))
            val join = awaitControl(pair.hostInbox) { it is GroupControl.Join } as GroupControl.Join
            assertEquals("队员", join.nickname)
            assertEquals("TCP authentication alone must not admit the preconnect member", 0, admitted.get())
            assertTrue(effects.none { it is GroupHybridEffect.AdmitPreconnectChannel })

            val forged = sendAndAwaitControl(
                pair.host,
                pair.memberInbox,
                GroupControl.Roster(roster(GroupMemberStatus.WAITING))
            ) as GroupControl.Roster
            orchestrator.dispatchInternal(GroupHybridInternalEvent.PreconnectControl(2L, pair.member.id, forged))
            assertEquals("An unauthorized roster must not admit the preconnect member", 0, admitted.get())

            pair.host.markAdmitted()
            val authorized = sendAndAwaitControl(pair.host, pair.memberInbox, GroupControl.Roster(roster())) as GroupControl.Roster
            orchestrator.dispatchInternal(GroupHybridInternalEvent.PreconnectControl(2L, pair.member.id, authorized))
            assertEquals("The host-authorized roster must admit the preconnect member", 1, admitted.get())
            assertTrue(effects.any { it is GroupHybridEffect.AdmitPreconnectChannel && it.channel == pair.member.id })

            exchangePastAdmissionDeadline(clock, pair)
            assertFalse("The admitted preconnect member channel must stay open past 10s", pair.member.isClosed)
            assertFalse("The admitted preconnect host channel must stay open past 10s", pair.host.isClosed)
            assertEquals(1, pair.memberClosed.count)
            assertEquals(1, pair.hostClosed.count)
        } finally {
            pair.close()
        }
    }

    @Test
    fun unadmittedLoopbackChannelClosesAtDeadlineEvenWhileControlMessagesKeepReadsFresh() {
        val clock = AtomicLong(0)
        val pair = newLoopbackPair(clock, memberAuthContext())
        try {
            repeat(4) { step ->
                clock.addAndGet(2_000L)
                sendAndAwaitControl(
                    pair.host,
                    pair.memberInbox,
                    GroupControl.Notice(GroupNoticeCode.entries[step % GroupNoticeCode.entries.size])
                )
                sendAndAwaitControl(
                    pair.member,
                    pair.hostInbox,
                    GroupControl.Notice(GroupNoticeCode.entries[(step + 1) % GroupNoticeCode.entries.size])
                )
                Thread.sleep(150)
            }
            assertFalse("Unadmitted channel must remain open before 10s", pair.member.isClosed)
            clock.set(10_000L)
            assertTrue("Unadmitted channel must close at the 10s admission deadline", pair.memberClosed.await(2, TimeUnit.SECONDS))
            assertTrue(pair.member.isClosed)
            assertTrue(pair.hostClosed.await(2, TimeUnit.SECONDS))
        } finally {
            pair.close()
        }
    }

    private fun exchangePastAdmissionDeadline(clock: AtomicLong, pair: LoopbackPair) {
        repeat(7) { step ->
            clock.addAndGet(2_000L)
            sendAndAwaitControl(
                pair.host,
                pair.memberInbox,
                GroupControl.Notice(GroupNoticeCode.entries[step % GroupNoticeCode.entries.size])
            )
            sendAndAwaitControl(
                pair.member,
                pair.hostInbox,
                GroupControl.Notice(GroupNoticeCode.entries[(step + 1) % GroupNoticeCode.entries.size])
            )
            Thread.sleep(150)
        }
    }

    private fun sendAndAwaitControl(
        from: GroupSocketChannel,
        inbox: MutableList<GroupControl>,
        control: GroupControl
    ): GroupControl {
        val index = inbox.size
        from.sendControl(control)
        awaitSize(inbox, index + 1)
        return inbox[index]
    }

    private fun awaitControl(
        inbox: Collection<GroupControl>,
        timeoutMs: Long = 5_000L,
        predicate: (GroupControl) -> Boolean
    ): GroupControl {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            inbox.firstOrNull(predicate)?.let { return it }
            Thread.sleep(10)
        }
        throw AssertionError("Timed out waiting for a control message; received=$inbox")
    }

    private fun awaitSize(inbox: Collection<GroupControl>, expected: Int, timeoutMs: Long = 5_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (inbox.size >= expected) return
            Thread.sleep(10)
        }
        throw AssertionError("Timed out waiting for control message #$expected; received=${inbox.size}")
    }

    private fun GroupSocketChannel.sendControl(control: GroupControl) = send {
        GroupControlCodec.encode(control, System.currentTimeMillis())
    }

    private class LoopbackPair(
        val host: GroupSocketChannel,
        val member: GroupSocketChannel,
        val hostInbox: MutableList<GroupControl>,
        val memberInbox: MutableList<GroupControl>,
        val hostClosed: CountDownLatch,
        val memberClosed: CountDownLatch,
        private val schedulers: List<ScheduledExecutorService>,
        private val sockets: List<Socket>
    ) : Closeable {
        override fun close() {
            runCatching { host.close() }
            runCatching { member.close() }
            sockets.forEach { runCatching { it.close() } }
            schedulers.forEach { it.shutdownNow() }
        }
    }

    private fun newLoopbackPair(clock: AtomicLong, memberContext: GroupAuthContext): LoopbackPair {
        val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val memberSocket = Socket(InetAddress.getLoopbackAddress(), listener.localPort)
        val hostSocket = listener.accept()
        listener.close()
        hostSocket.tcpNoDelay = true
        memberSocket.tcpNoDelay = true
        val hostContext = GroupAuthContext(
            room = memberContext.room,
            host = memberContext.host,
            client = memberContext.client,
            handshakeId = UUID.randomUUID().toString()
        )
        val keys = ByteArray(64) { (it * 7 + 11).toByte() }
        val binding = ByteArray(32) { (it + 3).toByte() }
        val hostScheduler = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "admission-test-host-timers").apply { isDaemon = true }
        }
        val memberScheduler = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "admission-test-member-timers").apply { isDaemon = true }
        }
        val hostInbox = CopyOnWriteArrayList<GroupControl>()
        val memberInbox = CopyOnWriteArrayList<GroupControl>()
        val hostClosed = CountDownLatch(1)
        val memberClosed = CountDownLatch(1)
        val hostChannel = GroupSocketChannel(
            socket = hostSocket,
            context = hostContext,
            secure = SecureGroupChannel(keys.copyOf(), binding.copyOf(), GroupAuthRole.HOST),
            scheduler = hostScheduler,
            isCurrent = { true },
            onMessage = { _, bytes -> hostInbox += GroupControlCodec.decode(bytes, System.currentTimeMillis()) },
            onClosed = { hostClosed.countDown() },
            nowMs = clock::get
        )
        val memberChannel = GroupSocketChannel(
            socket = memberSocket,
            context = memberContext,
            secure = SecureGroupChannel(keys.copyOf(), binding.copyOf(), GroupAuthRole.CLIENT),
            scheduler = memberScheduler,
            isCurrent = { true },
            onMessage = { _, bytes -> memberInbox += GroupControlCodec.decode(bytes, System.currentTimeMillis()) },
            onClosed = { memberClosed.countDown() },
            nowMs = clock::get
        )
        hostChannel.startTimers()
        memberChannel.startTimers()
        Thread({ hostChannel.readLoop() }, "admission-test-host-read").apply { isDaemon = true; start() }
        Thread({ memberChannel.readLoop() }, "admission-test-member-read").apply { isDaemon = true; start() }
        return LoopbackPair(
            host = hostChannel,
            member = memberChannel,
            hostInbox = hostInbox,
            memberInbox = memberInbox,
            hostClosed = hostClosed,
            memberClosed = memberClosed,
            schedulers = listOf(hostScheduler, memberScheduler),
            sockets = listOf(hostSocket, memberSocket)
        )
    }

    private fun hostMember(): GroupMember =
        GroupMember(GroupMemberLease(hostId, hostRun, 1, 1), role = GroupRole.OWNER)

    private fun peerMember(status: GroupMemberStatus = GroupMemberStatus.ADMITTED): GroupMember =
        GroupMember(GroupMemberLease(peerId, peerRun, 2, 1), status = status)

    private fun roster(selfStatus: GroupMemberStatus = GroupMemberStatus.ADMITTED): GroupRoster =
        GroupRoster(
            key = GroupRoomKey(roomId, hostRun),
            hostId = hostId,
            publication = 1L,
            ended = false,
            members = listOf(hostMember(), peerMember(selfStatus)),
            links = emptyList(),
            names = mapOf(hostId to "队长", peerId to "队员")
        )

    private fun memberAuthContext(): GroupAuthContext =
        GroupAuthContext(
            room = GroupRoomKey(roomId, hostRun),
            host = GroupAuthEndpoint(hostId, hostRun),
            client = GroupAuthEndpoint(peerId, peerRun),
            handshakeId = UUID.randomUUID().toString()
        )

    private fun GroupCloudStartRequestStart(): GroupHybridInternalEvent.Start =
        GroupHybridInternalEvent.Start(
            GroupCloudStartRequest.Join("https://cloud.test", GroupCloudInviteCode("123456"), GroupMode.HYBRID)
        )

    private fun tokenFor(rtcRoomId: String, userId: String, nowMs: Long): CloudRtcToken =
        CloudRtcToken(
            appId = "app-r5",
            rtcRoomId = rtcRoomId,
            rtcUserId = userId,
            rtcToken = "001token-$rtcRoomId-$userId",
            expiresAtMs = nowMs + 600_000L
        )

    private fun hybridSnapshot(
        revision: Long,
        activeTransport: GroupTransport,
        epoch: Long,
        reason: String = "INITIAL_LOCAL",
        members: List<GroupMember>,
        localCode: String?,
        rtcRoomId: String?,
        localP2pSsid: String? = null,
        localP2pPassphrase: String? = null,
        localHostAddress: String? = null,
        recoveryStage: GroupHybridRecoveryStage = GroupHybridRecoveryStage.IDLE
    ): GroupCloudSnapshotPayload {
        val transport = GroupHybridTransportPayload(
            active = activeTransport,
            epoch = epoch,
            reason = reason,
            localHostDeviceId = hostId,
            localRoomInstanceId = roomId,
            localCode = localCode,
            changedAtMs = 1_000L,
            cooldownUntilMs = 0L,
            localP2pSsid = localP2pSsid,
            localP2pPassphrase = localP2pPassphrase,
            localHostAddress = localHostAddress,
            recoveryStage = recoveryStage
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
        return GroupCloudSnapshotPayload(
            view = view,
            names = mapOf(hostId to "队长", peerId to "队员"),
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
}
