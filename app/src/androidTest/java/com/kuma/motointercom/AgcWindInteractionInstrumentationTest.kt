package com.kuma.motointercom

import android.Manifest
import android.media.AudioFormat
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.AudioTrackSink
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.AudioRecordDataCallback

/**
 * Deterministic synthetic wind + breath-pop + speech diagnostic comparing WebRTC AGC off/on
 * on the real native capture -> APM -> Opus encode/loopback/decode path.
 * Synthetic laboratory proxy; not road listening or real helmet acoustics.
 */
@RunWith(AndroidJUnit4::class)
class AgcWindInteractionInstrumentationTest {

    private data class Scenario(
        val id: String,
        val group: String,
        val preFilterWithWindAndBreath: Boolean,
        val productionPreFilterEnabled: Boolean,
        val voxEnabled: Boolean,
        val webrtcNs: Boolean,
        val webrtcAgc: Boolean,
        val agcResidualProtection: Boolean = webrtcAgc
    )

    private data class SegmentMetrics(
        val frames: Int,
        val samples: Long,
        val rate: Int,
        val channels: Int,
        val rms: Double,
        val dbfs: Double,
        val noiseFloorP10Dbfs: Double,
        val noiseFloorP50Dbfs: Double,
        val lowBandRms: Double,
        val speechBandRms: Double,
        val lowBandShare: Double
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("frames", frames)
            .put("samples", samples)
            .put("rate", rate)
            .put("channels", channels)
            .put("rms", round2(rms))
            .put("dbfs", round2(dbfs))
            .put("noiseFloorP10Dbfs", round2(noiseFloorP10Dbfs))
            .put("noiseFloorP50Dbfs", round2(noiseFloorP50Dbfs))
            .put("lowBandRms", round2(lowBandRms))
            .put("speechBandRms", round2(speechBandRms))
            .put("lowBandShare", round4(lowBandShare))
    }

    private data class CaseResult(
        val scenario: Scenario,
        val inputFormat: String,
        val warmupSamples: Int,
        val rawWarmupCrc32: Long,
        val preApmWarmupCrc32: Long,
        val windFilterMaxStrength: Double,
        val breathSuppressorMaxStrength: Double,
        val rawInitialNoise: SegmentMetrics,
        val preApmInitialNoise: SegmentMetrics,
        val preApmVoiceMix: SegmentMetrics,
        val preApmReturningNoise: SegmentMetrics,
        val decodedInitialNoise: SegmentMetrics,
        val decodedVoiceMix: SegmentMetrics,
        val decodedReturningNoise: SegmentMetrics,
        val captureFrames: Int,
        val productionCallbackP95Us: Double
    ) {
        val preApmSnrInitialDb: Double get() = ratioDb(preApmVoiceMix.rms, preApmInitialNoise.rms)
        val decodedSnrInitialDb: Double get() = ratioDb(decodedVoiceMix.rms, decodedInitialNoise.rms)
        val decodedSnrReturningDb: Double get() = ratioDb(decodedVoiceMix.rms, decodedReturningNoise.rms)

        fun toJson(): JSONObject = JSONObject()
            .put("id", scenario.id)
            .put("group", scenario.group)
            .put("preFilterWithWindAndBreath", scenario.preFilterWithWindAndBreath)
            .put("productionPreFilterEnabled", scenario.productionPreFilterEnabled)
            .put("voxEnabled", scenario.voxEnabled)
            .put("webrtcNs", scenario.webrtcNs)
            .put("webrtcAgc", scenario.webrtcAgc)
            .put("agcResidualProtection", scenario.agcResidualProtection)
            .put("inputFormat", inputFormat)
            .put("warmupSamples", warmupSamples)
            .put("rawWarmupCrc32", rawWarmupCrc32)
            .put("preApmWarmupCrc32", preApmWarmupCrc32)
            .put("windFilterMaxStrength", round4(windFilterMaxStrength))
            .put("breathSuppressorMaxStrength", round4(breathSuppressorMaxStrength))
            .put("captureFrames", captureFrames)
            .put("productionCallbackP95Us", round2(productionCallbackP95Us))
            .put("preApmSnrInitialDb", round2(preApmSnrInitialDb))
            .put("decodedSnrInitialDb", round2(decodedSnrInitialDb))
            .put("decodedSnrReturningDb", round2(decodedSnrReturningDb))
            .put("rawInitialNoise", rawInitialNoise.toJson())
            .put("preApmInitialNoise", preApmInitialNoise.toJson())
            .put("preApmVoiceMix", preApmVoiceMix.toJson())
            .put("preApmReturningNoise", preApmReturningNoise.toJson())
            .put("decodedInitialNoise", decodedInitialNoise.toJson())
            .put("decodedVoiceMix", decodedVoiceMix.toJson())
            .put("decodedReturningNoise", decodedReturningNoise.toJson())
    }

    @Test
    fun diagnoseWebRtcAgcInteractionWithWindAndBreathSuppression() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(
            context.packageName,
            Manifest.permission.RECORD_AUDIO
        )

        val scenarios = listOf(
            Scenario("filtered_ns_off_agc_off", "filtered_ns_off", true, false, false, false, false),
            Scenario("filtered_ns_off_agc_on", "filtered_ns_off", true, false, false, false, true),
            Scenario("filtered_ns_on_agc_off", "filtered_ns_on", true, false, false, true, false),
            Scenario("filtered_ns_on_agc_on", "filtered_ns_on", true, false, false, true, true),
            Scenario("raw_ns_on_agc_off", "raw_ns_on", false, false, false, true, false),
            Scenario("raw_ns_on_agc_on", "raw_ns_on", false, false, false, true, true),
            Scenario("prod_openmic_ns_on_agc_off", "prod_openmic_ns_on", false, true, false, true, false),
            Scenario("prod_openmic_r7_ns_on_agc_on", "prod_openmic_r7_ns_on", false, true, false, true, true, false),
            Scenario("prod_openmic_ns_on_agc_on", "prod_openmic_ns_on", false, true, false, true, true),
            Scenario("prod_vox_ns_on_agc_off", "prod_vox_ns_on", false, true, true, true, false),
            Scenario("prod_vox_ns_on_agc_on", "prod_vox_ns_on", false, true, true, true, true)
        )

        val results = scenarios.map { scenario ->
            runScenario(context, scenario).also { android.util.Log.i(LOG_TAG, "CASE " + it.toJson().toString()) }
        }

        val baseline = results.first()
        for (index in 1 until results.size) {
            val next = results[index]
            assertEquals("Input format changed for ${next.scenario.id}", baseline.inputFormat, next.inputFormat)
            assertEquals("Warmup sample count changed for ${next.scenario.id}", baseline.warmupSamples, next.warmupSamples)
            assertEquals("Raw input CRC32 diverged for ${next.scenario.id}", baseline.rawWarmupCrc32, next.rawWarmupCrc32)
        }

        val filteredCases = results.filter { it.scenario.preFilterWithWindAndBreath }
        assertEquals(4, filteredCases.size)
        val filteredBaseline = filteredCases.first()
        for (caseResult in filteredCases) {
            assertEquals(
                "Pre-APM filtered CRC32 diverged for ${caseResult.scenario.id}",
                filteredBaseline.preApmWarmupCrc32,
                caseResult.preApmWarmupCrc32
            )
            assertTrue(
                "WindNoiseFilter did not engage meaningfully in ${caseResult.scenario.id}: ${caseResult.windFilterMaxStrength}",
                caseResult.windFilterMaxStrength > 0.25
            )
            assertTrue(
                "Wind+Breath pre-filter did not attenuate initial wind RMS in ${caseResult.scenario.id}",
                caseResult.preApmInitialNoise.rms < caseResult.rawInitialNoise.rms
            )
            assertTrue(
                "Wind+Breath pre-filter did not reduce low-band wind share in ${caseResult.scenario.id}",
                caseResult.preApmInitialNoise.lowBandShare < caseResult.rawInitialNoise.lowBandShare
            )
        }

        results.filter { !it.scenario.preFilterWithWindAndBreath && !it.scenario.productionPreFilterEnabled }
            .forEach { rawCase ->
                assertEquals(
                    "Raw fixture did not remain byte-exact before APM in ${rawCase.scenario.id}",
                    rawCase.rawWarmupCrc32,
                    rawCase.preApmWarmupCrc32
                )
            }

        val pairComparisons = JSONArray()
        for (group in listOf("filtered_ns_off", "filtered_ns_on", "raw_ns_on", "prod_openmic_ns_on", "prod_vox_ns_on")) {
            val agcOff = results.single { it.scenario.group == group && !it.scenario.webrtcAgc }
            val agcOn = results.single { it.scenario.group == group && it.scenario.webrtcAgc }
            pairComparisons.put(
                JSONObject()
                    .put("group", group)
                    .put("initialNoiseLiftDb", round2(ratioDb(agcOn.decodedInitialNoise.rms, agcOff.decodedInitialNoise.rms)))
                    .put("returningNoiseLiftDb", round2(ratioDb(agcOn.decodedReturningNoise.rms, agcOff.decodedReturningNoise.rms)))
                    .put("voiceMixLiftDb", round2(ratioDb(agcOn.decodedVoiceMix.rms, agcOff.decodedVoiceMix.rms)))
                    .put("snrInitialDeltaDb", round2(agcOn.decodedSnrInitialDb - agcOff.decodedSnrInitialDb))
                    .put("snrReturningDeltaDb", round2(agcOn.decodedSnrReturningDb - agcOff.decodedSnrReturningDb))
                    .put("returningNoiseFloorP50LiftDb", round2(agcOn.decodedReturningNoise.noiseFloorP50Dbfs - agcOff.decodedReturningNoise.noiseFloorP50Dbfs))
                    .put("returningLowBandLiftDb", round2(ratioDb(agcOn.decodedReturningNoise.lowBandRms, agcOff.decodedReturningNoise.lowBandRms)))
                    .put("returningSpeechBandLiftDb", round2(ratioDb(agcOn.decodedReturningNoise.speechBandRms, agcOff.decodedReturningNoise.speechBandRms)))
            )
        }

        val rawAgcOn = results.single { it.scenario.id == "raw_ns_on_agc_on" }
        val r7ProductionOpenMicAgcOn = results.single { it.scenario.id == "prod_openmic_r7_ns_on_agc_on" }
        val productionOpenMicAgcOn = results.single { it.scenario.id == "prod_openmic_ns_on_agc_on" }
        val preVoiceReductionFromR7Db = ratioDb(
            r7ProductionOpenMicAgcOn.decodedInitialNoise.rms,
            productionOpenMicAgcOn.decodedInitialNoise.rms
        )
        assertTrue(
            "Candidate pre-voice noise improved only $preVoiceReductionFromR7Db dB over R7",
            preVoiceReductionFromR7Db >= 6.0
        )
        val preVoiceOnOffLiftDb = ratioDb(
            productionOpenMicAgcOn.decodedInitialNoise.rms,
            results.single { it.scenario.id == "prod_openmic_ns_on_agc_off" }.decodedInitialNoise.rms
        )
        assertTrue(
            "Candidate pre-voice ON/OFF lift=$preVoiceOnOffLiftDb dB",
            preVoiceOnOffLiftDb <= 1.5
        )
        val preVoiceSnrImprovementFromR7Db =
            productionOpenMicAgcOn.decodedSnrInitialDb - r7ProductionOpenMicAgcOn.decodedSnrInitialDb
        assertTrue(
            "Candidate pre-voice SNR improved only $preVoiceSnrImprovementFromR7Db dB over R7",
            preVoiceSnrImprovementFromR7Db >= 6.0
        )
        assertTrue(
            "Candidate pre-APM wind was hard-muted",
            productionOpenMicAgcOn.preApmInitialNoise.rms > 0.0
        )
        assertTrue(
            "Returning SNR did not improve over R7",
            productionOpenMicAgcOn.decodedSnrReturningDb >=
                r7ProductionOpenMicAgcOn.decodedSnrReturningDb + 12.0
        )
        val r7ToCandidateReturningReductionDb = ratioDb(
            r7ProductionOpenMicAgcOn.decodedReturningNoise.rms,
            productionOpenMicAgcOn.decodedReturningNoise.rms
        )
        assertTrue(
            "Candidate returning noise improved only $r7ToCandidateReturningReductionDb dB over R7",
            r7ToCandidateReturningReductionDb >= 12.0
        )
        val productionOpenMicAgcOff = results.single { it.scenario.id == "prod_openmic_ns_on_agc_off" }
        val candidateOnOffLiftDb = ratioDb(
            productionOpenMicAgcOn.decodedReturningNoise.rms,
            productionOpenMicAgcOff.decodedReturningNoise.rms
        )
        val r7OnOffLiftDb = ratioDb(
            r7ProductionOpenMicAgcOn.decodedReturningNoise.rms,
            productionOpenMicAgcOff.decodedReturningNoise.rms
        )
        assertTrue(
            "Candidate ON/OFF lift=$candidateOnOffLiftDb dB, R7=$r7OnOffLiftDb dB",
            candidateOnOffLiftDb <= r7OnOffLiftDb - 12.0
        )
        assertTrue(
            "Candidate returning P50 regressed: candidate=${productionOpenMicAgcOn.decodedReturningNoise.noiseFloorP50Dbfs}, " +
                "R7=${r7ProductionOpenMicAgcOn.decodedReturningNoise.noiseFloorP50Dbfs}",
            productionOpenMicAgcOn.decodedReturningNoise.noiseFloorP50Dbfs <=
                r7ProductionOpenMicAgcOn.decodedReturningNoise.noiseFloorP50Dbfs
        )
        val returningNoiseReductionDb = ratioDb(
            rawAgcOn.decodedReturningNoise.rms,
            productionOpenMicAgcOn.decodedReturningNoise.rms
        )
        assertTrue(
            "Production open-mic returning noise reduction was $returningNoiseReductionDb dB",
            returningNoiseReductionDb >= 6.0
        )
        assertTrue(
            "Production open-mic returning SNR did not improve: raw=${rawAgcOn.decodedSnrReturningDb}, " +
                "production=${productionOpenMicAgcOn.decodedSnrReturningDb}",
            productionOpenMicAgcOn.decodedSnrReturningDb > rawAgcOn.decodedSnrReturningDb
        )
        val productionVoiceDeltaDb = ratioDb(
            productionOpenMicAgcOn.decodedVoiceMix.rms,
            rawAgcOn.decodedVoiceMix.rms
        )
        assertTrue(
            "Production open-mic voice became lighter by ${-productionVoiceDeltaDb} dB",
            productionVoiceDeltaDb >= -1.0
        )
        val candidateVoiceDeltaFromR7Db = ratioDb(
            productionOpenMicAgcOn.decodedVoiceMix.rms,
            r7ProductionOpenMicAgcOn.decodedVoiceMix.rms
        )
        assertTrue(
            "Candidate voice became lighter than R7 by ${-candidateVoiceDeltaFromR7Db} dB",
            candidateVoiceDeltaFromR7Db >= -1.0
        )

        val casesJson = JSONArray()
        results.forEach { casesJson.put(it.toJson()) }

        val report = JSONObject()
            .put("scope", "deterministic synthetic wind+breath+speech -> native WebRTC APM/Opus loopback; not road acoustics")
            .put("constraintsMatchedToProduction", "googEchoCancellation=true, googEchoCancellation2=true, googHighpassFilter=true, googNoiseSuppression=webrtcNs, googAutoGainControl=webrtcAgc, googAutoGainControl2=webrtcAgc")
            .put("segmentFrames", "0..199 warmup_wind, 200..399 initial_wind_breath, 400..799 voice_in_wind_breath, 800..1199 returning_wind_breath")
            .put("comparisons", pairComparisons)
            .put("cases", casesJson)

        val outputFile = File(context.cacheDir, "agc-wind-interaction.json")
        outputFile.writeText(report.toString(2))
        android.util.Log.i(LOG_TAG, "REPORT_BEGIN")
        val serialized = report.toString()
        val chunkSize = 3_000
        var offset = 0
        while (offset < serialized.length) {
            val end = (offset + chunkSize).coerceAtMost(serialized.length)
            android.util.Log.i(LOG_TAG, serialized.substring(offset, end))
            offset = end
        }
        android.util.Log.i(LOG_TAG, "REPORT_END")
        assertEquals(11, results.size)
        assertEquals(5, pairComparisons.length())
    }

    private fun runScenario(context: android.content.Context, scenario: Scenario): CaseResult {
        val errors = LinkedBlockingQueue<Throwable>()
        val controls = VersionedAudioControls(
            revision = 0,
            settings = AudioControlSettings(
                muted = false,
                voxEnabled = scenario.voxEnabled,
                voxSensitivity = DEFAULT_VOX_SENSITIVITY,
                rnnoiseEnabled = false
            )
        )
        val sender = RiderAudioEngine(
            context,
            onEngineError = { errors.offer(it) },
            initialAudioControls = controls,
            preFilterEnabled = scenario.productionPreFilterEnabled,
            automaticGainControlEnabled = scenario.webrtcAgc,
            agcResidualProtectionEnabled = scenario.agcResidualProtection
        )
        val receiver = RiderAudioEngine(
            context,
            onEngineError = { errors.offer(it) },
            initialAudioControls = controls,
            preFilterEnabled = false
        )

        val firstCapture = CountDownLatch(1)
        val releaseCapture = CountDownLatch(1)
        val sinkReady = CountDownLatch(1)
        val captured = AtomicInteger()
        val callbackTimes = LinkedBlockingQueue<Long>()
        val decodedSink = DecodedFrameCollector()
        val generator = DeterministicWindBreathSpeechGenerator()
        val inputFormat = AtomicReference<String>()
        val rawWarmupCrc = CRC32()
        val preApmWarmupCrc = CRC32()
        val warmupSamples = AtomicInteger()

        val harnessWindFilter = WindNoiseFilter()
        val harnessBreathSuppressor = BreathPopSuppressor()
        var windFilterMaxStrength = 0.0
        var breathSuppressorMaxStrength = 0.0

        val rawInitialAcc = SegmentAccumulator()
        val preApmInitialAcc = SegmentAccumulator()
        val preApmVoiceAcc = SegmentAccumulator()
        val preApmReturningAcc = SegmentAccumulator()

        try {
            val rtc = field(sender, "rtc") as ExecutorService
            rtc.submit {
                assertTrue(
                    "Only replace test source before native media exists",
                    (field(sender, "activeSessions") as List<*>).isEmpty()
                )
                val factory = field(sender, "factory") as PeerConnectionFactory
                val previousTrack = field(sender, "localAudioTrack") as AudioTrack
                val previousSource = field(sender, "audioSource") as AudioSource
                val constraints = MediaConstraints().apply {
                    optional.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                    optional.add(MediaConstraints.KeyValuePair("googEchoCancellation2", "true"))
                    optional.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
                    optional.add(MediaConstraints.KeyValuePair("googNoiseSuppression", scenario.webrtcNs.toString()))
                    optional.add(MediaConstraints.KeyValuePair("googAutoGainControl", scenario.webrtcAgc.toString()))
                    optional.add(MediaConstraints.KeyValuePair("googAutoGainControl2", scenario.webrtcAgc.toString()))
                }
                val source = factory.createAudioSource(constraints)
                val track = factory.createAudioTrack("rider_audio_track", source).apply { setEnabled(true) }
                setField(sender, "audioSource", source)
                setField(sender, "localAudioTrack", track)
                previousTrack.dispose()
                previousSource.dispose()

                val module = field(sender, "audioDeviceModule")!!
                val recorder = module.javaClass.getDeclaredField("audioInput").apply { isAccessible = true }.get(module)
                val callbackField = recorder.javaClass.getField("motoCaptureCallback")
                val production = callbackField.get(recorder) as AudioRecordDataCallback
                callbackField.set(recorder, AudioRecordDataCallback { format, channels, rate, buffer ->
                    check(format == AudioFormat.ENCODING_PCM_16BIT && rate > 0 && channels > 0)
                    if (captured.get() == 0) {
                        firstCapture.countDown()
                        check(releaseCapture.await(25, TimeUnit.SECONDS))
                    }
                    val frameNumber = captured.get()
                    val segment = when {
                        frameNumber < 200 -> 0
                        frameNumber < 400 -> 1
                        frameNumber < 800 -> 2
                        else -> 3
                    }
                    val actualFormat = "$format/$rate/$channels/${buffer.capacity()}"
                    inputFormat.compareAndSet(null, actualFormat)
                    check(inputFormat.get() == actualFormat)

                    val frameSamples = buffer.capacity() / (2 * channels)
                    generator.fillFrame(buffer, rate, channels, frameSamples, voiceActive = segment == 2)

                    if (frameNumber < 200) {
                        updateCrc(rawWarmupCrc, buffer)
                        warmupSamples.addAndGet(buffer.capacity() / 2)
                    }
                    if (frameNumber in 220 until 360) {
                        rawInitialAcc.acceptBuffer(buffer, rate, channels)
                    }

                    if (scenario.preFilterWithWindAndBreath) {
                        buffer.position(0)
                        buffer.limit(buffer.capacity())
                        harnessWindFilter.process(buffer, rate, channels, 1L)
                        windFilterMaxStrength = maxOf(windFilterMaxStrength, harnessWindFilter.currentStrength)
                        buffer.position(0)
                        buffer.limit(buffer.capacity())
                        harnessBreathSuppressor.process(buffer, rate, channels, 1L)
                        breathSuppressorMaxStrength = maxOf(breathSuppressorMaxStrength, harnessBreathSuppressor.currentStrength)
                    }

                    buffer.position(0)
                    buffer.limit(buffer.capacity())
                    val started = System.nanoTime()
                    production.onAudioDataRecorded(format, channels, rate, buffer)
                    callbackTimes.offer(System.nanoTime() - started)

                    if (frameNumber < 200) {
                        updateCrc(preApmWarmupCrc, buffer)
                    }
                    when (frameNumber) {
                        in 220 until 360 -> preApmInitialAcc.acceptBuffer(buffer, rate, channels)
                        in 480 until 720 -> preApmVoiceAcc.acceptBuffer(buffer, rate, channels)
                        in 920 until 1140 -> preApmReturningAcc.acceptBuffer(buffer, rate, channels)
                    }
                    captured.incrementAndGet()
                })
            }.get(5, TimeUnit.SECONDS)

            lateinit var offerer: RiderMediaSession
            lateinit var answerer: RiderMediaSession
            val connected = CountDownLatch(2)
            offerer = sender.openSession(
                RiderMediaSessionCallbacks(
                    onLocalSdpGenerated = { sdp -> answerer.createAnswer(sdp) },
                    onLocalIceCandidateGenerated = { answerer.addRemoteIceCandidate(it) },
                    onConnectionStateChanged = {
                        if (it == PeerConnection.PeerConnectionState.CONNECTED) connected.countDown()
                    },
                    onError = { errors.offer(it) },
                    isSessionCurrent = { true }
                )
            )
            answerer = receiver.openSession(
                RiderMediaSessionCallbacks(
                    onLocalSdpGenerated = { offerer.setRemoteAnswer(it) },
                    onLocalIceCandidateGenerated = { offerer.addRemoteIceCandidate(it) },
                    onConnectionStateChanged = {
                        if (it == PeerConnection.PeerConnectionState.CONNECTED) connected.countDown()
                    },
                    onRemoteAudioTrack = {
                        it.addSink(decodedSink.sink)
                        sinkReady.countDown()
                    },
                    onError = { errors.offer(it) },
                    isSessionCurrent = { true }
                )
            )

            offerer.createOffer()
            assertTrue("Actual peers did not connect: $errors", connected.await(15, TimeUnit.SECONDS))
            assertTrue("Actual receiver sink absent", sinkReady.await(5, TimeUnit.SECONDS))
            assertTrue("Actual recorder never reached barrier", firstCapture.await(5, TimeUnit.SECONDS))
            assertEquals("Connection delay must not advance synthetic capture", 0, captured.get())

            releaseCapture.countDown()
            awaitCaptured(captured, 220)
            val decodedInitialNoise = decodedSink.collect(80)
            assertTrue("Initial wind window crossed into speech: ${captured.get()}", captured.get() < 400)

            awaitCaptured(captured, 480)
            val decodedVoiceMix = decodedSink.collect(80)
            assertTrue("Voice window crossed into returning wind: ${captured.get()}", captured.get() < 800)

            awaitCaptured(captured, 920)
            val decodedReturningNoise = decodedSink.collect(80)
            assertTrue("Returning wind window exceeded segment: ${captured.get()}", captured.get() < 1_200)

            assertTrue("Native engine reported errors in ${scenario.id}: $errors", errors.isEmpty())
            assertTrue("Decoded voice RMS must be active in ${scenario.id} (was ${decodedVoiceMix.rms})", decodedVoiceMix.rms > 5.0)

            val sortedTimes = callbackTimes.toList().sorted()
            val p95Us = sortedTimes[(sortedTimes.size * 0.95).toInt().coerceAtMost(sortedTimes.lastIndex)] / 1_000.0

            return CaseResult(
                scenario = scenario,
                inputFormat = requireNotNull(inputFormat.get()),
                warmupSamples = warmupSamples.get(),
                rawWarmupCrc32 = rawWarmupCrc.value,
                preApmWarmupCrc32 = preApmWarmupCrc.value,
                windFilterMaxStrength = windFilterMaxStrength,
                breathSuppressorMaxStrength = breathSuppressorMaxStrength,
                rawInitialNoise = rawInitialAcc.metrics(),
                preApmInitialNoise = preApmInitialAcc.metrics(),
                preApmVoiceMix = preApmVoiceAcc.metrics(),
                preApmReturningNoise = preApmReturningAcc.metrics(),
                decodedInitialNoise = decodedInitialNoise,
                decodedVoiceMix = decodedVoiceMix,
                decodedReturningNoise = decodedReturningNoise,
                captureFrames = captured.get(),
                productionCallbackP95Us = p95Us
            )
        } finally {
            releaseCapture.countDown()
            sender.close()
            receiver.close()
            assertTrue((field(sender, "rtc") as ExecutorService).awaitTermination(5, TimeUnit.SECONDS))
            assertTrue((field(receiver, "rtc") as ExecutorService).awaitTermination(5, TimeUnit.SECONDS))
            SystemClock.sleep(300)
        }
    }

    private fun awaitCaptured(count: AtomicInteger, target: Int) {
        val until = SystemClock.elapsedRealtime() + 10_000L
        while (count.get() < target && SystemClock.elapsedRealtime() < until) {
            SystemClock.sleep(10)
        }
        assertTrue("Synthetic capture did not reach $target (at ${count.get()})", count.get() >= target)
    }

    private fun updateCrc(crc: CRC32, buffer: ByteBuffer) {
        for (index in 0 until buffer.capacity()) {
            crc.update(buffer.get(index).toInt() and 0xff)
        }
    }

    /**
     * Deterministic wind rumble (<150 Hz low-passed turbulence + faint broadband residual),
     * periodic 60 ms aperiodic breath-pop puffs, and harmonic speech formants composed via
     * [SyntheticAudioSource].
     */
    private class DeterministicWindBreathSpeechGenerator {
        private val windRandom = Random(20260601L)
        private val breathRandom = Random(20260602L)
        private var sampleIndex = 0L
        private var windLp1 = 0.0
        private var windLp2 = 0.0
        private var breathLp = 0.0
        private var cachedRate = 0
        private var cachedFrameSamples = 0
        private var voiceFormants: List<Pair<SyntheticAudioSource, Double>> = emptyList()
        private var voiceSeq = 0

        fun fillFrame(
            buffer: ByteBuffer,
            rate: Int,
            channels: Int,
            frameSamples: Int,
            voiceActive: Boolean
        ) {
            if (rate != cachedRate || frameSamples != cachedFrameSamples) {
                cachedRate = rate
                cachedFrameSamples = frameSamples
                val frameMs = (frameSamples * 1_000 / rate).coerceAtLeast(1)
                voiceFormants = listOf(
                    SyntheticAudioSource(sampleRate = rate, frequencyHz = 220.0, amplitude = 0.10, frameDurationMillis = frameMs) to 1.0,
                    SyntheticAudioSource(sampleRate = rate, frequencyHz = 440.0, amplitude = 0.055, frameDurationMillis = frameMs) to 1.0,
                    SyntheticAudioSource(sampleRate = rate, frequencyHz = 880.0, amplitude = 0.038, frameDurationMillis = frameMs) to 1.0,
                    SyntheticAudioSource(sampleRate = rate, frequencyHz = 1_320.0, amplitude = 0.025, frameDurationMillis = frameMs) to 1.0
                )
            }

            val voiceFrames = if (voiceActive) {
                val seq = voiceSeq++
                voiceFormants.map { (source, weight) -> source.nextFrame(sequence = seq).samples to weight }
            } else {
                emptyList()
            }

            val windAlpha = 1.0 - exp(-2.0 * PI * 110.0 / rate)
            val breathAlpha = 1.0 - exp(-2.0 * PI * 140.0 / rate)

            for (frame in 0 until frameSamples) {
                val t = sampleIndex++.toDouble() / rate

                // Turbulent low-frequency wind rumble with slow gust modulation + faint broadband airflow.
                val whiteWind = windRandom.nextDouble() * 2.0 - 1.0
                windLp1 += windAlpha * (whiteWind - windLp1)
                windLp2 += windAlpha * (windLp1 - windLp2)
                val gustMod = 0.80 + 0.20 * sin(2.0 * PI * 0.65 * t)
                val windSample = gustMod * (windLp2 * 8_500.0 + whiteWind * 140.0)

                // Periodic 60 ms aperiodic low-frequency breath-pop burst every 400 ms.
                val cyclePos = t % 0.40
                val breathBurst = if (cyclePos < 0.06) {
                    val puffEnv = sin(PI * cyclePos / 0.06)
                    val whiteBreath = breathRandom.nextDouble() * 2.0 - 1.0
                    breathLp += breathAlpha * (whiteBreath - breathLp)
                    puffEnv * breathLp * 6_000.0
                } else {
                    breathLp *= 0.92
                    0.0
                }

                // Speech-like syllabic harmonics when voice segment is active.
                var voiceSample = 0.0
                if (voiceActive) {
                    val syllabicEnvelope = 0.35 + 0.65 * abs(sin(2.0 * PI * 3.2 * t))
                    var harmonicSum = 0.0
                    for ((samples, weight) in voiceFrames) {
                        val idx = frame.coerceAtMost(samples.lastIndex)
                        harmonicSum += samples[idx].toDouble() * weight
                    }
                    voiceSample = syllabicEnvelope * harmonicSum
                }

                val mixed = (windSample + breathBurst + voiceSample).toInt().coerceIn(-32_767, 32_767)
                for (channel in 0 until channels) {
                    val byteIndex = (frame * channels + channel) * 2
                    buffer.put(byteIndex, mixed.toByte())
                    buffer.put(byteIndex + 1, (mixed shr 8).toByte())
                }
            }
        }
    }

    private class SegmentAccumulator {
        private var frames = 0
        private var totalSamples = 0L
        private var sumSquares = 0.0
        private var lowSumSquares = 0.0
        private var speechSumSquares = 0.0
        private var rate = 0
        private var channels = 0
        private var lpState = 0.0
        private val frameRmsList = ArrayList<Double>()

        @Synchronized
        fun acceptBuffer(buffer: ByteBuffer, sampleRate: Int, channelCount: Int) {
            val copy = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            copy.position(0)
            copy.limit(buffer.capacity())
            acceptLittleEndianPcm16(copy, sampleRate, channelCount)
        }

        @Synchronized
        fun acceptLittleEndianPcm16(copy: ByteBuffer, sampleRate: Int, channelCount: Int) {
            if (copy.remaining() < 2 || sampleRate <= 0 || channelCount <= 0) return
            rate = sampleRate
            channels = channelCount
            val alpha = 1.0 - exp(-2.0 * PI * SPECTRAL_SPLIT_HZ / sampleRate)
            var framePower = 0.0
            var frameSamples = 0L
            while (copy.remaining() >= 2) {
                val sample = copy.short.toDouble()
                framePower += sample * sample
                lpState += alpha * (sample - lpState)
                val low = lpState
                val high = sample - low
                lowSumSquares += low * low
                speechSumSquares += high * high
                frameSamples++
            }
            if (frameSamples > 0L) {
                frames++
                totalSamples += frameSamples
                sumSquares += framePower
                frameRmsList.add(sqrt(framePower / frameSamples))
            }
        }

        @Synchronized
        fun metrics(): SegmentMetrics {
            check(totalSamples > 0L) { "No PCM samples accumulated" }
            val rms = sqrt(sumSquares / totalSamples)
            val lowRms = sqrt(lowSumSquares / totalSamples)
            val speechRms = sqrt(speechSumSquares / totalSamples)
            val totalBandEnergy = lowSumSquares + speechSumSquares
            val lowShare = if (totalBandEnergy > 0.0) lowSumSquares / totalBandEnergy else 0.0
            val sortedDbfs = frameRmsList.map { rmsToDbfs(it) }.sorted()
            val p10 = sortedDbfs[(sortedDbfs.size * 0.10).toInt().coerceIn(0, sortedDbfs.lastIndex)]
            val p50 = sortedDbfs[(sortedDbfs.size * 0.50).toInt().coerceIn(0, sortedDbfs.lastIndex)]
            return SegmentMetrics(
                frames = frames,
                samples = totalSamples,
                rate = rate,
                channels = channels,
                rms = rms,
                dbfs = rmsToDbfs(rms),
                noiseFloorP10Dbfs = p10,
                noiseFloorP50Dbfs = p50,
                lowBandRms = lowRms,
                speechBandRms = speechRms,
                lowBandShare = lowShare
            )
        }
    }

    private data class DecodedFrame(val bytes: ByteArray, val rate: Int, val channels: Int)

    private class DecodedFrameCollector {
        private val queue = LinkedBlockingQueue<DecodedFrame>()

        val sink = AudioTrackSink { data, bits, rate, channels, _, _ ->
            if (bits == 16 && data.remaining() >= 2 && rate > 0 && channels > 0) {
                val copy = data.duplicate()
                val bytes = ByteArray(copy.remaining())
                copy.get(bytes)
                queue.offer(DecodedFrame(bytes, rate, channels))
            }
        }

        fun collect(frameCount: Int): SegmentMetrics {
            queue.clear()
            val accumulator = SegmentAccumulator()
            repeat(frameCount) {
                val next = queue.poll(2, TimeUnit.SECONDS)
                    ?: error("Actual remote decoded frames absent")
                val buffer = ByteBuffer.wrap(next.bytes).order(ByteOrder.LITTLE_ENDIAN)
                accumulator.acceptLittleEndianPcm16(buffer, next.rate, next.channels)
            }
            return accumulator.metrics()
        }
    }

    private fun field(engine: RiderAudioEngine, name: String) =
        RiderAudioEngine::class.java.getDeclaredField(name).apply { isAccessible = true }.get(engine)

    private fun setField(engine: RiderAudioEngine, name: String, value: Any) =
        RiderAudioEngine::class.java.getDeclaredField(name).apply { isAccessible = true }.set(engine, value)

    companion object {
        private const val LOG_TAG = "MotoAgcWindDiag"
        private const val SPECTRAL_SPLIT_HZ = 300.0

        private fun rmsToDbfs(rms: Double): Double =
            if (rms <= 1e-6) -120.0 else (20.0 * log10(rms / 32_767.0)).coerceAtLeast(-120.0)

        private fun ratioDb(numerator: Double, denominator: Double): Double {
            val safeNum = numerator.coerceAtLeast(1e-6)
            val safeDen = denominator.coerceAtLeast(1e-6)
            return 20.0 * log10(safeNum / safeDen)
        }

        private fun round2(value: Double): Double = kotlin.math.round(value * 100.0) / 100.0
        private fun round4(value: Double): Double = kotlin.math.round(value * 10_000.0) / 10_000.0
    }
}
