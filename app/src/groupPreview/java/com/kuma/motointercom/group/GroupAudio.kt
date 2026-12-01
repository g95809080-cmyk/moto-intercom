package com.kuma.motointercom.group

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.kuma.motointercom.*
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.io.Closeable

internal interface GroupAudioEffects : Closeable {
    fun open(lease: GroupMediaLease, offerer: Boolean)
    fun close(lease: GroupMediaLease)
    fun signal(lease: GroupMediaLease, message: GroupMessage)
    fun mute(value: Boolean)
    fun vox(value: Boolean)
    fun voxSensitivity(value: Int) = Unit
    fun block(peer: String, value: Boolean)
    fun selectRoute(value: AudioRouteSelection)
    fun poll()
}
/** One shared platform; peer slots never own the coordinator, route or engine. Main-thread owner. */
internal class GroupAudio(
    context: Context,
    private val snapshot: () -> GroupSessionSnapshot,
    private val dispatch: (GroupSessionEvent) -> Unit,
    private val isCurrent: () -> Boolean,
    initialRoute: AudioRouteSelection,
    initialControls: AudioControlSettings,
    private val onRouteLabel: (String) -> Unit,
    lifetime: GroupAudioLifetime
) : GroupAudioEffects {
    private val main = Handler(Looper.getMainLooper())
    private var closed = false
    private var routeReady = false
    private var audioAvailable = false
    @Volatile private var routeEpoch = 0L
    private var routeSelection = initialRoute
    private var controls = initialControls
    private var controlsRevision = 0L
    private val leases = mutableMapOf<String, GroupMediaLease>()
    private val previous = mutableMapOf<GroupMediaLease, RiderMediaEvidence>()
    private val speakerTracker = GroupLocalSpeakerTracker()
    private var speakerExpiryScheduled = false
    private val speakerExpiryTick = Runnable {
        speakerExpiryScheduled = false
        if (closed || !isCurrent()) return@Runnable
        publishSpeakers(speakerTracker.expireStale(SystemClock.elapsedRealtime()))
    }
    private val engine = RiderAudioEngine(context, onEngineError = { post { unavailable() } },
        isRuntimeCurrent = { !closed && isCurrent() }, initialAudioControls = VersionedAudioControls(0, controls),
        onVoxStateChanged = { versioned, voxState ->
            if (!closed && isCurrent() && versioned.revision == controlsRevision) {
                publishSpeakers(speakerTracker.onVoxStateChanged(voxState, SystemClock.elapsedRealtime()))
            }
        },
        mediaMode = RiderMediaMode.GROUP, onDisposed = lifetime::disposed, onDisposeFailed = lifetime::disposeFailed,
        ).also { lifetime.acquired() }
    private lateinit var coordinator: CommunicationAudioCoordinator
    private val route = try { AudioRouteController(context,
        onScoConnected = { onRouteLabel("蓝牙：$it") },
        onScoDisconnected = { unavailable(); coordinator.reapplyPreferredRoute() },
        onRouteInvalidated = {
            if (!closed && isCurrent()) { unavailable(); coordinator.reapplyPreferredRoute() }
        },
        onSpeakerFallback = { onRouteLabel("手机扬声器") },
        onEarpieceActive = { onRouteLabel("手机听筒") },
        onExternalAudioActive = { onRouteLabel(it) },
        onError = { unavailable() },
        onRouteReady = {
            if (!closed && isCurrent()) { routeReady = true; coordinator.onRouteReady() }
        }) } catch (error: Throwable) { engine.close(); throw error }
    private val media: GroupMediaController
    init {
        try {
        coordinator = CommunicationAudioCoordinator(engine, route, AndroidIntercomAudioFocus(context),
            AndroidIntercomPhoneState(context), activateRoute = {
                invalidateRoute(); route.select(routeSelection)
            }, onStateChanged = { state ->
                post {
                    if (state != AudioInterruptionState.NORMAL && coordinator.currentState() == state) unavailable()
                }
            })
        media = GroupMediaController(engine, { !closed && isCurrent() && snapshot().allows(it) },
            { coordinator.beginMediaSession() }, { invalidateRoute(); coordinator.endMediaSession() })
        coordinator.start()
        } catch (error: Throwable) {
            runCatching { if (::coordinator.isInitialized) coordinator.close() }
            runCatching { route.close() }; engine.close()
            throw error
        }
    }
    private fun post(action: () -> Unit) { main.post { if (!closed && isCurrent()) action() } }
    private fun publishSpeakers(changed: Set<String>?) {
        if (changed != null && !closed && isCurrent()) {
            dispatch(GroupSessionEvent.LocalSpeakersChanged(changed))
        }
        scheduleSpeakerExpiryIfNeeded()
    }
    private fun scheduleSpeakerExpiryIfNeeded() {
        if (closed || !isCurrent()) return
        if (speakerTracker.hasActiveSpeakers() && !speakerExpiryScheduled) {
            speakerExpiryScheduled = true
            main.postDelayed(speakerExpiryTick, SPEAKER_EXPIRY_CHECK_MS)
        }
    }
    private fun syncSpeakerContext() {
        val snap = snapshot()
        val selfId = snap.local?.deviceId
        publishSpeakers(
            speakerTracker.updateContext(
                selfId = selfId,
                muted = controls.muted,
                vox = controls.voxEnabled,
                available = audioAvailable,
                peerSessionActive = leases.isNotEmpty(),
                nowMs = SystemClock.elapsedRealtime()
            )
        )
    }
    private fun invalidateRoute() {
        routeReady = false
        routeEpoch++
        previous.clear()
        audioAvailable = false
        syncSpeakerContext()
    }
    private fun unavailable() {
        invalidateRoute()
        engine.suspendAudio()
        dispatch(GroupSessionEvent.AudioAvailable(false))
    }
    override fun open(lease: GroupMediaLease, offerer: Boolean) {
        var lastRemoteSampleMs = -REMOTE_SAMPLE_INTERVAL_MS
        val accepted = media.open(lease, RiderMediaSessionCallbacks(
            onLocalSdpGenerated = { json ->
                val obj = JSONObject(json)
                val message = if (obj.getString("type").equals("offer", true)) GroupMessage.Offer(lease.link, obj.getString("sdp"))
                    else GroupMessage.Answer(lease.link, obj.getString("sdp"))
                dispatch(GroupSessionEvent.Outgoing(lease, message))
            }, onLocalIceCandidateGenerated = { json ->
                val obj = JSONObject(json)
                dispatch(GroupSessionEvent.Outgoing(lease, GroupMessage.Candidate(lease.link,
                    obj.getString("sdpMid"), obj.getInt("sdpMLineIndex"), obj.getString("candidate"))))
            }, onConnectionStateChanged = {
                if (it == PeerConnection.PeerConnectionState.FAILED || it == PeerConnection.PeerConnectionState.DISCONNECTED) {
                    publishSpeakers(speakerTracker.removePeer(lease.peer.deviceId, SystemClock.elapsedRealtime()))
                    dispatch(GroupSessionEvent.MediaFailed(lease))
                }
            }, onAudibleRemoteFrame = frame@{ pcm ->
                val now = SystemClock.elapsedRealtime()
                if (now - lastRemoteSampleMs < REMOTE_SAMPLE_INTERVAL_MS) return@frame
                lastRemoteSampleMs = now
                val epoch = routeEpoch
                val db = pcm16ApproximateDb(pcm)
                post {
                    if (epoch != routeEpoch || SystemClock.elapsedRealtime() - now >= GroupLocalSpeakerTracker.DEFAULT_HOLD_MS ||
                        leases[lease.peer.deviceId] != lease || !snapshot().allows(lease)
                    ) return@post
                    publishSpeakers(speakerTracker.onRemoteAudioDb(lease.peer.deviceId, db, now))
                }
            }, onAudioLevelChanged = { level ->
                if (!closed && isCurrent() && leases[lease.peer.deviceId] == lease && snapshot().allows(lease)) {
                    publishSpeakers(speakerTracker.onLocalAudioLevel(level, SystemClock.elapsedRealtime()))
                }
            }, onError = {
                publishSpeakers(speakerTracker.removePeer(lease.peer.deviceId, SystemClock.elapsedRealtime()))
                dispatch(GroupSessionEvent.MediaFailed(lease))
            },
            isSessionCurrent = { !closed && isCurrent() && snapshot().allows(lease) }))
        if (accepted) {
            leases[lease.peer.deviceId] = lease
            syncSpeakerContext()
            if (offerer) media.offer(lease)
        }
    }
    override fun close(lease: GroupMediaLease) {
        previous.remove(lease)
        try {
            media.close(lease)
            if (leases[lease.peer.deviceId] == lease) {
                leases.remove(lease.peer.deviceId)
                publishSpeakers(speakerTracker.removePeer(lease.peer.deviceId, SystemClock.elapsedRealtime()))
                syncSpeakerContext()
            }
        } catch (error: Throwable) {
            unavailable()
            throw error
        }
    }
    override fun signal(lease: GroupMediaLease, message: GroupMessage) {
        fun sdp(type: String, value: String) = JSONObject().put("type", type).put("sdp", value).toString()
        when (message) {
            is GroupMessage.Offer -> media.answer(lease, sdp("offer", message.sdp))
            is GroupMessage.Answer -> media.remoteAnswer(lease, sdp("answer", message.sdp))
            is GroupMessage.Candidate -> media.candidate(lease, JSONObject().put("sdpMid", message.mid)
                .put("sdpMLineIndex", message.line).put("candidate", message.candidate).toString())
            else -> Unit
        }
    }
    override fun mute(value: Boolean) {
        controls = controls.copy(muted = value)
        updateControls()
        syncSpeakerContext()
    }
    override fun vox(value: Boolean) {
        controls = controls.copy(voxEnabled = value)
        updateControls()
        syncSpeakerContext()
    }
    override fun voxSensitivity(value: Int) {
        controls = controls.copy(voxSensitivity = value.coerceIn(MIN_VOX_SENSITIVITY, MAX_VOX_SENSITIVITY))
        updateControls()
    }
    private fun updateControls() { media.updateAudioControls(VersionedAudioControls(++controlsRevision, controls)) }
    override fun block(peer: String, value: Boolean) {
        media.block(peer, value)
        publishSpeakers(speakerTracker.setPeerBlocked(peer, value, SystemClock.elapsedRealtime()))
    }
    override fun selectRoute(value: AudioRouteSelection) {
        routeSelection = value; unavailable(); coordinator.reapplyPreferredRoute(force = true)
    }
    override fun poll() {
        val routeEvidence = route.evidence()
        val epoch = routeEpoch
        leases.values.toList().forEach { lease -> media.evidence(lease) { evidence ->
            if (closed || !isCurrent() || !snapshot().allows(lease) || epoch != routeEpoch || routeEvidence != route.evidence()) return@evidence
            val ready = routeEvidence.ready && routeReady && coordinator.currentState() == AudioInterruptionState.NORMAL
            if (evidence != null && (!evidence.audioIoEnabled || !ready)) {
                previous.remove(lease)
                audioAvailable = false
                syncSpeakerContext()
                dispatch(GroupSessionEvent.AudioAvailable(false)); return@evidence
            }
            if (evidence == null || !ready) return@evidence
            dispatch(GroupSessionEvent.AudioAvailable(true))
            if (closed || !isCurrent() || !snapshot().allows(lease)) return@evidence
            if (!audioAvailable) {
                audioAvailable = true
                syncSpeakerContext()
            }
            val before = previous.put(lease, evidence) ?: return@evidence
            if (before.counters.streamIds != evidence.counters.streamIds || before.gateRevision != evidence.gateRevision ||
                before.nativeRevision != evidence.nativeRevision) return@evidence
            dispatch(GroupSessionEvent.Evidence(GroupVoiceEvidence(lease, evidence.connected, evidence.remoteTrack,
                evidence.audioIoEnabled, ready, before.counters.sent, before.counters.received, evidence.counters.sent,
                evidence.counters.received, groupNowMs())))
        } }
    }
    override fun close() {
        if (closed) return
        closed = true
        speakerExpiryScheduled = false
        main.removeCallbacksAndMessages(null)
        leases.clear()
        previous.clear()
        val phone = coordinator.isPhoneCallActive()
        runAllCleanupSteps(media::close, coordinator::close, engine::close, { route.closeRoute(!phone) })
    }

    companion object {
        private const val REMOTE_SAMPLE_INTERVAL_MS = 80L
        private const val SPEAKER_EXPIRY_CHECK_MS = 250L
    }
}
