package com.kuma.motointercom

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.kuma.motointercom.group.*
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNotificationManager
import java.util.concurrent.TimeUnit
import java.util.UUID

@Implements(NotificationManager::class)
class CountingShadowNotificationManager : ShadowNotificationManager() {
    val notifyCalls = mutableListOf<Pair<Int, Notification>>()

    @Implementation
    protected override fun notify(id: Int, notification: Notification) {
        notifyCalls += id to notification
        super.notify(id, notification)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, shadows = [CountingShadowNotificationManager::class])
class GroupIntercomServiceTest {
    private lateinit var identity: CompletableDeferred<String>
    private var savedNickname = "测试骑士"
    private val created = mutableListOf<FakeRuntime>()

    private class FakeRuntime(
        endpoint: GroupAuthEndpoint,
        val nickname: String,
        private val publish: (GroupSessionSnapshot) -> Unit,
        private val released: () -> Unit
    ) : GroupRuntimeHandle {
        private val writer = GroupSessionOrchestrator(endpoint, nickname, { 0 }, {}, {})
        private var overrideSnapshot: GroupSessionSnapshot? = null
        override val snapshot get() = overrideSnapshot ?: writer.snapshot
        var closed = false
        var deferCleanup = false
        override fun start(code: GroupJoinCode?) {
            overrideSnapshot = null
            writer.dispatch(if (code == null) GroupSessionEvent.Create else GroupSessionEvent.Search(code))
            publish(snapshot)
        }
        override fun dispatch(event: GroupSessionEvent) {
            overrideSnapshot = null
            writer.dispatch(event)
            publish(snapshot)
            if (event == GroupSessionEvent.Leave) close()
        }
        override fun route(value: AudioRouteSelection) = Unit
        override fun vox(value: Boolean) = Unit
        override fun close() {
            closed = true
            if (!deferCleanup) completeCleanup()
        }
        fun simulateSnapshot(value: GroupSessionSnapshot) {
            overrideSnapshot = value
            publish(value)
        }
        fun simulateTermination(value: GroupSessionSnapshot) {
            overrideSnapshot = value
            publish(value)
            close()
        }
        fun completeCleanup() = released()
    }

    internal class TestService : GroupIntercomService() {
        override fun available() = true
        override fun identityStore(): LocalIdentityStore = identityProvider()
        override fun createRuntime(endpoint: GroupAuthEndpoint, nickname: String,
            onSnapshot: (GroupSessionSnapshot) -> Unit, onLabel: (String) -> Unit,
            onReleased: () -> Unit): GroupRuntimeHandle = factory(endpoint, nickname, onSnapshot, onReleased)
        companion object {
            lateinit var identityProvider: () -> LocalIdentityStore
            lateinit var factory: (GroupAuthEndpoint, String, (GroupSessionSnapshot) -> Unit, () -> Unit) -> GroupRuntimeHandle
        }
    }

    @Before fun setup() {
        notificationShadow().notifyCalls.clear()
        identity = CompletableDeferred()
        TestService.identityProvider = {
            object : LocalIdentityStore {
                override suspend fun getOrCreateDeviceId() = identity.await()
                override suspend fun getNickname() = savedNickname
                override suspend fun updateNickname(value: String) = Unit
            }
        }
        TestService.factory = { endpoint, nickname, publish, released ->
            FakeRuntime(endpoint, nickname, publish, released).also(created::add)
        }
    }

    private fun notificationShadow(): CountingShadowNotificationManager {
        val manager = ApplicationProvider.getApplicationContext<Application>()
            .getSystemService(NotificationManager::class.java)
        return Shadow.extract(manager)
    }

    private fun advanceNotificationThrottle() {
        shadowOf(Looper.getMainLooper()).idleFor(
            GroupIntercomService.NOTIFICATION_MIN_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        )
    }

    private fun snapshotWithMessage(base: GroupSessionSnapshot, message: String) = GroupSessionSnapshot(
        phase = base.phase,
        operation = base.operation,
        networkAttempt = base.networkAttempt,
        view = base.view,
        local = base.local,
        participation = base.participation,
        code = base.code,
        host = base.host,
        message = message,
        matches = base.matches,
        names = base.names,
        removed = base.removed,
        channelSwitching = base.channelSwitching,
        pendingSwitchTarget = base.pendingSwitchTarget,
        terminalReason = base.terminalReason,
        mode = base.mode,
        inviteCode = base.inviteCode,
        requireApproval = base.requireApproval,
        pendingJoinRequests = base.pendingJoinRequests,
        networkMediaState = base.networkMediaState,
        activeSpeakerIds = base.activeSpeakerIds,
        activeTransport = base.activeTransport,
        transportSwitching = base.transportSwitching,
        transportEpoch = base.transportEpoch,
        transportReason = base.transportReason,
        cloudOffline = base.cloudOffline
    )

    private fun startIntent(code: String? = null) =
        Intent(ApplicationProvider.getApplicationContext(), TestService::class.java)
            .setAction(GroupIntercomService.ACTION_START_GROUP)
            .apply { if (code != null) putExtra(GroupIntercomService.EXTRA_GROUP_CODE, code) }

    @Test fun cancellingWhileIdentityLoadsCannotStartALateRoom() {
        val controller = Robolectric.buildService(TestService::class.java).create()
        try {
            val service = controller.get()
            val states = mutableListOf<GroupServiceState>()
            service.addGroupListener(states::add)
            service.onStartCommand(startIntent(), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(states.last().busy)
            service.groupAction(GroupSessionEvent.Leave)
            identity.complete(UUID.randomUUID().toString())
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(created.isEmpty())
            assertEquals("已取消", states.last().message)
            assertFalse(states.last().busy)
        } finally { controller.destroy() }
    }

    @Test fun nullIntentAndInvalidCodeNeverAcquireAMicrophoneOrCreateARoom() {
        val controller = Robolectric.buildService(TestService::class.java).create()
        try {
            val service = controller.get()
            assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
            service.onStartCommand(startIntent("123"), 0, 2)
            identity.complete(UUID.randomUUID().toString())
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(created.isEmpty())
        } finally { controller.destroy() }
    }

    @Test fun startingAgainDoesNotReplaceAnActiveRuntimeAndDestroyClosesIt() {
        val controller = Robolectric.buildService(TestService::class.java).create()
        val service = controller.get()
        identity.complete(UUID.randomUUID().toString())
        service.onStartCommand(startIntent(), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, created.size)
        service.onStartCommand(startIntent(), 0, 2)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, created.size)
        controller.destroy()
        assertTrue(created.single().closed)
    }

    @Test fun newInstallUsesAStableDistinguishableMemberName() {
        savedNickname = ""
        val controller = Robolectric.buildService(TestService::class.java).create()
        try {
            identity.complete("00000000-0000-0000-0000-000000abc123")
            controller.get().onStartCommand(startIntent(), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("骑士 ABC123", created.single().nickname)
        } finally { controller.destroy() }
    }

    @Test fun endedRoomStaysBusyUntilAsynchronousCleanupCompletes() {
        val controller = Robolectric.buildService(TestService::class.java).create()
        try {
            val service = controller.get()
            val states = mutableListOf<GroupServiceState>()
            service.addGroupListener(states::add)
            identity.complete(UUID.randomUUID().toString())
            service.onStartCommand(startIntent(), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            val runtime = created.single()
            runtime.deferCleanup = true
            service.groupAction(GroupSessionEvent.Leave)
            assertEquals(GroupPhase.IDLE, runtime.snapshot.phase)
            assertTrue(states.last().busy)
            service.onStartCommand(startIntent(), 0, 2)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, created.size)
            runtime.completeCleanup()
            assertFalse(states.last().busy)
            assertEquals(GroupPhase.IDLE, states.last().snapshot?.phase)
        } finally { controller.destroy() }
    }

    @Test fun previewManifestExposesOnlyTheGroupLauncherAndService() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val manager = context.packageManager
        val launcher = manager.getLaunchIntentForPackage(context.packageName)
        assertEquals(GroupActivity::class.java.name, launcher?.component?.className)
        assertThrows(PackageManager.NameNotFoundException::class.java) {
            manager.getServiceInfo(ComponentName(context, IntercomService::class.java), 0)
        }
        assertFalse(manager.getServiceInfo(ComponentName(context, GroupIntercomService::class.java), 0).exported)
    }

    @Test fun foregroundNotificationReflectsChannelWithoutLeakingCodeAndTerminalNotificationsLifecycle() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val controller = Robolectric.buildService(TestService::class.java).create()
        try {
            val service = controller.get()
            val hostId = UUID(0, 1).toString()
            val peerId = UUID(0, 2).toString()
            identity.complete(hostId)
            service.onStartCommand(startIntent(), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            val runtime = created.single()
            val codeDigits = runtime.snapshot.code!!.digits

            val publicNotification = shadowOf(notificationManager).getNotification(GroupIntercomService.NOTIFICATION_ID)
            assertNotNull(publicNotification)
            assertEquals(Notification.VISIBILITY_PUBLIC, publicNotification.visibility)
            assertEquals("摩声群组 · 公共频道", publicNotification.extras.getString(Notification.EXTRA_TITLE))
            assertFalse(publicNotification.extras.getString(Notification.EXTRA_TITLE).orEmpty().contains(codeDigits))
            assertFalse(publicNotification.extras.getString(Notification.EXTRA_TEXT).orEmpty().contains(codeDigits))

            runtime.dispatch(GroupSessionEvent.HostReady(runtime.snapshot.operation!!))
            service.groupAction(GroupSessionEvent.SwitchChannel(GroupChannel.Rider))
            advanceNotificationThrottle()
            val riderNotification = shadowOf(notificationManager).getNotification(GroupIntercomService.NOTIFICATION_ID)
            assertEquals("摩声群组 · 领队频道", riderNotification.extras.getString(Notification.EXTRA_TITLE))

            val roomKey = runtime.snapshot.view!!.key
            val hostLease = runtime.snapshot.local!!
            val peerLease = GroupMemberLease(peerId, UUID(0, 22).toString(), 2, 1)
            val privateId = UUID(0, 99).toString()
            val privateRoster = GroupRoster(
                key = roomKey,
                hostId = hostId,
                publication = 2,
                ended = false,
                members = listOf(
                    GroupMember(hostLease, role = GroupRole.OWNER, channel = GroupChannel.Private(privateId), channelRevision = 3),
                    GroupMember(peerLease, role = GroupRole.MEMBER, channel = GroupChannel.Private(privateId), channelRevision = 3)
                ),
                links = emptyList(),
                names = mapOf(hostId to "测试骑士", peerId to "头车阿明")
            )
            val privateSnap = GroupSessionSnapshot(
                GroupPhase.IN_ROOM, runtime.snapshot.operation, null, privateRoster, hostLease,
                runtime.snapshot.participation, runtime.snapshot.code, true, "已与 头车阿明 建立 1:1 私聊",
                emptyList(), privateRoster.names, emptySet()
            )
            runtime.simulateSnapshot(privateSnap)
            advanceNotificationThrottle()
            val privateNotification = shadowOf(notificationManager).getNotification(GroupIntercomService.NOTIFICATION_ID)
            assertEquals("摩声群组 · 私聊（头车阿明）", privateNotification.extras.getString(Notification.EXTRA_TITLE))

            val reconnectingSnap = GroupSessionSnapshot(
                GroupPhase.RECONNECTING, runtime.snapshot.operation, null, privateRoster, hostLease,
                runtime.snapshot.participation, runtime.snapshot.code, true, "离线网络已断开，正在恢复原房间",
                emptyList(), privateRoster.names, emptySet()
            )
            runtime.simulateSnapshot(reconnectingSnap)
            advanceNotificationThrottle()
            val reconnectingNotification = shadowOf(notificationManager).getNotification(GroupIntercomService.NOTIFICATION_ID)
            assertEquals("摩声群组 · 私聊（头车阿明） · 恢复中", reconnectingNotification.extras.getString(Notification.EXTRA_TITLE))

            service.groupAction(GroupSessionEvent.Leave)
            assertNull(shadowOf(notificationManager).getNotification(GroupIntercomService.TERMINAL_NOTIFICATION_ID))

            val terminalCases = listOf(
                GroupTerminalReason.HOST_ENDED to "摩声群组 · 房间已结束",
                GroupTerminalReason.REMOVED to "摩声群组 · 你已被移出房间",
                GroupTerminalReason.RECOVERY_EXPIRED to "摩声群组 · 重连已超时"
            )
            terminalCases.forEachIndexed { index, (reason, expectedTitle) ->
                service.onStartCommand(startIntent(), 0, index + 2)
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(shadowOf(notificationManager).getNotification(GroupIntercomService.TERMINAL_NOTIFICATION_ID))
                val currentRuntime = created.last()
                val terminalSnap = GroupSessionSnapshot(
                    GroupPhase.IDLE, null, null, null, null, GroupParticipation(), null, false,
                    "终态说明", emptyList(), emptyMap(), emptySet(), terminalReason = reason
                )
                currentRuntime.simulateTermination(terminalSnap)
                val terminalNotification = shadowOf(notificationManager).getNotification(GroupIntercomService.TERMINAL_NOTIFICATION_ID)
                assertNotNull(terminalNotification)
                assertEquals(expectedTitle, terminalNotification.extras.getString(Notification.EXTRA_TITLE))
                assertEquals(Notification.VISIBILITY_PUBLIC, terminalNotification.visibility)
                assertEquals(0, terminalNotification.flags and Notification.FLAG_ONGOING_EVENT)
                assertTrue((terminalNotification.flags and Notification.FLAG_AUTO_CANCEL) != 0)
            }
        } finally { controller.destroy() }
    }

    @Test fun firstForegroundNotificationIsImmediateAndDeduplicatedBeforeIdentityResolves() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val controller = Robolectric.buildService(TestService::class.java).create()
        try {
            val service = controller.get()
            service.onStartCommand(startIntent(), 0, 1)

            val foreground = checkNotNull(shadowOf(service).lastForegroundNotification)
            assertEquals(GroupIntercomService.NOTIFICATION_ID, shadowOf(service).lastForegroundNotificationId)
            assertEquals("motocom_group", foreground.channelId)
            assertEquals("摩声群组 · 准备中", foreground.extras.getString(Notification.EXTRA_TITLE))
            assertEquals("正在准备本地群组", foreground.extras.getString(Notification.EXTRA_TEXT))
            assertEquals(Notification.VISIBILITY_PUBLIC, foreground.visibility)
            assertTrue((foreground.flags and Notification.FLAG_ONGOING_EVENT) != 0)
            assertNotNull(foreground.contentIntent)
            assertEquals(1, notificationShadow().notifyCalls.size)
            assertEquals(GroupIntercomService.NOTIFICATION_ID, notificationShadow().notifyCalls.single().first)

            identity.complete(UUID.randomUUID().toString())
            shadowOf(Looper.getMainLooper()).idle()
            val firstRoomNotification =
                shadowOf(notificationManager).getNotification(GroupIntercomService.NOTIFICATION_ID)
            assertEquals("摩声群组 · 公共频道", firstRoomNotification.extras.getString(Notification.EXTRA_TITLE))
            assertEquals(2, notificationShadow().notifyCalls.size)
        } finally { controller.destroy() }
    }

    @Test fun duplicateNotificationContentDoesNotRepost() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val controller = Robolectric.buildService(TestService::class.java).create()
        try {
            val service = controller.get()
            identity.complete(UUID.randomUUID().toString())
            service.onStartCommand(startIntent(), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            val runtime = created.single()
            advanceNotificationThrottle()

            val callsBefore = notificationShadow().notifyCalls.size
            val before = checkNotNull(
                shadowOf(notificationManager).getNotification(GroupIntercomService.NOTIFICATION_ID)
            )
            runtime.simulateSnapshot(runtime.snapshot)
            assertEquals(callsBefore, notificationShadow().notifyCalls.size)

            shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
            assertEquals(callsBefore, notificationShadow().notifyCalls.size)
            val after = checkNotNull(
                shadowOf(notificationManager).getNotification(GroupIntercomService.NOTIFICATION_ID)
            )
            assertEquals(before.extras.getString(Notification.EXTRA_TITLE), after.extras.getString(Notification.EXTRA_TITLE))
            assertEquals(before.extras.getString(Notification.EXTRA_TEXT), after.extras.getString(Notification.EXTRA_TEXT))
        } finally { controller.destroy() }
    }

    @Test fun highFrequencyChangesAreThrottledAndTailStateIsFlushed() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val controller = Robolectric.buildService(TestService::class.java).create()
        try {
            val service = controller.get()
            identity.complete(UUID.randomUUID().toString())
            service.onStartCommand(startIntent(), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            val runtime = created.single()
            advanceNotificationThrottle()

            val callsBefore = notificationShadow().notifyCalls.size
            val base = runtime.snapshot
            repeat(20) { index ->
                runtime.simulateSnapshot(snapshotWithMessage(base, "高频状态 $index"))
            }
            assertEquals(callsBefore + 1, notificationShadow().notifyCalls.size)
            assertEquals(
                "高频状态 0",
                shadowOf(notificationManager).getNotification(GroupIntercomService.NOTIFICATION_ID)
                    .extras.getString(Notification.EXTRA_TEXT)
            )

            shadowOf(Looper.getMainLooper()).idleFor(
                GroupIntercomService.NOTIFICATION_MIN_INTERVAL_MS - 1,
                TimeUnit.MILLISECONDS
            )
            assertEquals(callsBefore + 1, notificationShadow().notifyCalls.size)
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MILLISECONDS)
            assertEquals(callsBefore + 2, notificationShadow().notifyCalls.size)
            assertEquals(
                "高频状态 19",
                shadowOf(notificationManager).getNotification(GroupIntercomService.NOTIFICATION_ID)
                    .extras.getString(Notification.EXTRA_TEXT)
            )
        } finally { controller.destroy() }
    }

    @Test fun terminalAndErrorNotificationsAreNotDelayedByThrottle() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val controller = Robolectric.buildService(TestService::class.java).create()
        try {
            val service = controller.get()
            identity.complete(UUID.randomUUID().toString())
            service.onStartCommand(startIntent(), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            val runtime = created.single()
            advanceNotificationThrottle()

            val base = runtime.snapshot
            runtime.simulateSnapshot(snapshotWithMessage(base, "状态 A"))
            val afterA = notificationShadow().notifyCalls.size
            runtime.simulateSnapshot(snapshotWithMessage(base, "状态 B"))
            assertEquals(afterA, notificationShadow().notifyCalls.size)

            service.onStartCommand(startIntent("123"), 0, 2)
            assertEquals(
                "请输入六位数字房间码",
                shadowOf(notificationManager).getNotification(GroupIntercomService.NOTIFICATION_ID)
                    .extras.getString(Notification.EXTRA_TEXT)
            )
            assertEquals(afterA + 1, notificationShadow().notifyCalls.size)
            shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
            assertEquals(afterA + 1, notificationShadow().notifyCalls.size)

            val terminal = GroupSessionSnapshot(
                GroupPhase.IDLE, null, null, null, null, GroupParticipation(), null, false,
                "房主已结束全队对讲", emptyList(), emptyMap(), emptySet(),
                terminalReason = GroupTerminalReason.HOST_ENDED
            )
            runtime.simulateTermination(terminal)
            val terminalNotification =
                shadowOf(notificationManager).getNotification(GroupIntercomService.TERMINAL_NOTIFICATION_ID)
            assertNotNull(terminalNotification)
            assertEquals("摩声群组 · 房间已结束", terminalNotification.extras.getString(Notification.EXTRA_TITLE))
            val afterTerminal = notificationShadow().notifyCalls.size
            shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
            assertEquals(afterTerminal, notificationShadow().notifyCalls.size)
        } finally { controller.destroy() }
    }
}
