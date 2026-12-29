package com.kuma.motointercom.group.hybrid

import com.kuma.motointercom.group.GroupControl
import com.kuma.motointercom.group.GroupNoticeCode
import com.kuma.motointercom.group.SocketFaultHarness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * R11-02 baseline: real loopback sockets behind a gateable TCP proxy.
 * Production behavior is not modified; timings are observations of the
 * current 2s heartbeat, 8s read-idle, 5s write-block and 10s admission bounds.
 */
class GroupSocketFaultInjectionTest {
    @Test
    fun admittedLoopbackChannelsStayAlivePastAdmissionDeadlineWithHeartbeatsAndBidirectionalControl() {
        val harness = SocketFaultHarness()
        try {
            harness.start()
            harness.awaitAdmitted()
            val admittedAt = System.nanoTime()
            assertFalse(harness.hostChannel.isClosed)
            assertFalse(harness.clientChannel.isClosed)

            harness.resetProxyCounters()
            Thread.sleep(2_600L)
            val hostHeartbeatBytes = harness.bytesHostToClient()
            val clientHeartbeatBytes = harness.bytesClientToHost()
            assertTrue("host heartbeat must cross the loopback socket", hostHeartbeatBytes > 0L)
            assertTrue("client heartbeat must cross the loopback socket", clientHeartbeatBytes > 0L)

            exchangeNotices(harness)

            sleepUntil(admittedAt, 10_600L)
            assertFalse("admitted host channel must survive the 10s admission deadline", harness.hostChannel.isClosed)
            assertFalse("admitted client channel must survive the 10s admission deadline", harness.clientChannel.isClosed)

            exchangeNotices(harness)
            assertEquals(0, harness.failures)
            println(
                "R11-02 normal_path admitted_survived_ms=${elapsedMs(admittedAt)} " +
                    "host_heartbeat_bytes=$hostHeartbeatBytes client_heartbeat_bytes=$clientHeartbeatBytes"
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun oneWaySilenceClosesReceivingChannelAroundEightSecondsWhileReverseTrafficStillSucceeds() {
        val harness = SocketFaultHarness()
        try {
            harness.start()
            harness.awaitAdmitted()
            exchangeNotices(harness)

            harness.pauseHostToClient()
            harness.resetProxyCounters()
            val pausedAt = System.nanoTime()

            // The receiving side can still write: outbound controls reach the silent peer.
            val hostBefore = harness.hostInboxSize
            harness.sendClientNotice()
            harness.awaitHostInbox(hostBefore + 1)
            Thread.sleep(2_300L)
            harness.sendClientNotice()
            harness.awaitHostInbox(hostBefore + 2)

            sleepUntil(pausedAt, 6_000L)
            assertFalse("read-idle close must not happen before 6s", harness.clientChannel.isClosed)
            assertFalse("reverse traffic is healthy, so the host channel stays open", harness.hostChannel.isClosed)

            assertTrue("silent receiver must close on read idle", harness.awaitClientClosed(6_000L))
            val closeMs = elapsedMs(pausedAt, harness.clientClosedAtNanos)
            val forwardedDuringPause = harness.bytesHostToClient()
            assertTrue("read-idle close observed too early: ${closeMs}ms", closeMs >= 7_000L)
            assertTrue("read-idle close observed too late: ${closeMs}ms", closeMs <= 10_000L)
            assertEquals("paused direction must not deliver bytes", 0L, forwardedDuringPause)
            assertTrue("host closes when the proxy tears down after the client loss", harness.awaitHostClosed(2_000L))
            println(
                "R11-02 one_way_silence read_idle_close_ms=$closeMs " +
                    "host_to_client_forwarded_during_pause=$forwardedDuringPause"
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun blockedOutputClosesChannelNearFiveSecondsWithRealLoopbackBackpressure() {
        val harness = SocketFaultHarness(sendBufferSize = 8_192)
        try {
            harness.start()
            harness.awaitAdmitted()
            exchangeNotices(harness)

            harness.pauseClientToHost()
            harness.resetProxyCounters()
            val floodAt = System.nanoTime()
            harness.floodClientWithLargeSignals(count = 60)

            sleepUntil(floodAt, 1_500L)
            assertFalse("channel must remain open while the output writer is blocked", harness.clientChannel.isClosed)

            assertTrue("blocked writer must trip the 5s watchdog", harness.awaitClientClosed(8_000L))
            val closeMs = elapsedMs(floodAt, harness.clientClosedAtNanos)
            val forwardedDuringPause = harness.bytesClientToHost()
            assertTrue("write-block close observed too early: ${closeMs}ms", closeMs >= 3_500L)
            assertTrue("write-block close observed too late: ${closeMs}ms", closeMs <= 7_500L)
            assertEquals("paused direction must not drain the blocked socket", 0L, forwardedDuringPause)
            println(
                "R11-02 write_block write_block_close_ms=$closeMs " +
                    "client_to_host_forwarded_during_pause=$forwardedDuringPause"
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun repeatedShortOneWayAndBidirectionalJitterRecoversWithoutClosing() {
        val harness = SocketFaultHarness()
        try {
            harness.start()
            harness.awaitAdmitted()
            exchangeNotices(harness)

            pauseAndResume(3_000L, harness::pauseHostToClient, harness::resumeHostToClient)
            assertFalse("host->client jitter must not close the client", harness.clientChannel.isClosed)
            assertFalse("host->client jitter must not close the host", harness.hostChannel.isClosed)
            exchangeNotices(harness)

            pauseAndResume(3_000L, harness::pauseClientToHost, harness::resumeClientToHost)
            assertFalse("client->host jitter must not close the client", harness.clientChannel.isClosed)
            assertFalse("client->host jitter must not close the host", harness.hostChannel.isClosed)
            exchangeNotices(harness)

            pauseAndResume(3_000L, harness::pauseBoth, harness::resumeBoth)
            assertFalse("short bidirectional jitter must not close the client", harness.clientChannel.isClosed)
            assertFalse("short bidirectional jitter must not close the host", harness.hostChannel.isClosed)
            exchangeNotices(harness)

            assertEquals(0, harness.failures)
            println("R11-02 short_jitter repeated_pauses_ms=3000 each_direction=recovered")
        } finally {
            harness.close()
        }
    }

    @Test
    fun longBidirectionalSilenceClosesBothChannelsDespiteTwoSecondHeartbeats() {
        val harness = SocketFaultHarness()
        try {
            harness.start()
            harness.awaitAdmitted()
            exchangeNotices(harness)

            harness.pauseBoth()
            harness.resetProxyCounters()
            val pausedAt = System.nanoTime()

            sleepUntil(pausedAt, 6_000L)
            assertFalse("heartbeats alone must not trip the 5s write-block check", harness.hostChannel.isClosed)
            assertFalse("heartbeats alone must not trip the 5s write-block check", harness.clientChannel.isClosed)
            assertEquals("paused host->client direction delivered bytes", 0L, harness.bytesHostToClient())
            assertEquals("paused client->host direction delivered bytes", 0L, harness.bytesClientToHost())

            assertTrue("host must close on read idle", harness.awaitHostClosed(6_000L))
            assertTrue("client must close on read idle", harness.awaitClientClosed(6_000L))
            val hostCloseMs = elapsedMs(pausedAt, harness.hostClosedAtNanos)
            val clientCloseMs = elapsedMs(pausedAt, harness.clientClosedAtNanos)
            assertTrue("host read-idle close observed too early: ${hostCloseMs}ms", hostCloseMs >= 7_000L)
            assertTrue("host read-idle close observed too late: ${hostCloseMs}ms", hostCloseMs <= 10_000L)
            assertTrue("client read-idle close observed too early: ${clientCloseMs}ms", clientCloseMs >= 7_000L)
            assertTrue("client read-idle close observed too late: ${clientCloseMs}ms", clientCloseMs <= 10_000L)
            assertEquals("closed channels must not have delivered bytes during silence", 0L, harness.bytesHostToClient())
            assertEquals("closed channels must not have delivered bytes during silence", 0L, harness.bytesClientToHost())
            println(
                "R11-02 bidirectional_silence host_close_ms=$hostCloseMs client_close_ms=$clientCloseMs " +
                    "forwarded_during_pause=0"
            )
        } finally {
            harness.close()
        }
    }

    private fun exchangeNotices(harness: SocketFaultHarness, timeoutMs: Long = 5_000L) {
        val hostBefore = harness.hostInboxSize
        val clientBefore = harness.clientInboxSize
        harness.sendHostNotice()
        harness.sendClientNotice()
        harness.awaitHostInbox(hostBefore + 1, timeoutMs)
        harness.awaitClientInbox(clientBefore + 1, timeoutMs)
        assertTrue(harness.lastHostControl() is GroupControl.Notice)
        assertTrue(harness.lastClientControl() is GroupControl.Notice)
        assertEquals(GroupNoticeCode.PRIVATE_ENDED, (harness.lastHostControl() as GroupControl.Notice).code)
        assertEquals(GroupNoticeCode.PRIVATE_ENDED, (harness.lastClientControl() as GroupControl.Notice).code)
    }

    private fun pauseAndResume(durationMs: Long, pause: () -> Unit, resume: () -> Unit) {
        pause()
        Thread.sleep(durationMs)
        resume()
    }

    private fun sleepUntil(startNanos: Long, targetMs: Long) {
        val remaining = TimeUnit.MILLISECONDS.toNanos(targetMs) - (System.nanoTime() - startNanos)
        if (remaining > 0L) Thread.sleep(TimeUnit.NANOSECONDS.toMillis(remaining))
    }

    private fun elapsedMs(startNanos: Long, endNanos: Long = System.nanoTime()): Long =
        TimeUnit.NANOSECONDS.toMillis(endNanos - startNanos)
}
