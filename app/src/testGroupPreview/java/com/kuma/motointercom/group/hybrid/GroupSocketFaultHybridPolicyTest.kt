package com.kuma.motointercom.group.hybrid

import com.kuma.motointercom.group.GroupControl
import com.kuma.motointercom.group.GroupNoticeCode
import com.kuma.motointercom.group.GroupSocketDetectionPolicy
import com.kuma.motointercom.group.SocketFaultHarness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * R11-03: real loopback sockets using the hybrid admitted detection policy.
 * The same direct proxy/host/client harness is used; no transport framing or
 * encryption is simulated, and the default-policy baseline test is unchanged.
 */
class GroupSocketFaultHybridPolicyTest {
    @Test
    fun admittedHybridPolicySendsTwoHeartbeatsPerDirectionIn2600msAndSurvivesAdmissionDeadline() {
        var standardHostBytes = 0L
        var standardClientBytes = 0L
        val standard = SocketFaultHarness()
        try {
            standard.start()
            standard.awaitAdmitted()
            standard.resetProxyCounters()
            Thread.sleep(2_600L)
            standardHostBytes = standard.bytesHostToClient()
            standardClientBytes = standard.bytesClientToHost()
            assertFalse(standard.hostChannel.isClosed)
            assertFalse(standard.clientChannel.isClosed)
        } finally {
            standard.close()
        }
        assertEquals("default policy must stay at 1 heartbeat per direction in 2.6s",
            HEARTBEAT_FRAME_BYTES, standardHostBytes)
        assertEquals("default policy must stay at 1 heartbeat per direction in 2.6s",
            HEARTBEAT_FRAME_BYTES, standardClientBytes)

        val hybrid = SocketFaultHarness(policy = GroupSocketDetectionPolicy.HybridAdmitted)
        try {
            hybrid.start()
            hybrid.awaitAdmitted()
            val admittedAt = System.nanoTime()
            hybrid.resetProxyCounters()
            Thread.sleep(2_600L)
            val hostBytes = hybrid.bytesHostToClient()
            val clientBytes = hybrid.bytesClientToHost()
            val hostFrames = hostBytes / HEARTBEAT_FRAME_BYTES
            val clientFrames = clientBytes / HEARTBEAT_FRAME_BYTES
            assertTrue("hybrid host must send at least 2 heartbeats in 2.6s, got $hostFrames ($hostBytes bytes)",
                hostFrames >= 2L)
            assertTrue("hybrid client must send at least 2 heartbeats in 2.6s, got $clientFrames ($clientBytes bytes)",
                clientFrames >= 2L)
            assertFalse(hybrid.hostChannel.isClosed)
            assertFalse(hybrid.clientChannel.isClosed)

            exchangeNotices(hybrid)
            sleepUntil(admittedAt, 10_600L)
            assertFalse("admitted hybrid host must survive the 10s admission deadline", hybrid.hostChannel.isClosed)
            assertFalse("admitted hybrid client must survive the 10s admission deadline", hybrid.clientChannel.isClosed)
            exchangeNotices(hybrid)
            assertEquals(0, hybrid.failures)
            println(
                "R11-03 hybrid_heartbeat standard_bytes=$standardHostBytes/$standardClientBytes " +
                    "hybrid_bytes=$hostBytes/$clientBytes hybrid_frames=$hostFrames/$clientFrames " +
                    "admitted_survived_ms=${elapsedMs(admittedAt)}"
            )
        } finally {
            hybrid.close()
        }
    }

    @Test
    fun admittedHybridOneWaySilenceClosesReceiverNearFourSeconds() {
        val harness = SocketFaultHarness(policy = GroupSocketDetectionPolicy.HybridAdmitted)
        try {
            harness.start()
            harness.awaitAdmitted()
            exchangeNotices(harness)

            harness.pauseHostToClient()
            harness.resetProxyCounters()
            val pausedAt = System.nanoTime()

            Thread.sleep(2_200L)
            val hostBefore = harness.hostInboxSize
            harness.sendClientNotice()
            harness.awaitHostInbox(hostBefore + 1)

            sleepUntil(pausedAt, 3_000L)
            assertFalse("hybrid read-idle must not close before 3s", harness.clientChannel.isClosed)
            assertFalse("reverse direction is healthy, so the host stays open", harness.hostChannel.isClosed)

            assertTrue("hybrid silent receiver must close on 4s read idle", harness.awaitClientClosed(3_000L))
            val closeMs = elapsedMs(pausedAt, harness.clientClosedAtNanos)
            val forwardedDuringPause = harness.bytesHostToClient()
            assertTrue("hybrid read-idle close observed too early: ${closeMs}ms", closeMs >= 3_500L)
            assertTrue("hybrid read-idle close observed too late: ${closeMs}ms", closeMs <= 5_000L)
            assertEquals("paused direction must not deliver bytes", 0L, forwardedDuringPause)
            assertTrue("host closes after proxy teardown", harness.awaitHostClosed(2_000L))
            println(
                "R11-03 hybrid_one_way_silence read_idle_close_ms=$closeMs " +
                    "host_to_client_forwarded_during_pause=$forwardedDuringPause"
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun admittedHybridBlockedOutputClosesNearThreeSeconds() {
        val harness = SocketFaultHarness(
            sendBufferSize = 8_192,
            policy = GroupSocketDetectionPolicy.HybridAdmitted
        )
        try {
            harness.start()
            harness.awaitAdmitted()
            exchangeNotices(harness)

            harness.pauseClientToHost()
            harness.resetProxyCounters()
            val floodAt = System.nanoTime()
            harness.floodClientWithLargeSignals(count = 60)

            sleepUntil(floodAt, 2_000L)
            assertFalse("hybrid channel must remain open before the 3s write-block bound",
                harness.clientChannel.isClosed)

            assertTrue("blocked hybrid writer must trip the 3s watchdog", harness.awaitClientClosed(4_000L))
            val closeMs = elapsedMs(floodAt, harness.clientClosedAtNanos)
            val forwardedDuringPause = harness.bytesClientToHost()
            assertTrue("hybrid write-block close observed too early: ${closeMs}ms", closeMs >= 2_500L)
            assertTrue("hybrid write-block close observed too late: ${closeMs}ms", closeMs <= 4_000L)
            assertEquals("paused direction must not drain the blocked socket", 0L, forwardedDuringPause)
            println(
                "R11-03 hybrid_write_block write_block_close_ms=$closeMs " +
                    "client_to_host_forwarded_during_pause=$forwardedDuringPause"
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun admittedHybridShortJitterRecoversWithoutClosing() {
        val harness = SocketFaultHarness(policy = GroupSocketDetectionPolicy.HybridAdmitted)
        try {
            harness.start()
            harness.awaitAdmitted()
            exchangeNotices(harness)

            pauseAndResume(2_200L, harness::pauseHostToClient, harness::resumeHostToClient)
            assertFalse("2.2s host->client jitter must not close the client", harness.clientChannel.isClosed)
            assertFalse("2.2s host->client jitter must not close the host", harness.hostChannel.isClosed)
            exchangeNotices(harness)

            pauseAndResume(2_400L, harness::pauseBoth, harness::resumeBoth)
            assertFalse("2.4s bidirectional jitter must not close the client", harness.clientChannel.isClosed)
            assertFalse("2.4s bidirectional jitter must not close the host", harness.hostChannel.isClosed)
            exchangeNotices(harness)

            pauseAndResume(2_000L, harness::pauseClientToHost, harness::resumeClientToHost)
            assertFalse("2.0s client->host jitter must not close the client", harness.clientChannel.isClosed)
            assertFalse("2.0s client->host jitter must not close the host", harness.hostChannel.isClosed)
            exchangeNotices(harness)

            assertEquals(0, harness.failures)
            println("R11-03 hybrid_short_jitter pauses_ms=2200/2400/2000 all_recovered=true")
        } finally {
            harness.close()
        }
    }

    @Test
    fun admittedHybridOneSecondHeartbeatsDoNotMaskLongBidirectionalSilence() {
        val harness = SocketFaultHarness(policy = GroupSocketDetectionPolicy.HybridAdmitted)
        try {
            harness.start()
            harness.awaitAdmitted()
            exchangeNotices(harness)

            harness.pauseBoth()
            harness.resetProxyCounters()
            val pausedAt = System.nanoTime()

            sleepUntil(pausedAt, 2_600L)
            assertFalse("1s heartbeats must not close before the 3s write-block or 4s read-idle bounds",
                harness.hostChannel.isClosed)
            assertFalse("1s heartbeats must not close before the 3s write-block or 4s read-idle bounds",
                harness.clientChannel.isClosed)

            assertTrue("hybrid host must close on 4s read idle", harness.awaitHostClosed(3_000L))
            assertTrue("hybrid client must close on 4s read idle", harness.awaitClientClosed(3_000L))
            val hostCloseMs = elapsedMs(pausedAt, harness.hostClosedAtNanos)
            val clientCloseMs = elapsedMs(pausedAt, harness.clientClosedAtNanos)
            assertTrue("hybrid host read-idle close observed too early: ${hostCloseMs}ms", hostCloseMs >= 3_500L)
            assertTrue("hybrid host read-idle close observed too late: ${hostCloseMs}ms", hostCloseMs <= 5_000L)
            assertTrue("hybrid client read-idle close observed too early: ${clientCloseMs}ms", clientCloseMs >= 3_500L)
            assertTrue("hybrid client read-idle close observed too late: ${clientCloseMs}ms", clientCloseMs <= 5_000L)
            assertEquals("paused host->client direction delivered bytes", 0L, harness.bytesHostToClient())
            assertEquals("paused client->host direction delivered bytes", 0L, harness.bytesClientToHost())
            println(
                "R11-03 hybrid_bidirectional_silence host_close_ms=$hostCloseMs client_close_ms=$clientCloseMs " +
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

    private companion object {
        const val HEARTBEAT_FRAME_BYTES = 29L
    }
}
