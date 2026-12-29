package com.kuma.motointercom.group

import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Loopback-only TCP proxy that gates each direction independently.
 * Pausing a direction parks the pump before it consumes more bytes, so the
 * opposite TCP peer observes silence and its send buffer can fill naturally.
 * No framing, encryption or transport logic is simulated here.
 */
internal class LoopbackFaultProxy : Closeable {
    enum class Direction { CLIENT_TO_HOST, HOST_TO_CLIENT }

    private val server = ServerSocket().apply {
        receiveBufferSize = 8_192
        reuseAddress = true
        bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 1)
    }
    val port: Int get() = server.localPort

    private val closed = AtomicBoolean(false)
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val enabled = mutableMapOf(
        Direction.CLIENT_TO_HOST to true,
        Direction.HOST_TO_CLIENT to true
    )
    private val parked = mutableMapOf(
        Direction.CLIENT_TO_HOST to false,
        Direction.HOST_TO_CLIENT to false
    )
    private val clientSide = AtomicReference<Socket?>()
    private val hostSide = AtomicReference<Socket?>()
    private val clientToHostBytes = AtomicLong(0)
    private val hostToClientBytes = AtomicLong(0)
    private val threads = CopyOnWriteArrayList<Thread>()
    @Volatile private var targetPort = 0

    fun start(targetPort: Int) {
        check(!closed.get() && this.targetPort == 0 && targetPort in 1..65_535)
        this.targetPort = targetPort
        val accept = Thread({ acceptLoop() }, "r11-fault-proxy-accept").apply { isDaemon = true }
        threads += accept
        accept.start()
    }

    private fun acceptLoop() {
        try {
            val accepted = server.accept()
            if (closed.get()) {
                runCatching { accepted.close() }
                return
            }
            accepted.tcpNoDelay = true
            accepted.soTimeout = 50
            clientSide.set(accepted)
            val upstream = Socket(InetAddress.getLoopbackAddress(), targetPort)
            upstream.tcpNoDelay = true
            upstream.soTimeout = 50
            if (closed.get()) {
                runCatching { accepted.close() }
                runCatching { upstream.close() }
                return
            }
            hostSide.set(upstream)
            startPump("r11-fault-proxy-client-to-host", accepted, upstream, Direction.CLIENT_TO_HOST)
            startPump("r11-fault-proxy-host-to-client", upstream, accepted, Direction.HOST_TO_CLIENT)
        } catch (_: Exception) {
            close()
        } finally {
            runCatching { server.close() }
        }
    }

    private fun startPump(name: String, from: Socket, to: Socket, direction: Direction) {
        val thread = Thread({
            val buffer = ByteArray(8_192)
            try {
                val input = from.getInputStream()
                val output = to.getOutputStream()
                while (!closed.get()) {
                    if (!awaitEnabled(direction)) break
                    val read = try {
                        input.read(buffer)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    if (read < 0) break
                    if (!awaitEnabled(direction)) break
                    output.write(buffer, 0, read)
                    output.flush()
                    counter(direction).addAndGet(read.toLong())
                }
            } catch (_: Exception) {
            } finally {
                close()
            }
        }, name).apply { isDaemon = true }
        threads += thread
        thread.start()
    }

    private fun awaitEnabled(direction: Direction): Boolean = lock.withLock {
        while (!closed.get() && enabled.getValue(direction).not()) {
            parked[direction] = true
            changed.signalAll()
            changed.await(50, TimeUnit.MILLISECONDS)
        }
        parked[direction] = false
        !closed.get()
    }

    private fun counter(direction: Direction): AtomicLong =
        if (direction == Direction.CLIENT_TO_HOST) clientToHostBytes else hostToClientBytes

    /** Blocks until the pump has stopped consuming bytes for the direction (bounded). */
    fun pause(direction: Direction, timeoutMs: Long = 2_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            enabled[direction] = false
            changed.signalAll()
            while (!closed.get() && !parked.getValue(direction) && System.nanoTime() < deadline) {
                changed.await(10, TimeUnit.MILLISECONDS)
            }
        }
    }

    fun resume(direction: Direction, timeoutMs: Long = 500L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            enabled[direction] = true
            changed.signalAll()
            while (!closed.get() && parked.getValue(direction) && System.nanoTime() < deadline) {
                changed.await(10, TimeUnit.MILLISECONDS)
            }
        }
    }

    fun pauseBoth() {
        pause(Direction.CLIENT_TO_HOST)
        pause(Direction.HOST_TO_CLIENT)
    }

    fun resumeBoth() {
        resume(Direction.CLIENT_TO_HOST)
        resume(Direction.HOST_TO_CLIENT)
    }

    fun bytes(direction: Direction): Long = counter(direction).get()

    fun resetCounters() {
        clientToHostBytes.set(0)
        hostToClientBytes.set(0)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        lock.withLock {
            enabled[Direction.CLIENT_TO_HOST] = false
            enabled[Direction.HOST_TO_CLIENT] = false
            changed.signalAll()
        }
        runCatching { server.close() }
        runCatching { clientSide.get()?.close() }
        runCatching { hostSide.get()?.close() }
        val current = Thread.currentThread()
        threads.forEach { runCatching { it.interrupt() } }
        threads.forEach { if (it !== current) runCatching { it.join(500) } }
    }
}

/**
 * Real loopback host/client pair behind [LoopbackFaultProxy].
 * Authentication, admission (Join -> host-authorized Roster -> markAdmitted),
 * heartbeats, read loop and watchdog timers are all production code.
 */
internal class SocketFaultHarness(
    private val nickname: String = "队员",
    sendBufferSize: Int? = null,
    private val policy: GroupSocketDetectionPolicy = GroupSocketDetectionPolicy.Standard
) : Closeable {
    private val hostDeviceId = UUID.fromString("11111111-1111-4111-8111-111111111111").toString()
    private val hostRuntimeId = UUID.fromString("11111111-1111-4111-8111-111111111112").toString()
    private val clientDeviceId = UUID.fromString("22222222-2222-4222-8222-222222222221").toString()
    private val clientRuntimeId = UUID.fromString("22222222-2222-4222-8222-222222222222").toString()
    private val roomId = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa").toString()
    private val joinCode = GroupJoinCode("000042")
    private val hostLease = GroupMemberLease(hostDeviceId, hostRuntimeId, 1L, 1L)
    private val clientLease = GroupMemberLease(clientDeviceId, clientRuntimeId, 2L, 1L)
    private val hostEndpoint = GroupAuthEndpoint(hostDeviceId, hostRuntimeId)
    private val clientEndpoint = GroupAuthEndpoint(clientDeviceId, clientRuntimeId)
    private val descriptor = GroupDescriptor(GroupRoomKey(roomId, hostRuntimeId), hostEndpoint, "队长")
    private val context = GroupAuthContext(
        room = descriptor.room,
        host = hostEndpoint,
        client = clientEndpoint,
        handshakeId = UUID.randomUUID().toString()
    )
    private val roster = GroupRoster(
        key = descriptor.room,
        hostId = hostDeviceId,
        publication = 1L,
        ended = false,
        members = listOf(
            GroupMember(hostLease, role = GroupRole.OWNER),
            GroupMember(clientLease)
        ),
        links = emptyList(),
        names = mapOf(hostDeviceId to "队长", clientDeviceId to nickname)
    )

    private val proxy = LoopbackFaultProxy()
    private val hostChannelRef = AtomicReference<GroupSocketChannel?>()
    private val clientChannelRef = AtomicReference<GroupSocketChannel?>()
    private val hostAuthenticated = CountDownLatch(1)
    private val clientAuthenticated = CountDownLatch(1)
    private val hostAdmitted = CountDownLatch(1)
    private val clientAdmitted = CountDownLatch(1)
    private val hostClosedLatch = CountDownLatch(1)
    private val clientClosedLatch = CountDownLatch(1)
    private val hostClosedAt = AtomicLong(0L)
    private val clientClosedAt = AtomicLong(0L)
    private val hostInbox = CopyOnWriteArrayList<GroupControl>()
    private val clientInbox = CopyOnWriteArrayList<GroupControl>()
    private val failureCount = AtomicInteger(0)
    private val closed = AtomicBoolean(false)

    private val host = GroupSocketHost(
        descriptor = descriptor,
        code = joinCode,
        bindAddress = InetAddress.getLoopbackAddress(),
        port = 0,
        isCurrent = { !closed.get() },
        onAuthenticated = { channel ->
            hostChannelRef.set(channel)
            hostAuthenticated.countDown()
        },
        onMessage = ::onHostMessage,
        onClosed = { channel ->
            if (channel === hostChannelRef.get()) {
                hostClosedAt.compareAndSet(0L, System.nanoTime())
                hostClosedLatch.countDown()
            }
        },
        onError = { failureCount.incrementAndGet() },
        policy = policy
    )

    private val client = GroupSocketClient(
        context = context,
        code = joinCode,
        address = InetSocketAddress(InetAddress.getLoopbackAddress(), proxy.port),
        bindSocket = { socket ->
            socket.tcpNoDelay = true
            if (sendBufferSize != null) socket.sendBufferSize = sendBufferSize
        },
        isCurrent = { !closed.get() },
        onAuthenticated = { channel ->
            clientChannelRef.set(channel)
            channel.send {
                GroupControlCodec.encode(GroupControl.Join(nickname), System.currentTimeMillis())
            }
            clientAuthenticated.countDown()
        },
        onMessage = ::onClientMessage,
        onClosed = { channel ->
            if (channel === clientChannelRef.get()) {
                clientClosedAt.compareAndSet(0L, System.nanoTime())
                clientClosedLatch.countDown()
            }
        },
        onFailed = { failureCount.incrementAndGet() },
        policy = policy
    )

    val failures: Int get() = failureCount.get()
    val hostChannel: GroupSocketChannel get() = checkNotNull(hostChannelRef.get()) { "host channel not authenticated" }
    val clientChannel: GroupSocketChannel get() = checkNotNull(clientChannelRef.get()) { "client channel not authenticated" }
    val hostInboxSize: Int get() = hostInbox.size
    val clientInboxSize: Int get() = clientInbox.size
    val hostClosedAtNanos: Long get() = hostClosedAt.get()
    val clientClosedAtNanos: Long get() = clientClosedAt.get()

    fun start() {
        check(!closed.get())
        host.start()
        proxy.start(host.localPort)
        client.start()
    }

    fun awaitAdmitted(timeoutMs: Long = 20_000L) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        awaitLatch(hostAuthenticated, deadline, "host socket authentication")
        awaitLatch(clientAuthenticated, deadline, "client socket authentication")
        awaitLatch(hostAdmitted, deadline, "host join admission")
        awaitLatch(clientAdmitted, deadline, "client roster admission")
    }

    private fun awaitLatch(latch: CountDownLatch, deadlineNanos: Long, label: String) {
        val remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (remaining <= 0L || !latch.await(remaining, TimeUnit.MILLISECONDS)) {
            throw AssertionError(
                "$label timed out; failures=${failureCount.get()}, " +
                    "hostAuthenticated=${hostAuthenticated.count}, clientAuthenticated=${clientAuthenticated.count}, " +
                    "hostAdmitted=${hostAdmitted.count}, clientAdmitted=${clientAdmitted.count}"
            )
        }
    }

    private fun onHostMessage(channel: GroupSocketChannel, bytes: ByteArray) {
        val control = GroupControlCodec.decode(bytes, System.currentTimeMillis())
        hostInbox += control
        if (control is GroupControl.Join && hostAdmitted.count > 0L) {
            channel.markAdmitted()
            channel.send {
                GroupControlCodec.encode(GroupControl.Roster(roster), System.currentTimeMillis())
            }
            hostAdmitted.countDown()
        }
    }

    private fun onClientMessage(channel: GroupSocketChannel, bytes: ByteArray) {
        val control = GroupControlCodec.decode(bytes, System.currentTimeMillis())
        clientInbox += control
        if (control is GroupControl.Roster && clientAdmitted.count > 0L) {
            val admitted = control.value.members.any {
                it.lease == clientLease && it.status == GroupMemberStatus.ADMITTED
            }
            if (admitted) {
                channel.markAdmitted()
                clientAdmitted.countDown()
            }
        }
    }

    fun awaitHostInbox(expectedSize: Int, timeoutMs: Long = 5_000L) {
        awaitInbox(hostInbox, expectedSize, timeoutMs, "host")
    }

    fun awaitClientInbox(expectedSize: Int, timeoutMs: Long = 5_000L) {
        awaitInbox(clientInbox, expectedSize, timeoutMs, "client")
    }

    private fun awaitInbox(inbox: List<GroupControl>, expectedSize: Int, timeoutMs: Long, label: String) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (inbox.size >= expectedSize) return
            Thread.sleep(5)
        }
        throw AssertionError("Timed out waiting for $label control #$expectedSize; received=${inbox.size}")
    }

    fun lastHostControl(): GroupControl = hostInbox.last()
    fun lastClientControl(): GroupControl = clientInbox.last()

    fun sendHostNotice() {
        hostChannel.send {
            GroupControlCodec.encode(GroupControl.Notice(GroupNoticeCode.PRIVATE_ENDED), System.currentTimeMillis())
        }
    }

    fun sendClientNotice() {
        clientChannel.send {
            GroupControlCodec.encode(GroupControl.Notice(GroupNoticeCode.PRIVATE_ENDED), System.currentTimeMillis())
        }
    }

    /**
     * Enqueues valid large group control frames on the client writer.
     * Used only to fill the loopback send window while the proxy parks reads.
     */
    fun floodClientWithLargeSignals(count: Int, payloadChars: Int = 49_000) {
        val channel = clientChannel
        repeat(count) { index ->
            channel.send {
                buildLargeSignal(sequence = index + 1L, fromClient = true, payloadChars = payloadChars)
            }
        }
    }

    private fun buildLargeSignal(sequence: Long, fromClient: Boolean, payloadChars: Int): ByteArray {
        val sender = if (fromClient) clientLease else hostLease
        val recipient = if (fromClient) hostLease else clientLease
        val link = GroupLinkLease(GroupPair(hostDeviceId, clientDeviceId), 1L, 1L, 1L)
        val frame = GroupFrame(
            room = descriptor.room,
            sender = sender,
            recipient = recipient,
            sequence = sequence,
            message = GroupMessage.Offer(link, "s".repeat(payloadChars.coerceIn(1, 49_000)))
        )
        return GroupControlCodec.encode(GroupControl.Signal(frame), System.currentTimeMillis())
    }

    fun pauseHostToClient() = proxy.pause(LoopbackFaultProxy.Direction.HOST_TO_CLIENT)
    fun resumeHostToClient() = proxy.resume(LoopbackFaultProxy.Direction.HOST_TO_CLIENT)
    fun pauseClientToHost() = proxy.pause(LoopbackFaultProxy.Direction.CLIENT_TO_HOST)
    fun resumeClientToHost() = proxy.resume(LoopbackFaultProxy.Direction.CLIENT_TO_HOST)
    fun pauseBoth() = proxy.pauseBoth()
    fun resumeBoth() = proxy.resumeBoth()
    fun bytesHostToClient(): Long = proxy.bytes(LoopbackFaultProxy.Direction.HOST_TO_CLIENT)
    fun bytesClientToHost(): Long = proxy.bytes(LoopbackFaultProxy.Direction.CLIENT_TO_HOST)
    fun resetProxyCounters() = proxy.resetCounters()

    fun awaitHostClosed(timeoutMs: Long = 2_000L): Boolean = hostClosedLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
    fun awaitClientClosed(timeoutMs: Long = 2_000L): Boolean = clientClosedLatch.await(timeoutMs, TimeUnit.MILLISECONDS)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { client.close() }
        runCatching { host.close() }
        runCatching { proxy.close() }
        runCatching { hostClosedLatch.await(2, TimeUnit.SECONDS) }
        runCatching { clientClosedLatch.await(2, TimeUnit.SECONDS) }
    }
}
