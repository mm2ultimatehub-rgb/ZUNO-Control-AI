package ai.zuno.control.stream

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import org.json.JSONObject
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.HardwareVideoEncoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Video-only WebRTC publisher. The supplied MediaProjection grant is consumed by
 * ScreenCapturerAndroid; callers must not create a second VirtualDisplay from the
 * same grant. Signaling is transported by the authenticated ZUNO device bridge.
 */
class LiveStreamController(
    private val context: Context,
    private val resultCode: Int,
    private val permissionData: Intent,
    private val onSignal: (JSONObject) -> Unit,
    private val onState: (String) -> Unit,
    private val maxCaptureSide: Int = 1200,
    private val fps: Int = 15
) {
    private val closed = AtomicBoolean(false)
    private val thread = HandlerThread("ZunoWebRtc").apply { start() }
    private val handler = Handler(thread.looper)
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var texture: SurfaceTextureHelper? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var remoteDescriptionReady = false
    private val queuedCandidates = mutableListOf<IceCandidate>()

    fun start() {
        handler.post {
            if (closed.get()) return@post
            try {
                check(resultCode == Activity.RESULT_OK) { "MEDIA_PROJECTION_CONSENT_REQUIRED" }
                initializeFactory()
                val eglContext = checkNotNull(egl).eglBaseContext
                val iceServers = listOf(
                    PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
                )
                val configuration = PeerConnection.RTCConfiguration(iceServers).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                }
                peer = checkNotNull(factory).createPeerConnection(configuration, observer)
                val videoSource = checkNotNull(factory).createVideoSource(true)
                source = videoSource
                val metrics = context.resources.displayMetrics
                val sourceWidth = metrics.widthPixels.coerceAtLeast(2)
                val sourceHeight = metrics.heightPixels.coerceAtLeast(2)
                val scale = minOf(1.0, maxCaptureSide.toDouble() / maxOf(sourceWidth, sourceHeight).toDouble())
                val captureWidth = ((sourceWidth * scale).toInt().coerceAtLeast(2) / 2) * 2
                val captureHeight = ((sourceHeight * scale).toInt().coerceAtLeast(2) / 2) * 2
                videoSource.adaptOutputFormat(captureWidth, captureHeight, fps.coerceIn(5, 30))
                track = checkNotNull(factory).createVideoTrack("zuno-screen", videoSource)
                val sender = checkNotNull(peer).addTrack(checkNotNull(track), listOf("zuno-screen"))
                val senderParameters = sender.parameters
                senderParameters.encodings.forEach { encoding ->
                    encoding.maxBitrateBps = MAX_BITRATE_BPS
                }
                if (!sender.setParameters(senderParameters)) {
                    Log.w(TAG, "WebRTC encoder kept its default bitrate")
                }
                val helper = SurfaceTextureHelper.create("ZunoWebRtcCapture", eglContext)
                texture = helper
                val screenCapturer = ScreenCapturerAndroid(permissionData, object : MediaProjection.Callback() {
                    override fun onStop() {
                        onState("projection_stopped")
                        close()
                    }

                    override fun onCapturedContentResize(width: Int, height: Int) {
                        if (width <= 0 || height <= 0) return
                        val scale = minOf(1.0, maxCaptureSide.toDouble() / maxOf(width, height).toDouble())
                        val nextWidth = ((width * scale).toInt().coerceAtLeast(2) / 2) * 2
                        val nextHeight = ((height * scale).toInt().coerceAtLeast(2) / 2) * 2
                        handler.post {
                            if (!closed.get()) {
                                source?.adaptOutputFormat(nextWidth, nextHeight, fps.coerceIn(5, 30))
                                capturer?.changeCaptureFormat(nextWidth, nextHeight, fps.coerceIn(5, 30))
                            }
                        }
                    }
                })
                capturer = screenCapturer
                screenCapturer.initialize(helper, context.applicationContext, videoSource.capturerObserver)
                screenCapturer.startCapture(captureWidth, captureHeight, fps.coerceIn(5, 30))
                onState("capturing")
                createOffer()
            } catch (error: Exception) {
                Log.e(TAG, "Could not start WebRTC capture", error)
                onState("start_failed:" + (error.message ?: error.javaClass.simpleName))
                close()
            }
        }
    }

    fun acceptRemoteSignal(signal: JSONObject) {
        handler.post {
            if (closed.get()) return@post
            when (signal.optString("type")) {
                "answer" -> {
                    val sdp = signal.optString("sdp")
                    if (sdp.isBlank() || sdp.length > MAX_SDP_CHARS) {
                        onState("invalid_answer")
                        close()
                        return@post
                    }
                    checkNotNull(peer).setRemoteDescription(object : SdpObserver {
                        override fun onCreateSuccess(description: SessionDescription) = Unit
                        override fun onSetSuccess() {
                            remoteDescriptionReady = true
                            queuedCandidates.toList().forEach { checkNotNull(peer).addIceCandidate(it) }
                            queuedCandidates.clear()
                            onState("answer_applied")
                        }
                        override fun onCreateFailure(error: String) { fail("answer_create:$error") }
                        override fun onSetFailure(error: String) { fail("answer_set:$error") }
                    }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
                }
                "ice" -> {
                    val candidate = signal.optString("candidate")
                    val mid = signal.optString("sdpMid")
                    val line = signal.optInt("sdpMLineIndex", -1)
                    if (candidate.isBlank() || candidate.length > 4096 || line !in 0..16) return@post
                    val ice = IceCandidate(mid, line, candidate)
                    if (remoteDescriptionReady) checkNotNull(peer).addIceCandidate(ice)
                    else if (queuedCandidates.size < MAX_QUEUED_CANDIDATES) queuedCandidates.add(ice)
                }
                "close" -> close()
            }
        }
    }

    private fun initializeFactory() {
        initializeWebRtc(context)
        val root = EglBase.create()
        egl = root
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(HardwareVideoEncoderFactory(root.eglBaseContext, false, false))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(root.eglBaseContext))
            .createPeerConnectionFactory()
    }

    private fun createOffer() {
        val connection = checkNotNull(peer)
        connection.createOffer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                if (closed.get()) return
                connection.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(value: SessionDescription) = Unit
                    override fun onSetSuccess() {
                        if (!closed.get()) {
                            onSignal(JSONObject().put("type", "offer").put("sdp", description.description))
                            onState("offer_sent")
                        }
                    }
                    override fun onCreateFailure(error: String) { fail("local_offer:$error") }
                    override fun onSetFailure(error: String) { fail("local_offer_set:$error") }
                }, description)
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(error: String) { fail("offer:$error") }
            override fun onSetFailure(error: String) { fail("offer_set:$error") }
        }, org.webrtc.MediaConstraints())
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            onState("ice_" + state.name.lowercase())
            if (state == PeerConnection.IceConnectionState.FAILED ||
                state == PeerConnection.IceConnectionState.CLOSED) close()
        }
        override fun onStandardizedIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            onState("peer_" + state.name.lowercase())
            if (state == PeerConnection.PeerConnectionState.FAILED ||
                state == PeerConnection.PeerConnectionState.CLOSED) close()
        }
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
        override fun onIceCandidate(candidate: IceCandidate) {
            if (!closed.get()) {
                onSignal(JSONObject()
                    .put("type", "ice")
                    .put("sdpMid", candidate.sdpMid)
                    .put("sdpMLineIndex", candidate.sdpMLineIndex)
                    .put("candidate", candidate.sdp))
            }
        }
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: org.webrtc.MediaStream) = Unit
        override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit
        override fun onDataChannel(channel: org.webrtc.DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: org.webrtc.RtpReceiver, mediaStreams: Array<out org.webrtc.MediaStream>) = Unit
        override fun onTrack(transceiver: RtpTransceiver) = Unit
    }

    private fun fail(reason: String) {
        onState("failed:" + reason.take(160))
        close()
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        handler.post {
            runCatching { capturer?.stopCapture() }
            runCatching { capturer?.dispose() }
            capturer = null
            runCatching { track?.dispose() }
            track = null
            runCatching { source?.dispose() }
            source = null
            runCatching { peer?.close() }
            runCatching { peer?.dispose() }
            peer = null
            runCatching { texture?.dispose() }
            texture = null
            runCatching { factory?.dispose() }
            factory = null
            runCatching { egl?.release() }
            egl = null
            queuedCandidates.clear()
            thread.quitSafely()
            onState("closed")
        }
    }

    companion object {
        private const val TAG = "ZunoLiveStream"
        private const val MAX_SDP_CHARS = 48 * 1024
        private const val MAX_BITRATE_BPS = 1_500_000
        private const val MAX_QUEUED_CANDIDATES = 64
        @Volatile private var factoryInitialized = false

        @Synchronized
        private fun initializeWebRtc(context: Context) {
            if (factoryInitialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            factoryInitialized = true
        }
    }
}
