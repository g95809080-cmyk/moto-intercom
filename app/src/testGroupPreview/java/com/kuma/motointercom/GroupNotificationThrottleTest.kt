package com.kuma.motointercom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupNotificationThrottleTest {
    private class FakeClockScheduler {
        var nowMs = 0L
        private var dueAtMs: Long? = null
        val delays = mutableListOf<Long>()

        fun now(): Long = nowMs

        fun schedule(delayMs: Long) {
            delays += delayMs
            dueAtMs = nowMs + delayMs
        }

        fun cancel() {
            dueAtMs = null
        }

        fun flushDue(throttle: GroupNotificationThrottle) {
            val due = dueAtMs ?: return
            if (nowMs >= due) {
                dueAtMs = null
                throttle.flushPending()
            }
        }
    }

    private class Fixture(intervalMs: Long = 350L) {
        val scheduler = FakeClockScheduler()
        val posted = mutableListOf<String>()
        val throttle = GroupNotificationThrottle(
            minIntervalMs = intervalMs,
            nowMs = scheduler::now,
            scheduleFlush = scheduler::schedule,
            cancelFlush = scheduler::cancel
        )

        fun submit(key: String, immediate: Boolean = false) {
            throttle.submit(key, immediate) { posted += key }
        }

        fun flushDue() = scheduler.flushDue(throttle)
    }

    @Test fun duplicateContentIsNotPostedTwice() {
        val fixture = Fixture()

        fixture.submit("A")
        fixture.submit("A")
        fixture.scheduler.nowMs = 1_000L
        fixture.flushDue()

        assertEquals(listOf("A"), fixture.posted)
        assertTrue(fixture.scheduler.delays.isEmpty())
    }

    @Test fun rapidChangesAreCoalescedAndTailStateIsFlushed() {
        val fixture = Fixture()

        fixture.submit("A")
        fixture.scheduler.nowMs = 50L
        fixture.submit("B")
        fixture.scheduler.nowMs = 100L
        fixture.submit("C")
        fixture.scheduler.nowMs = 200L
        fixture.submit("D")

        assertEquals(listOf("A"), fixture.posted)
        assertEquals(listOf(300L), fixture.scheduler.delays)
        fixture.scheduler.nowMs = 349L
        fixture.flushDue()
        assertEquals(listOf("A"), fixture.posted)
        fixture.scheduler.nowMs = 350L
        fixture.flushDue()
        assertEquals(listOf("A", "D"), fixture.posted)
    }

    @Test fun returningToDisplayedContentCancelsPendingUpdate() {
        val fixture = Fixture()

        fixture.submit("A")
        fixture.scheduler.nowMs = 50L
        fixture.submit("B")
        fixture.scheduler.nowMs = 100L
        fixture.submit("A")
        fixture.scheduler.nowMs = 1_000L
        fixture.flushDue()

        assertEquals(listOf("A"), fixture.posted)
    }

    @Test fun immediateStateBypassesThrottleAndSupersedesPendingUpdate() {
        val fixture = Fixture()

        fixture.submit("A")
        fixture.scheduler.nowMs = 50L
        fixture.submit("B")
        fixture.scheduler.nowMs = 100L
        fixture.submit("C", immediate = true)
        fixture.scheduler.nowMs = 1_000L
        fixture.flushDue()

        assertEquals(listOf("A", "C"), fixture.posted)
    }

    @Test fun baselineDeduplicatesInitialContentWithoutDelayingFirstChange() {
        val fixture = Fixture()
        fixture.throttle.recordBaseline("initial")

        fixture.submit("initial")
        assertTrue(fixture.posted.isEmpty())

        fixture.submit("ready")
        fixture.submit("next")

        assertEquals(listOf("ready"), fixture.posted)
        fixture.scheduler.nowMs = 350L
        fixture.flushDue()
        assertEquals(listOf("ready", "next"), fixture.posted)
    }

    @Test fun resetCancelsPendingUpdate() {
        val fixture = Fixture()

        fixture.submit("A")
        fixture.scheduler.nowMs = 50L
        fixture.submit("B")
        fixture.throttle.reset()
        fixture.scheduler.nowMs = 1_000L
        fixture.flushDue()
        assertEquals(listOf("A"), fixture.posted)

        fixture.submit("B")
        assertEquals(listOf("A", "B"), fixture.posted)
    }

    @Test fun continuousBurstStaysWithinRateAndEndsOnLatestState() {
        val fixture = Fixture()

        repeat(20) { index ->
            fixture.scheduler.nowMs = index * 50L
            fixture.submit("状态 $index")
            fixture.flushDue()
        }
        fixture.scheduler.nowMs = 1_050L
        fixture.flushDue()

        assertTrue(fixture.posted.size <= 4)
        assertTrue(fixture.posted.size < 20)
        assertEquals("状态 19", fixture.posted.last())
    }
}
