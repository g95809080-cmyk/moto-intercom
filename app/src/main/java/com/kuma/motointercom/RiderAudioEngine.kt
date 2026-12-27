package com.kuma.motointercom

import android.Manifest
import android.os.SystemClock
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.kuma.motointercom.DiagnosticLog as Log
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.NetworkMonitorAutoDetect
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.Closeable
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal data class RiderMediaSessionCallbacks(
    val onLocalSdpGenerated: (sdpJson: String) -> Unit,
    val onLocalIceCandidateGenerated: (candidateJson: String) -> Unit,
    val onConnectionStateChanged: (PeerConnection.PeerConnectionState) -> Unit = {},
    val onRemoteAudioTrack: (AudioTrack) -> Unit = {},
    val onAudioLevelChanged: (Float) -> Unit = {},
    val onError: (Throwable) -> Unit = {},
    val isSessionCurrent: () -> Boolean,
    val freezeConnectionLoss: (() -> ConnectionLossObservation?)? = null,
    val onConnectionStateObserved: ((NativeConnectionObservation) -> Unit)? = null,
    val controlIsOpen: () -> Boolean = { true },
    val initialPlaybackMuted: Boolean = false,
    val onAudibleRemoteFrame: ((ByteArray) -> Unit)? = null
)

internal interface RiderMediaSession : Closeable {
    fun createOffer()
    fun createAnswer(remoteSdpJson: String)
    fun setRemoteAnswer(remoteSdpJson: String)
    fun addRemoteIceCandidate(candidateJson: String)
    fun queryEvidence(callback: (RiderMediaEvidence?) -> Unit) = callback(null)
    fun queryAudioIoRoute(callback: (RiderAudioIoRouteSnapshot?) -> Unit) = callback(null)
    fun setPlaybackMuted(muted: Boolean) = Unit
}

internal enum class RiderMediaMode(val maxSessions: Int) {
    SINGLE(1), GROUP(3)
}

internal data class RiderAudioIoRouteSnapshot(
    val connected: Boolean,
    val fresh: Boolean,
    val inputType: Int?,
    val outputType: Int?,
    val sampledAtElapsedRealtimeMs: Long
) {
    val bluetoothReady: Boolean get() = fresh && bluetoothAudioType(inputType) && bluetoothAudioType(outputType)
    private fun bluetoothAudioType(type: Int?) = type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
}

internal interface RiderMediaEngine : Closeable {
    fun updateAudioControls(controls: VersionedAudioControls)
    fun openSession(callbacks: RiderMediaSessionCallbacks): RiderMediaSession
    fun suspendAudio() = Unit
    fun resumeAudio() = Unit
}

internal fun runAllCleanupSteps(vararg steps: () -> Unit) {
    var failure: Throwable? = null
    steps.forEach { step ->
        runCatching(step).exceptionOrNull()?.let {
            if (failure == null) failure = it else failure?.addSuppressed(it)
        }
    }
    failure?.let { throw it }
}

/**
 * Online-runtime audio platform owner with one replaceable WebRTC media session.
 *
 * The audio device module, factory, local source/track, and VOX state stay alive
 * until the online runtime stops. PeerConnection and signaling callbacks belong
 * to the current [RiderMediaSession].
 */
internal class RiderAudioEngine(
    context: Context,
    private val onEngineError: (Throwable) -> Unit = {},
    private val isRuntimeCurrent: () -> Boolean = { true },
    initialAudioControls: VersionedAudioControls = VersionedAudioControls(
        revision = 0,
        settings = AudioControlSettings()
    ),
    private val onVoxStateChanged: (VersionedAudioControls, VoxRuntimeState) -> Unit = { _, _ -> },
    private val mediaMode: RiderMediaMode = RiderMediaMode.SINGLE,
    private val onDisposed: () -> Unit = {},
    private val onDisposeFailed: (Throwable) -> Unit = {},
    private val rtc: ExecutorService = Executors.newSingleThreadExecutor(),
    private val disposePeerConnection: (PeerConnection?) -> Unit = { it?.dispose() },
    private val preFilterEnabled: Boolean = true,
    private val automaticGainControlEnabled: Boolean = true,
    private val agcResidualProtectionEnabled: Boolean = automaticGainControlEnabled
) : RiderMediaEngine {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private val rtcSessions = mutableSetOf<MediaSession>()
    private var deferredSessionDisposeFailure: Throwable? = null
    private val closed = AtomicBoolean(false)
    private val captureFailed = AtomicBoolean(false)
    private val ioEvidence = RiderAudioIoEvidence()
    private val recordingOwner = NativeAudioProducerOwner()
    private val windNoiseFilter = WindNoiseFilter()
    private val breathPopSuppressor = BreathPopSuppressor()
    private val voxVoiceEvidence = VoxVoiceEvidence()
    private val agcWindFloorGuard = AgcWindFloorGuard()
    private val pcmFormatLogged = AtomicBoolean(false)
    private val audioControlLock = Any()
    private var versionedAudioControls = initialAudioControls.normalized()
    private var audioControls = versionedAudioControls.settings
    private val rnnoiseEnabled = initialAudioControls.settings.rnnoiseEnabled
    private var rnnoise: RnNoiseProcessor? = null
    // Accessed only under audioControlLock, after the current-producer check.
    private var rnnoiseRevision = Long.MIN_VALUE
    private var rnnoiseProducer: Thread? = null
    private var rnnoiseSending = false
    private var rnnoiseResetPending = true
    private var rnnoiseFrames = 0L
    private var rnnoiseTotalNs = 0L
    private var rnnoiseMaxNs = 0L
    private var rnnoiseSlowFrames = 0L
    private var voxGate = VoxGate(
        enabled = audioControls.voxEnabled,
        sensitivity = audioControls.voxSensitivity
    )
    private var gateState = voxGate.currentState()
    private var lastPublishedVoxSnapshot: Pair<VersionedAudioControls, VoxRuntimeState>? = null
    private var engineState = EngineState.INITIALIZING
    private var lastAudioLevelAt = 0L
    private var lastVoxLogAt = 0L
    private val sessionLock = Any()
    // Device operations may synchronously join the native PCM thread. Neither native producer
    // takes this mutex; session registration/removal uses a separate lock.
    private val audioIoLock = Any()
    @Volatile private var activeSessions: List<MediaSession> = emptyList()
    private val audioIoGate = AudioIoGate(audioIoLock, mediaMode == RiderMediaMode.SINGLE,
        { work -> runRtc(allowClosed = true, block = work) }, ::applyNativeAudioIo)
    private val audioSuspended get() = !audioIoGate.allows(audioIoGate.revision())

    init {
        runRtc { initializeRtc() }
    }

    override fun updateAudioControls(controls: VersionedAudioControls) {
        if (closed.get()) return
        val normalized = controls.normalized()
        val accepted = synchronized(audioControlLock) {
            if (closed.get()) return@synchronized false
            if (normalized.revision <= versionedAudioControls.revision) {
                return@synchronized false
            }
            require(normalized.settings.rnnoiseEnabled == rnnoiseEnabled) { "停止摩声后再切换降噪模式" }
            if (audioControls.muted != normalized.settings.muted ||
                audioControls.voxEnabled != normalized.settings.voxEnabled) {
                rnnoiseResetPending = true
                windNoiseFilter.reset()
                breathPopSuppressor.reset()
                voxVoiceEvidence.reset()
                agcWindFloorGuard.reset()
            }
            if (
                audioControls.voxEnabled != normalized.settings.voxEnabled ||
                audioControls.voxSensitivity != normalized.settings.voxSensitivity
            ) {
                voxGate.updateSettings(
                    enabled = normalized.settings.voxEnabled,
                    sensitivity = normalized.settings.voxSensitivity
                )
                gateState = voxGate.currentState()
            }
            versionedAudioControls = normalized
            audioControls = normalized.settings
            true
        }
        if (!accepted) return
        publishCurrentVoxState()
    }

    override fun suspendAudio() {
        synchronized(audioIoLock) {
            audioIoGate.request(false)
            revokeNativeProducers()
        }
    }

    private fun revokeNativeProducers() {
        recordingOwner.authorize(false) { NativeCaptureDiagnostics.currentProducer(audioDeviceModule, true) }
        activeSessions.forEach { it.playout.pause() }
        ioEvidence.recording(false)
        ioEvidence.playing(false)
    }

    override fun resumeAudio() {
        audioIoGate.request(true)
    }

    private fun applyNativeAudioIo(enabled: Boolean) {
        if (engineState != EngineState.READY) return
        Log.i(TAG, "ADM I/O apply enabled=$enabled revision=${audioIoGate.revision()}")
        if (!enabled) revokeNativeProducers()
        else {
            recordingOwner.authorize(true)
        }
        rtcSessions.filter { !it.closed.get() || !enabled }.forEach {
            it.peerConnection?.setAudioRecording(enabled)
            it.peerConnection?.setAudioPlayout(false)
        }
        // Pinned m125.4 cannot restart Android ADM playout after stopping it.
        // Its NullAudioPoller keeps decoding/reverse AEC processing; the public sink owns output.
        // m125.4 SetRecording(true) does not reinitialize Android ADM after StopRecording.
        // A real interruption toggles the sending track, whose OnMuteStreamChanged reinitializes it.
        // VOX/manual mute still act only on PCM and never disable this track.
        localAudioTrack?.setEnabled(enabled)
        if (enabled) activeSessions.forEach { it.playout.resume(audioIoGate.revision()) }
        audioDeviceModule?.setMicrophoneMute(!enabled)
        audioDeviceModule?.setSpeakerMute(!enabled)
        Log.i(TAG, "ADM I/O applied enabled=$enabled; ${NativeCaptureDiagnostics.describe(audioDeviceModule)}")
    }

    private fun initializeRtc() {
        try {
            require(hasRequiredPermissions(appContext)) { "缺少 RECORD_AUDIO 运行时权限" }
            if (rnnoiseEnabled) rnnoise = RnNoiseProcessor()
            initFactory()
            createLocalAudioTrack()
            engineState = EngineState.READY
        } catch (t: Throwable) {
            engineState = EngineState.FAILED
            runCatching(::disposePlatformResources).exceptionOrNull()?.let { cleanupError ->
                recordDeferredSessionDisposeFailure(cleanupError)
                t.addSuppressed(cleanupError)
            }
            postEngineError(t)
        }
    }

    override fun openSession(callbacks: RiderMediaSessionCallbacks): RiderMediaSession {
        check(!closed.get()) { "WebRTC engine is closed" }
        val session = MediaSession(callbacks)
        synchronized(sessionLock) {
            check(!closed.get() && isRuntimeCurrent() && callbacks.isSessionCurrent()) { "media authorization is stale" }
            check(activeSessions.size < mediaMode.maxSessions) { "WebRTC media session capacity reached" }
            activeSessions = activeSessions + session
        }
        runRtc(onFailure = session::postError) {
            initializeMediaSession(session)
        }
        return session
    }

    private fun initializeMediaSession(session: MediaSession) {
        if (!isActiveSession(session)) return
        try {
            requireEngineReady()
            audioIoGate.applyCurrent { enabled ->
                if (enabled) {
                    recordingOwner.authorize(true)
                }
                createPeerConnection(session)
                check(ownsSession(session)) { "media authorization revoked during creation" }
                if (enabled) session.playout.resume(audioIoGate.revision())
            }
            attachLocalAudioTrack(session)
            check(isActiveSession(session)) { "media authorization revoked during attachment" }
            session.state = MediaSessionState.READY
        } catch (t: Throwable) {
            session.state = MediaSessionState.FAILED
            runCatching { disposeMediaSession(session) }.exceptionOrNull()?.let { cleanupError ->
                recordDeferredSessionDisposeFailure(cleanupError)
                t.addSuppressed(cleanupError)
            }
            session.postError(t)
        }
    }

    private fun createOffer(session: MediaSession) {
        runSession(session) {
            requireSessionReady(session)
            Log.i(TAG, "createOffer 开始")
            peerConnectionOrThrow(session).createOffer(localSdpObserver(session), sdpConstraints())
        }
    }

    private fun createAnswer(session: MediaSession, remoteSdpJson: String) {
        runSession(session) {
            requireSessionReady(session)
            Log.i(TAG, "createAnswer 收到远端 Offer")
            setRemoteDescription(session, remoteSdpJson) {
                Log.i(TAG, "createAnswer 开始")
                peerConnectionOrThrow(session).createAnswer(localSdpObserver(session), sdpConstraints())
            }
        }
    }

    private fun setRemoteAnswer(session: MediaSession, remoteSdpJson: String) {
        runSession(session) {
            requireSessionReady(session)
            setRemoteDescription(session, remoteSdpJson) {}
        }
    }

    private fun addRemoteIceCandidate(session: MediaSession, candidateJson: String) {
        runSession(session) {
            requireSessionReady(session)
            try {
                val candidate = candidateFromJson(candidateJson)
                Log.i(TAG, "收到远端 ICE candidate: ${candidateSummary(candidate)}")
                if (session.remoteDescriptionSet) {
                    check(peerConnectionOrThrow(session).addIceCandidate(candidate)) {
                        "addIceCandidate 返回 false"
                    }
                    Log.i(TAG, "addIceCandidate 成功")
                } else {
                    session.pendingRemoteCandidates += candidate
                    Log.i(TAG, "addIceCandidate 等待远端描述")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "addIceCandidate 失败", t)
                throw t
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        audioIoGate.close()
        revokeNativeProducers()
        val sessions = synchronized(sessionLock) {
            activeSessions.also { activeSessions = emptyList() }
        }
        sessions.forEach { it.markClosed() }
        runRtc(
            allowClosed = true,
            onFailure = { error ->
                postEngineError(error)
                mainHandler.post { onDisposeFailed(error) }
            }
        ) {
            var disposeFailure: Throwable? = null
            try {
                engineState = EngineState.CLOSED
                runAllCleanupSteps(
                    { deferredSessionDisposeFailure?.let { throw it } },
                    { runAllCleanupSteps(*rtcSessions.toList().map { session ->
                        { disposeMediaSession(session) }
                    }.toTypedArray()) },
                    ::disposePlatformResources
                )
            } catch (t: Throwable) {
                disposeFailure = t
                Log.e(TAG, "WebRTC 资源关闭失败", t)
            } finally {
                rtc.shutdown()
                val failure = disposeFailure
                if (failure == null) {
                    mainHandler.post { onDisposed() }
                } else {
                    mainHandler.post { onDisposeFailed(failure) }
                }
            }
        }
    }

    private fun disposeMediaSession(session: MediaSession) = runAllCleanupSteps(
        session.playout::close,
        session::detachRemoteSink,
        { disposeMediaSessionResources(session) }
    )

    private fun disposeMediaSessionResources(session: MediaSession) {
        val peer = session.peerConnection
        session.peerConnection = null
        session.localAudioSender = null
        session.remoteDescriptionSet = false
        session.pendingRemoteCandidates.clear()
        try {
            disposePeerConnection(peer)
        } finally {
            rtcSessions.remove(session)
        }
    }

    private fun recordDeferredSessionDisposeFailure(error: Throwable) {
        val existing = deferredSessionDisposeFailure
        if (existing == null) deferredSessionDisposeFailure = error else if (existing !== error) existing.addSuppressed(error)
    }

    private fun disposePlatformResources() {
        val track = localAudioTrack
        val source = audioSource
        val connectionFactory = factory
        val deviceModule = audioDeviceModule
        localAudioTrack = null
        audioSource = null
        factory = null
        audioDeviceModule = null

        var failure: Throwable? = null
        fun dispose(action: () -> Unit) {
            runCatching(action).exceptionOrNull()?.let {
                if (failure == null) failure = it else failure?.addSuppressed(it)
            }
        }
        track?.let { dispose(it::dispose) }
        source?.let { dispose(it::dispose) }
        connectionFactory?.let { dispose(it::dispose) }
        deviceModule?.let { dispose(it::release) }
        synchronized(audioControlLock) {
            rnnoise?.let { dispose(it::close) }
            rnnoise = null
            rnnoiseSending = false
            rnnoiseProducer = null
            windNoiseFilter.reset()
            breathPopSuppressor.reset()
            voxVoiceEvidence.reset()
            agcWindFloorGuard.reset()
        }
        failure?.let { throw it }
    }

    private fun requireEngineReady() {
        check(engineState == EngineState.READY) { "WebRTC engine state=$engineState" }
    }

    private fun requireSessionReady(session: MediaSession) {
        requireEngineReady()
        check(session.state == MediaSessionState.READY) {
            "WebRTC media session state=${session.state}"
        }
    }

    private fun runSession(session: MediaSession, block: () -> Unit) {
        runRtc(onFailure = session::postError) {
            if (isActiveSession(session)) block()
        }
    }

    private fun isActiveSession(session: MediaSession): Boolean =
        ownsSession(session) &&
            isRuntimeCurrent() && session.callbacks.isSessionCurrent()

    private fun ownsSession(session: MediaSession): Boolean =
        !closed.get() && !session.closed.get() && session in activeSessions

    private fun runRtc(
        allowClosed: Boolean = false,
        onFailure: (Throwable) -> Unit = ::postEngineError,
        block: () -> Unit
    ) {
        try {
            rtc.execute {
                try {
                    if (allowClosed || !closed.get()) block()
                } catch (t: Throwable) {
                    onFailure(t)
                }
            }
        } catch (t: Throwable) {
            onFailure(t)
        }
    }

    private fun initFactory() = mediaStep("PeerConnectionFactory 初始化") {
        NetworkMonitorAutoDetect.setIncludeWifiDirect(true)
        initWebRtcOnce(appContext)

        audioDeviceModule = JavaAudioDeviceModule.builder(appContext)
            .setAudioFormat(AudioFormat.ENCODING_PCM_16BIT)
            .setAudioRecordStateCallback(object : JavaAudioDeviceModule.AudioRecordStateCallback {
                override fun onWebRtcAudioRecordStart() {
                    val thread = Thread.currentThread()
                    recordingOwner.start(thread, { NativeCaptureDiagnostics.isCurrentProducer(audioDeviceModule, true, thread) }) {
                        ioEvidence.recording(true)
                        pcmFormatLogged.set(false)
                        postRuntimeMain { Log.i(TAG, "ADM recording started; ${NativeCaptureDiagnostics.describe(audioDeviceModule)}; NS=${if (rnnoiseEnabled) "RNNoise" else "WebRTC-software"}") }
                    }
                }
                override fun onWebRtcAudioRecordStop() {
                    recordingOwner.stop(Thread.currentThread()) {
                        ioEvidence.recording(false)
                        postRuntimeMain { Log.i(TAG, "ADM recording stopped") }
                    }
                }
            })
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(error: String) = captureError("init", error)
                override fun onWebRtcAudioRecordStartError(code: JavaAudioDeviceModule.AudioRecordStartErrorCode, error: String) = captureError("start:$code", error)
                override fun onWebRtcAudioRecordError(error: String) = recordingOwner.current(Thread.currentThread()) { captureError("read", error) }
            })
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            // 低延迟优先；耳机/头盔链路里这比高保真更重要。
            .setUseLowLatency(true)
            // The build patch wires the SDK's unused public callback before native encoding.
            // Keep native tracks active: this pinned native build stops capture when all tracks mute.
            .setAudioRecordDataCallback { format, channels, rate, buffer ->
                val gate = audioIoGate.revision()
                try {
                    if (captureFailed.get() || !audioIoGate.allows(gate) || !recordingOwner.isCurrent(Thread.currentThread())) PcmTransmitGate.silence(buffer)
                    else {
                        ioEvidence.pcm(SystemClock.elapsedRealtime())
                        if (pcmFormatLogged.compareAndSet(false, true)) {
                            postRuntimeMain { Log.i(TAG, "ADM captured PCM format=$format rate=$rate channels=$channels") }
                        }
                        handleCapturedPcm(format, channels, rate, buffer, gate)
                    }
                } catch (error: Throwable) {
                    PcmTransmitGate.silence(buffer)
                    if (captureFailed.compareAndSet(false, true)) postEngineError(error)
                }
            }
            // Keep AEC; software NS is selected when creating the audio source below.
            // Declared hardware support cannot prove the effect was created/enabled on this input.
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(false)
            .setUseStereoInput(false)
            .setUseStereoOutput(false)
            .apply {
                // Both Beta modes share this request for a controlled comparison.
                // Android performs device-rate conversion; the callback verifies the actual format.
                if (BuildConfig.RNNOISE_BETA || rnnoiseEnabled) setInputSampleRate(48_000)
            }
            .createAudioDeviceModule()

        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDeviceModule)
            .createPeerConnectionFactory()
    }

    private fun captureError(stage: String, error: String) {
        recordingOwner.authorized {
            ioEvidence.recording(false)
            audioDeviceFailure("capture:$stage", error)
        }
    }

    private fun audioDeviceFailure(stage: String, error: String) {
        if (!closed.get() && !audioSuspended && captureFailed.compareAndSet(false, true)) {
            postEngineError(IllegalStateException("ADM $stage failed: $error"))
        }
    }

    private fun createPeerConnection(session: MediaSession) = mediaStep("PeerConnection 创建") {
        check(session.peerConnection == null) { "previous PeerConnection is still active" }
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            iceServers = emptyList()
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            candidateNetworkPolicy = PeerConnection.CandidateNetworkPolicy.ALL
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }

        session.peerConnection = factoryOrThrow().createPeerConnection(config, observer(session))
            ?: error("创建 PeerConnection 失败")
        rtcSessions.add(session)
        session.peerConnection!!.setAudioRecording(!audioSuspended)
        session.peerConnection!!.setAudioPlayout(false)
        localAudioTrack?.setEnabled(!audioSuspended)
        audioDeviceModule?.setMicrophoneMute(audioSuspended)
        audioDeviceModule?.setSpeakerMute(audioSuspended)
    }

    private fun createLocalAudioTrack() = mediaStep("local audio track 创建") {
        // 3A 开关：AEC 回声消除、ANS 噪声抑制、AGC 自动增益。
        // Pinned m125.4 maps software NS=true to its kHigh processing policy.
        // This configures the processing path; real wind-noise reduction still needs listening evidence.
        val constraints = MediaConstraints().apply {
            optional.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            optional.add(MediaConstraints.KeyValuePair("googEchoCancellation2", "true"))
            optional.add(MediaConstraints.KeyValuePair("googNoiseSuppression", (!rnnoiseEnabled).toString()))
            optional.add(MediaConstraints.KeyValuePair("googAutoGainControl", automaticGainControlEnabled.toString()))
            optional.add(MediaConstraints.KeyValuePair("googAutoGainControl2", automaticGainControlEnabled.toString()))
            optional.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
        }

        audioSource = factoryOrThrow().createAudioSource(constraints)
        Log.i(TAG, "Noise reduction=${if (rnnoiseEnabled) "RNNoise" else "WebRTC"}; capture48k=${BuildConfig.RNNOISE_BETA || rnnoiseEnabled}; AEC retained; AGC=$automaticGainControlEnabled")
        val initialApplication = synchronized(audioControlLock) {
            currentAudioControlApplicationLocked()
        }
        localAudioTrack = factoryOrThrow().createAudioTrack(AUDIO_TRACK_ID, audioSource).apply {
            setEnabled(true)
        }
        publishCurrentVoxState()
        Log.i(
            TAG,
            "VOX 初始化 enabled=${audioControls.voxEnabled} " +
                "sensitivity=${audioControls.voxSensitivity} " +
                "transmitEnabled=${initialApplication.trackVolume > 0.0}"
        )

    }

    private fun attachLocalAudioTrack(session: MediaSession) = mediaStep("local audio track attach") {
        session.localAudioSender = peerConnectionOrThrow(session).addTrack(
            localAudioTrack ?: error("local audio track 尚未初始化"),
            listOf(STREAM_ID)
        )
        setOpusBitrate(session.localAudioSender)
    }

    private fun handleCapturedPcm(format: Int, channels: Int, rate: Int, buffer: java.nio.ByteBuffer, gateRevision: Long) {
        if (closed.get() || !audioIoGate.allows(gateRevision) ||
            (format != AudioFormat.ENCODING_PCM_16BIT && !rnnoiseEnabled)) {
            PcmTransmitGate.silence(buffer)
            return
        }
        val now = SystemClock.elapsedRealtime()
        val result = synchronized(audioControlLock) {
            // The owner's synchronized lifecycle cannot acknowledge replacement while this
            // short detector/PCM update is in flight. No device operations run under either lock.
            synchronized(recordingOwner) {
                if (closed.get() || !audioIoGate.allows(gateRevision) || !recordingOwner.isCurrent(Thread.currentThread())) {
                    PcmTransmitGate.silence(buffer)
                    return
                }
                if (rnnoiseEnabled) {
                    check(format == AudioFormat.ENCODING_PCM_16BIT && rate == 48_000 && channels == 1 && buffer.remaining() == 960) {
                        "RNNoise 需要 48 kHz 单声道录音；请停止摩声后切回 WebRTC 降噪。当前 rate=$rate channels=$channels bytes=${buffer.remaining()}"
                    }
                }
                if (preFilterEnabled && !audioControls.muted) {
                    windNoiseFilter.process(buffer, rate, channels, gateRevision)
                    breathPopSuppressor.process(buffer, rate, channels, gateRevision)
                    voxVoiceEvidence.updateFrom(windNoiseFilter, buffer, rate, channels)
                } else {
                    windNoiseFilter.reset()
                    breathPopSuppressor.reset()
                    voxVoiceEvidence.reset()
                }
                val energy = PcmTransmitGate.approximateLevel(buffer)
                val decision = voxGate.update(energy, now, voxVoiceEvidence)
                gateState = decision.state
                val sending = effectiveTrackVolume(audioControls, decision.trackVolume) > 0.0
                // Controls and actual frame mutation share a lock, so an acknowledged mute
                // cannot leak a subsequent frame through a stale queued RTC task.
                if (closed.get() || !audioIoGate.allows(gateRevision) || !sending) {
                    PcmTransmitGate.silence(buffer)
                    agcWindFloorGuard.reset()
                    if (audioControls.muted) {
                        windNoiseFilter.reset()
                        breathPopSuppressor.reset()
                        voxVoiceEvidence.reset()
                    } else {
                        windNoiseFilter.resetFilterHistory()
                        breathPopSuppressor.resetFilterHistory()
                    }
                    if (rnnoiseSending) rnnoise?.reset()
                    rnnoiseSending = false
                } else {
                    if (preFilterEnabled) {
                        agcWindFloorGuard.process(
                            buffer = buffer,
                            evidence = voxVoiceEvidence,
                            rate = rate,
                            channels = channels,
                            revision = gateRevision,
                            sending = true,
                            agcEnabled = agcResidualProtectionEnabled
                        )
                    } else {
                        agcWindFloorGuard.reset()
                    }
                    if (rnnoiseEnabled) {
                        val processor = checkNotNull(rnnoise) { "RNNoise 尚未就绪" }
                        val producer = Thread.currentThread()
                        if (rnnoiseResetPending || rnnoiseRevision != gateRevision ||
                            rnnoiseProducer !== producer || !rnnoiseSending) {
                            processor.reset()
                            rnnoiseResetPending = false
                            rnnoiseRevision = gateRevision
                            rnnoiseProducer = producer
                        }
                        val started = SystemClock.elapsedRealtimeNanos()
                        processor.process(buffer, rate, channels)
                        val elapsed = SystemClock.elapsedRealtimeNanos() - started
                        rnnoiseSending = true
                        rnnoiseFrames++
                        rnnoiseTotalNs += elapsed
                        rnnoiseMaxNs = maxOf(rnnoiseMaxNs, elapsed)
                        if (elapsed > 10_000_000L) rnnoiseSlowFrames++
                        if (rnnoiseFrames % 1_000L == 0L) {
                            val diagnostic = "RNNoise frames=$rnnoiseFrames avgUs=${rnnoiseTotalNs / rnnoiseFrames / 1_000} maxUs=${rnnoiseMaxNs / 1_000} over10ms=$rnnoiseSlowFrames"
                            postRuntimeMain { Log.i(TAG, diagnostic) }
                        }
                        if (closed.get() || !audioIoGate.allows(gateRevision)) PcmTransmitGate.silence(buffer)
                    }
                }
                VoxSampleResult(
                    decision = decision,
                    controls = versionedAudioControls,
                    state = effectiveVoxRuntimeState(audioControls, decision.state),
                    trackVolume = effectiveTrackVolume(audioControls, decision.trackVolume),
                    energy = energy
                )
            }
        }
        val decision = result.decision
        val energy = result.energy
        if (decision.stateChanged) {
            Log.i(
                TAG,
                String.format(
                    Locale.US,
                    "VOX state=%s energy=%.1f noise=%.1f open=%.1f close=%.1f volume=%.1f",
                    decision.state,
                    energy,
                    decision.noiseFloor,
                    decision.openThreshold,
                    decision.closeThreshold,
                    result.trackVolume
                )
            )
        }
        publishCurrentVoxState()
        postAudioLevel(energy)
        logVoxSnapshot(now, energy, result)
    }

    private fun logVoxSnapshot(now: Long, energy: Double, result: VoxSampleResult) {
        if (now - lastVoxLogAt < VOX_LOG_INTERVAL_MS) return
        lastVoxLogAt = now
        val decision = result.decision
        Log.d(
            TAG,
            String.format(
                Locale.US,
                "VOX enabled=%s state=%s energy=%.1f noise=%.1f open=%.1f close=%.1f volume=%.1f",
                result.controls.settings.voxEnabled,
                result.state,
                energy,
                decision.noiseFloor,
                decision.openThreshold,
                decision.closeThreshold,
                result.trackVolume
            )
        )
    }

    private fun currentAudioControlApplicationLocked(): AudioControlApplication =
        AudioControlApplication(
            controls = versionedAudioControls,
            state = effectiveVoxRuntimeState(audioControls, gateState),
            trackVolume = trackVolumeForCurrentState(audioControls, gateState)
        )

    private fun publishCurrentVoxState() {
        synchronized(audioControlLock) {
            val application = currentAudioControlApplicationLocked()
            val snapshot = application.controls to application.state
            if (lastPublishedVoxSnapshot == snapshot) {
                return
            }
            lastPublishedVoxSnapshot = snapshot
            // Enqueue while holding the state lock so callbacks preserve state-transition order.
            postRuntimeMain {
                onVoxStateChanged(application.controls, application.state)
            }
        }
    }

    private fun postAudioLevel(db: Double) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAudioLevelAt < AUDIO_LEVEL_INTERVAL_MS) return
        lastAudioLevelAt = now
        val level = (db / PCM_DBFS_TO_APPROX_SPL_OFFSET).toFloat().coerceIn(0f, 1f)
        // Native stop joins this PCM thread while holding sessionLock.
        // Snapshot without that lock; delivery still validates the exact session on main.
        activeSessions.forEach { session ->
            postSessionMain(session) { session.callbacks.onAudioLevelChanged(level) }
        }
    }

    private fun localSdpObserver(session: MediaSession): SdpObserver = object : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {
            runSession(session) {
                requireSessionReady(session)
                Log.i(TAG, "${sdp.type} 创建成功: ${sdpSummary(sdp.description)}")
                val local = SessionDescription(sdp.type, forceOpus32k(sdp.description))
                peerConnectionOrThrow(session).setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        runSession(session) {
                            if (session.state != MediaSessionState.READY) return@runSession
                            Log.i(TAG, "setLocalDescription ${local.type} 成功: ${sdpSummary(local.description)}")
                            postSessionMain(session) {
                                session.callbacks.onLocalSdpGenerated(local.toJson())
                            }
                        }
                    }

                    override fun onSetFailure(error: String) {
                        runSession(session) {
                            reportSdpFailure(session, "setLocalDescription ${local.type} 失败: $error")
                        }
                    }
                }, local)
            }
        }

        override fun onSetSuccess() {
            runSession(session) { Unit }
        }

        override fun onCreateFailure(error: String) {
            runSession(session) { reportSdpFailure(session, "创建 SDP 失败: $error") }
        }

        override fun onSetFailure(error: String) {
            runSession(session) { reportSdpFailure(session, "设置 SDP 失败: $error") }
        }
    }

    private fun setRemoteDescription(
        session: MediaSession,
        remoteSdpJson: String,
        onSet: () -> Unit
    ) {
        try {
            val remote = sessionDescriptionFromJson(remoteSdpJson)
            Log.i(TAG, "setRemoteDescription ${remote.type} 开始: ${sdpSummary(remote.description)}")
            peerConnectionOrThrow(session).setRemoteDescription(object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    runSession(session) {
                        if (session.state != MediaSessionState.READY) return@runSession
                        Log.i(TAG, "setRemoteDescription 成功")
                        session.remoteDescriptionSet = true
                        session.pendingRemoteCandidates.forEach {
                            if (!peerConnectionOrThrow(session).addIceCandidate(it)) {
                                Log.e(TAG, "补交 ICE candidate 失败")
                            } else {
                                Log.i(TAG, "补交 ICE candidate 成功: ${candidateSummary(it)}")
                            }
                        }
                        session.pendingRemoteCandidates.clear()
                        onSet()
                    }
                }

                override fun onSetFailure(error: String) {
                    runSession(session) {
                        reportSdpFailure(session, "setRemoteDescription 失败: $error")
                    }
                }
            }, remote)
        } catch (t: Throwable) {
            Log.e(TAG, "setRemoteDescription 调用失败", t)
            throw t
        }
    }

    private fun observer(session: MediaSession): PeerConnection.Observer = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            runSession(session) {
                if (session.state != MediaSessionState.READY) return@runSession
                Log.i(TAG, "生成本地 ICE candidate: ${candidateSummary(candidate)}")
                postSessionMain(session) {
                    session.callbacks.onLocalIceCandidateGenerated(candidate.toJson())
                }
            }
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            val elapsedMs = SystemClock.elapsedRealtime()
            val wallMs = System.currentTimeMillis()
            if (!ownsSession(session)) return
            val observation = session.connectionObservations.capture(newState, elapsedMs, wallMs) {
                session.callbacks.freezeConnectionLoss?.invoke()
            } ?: return
            Log.i(TAG, "Native PeerConnection receipt state=$newState sequence=${observation.sequence} " +
                "capturedElapsed=$elapsedMs firstLossElapsed=${observation.firstLoss?.occurredAtElapsedMs}")
            runSession(session) {
                session.connected = newState == PeerConnection.PeerConnectionState.CONNECTED
                if (session.state != MediaSessionState.READY) return@runSession
                Log.i(TAG, "PeerConnection state=$newState")
                if (observation.sequence == observation.firstLossSequence && newState != PeerConnection.PeerConnectionState.CLOSED) {
                    session.peerConnection?.getStats { report ->
                        runSession(session) {
                            val pairId = report.statsMap.values.firstOrNull { it.type == "transport" }
                                ?.members?.get("selectedCandidatePairId") as? String
                            val pair = report.statsMap[pairId] ?: report.statsMap.values.firstOrNull {
                                it.type == "candidate-pair" && it.members["nominated"] == true
                            }
                            val local = report.statsMap[pair?.members?.get("localCandidateId") as? String]
                            val remote = report.statsMap[pair?.members?.get("remoteCandidateId") as? String]
                            Log.i(TAG, "ICE first-loss sequence=${observation.sequence} elapsed=$elapsedMs " +
                                "pair=${pair?.id} state=${pair?.members?.get("state")} " +
                                "rtt=${pair?.members?.get("currentRoundTripTime")} " +
                                "sent=${pair?.members?.get("bytesSent")} received=${pair?.members?.get("bytesReceived")} " +
                                "localType=${local?.members?.get("candidateType")} network=${local?.members?.get("networkType")} " +
                                "remoteType=${remote?.members?.get("candidateType")} protocol=${local?.members?.get("protocol")}")
                        }
                    }
                }
                postSessionMain(session) {
                    val observed = session.callbacks.onConnectionStateObserved
                    if (observed == null) session.callbacks.onConnectionStateChanged(newState)
                    else observed(observation)
                }
            }
        }

        override fun onTrack(transceiver: RtpTransceiver) {
            runSession(session) {
                if (session.state == MediaSessionState.READY) {
                    enableRemoteTrack(session, transceiver.receiver.track())
                }
            }
        }

        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            runSession(session) {
                if (session.state == MediaSessionState.READY) {
                    enableRemoteTrack(session, receiver.track())
                }
            }
        }

        override fun onAddStream(stream: MediaStream) {
            runSession(session) {
                if (session.state == MediaSessionState.READY) {
                    stream.audioTracks.forEach { enableRemoteTrack(session, it) }
                }
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) {
            runSession(session) {
                if (session.state == MediaSessionState.READY) Log.i(TAG, "Signaling state=$state")
            }
        }

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            runSession(session) {
                if (session.state == MediaSessionState.READY) Log.i(TAG, "ICE connection state=$state")
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) {
            runSession(session) {
                if (session.state == MediaSessionState.READY) Log.i(TAG, "ICE receiving=$receiving")
            }
        }

        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            runSession(session) {
                if (session.state == MediaSessionState.READY) Log.i(TAG, "ICE gathering state=$state")
            }
        }
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {
            runSession(session) { if (session.state == MediaSessionState.READY) Unit }
        }
        override fun onRemoveStream(stream: MediaStream) {
            runSession(session) { if (session.state == MediaSessionState.READY) Unit }
        }
        override fun onDataChannel(dataChannel: DataChannel) {
            runSession(session) { if (session.state == MediaSessionState.READY) Unit }
        }
        override fun onRenegotiationNeeded() {
            runSession(session) { if (session.state == MediaSessionState.READY) Unit }
        }
    }

    private fun enableRemoteTrack(session: MediaSession, track: MediaStreamTrack?) {
        if (track is AudioTrack && session.remoteAudioTrack?.id() != track.id()) {
            session.playout.pause()
            session.detachRemoteSink()
            session.remoteAudioTrack = track
            session.remoteTrackObserved = true
            track.setEnabled(true)
            track.addSink(session.playout)
            if (!audioSuspended) session.playout.resume(audioIoGate.revision())
            postSessionMain(session) { session.callbacks.onRemoteAudioTrack(track) }
        }
    }

    private fun reportSdpFailure(session: MediaSession, message: String) {
        if (engineState != EngineState.READY || session.state != MediaSessionState.READY) return
        val failure = IllegalStateException(message)
        Log.e(TAG, failure.message, failure)
        session.postError(failure)
    }

    private fun sdpConstraints(): MediaConstraints = MediaConstraints().apply {
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
    }

    private fun setOpusBitrate(sender: RtpSender?) {
        val parameters = sender?.parameters ?: return
        parameters.encodings.forEach {
            it.maxBitrateBps = OPUS_BITRATE_BPS
            it.minBitrateBps = OPUS_BITRATE_BPS
        }
        check(sender.setParameters(parameters)) { "Cannot configure Opus bitrate" }
    }

    private fun forceOpus32k(sdp: String): String {
        val lines = sdp.replace("\r\n", "\n").split('\n').filter { it.isNotEmpty() }.toMutableList()
        val opusPayload = lines.firstOrNull {
            it.startsWith("a=rtpmap:") && it.contains("opus/48000", ignoreCase = true)
        }?.substringAfter("a=rtpmap:")?.substringBefore(' ') ?: return sdp

        val audioIndex = lines.indexOfFirst { it.startsWith("m=audio ") }
        if (audioIndex >= 0) {
            val parts = lines[audioIndex].split(' ').toMutableList()
            val header = parts.take(3)
            val payloads = parts.drop(3).filterNot { it == opusPayload }
            lines[audioIndex] = (header + opusPayload + payloads).joinToString(" ")
        }

        val fmtpIndex = lines.indexOfFirst { it.startsWith("a=fmtp:$opusPayload") }
        if (fmtpIndex >= 0) {
            lines[fmtpIndex] = mergeOpusFmtp(lines[fmtpIndex])
        } else {
            val rtpmapIndex = lines.indexOfFirst { it.startsWith("a=rtpmap:$opusPayload") }
            lines.add(rtpmapIndex + 1, "a=fmtp:$opusPayload ${OPUS_FMTP}")
        }
        return lines.joinToString("\r\n", postfix = "\r\n")
    }

    private fun mergeOpusFmtp(line: String): String {
        val prefix = line.substringBefore(' ')
        val params = linkedMapOf<String, String>()
        line.substringAfter(' ', "").split(';').map { it.trim() }.filter { it.isNotEmpty() }
            .forEach {
                val key = it.substringBefore('=')
                val value = it.substringAfter('=', "")
                params[key] = value
            }
        OPUS_FMTP.split(';').map { it.trim() }.forEach {
            params[it.substringBefore('=')] = it.substringAfter('=', "")
        }
        return prefix + " " + params.entries.joinToString(";") {
            if (it.value.isEmpty()) it.key else "${it.key}=${it.value}"
        }
    }

    private fun factoryOrThrow(): PeerConnectionFactory =
        factory ?: error("PeerConnectionFactory 尚未初始化")

    private fun peerConnectionOrThrow(session: MediaSession): PeerConnection =
        session.peerConnection ?: error("PeerConnection 尚未初始化")

    private fun postEngineError(t: Throwable) {
        Log.e(TAG, "WebRTC audio platform error", t)
        postRuntimeMain { onEngineError(t) }
    }

    private fun postRuntimeMain(block: () -> Unit) {
        mainHandler.post {
            if (!closed.get() && isRuntimeCurrent()) block()
        }
    }

    private fun postSessionMain(session: MediaSession, block: () -> Unit) {
        mainHandler.post {
            if (
                !closed.get() &&
                isRuntimeCurrent() &&
                isActiveSession(session) &&
                session.callbacks.isSessionCurrent()
            ) {
                block()
            }
        }
    }

    private inline fun <T> mediaStep(name: String, block: () -> T): T {
        Log.i(TAG, "$name 开始")
        return try {
            block().also { Log.i(TAG, "$name 成功") }
        } catch (t: Throwable) {
            Log.e(TAG, "$name 失败", t)
            throw t
        }
    }

    private fun SessionDescription.toJson(): String = JSONObject()
        .put("type", type.canonicalForm())
        .put("sdp", description)
        .toString()

    private fun IceCandidate.toJson(): String = JSONObject()
        .put("sdpMid", sdpMid)
        .put("sdpMLineIndex", sdpMLineIndex)
        .put("candidate", sdp)
        .toString()

    private fun candidateSummary(candidate: IceCandidate): String =
        "mid=${candidate.sdpMid} mLine=${candidate.sdpMLineIndex} ${candidate.sdp}"

    private fun sdpSummary(sdp: String): String {
        val lines = sdp.lineSequence()
            .filter {
                it.startsWith("m=") ||
                    it.startsWith("c=") ||
                    it.startsWith("a=candidate:") ||
                    it.startsWith("a=ice-ufrag:")
            }
            .take(12)
            .toList()
        return lines.joinToString(" | ").ifBlank { "无候选摘要" }
    }

    private fun sessionDescriptionFromJson(json: String): SessionDescription {
        val obj = JSONObject(json)
        return SessionDescription(
            SessionDescription.Type.fromCanonicalForm(obj.getString("type")),
            obj.getString("sdp")
        )
    }

    private fun candidateFromJson(json: String): IceCandidate {
        val obj = JSONObject(json)
        return IceCandidate(
            obj.getString("sdpMid"),
            obj.getInt("sdpMLineIndex"),
            obj.getString("candidate")
        )
    }

    private inner class MediaSession(
        val callbacks: RiderMediaSessionCallbacks
    ) : RiderMediaSession {
        val closed = AtomicBoolean(false)
        val connectionObservations = NativeConnectionObservationSource(callbacks.controlIsOpen)
        @Volatile var state = MediaSessionState.INITIALIZING
        var peerConnection: PeerConnection? = null
        var localAudioSender: RtpSender? = null
        var remoteDescriptionSet = false
        val pendingRemoteCandidates = mutableListOf<IceCandidate>()
        @Volatile var rendering = false
        var connected = false
        var remoteTrackObserved = false
        var remoteAudioTrack: AudioTrack? = null // RTC queue owns attachment/removal.
        val playout = DecodedAudioPlayout(
            permits = { revision -> !closed.get() && this in activeSessions && !this@RiderAudioEngine.closed.get() && audioIoGate.allows(revision) },
            onAudibleFrame = callbacks.onAudibleRemoteFrame,
            onPlaying = { value ->
                rendering = value && !closed.get()
                ioEvidence.playing(!audioSuspended && activeSessions.any { it.rendering && !it.closed.get() })
            },
            onWritten = { ioEvidence.rendered(SystemClock.elapsedRealtime()) },
            onError = { error ->
                // Renderer invokes this only for its current lease; teardown errors cannot fail a replacement.
                if (this in activeSessions && !closed.get()) {
                    if (mediaMode == RiderMediaMode.SINGLE) {
                        audioDeviceFailure("playout", error.message ?: error.javaClass.simpleName)
                    } else {
                        postError(error)
                    }
                }
            }
        ).also { it.setMuted(callbacks.initialPlaybackMuted) }
        private val statsPending = AtomicBoolean(false)

        override fun queryAudioIoRoute(callback: (RiderAudioIoRouteSnapshot?) -> Unit) {
            runSession(this) {
                val sampledAt = SystemClock.elapsedRealtime()
                val gate = audioIoGate.revision()
                val native = ioEvidence.revision()
                val input = NativeCaptureDiagnostics.routedDeviceType(audioDeviceModule)
                val output = playout.snapshot()
                val wasFresh = audioIoGate.allows(gate) && output?.revision == gate &&
                    ioEvidence.ready(native, SystemClock.elapsedRealtime())
                val wasConnected = connected
                postSessionMain(this) {
                    callback(RiderAudioIoRouteSnapshot(
                        connected = wasConnected && audioIoGate.allows(gate),
                        fresh = wasFresh && SystemClock.elapsedRealtime() - sampledAt in 0..2_000 &&
                            audioIoGate.allows(gate) &&
                            playout.isCurrentRevision(gate) && ioEvidence.ready(native, SystemClock.elapsedRealtime()),
                        inputType = input,
                        outputType = output?.routedDeviceType,
                        sampledAtElapsedRealtimeMs = sampledAt
                    ))
                }
            }
        }

        fun detachRemoteSink() {
            remoteAudioTrack?.removeSink(playout)
            remoteAudioTrack = null
        }

        override fun queryEvidence(callback: (RiderMediaEvidence?) -> Unit) {
            if (!statsPending.compareAndSet(false, true)) return
            runSession(this) {
                val peer = peerConnection
                if (peer == null) { statsPending.set(false); return@runSession }
                val gate = audioIoGate.revision()
                val native = ioEvidence.revision()
                peer.getStats { report ->
                    runSession(this) {
                        val counters = audioRtpCounters(report.statsMap.values.map { Triple(it.id, it.type, it.members) })
                        val result = counters?.let { RiderMediaEvidence(it, connected, remoteTrackObserved,
                            audioIoGate.allows(gate) && playout.isCurrentRevision(gate) && ioEvidence.ready(native, SystemClock.elapsedRealtime()), gate, native) }
                        postSessionMain(this) {
                            statsPending.set(false)
                            callback(result?.copy(audioIoEnabled = result.audioIoEnabled && audioIoGate.allows(gate) && playout.isCurrentRevision(gate) &&
                                ioEvidence.ready(native, SystemClock.elapsedRealtime())))
                        }
                    }
                }
            }
        }

        override fun createOffer() = this@RiderAudioEngine.createOffer(this)

        override fun createAnswer(remoteSdpJson: String) =
            this@RiderAudioEngine.createAnswer(this, remoteSdpJson)

        override fun setRemoteAnswer(remoteSdpJson: String) =
            this@RiderAudioEngine.setRemoteAnswer(this, remoteSdpJson)

        override fun addRemoteIceCandidate(candidateJson: String) =
            this@RiderAudioEngine.addRemoteIceCandidate(this, candidateJson)

        override fun setPlaybackMuted(muted: Boolean) = playout.setMuted(muted)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            connectionObservations.retire()
            state = MediaSessionState.CLOSED
            // Release our renderer before removing the registry owner; this never holds sessionLock.
            playout.close()
            val shouldDispose = synchronized(sessionLock) {
                if (this in activeSessions) {
                    // Revoke native producers before dispose can stop their I/O threads.
                    // Keep this enqueue ordered before any replacement session initialization.
                    activeSessions = activeSessions - this
                    if (activeSessions.isEmpty()) {
                        revokeNativeProducers()
                        audioIoGate.invalidate()
                    }
                    runRtc(allowClosed = true, onFailure = { error ->
                        recordDeferredSessionDisposeFailure(error)
                        postEngineError(error)
                    }) {
                        disposeMediaSession(this)
                    }
                    true
                } else {
                    false
                }
            }
            if (!shouldDispose) return
        }

        fun markClosed() {
            connectionObservations.retire()
            if (closed.compareAndSet(false, true)) { state = MediaSessionState.CLOSED; playout.close() }
        }

        fun postError(t: Throwable) {
            Log.e(TAG, "WebRTC media session error", t)
            postSessionMain(this) { callbacks.onError(t) }
        }
    }

    private open inner class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {
            runRtc { Unit }
        }

        override fun onSetSuccess() {
            runRtc { Unit }
        }

        override fun onCreateFailure(error: String) {
            runRtc { Unit }
        }

        override fun onSetFailure(error: String) {
            runRtc { Unit }
        }
    }

    private enum class EngineState {
        INITIALIZING,
        READY,
        FAILED,
        CLOSED
    }

    private enum class MediaSessionState {
        INITIALIZING,
        READY,
        FAILED,
        CLOSED
    }

    private data class AudioControlApplication(
        val controls: VersionedAudioControls,
        val state: VoxRuntimeState,
        val trackVolume: Double
    )

    private data class VoxSampleResult(
        val decision: VoxGate.Decision,
        val controls: VersionedAudioControls,
        val state: VoxRuntimeState,
        val trackVolume: Double,
        val energy: Double
    )

    companion object {
        private const val TAG = "RiderAudioEngine"
        private const val STREAM_ID = "rider_audio_stream"
        private const val AUDIO_TRACK_ID = "rider_audio_track"
        private const val OPUS_BITRATE_BPS = 32_000
        private const val VOX_LOG_INTERVAL_MS = 1_000L
        private const val PCM_DBFS_TO_APPROX_SPL_OFFSET = 90.0
        private const val AUDIO_LEVEL_INTERVAL_MS = 80L
        private const val OPUS_FMTP =
            "minptime=10;useinbandfec=1;usedtx=1;maxaveragebitrate=32000;stereo=0;sprop-stereo=0"
        private val webRtcInitialized = AtomicBoolean(false)

        fun requiredPermissions(): Array<String> = arrayOf(Manifest.permission.RECORD_AUDIO)

        fun hasRequiredPermissions(context: Context): Boolean {
            return requiredPermissions().all {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                    context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }
        }

        private fun initWebRtcOnce(context: Context) {
            if (webRtcInitialized.compareAndSet(false, true)) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                        .createInitializationOptions()
                )
            }
        }
    }
}
