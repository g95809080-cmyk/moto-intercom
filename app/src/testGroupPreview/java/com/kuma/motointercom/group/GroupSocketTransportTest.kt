package com.kuma.motointercom.group

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class GroupSocketTransportTest {
    @Test fun admissionDeadlineClosesSocketEvenWhenNoReadLoopIsRunning() {
        val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val peer = Socket(InetAddress.getLoopbackAddress(), listener.localPort)
        val socket = listener.accept()
        listener.close()
        val clock = AtomicLong(0)
        val closed = CountDownLatch(1)
        val timers = Executors.newSingleThreadScheduledExecutor()
        val channel = GroupSocketChannel(socket, context(50), SecureGroupChannel(ByteArray(64) { it.toByte() }, ByteArray(32), GroupAuthRole.HOST),
            timers, { true }, { _, _ -> }, { closed.countDown() }, clock::get)
        try {
            channel.startTimers()
            clock.set(10_000)
            assertTrue(closed.await(2, TimeUnit.SECONDS))
            assertTrue(channel.isClosed)
            peer.soTimeout = 1_000
            assertEquals(-1, peer.getInputStream().read())
        } finally { channel.close(); peer.close(); timers.shutdownNow() }
    }
    private fun id(n: Long) = UUID(0, n).toString()
    private val descriptor = GroupDescriptor(GroupRoomKey(id(1), id(2)), GroupAuthEndpoint(id(3), id(2)), "host")
    private val code = GroupJoinCode("000042")
    private fun context(n: Long) = GroupAuthContext(descriptor.room, descriptor.host, GroupAuthEndpoint(id(n), id(n + 100)), UUID.randomUUID().toString())
    @Test fun threeRealLoopbackClientsAuthenticateAndReceiveOrderedEncryptedReplies() {
        val hostChannels = ConcurrentHashMap<String, GroupSocketChannel>()
        val clients = mutableListOf<GroupSocketClient>()
        val ready = CountDownLatch(3)
        val replies = CountDownLatch(9)
        val failures = AtomicInteger()
        val seen = ConcurrentHashMap<String, MutableList<Int>>()
        val host = GroupSocketHost(descriptor, code, InetAddress.getLoopbackAddress(), 0, { true }, {
            hostChannels[it.context.client.deviceId] = it
            it.markAdmitted()
        }, { channel, packet -> channel.send { packet.copyOf() } }, {}, { failures.incrementAndGet() })
        host.start()
        try {
            repeat(3) { index ->
                val ctx = context(index.toLong() + 10)
                val client = GroupSocketClient(ctx, code, InetSocketAddress(InetAddress.getLoopbackAddress(), host.localPort), {}, { true }, { channel ->
                    channel.markAdmitted()
                    repeat(3) { expected -> channel.send { sequence -> byteArrayOf(expected.toByte(), sequence.toByte()) } }
                    ready.countDown()
                }, { _, bytes ->
                    seen.getOrPut(ctx.client.deviceId) { mutableListOf() }.add(bytes[0].toInt())
                    assertEquals(bytes[0].toInt() + 1, bytes[1].toInt())
                    replies.countDown()
                }, {}, { failures.incrementAndGet() })
                clients += client; client.start()
            }
            assertTrue(ready.await(15, TimeUnit.SECONDS))
            assertTrue(replies.await(5, TimeUnit.SECONDS))
            assertEquals(3, hostChannels.size)
            assertEquals(0, failures.get())
            seen.values.forEach { assertEquals(listOf(0, 1, 2), it) }
        } finally { clients.forEach { it.close() }; host.close() }
        assertTrue(hostChannels.values.all { it.isClosed })
    }
    @Test fun wrongCodeNeverPublishesAuthenticatedChannelAndCancellationClosesAttempt() {
        val admitted = AtomicInteger()
        val failed = CountDownLatch(1)
        val host = GroupSocketHost(descriptor, code, InetAddress.getLoopbackAddress(), 0, { true }, { admitted.incrementAndGet() }, { _, _ -> }, {}, {})
        host.start()
        val client = GroupSocketClient(context(20), GroupJoinCode("000043"),
            InetSocketAddress(InetAddress.getLoopbackAddress(), host.localPort), {}, { true },
            { admitted.incrementAndGet() }, { _, _ -> }, {}, { failed.countDown() })
        try {
            client.start()
            assertTrue(failed.await(15, TimeUnit.SECONDS))
            assertEquals(0, admitted.get())
        } finally { client.close(); host.close() }
    }
    @Test fun wrongRoomIsRejectedBeforeCryptography() {
        val failed = CountDownLatch(1)
        val host = GroupSocketHost(descriptor, code, InetAddress.getLoopbackAddress(), 0, { true }, { fail("wrong room") }, { _, _ -> }, {}, {})
        host.start()
        val ctx = context(30).copy(room = GroupRoomKey(id(99), descriptor.host.runtimeId))
        val client = GroupSocketClient(ctx, code, InetSocketAddress(InetAddress.getLoopbackAddress(), host.localPort), {}, { true },
            { fail("wrong room") }, { _, _ -> }, {}, { failed.countDown() })
        try { client.start(); assertTrue(failed.await(5, TimeUnit.SECONDS)) }
        finally { client.close(); host.close() }
    }
    @Test fun frameLengthIsRejectedBeforePayloadAllocationAndHeaderIsStrict() {
        listOf(byteArrayOf(0, 0, 0, 0), byteArrayOf(127, -1, -1, -1), byteArrayOf(-1, -1, -1, -1)).forEach {
            assertThrows(Exception::class.java) { GroupSocketPackets.read(DataInputStream(ByteArrayInputStream(it)), 65560) }
        }
        val header = GroupSocketPackets.header(context(40))
        assertThrows(Exception::class.java) { GroupSocketPackets.header(header + 1) }
        assertThrows(Exception::class.java) { GroupSocketPackets.header(header.copyOf(10)) }
        assertEquals(context(40).room, GroupSocketPackets.header(header).room)
    }
    @Test fun admittedLoopbackChannelSurvivesPastAdmissionDeadlineAndExchangesControlMessages() {
        val ready = CountDownLatch(1)
        val admitted = CountDownLatch(1)
        val hostReceivedAfterDeadline = CountDownLatch(1)
        val clientReceivedAfterDeadline = CountDownLatch(1)
        val failures = AtomicInteger()
        val hostChannel = AtomicReference<GroupSocketChannel?>()
        val clientChannel = AtomicReference<GroupSocketChannel?>()
        val ctx = context(10)
        val members = listOf(
            GroupMember(GroupMemberLease(descriptor.host.deviceId, descriptor.host.runtimeId, 1, 1), role = GroupRole.OWNER),
            GroupMember(GroupMemberLease(ctx.client.deviceId, ctx.client.runtimeId, 2, 1))
        )
        val roster = GroupRoster(
            key = descriptor.room,
            hostId = descriptor.host.deviceId,
            publication = 1L,
            ended = false,
            members = members,
            links = emptyList(),
            names = mapOf(descriptor.host.deviceId to "队长", ctx.client.deviceId to "队员")
        )
        val host = GroupSocketHost(descriptor, code, InetAddress.getLoopbackAddress(), 0, { true }, {
            hostChannel.set(it)
            ready.countDown()
        }, { channel, bytes ->
            val control = GroupControlCodec.decode(bytes, System.currentTimeMillis())
            when {
                control is GroupControl.Join -> {
                    channel.markAdmitted()
                    channel.send { GroupControlCodec.encode(GroupControl.Roster(roster), System.currentTimeMillis()) }
                }
                control is GroupControl.Notice && control.code == GroupNoticeCode.PRIVATE_ENDED -> hostReceivedAfterDeadline.countDown()
            }
        }, {}, { failures.incrementAndGet() })
        host.start()
        val client = GroupSocketClient(ctx, code, InetSocketAddress(InetAddress.getLoopbackAddress(), host.localPort), {}, { true }, { channel ->
            clientChannel.set(channel)
            channel.send { GroupControlCodec.encode(GroupControl.Join("队员"), System.currentTimeMillis()) }
        }, { channel, bytes ->
            val control = GroupControlCodec.decode(bytes, System.currentTimeMillis())
            when {
                control is GroupControl.Roster && control.value.members.any {
                    it.lease.deviceId == ctx.client.deviceId && it.status == GroupMemberStatus.ADMITTED
                } -> {
                    channel.markAdmitted()
                    admitted.countDown()
                }
                control is GroupControl.Notice && control.code == GroupNoticeCode.PRIVATE_ENDED -> clientReceivedAfterDeadline.countDown()
            }
        }, {}, { failures.incrementAndGet() })
        try {
            client.start()
            assertTrue(ready.await(15, TimeUnit.SECONDS))
            assertTrue(admitted.await(5, TimeUnit.SECONDS))
            Thread.sleep(10_600)
            assertFalse("Admitted host channel must survive the admission deadline", hostChannel.get()!!.isClosed)
            assertFalse("Admitted client channel must survive the admission deadline", clientChannel.get()!!.isClosed)
            hostChannel.get()!!.send { GroupControlCodec.encode(GroupControl.Notice(GroupNoticeCode.PRIVATE_ENDED), System.currentTimeMillis()) }
            assertTrue(clientReceivedAfterDeadline.await(5, TimeUnit.SECONDS))
            clientChannel.get()!!.send { GroupControlCodec.encode(GroupControl.Notice(GroupNoticeCode.PRIVATE_ENDED), System.currentTimeMillis()) }
            assertTrue(hostReceivedAfterDeadline.await(5, TimeUnit.SECONDS))
            assertEquals(0, failures.get())
        } finally {
            client.close()
            host.close()
        }
    }

    @Test fun detectionPolicyDefaultsToStandardAndExposesHybridAdmittedThresholds() {
        assertEquals(GroupSocketDetectionPolicy.Standard, GroupSocketDetectionPolicy())
        assertEquals(2_000L, GroupSocketDetectionPolicy.Standard.heartbeatIntervalMs)
        assertEquals(8_000L, GroupSocketDetectionPolicy.Standard.readIdleTimeoutMs)
        assertEquals(5_000L, GroupSocketDetectionPolicy.Standard.writeBlockTimeoutMs)
        assertEquals(1_000L, GroupSocketDetectionPolicy.HybridAdmitted.heartbeatIntervalMs)
        assertEquals(4_000L, GroupSocketDetectionPolicy.HybridAdmitted.readIdleTimeoutMs)
        assertEquals(3_000L, GroupSocketDetectionPolicy.HybridAdmitted.writeBlockTimeoutMs)
    }

    @Test fun defaultPolicyReadIdleClosesAtEightSecondsWithControlledClock() {
        assertReadIdleClosesAt(policy = null, markAdmitted = false, expectedElapsedMs = 8_000L)
    }

    @Test fun defaultPolicyWriteBlockClosesAtFiveSecondsWithControlledClock() {
        assertBlockedWriteClosesAt(policy = null, markAdmitted = false, expectedElapsedMs = 5_000L)
    }

    @Test fun hybridPolicyKeepsUnadmittedReadIdleAtEightSecondsAndSwitchesAdmittedToFourSeconds() {
        assertReadIdleClosesAt(
            policy = GroupSocketDetectionPolicy.HybridAdmitted,
            markAdmitted = false,
            expectedElapsedMs = 8_000L
        )
        assertReadIdleClosesAt(
            policy = GroupSocketDetectionPolicy.HybridAdmitted,
            markAdmitted = true,
            expectedElapsedMs = 4_000L
        )
    }

    @Test fun hybridPolicyKeepsUnadmittedWriteBlockAtFiveSecondsAndSwitchesAdmittedToThreeSeconds() {
        assertBlockedWriteClosesAt(
            policy = GroupSocketDetectionPolicy.HybridAdmitted,
            markAdmitted = false,
            expectedElapsedMs = 5_000L
        )
        assertBlockedWriteClosesAt(
            policy = GroupSocketDetectionPolicy.HybridAdmitted,
            markAdmitted = true,
            expectedElapsedMs = 3_000L
        )
    }

    @Test fun hybridUnadmittedChannelSurvivesUntilTenSecondAdmissionDeadlineWhileReadsStayFresh() {
        val (targetSocket, peerSocket) = loopbackSocketPair()
        val targetClock = AtomicLong(0L)
        val targetScheduler = daemonScheduler("transport-test-target-timers")
        val peerScheduler = daemonScheduler("transport-test-peer-timers")
        val received = AtomicInteger()
        val targetClosed = CountDownLatch(1)
        val target = newChannel(
            socket = targetSocket,
            scheduler = targetScheduler,
            clock = targetClock,
            policy = GroupSocketDetectionPolicy.HybridAdmitted,
            role = GroupAuthRole.HOST,
            onMessage = { _, _ -> received.incrementAndGet() },
            onClosed = targetClosed::countDown
        )
        val peer = newChannel(
            socket = peerSocket,
            scheduler = peerScheduler,
            clock = AtomicLong(0L),
            role = GroupAuthRole.CLIENT
        )
        val reader = Thread({ target.readLoop() }, "transport-test-target-read").apply {
            isDaemon = true
            start()
        }
        try {
            target.startTimers()
            sendAndAwait(peer, received, 1)
            targetClock.set(5_000L)
            sendAndAwait(peer, received, 2)
            Thread.sleep(200L)
            assertFalse("hybrid policy must not fast-close an unadmitted channel", target.isClosed)
            targetClock.set(9_000L)
            sendAndAwait(peer, received, 3)
            Thread.sleep(200L)
            assertFalse("unadmitted hybrid channel must survive before 10s", target.isClosed)
            targetClock.set(9_900L)
            sendAndAwait(peer, received, 4)
            targetClock.set(10_000L)
            assertTrue("unadmitted hybrid channel must close at the 10s admission deadline", targetClosed.await(2, TimeUnit.SECONDS))
            assertTrue(target.isClosed)
        } finally {
            target.close()
            peer.close()
            targetSocket.close()
            peerSocket.close()
            targetScheduler.shutdownNow()
            peerScheduler.shutdownNow()
            reader.join(2_000L)
        }
    }

    @Test fun hybridAdmissionSwitchesHeartbeatCancelsOldTimerAndCleansUp() {
        val (serverSocket, clientSocket) = loopbackSocketPair()
        val scheduler = RecordingScheduler()
        val closed = CountDownLatch(1)
        val channel = newChannel(
            socket = serverSocket,
            scheduler = scheduler,
            clock = AtomicLong(0L),
            policy = GroupSocketDetectionPolicy.HybridAdmitted,
            onClosed = closed::countDown
        )
        try {
            channel.startTimers()
            val initial = scheduler.fixedRateTasks.toList()
            assertEquals(2, initial.size)
            val watchdog = initial.single { it.periodMs == 100L }
            val oldHeartbeat = initial.single { it.periodMs == 2_000L }
            assertFalse(watchdog.future.isCancelled)
            assertFalse(oldHeartbeat.future.isCancelled)

            channel.markAdmitted()
            val switched = scheduler.fixedRateTasks.toList()
            assertEquals(3, switched.size)
            assertTrue("old 2s heartbeat must be cancelled on admission", oldHeartbeat.future.isCancelled)
            val newHeartbeat = switched.single { it.future !== oldHeartbeat.future && it.periodMs == 1_000L }
            assertFalse(newHeartbeat.future.isCancelled)
            assertFalse("watchdog must remain active after heartbeat switch", watchdog.future.isCancelled)

            channel.close()
            assertTrue(closed.await(2, TimeUnit.SECONDS))
            assertTrue(watchdog.future.isCancelled)
            assertTrue(newHeartbeat.future.isCancelled)
            scheduler.shutdownNow()
            assertTrue(scheduler.awaitTermination(2, TimeUnit.SECONDS))
        } finally {
            channel.close()
            serverSocket.close()
            clientSocket.close()
            scheduler.shutdownNow()
        }
    }

    private fun assertReadIdleClosesAt(
        policy: GroupSocketDetectionPolicy?,
        markAdmitted: Boolean,
        expectedElapsedMs: Long
    ) {
        val (serverSocket, clientSocket) = loopbackSocketPair()
        val clock = AtomicLong(0L)
        val scheduler = daemonScheduler("transport-test-read-idle-timers")
        val closed = CountDownLatch(1)
        val channel = newChannel(
            socket = serverSocket,
            scheduler = scheduler,
            clock = clock,
            policy = policy,
            onClosed = closed::countDown
        )
        try {
            channel.startTimers()
            if (markAdmitted) channel.markAdmitted()
            clock.set(expectedElapsedMs - 1L)
            Thread.sleep(250L)
            assertFalse("read-idle must not close before ${expectedElapsedMs}ms", channel.isClosed)
            clock.set(expectedElapsedMs)
            assertTrue("read-idle must close at ${expectedElapsedMs}ms", closed.await(2, TimeUnit.SECONDS))
            assertTrue(channel.isClosed)
        } finally {
            channel.close()
            serverSocket.close()
            clientSocket.close()
            scheduler.shutdownNow()
        }
    }

    private fun assertBlockedWriteClosesAt(
        policy: GroupSocketDetectionPolicy?,
        markAdmitted: Boolean,
        expectedElapsedMs: Long
    ) {
        val socket = BlockingWriteSocket()
        val clock = AtomicLong(1_000L)
        val scheduler = daemonScheduler("transport-test-write-block-timers")
        val closed = CountDownLatch(1)
        val channel = newChannel(
            socket = socket,
            scheduler = scheduler,
            clock = clock,
            policy = policy,
            onClosed = closed::countDown
        )
        try {
            channel.startTimers()
            if (markAdmitted) channel.markAdmitted()
            channel.send { byteArrayOf(1) }
            assertTrue("writer must enter the blocking output stream", socket.writeEntered.await(2, TimeUnit.SECONDS))
            val closeAt = 1_000L + expectedElapsedMs
            clock.set(closeAt - 1L)
            Thread.sleep(250L)
            assertFalse("write-block must not close before ${expectedElapsedMs}ms", channel.isClosed)
            clock.set(closeAt)
            assertTrue("write-block must close at ${expectedElapsedMs}ms", closed.await(2, TimeUnit.SECONDS))
            assertTrue(channel.isClosed)
        } finally {
            socket.releaseWrite()
            channel.close()
            scheduler.shutdownNow()
        }
    }

    private fun newChannel(
        socket: Socket,
        scheduler: ScheduledExecutorService,
        clock: AtomicLong,
        policy: GroupSocketDetectionPolicy? = null,
        role: GroupAuthRole = GroupAuthRole.HOST,
        onMessage: (GroupSocketChannel, ByteArray) -> Unit = { _, _ -> },
        onClosed: () -> Unit = {}
    ): GroupSocketChannel {
        val secure = SecureGroupChannel(
            ByteArray(64) { it.toByte() },
            ByteArray(32) { (it + 3).toByte() },
            role
        )
        return if (policy == null) {
            GroupSocketChannel(
                socket = socket,
                context = context(50),
                secure = secure,
                scheduler = scheduler,
                isCurrent = { true },
                onMessage = onMessage,
                onClosed = { onClosed() },
                nowMs = clock::get
            )
        } else {
            GroupSocketChannel(
                socket = socket,
                context = context(50),
                secure = secure,
                scheduler = scheduler,
                isCurrent = { true },
                onMessage = onMessage,
                onClosed = { onClosed() },
                nowMs = clock::get,
                policy = policy
            )
        }
    }

    private fun loopbackSocketPair(): Pair<Socket, Socket> {
        val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val client = Socket(InetAddress.getLoopbackAddress(), listener.localPort)
        val server = listener.accept()
        listener.close()
        return server to client
    }

    private fun daemonScheduler(name: String): ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, name).apply { isDaemon = true }
        }

    private fun sendAndAwait(channel: GroupSocketChannel, received: AtomicInteger, expected: Int) {
        channel.send { byteArrayOf(1) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (received.get() < expected && System.nanoTime() < deadline) Thread.sleep(5L)
        assertEquals(expected, received.get())
        Thread.sleep(25L)
    }

    private class BlockingWriteSocket : Socket() {
        val writeEntered = CountDownLatch(1)
        private val writeRelease = CountDownLatch(1)
        private val stream = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                writeEntered.countDown()
                try {
                    writeRelease.await()
                } catch (_: InterruptedException) {
                    throw IOException("test write interrupted")
                }
            }
        }

        override fun getOutputStream(): OutputStream = stream
        fun releaseWrite() = writeRelease.countDown()
        override fun close() {
            writeRelease.countDown()
            super.close()
        }
    }

    private class RecordingScheduler : ScheduledThreadPoolExecutor(1) {
        data class FixedRateTask(val future: ScheduledFuture<*>, val periodMs: Long)

        val fixedRateTasks = CopyOnWriteArrayList<FixedRateTask>()

        override fun scheduleAtFixedRate(
            command: Runnable,
            initialDelay: Long,
            period: Long,
            unit: TimeUnit
        ): ScheduledFuture<*> {
            val future = super.scheduleAtFixedRate(command, initialDelay, period, unit)
            fixedRateTasks += FixedRateTask(future, unit.toMillis(period))
            return future
        }
    }
}
