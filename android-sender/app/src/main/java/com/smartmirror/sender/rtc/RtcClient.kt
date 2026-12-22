package com.smartmirror.sender.rtc

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.smartmirror.sender.capture.CaptureEncoder
import org.webrtc.RtpParameters
import org.webrtc.DefaultVideoEncoderFactory
import com.smartmirror.sender.capture.PlaybackAudioBridge
import com.smartmirror.sender.capture.PlaybackAudioDeviceModule
import com.smartmirror.sender.protocol.ByeReasons
import com.smartmirror.sender.protocol.ClientMessages
import com.smartmirror.sender.protocol.DeviceInfo
import com.smartmirror.sender.protocol.EnvelopeCodec
import com.smartmirror.sender.protocol.IcePayload
import com.smartmirror.sender.protocol.PeerLeft
import com.smartmirror.sender.protocol.PairResult
import com.smartmirror.sender.protocol.PeerRef
import com.smartmirror.sender.protocol.Protocol
import com.smartmirror.sender.protocol.RemoteIce
import com.smartmirror.sender.protocol.ServerError
import com.smartmirror.sender.protocol.ServerMessages
import com.smartmirror.sender.protocol.Welcome
import com.smartmirror.sender.state.ConnectionState
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import org.webrtc.audio.AudioDeviceModule
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.TimeUnit

/**
 * WebSocket signaling client + WebRTC sender, implementing
 * `docs/SIGNALING_PROTOCOL.md` v0.1 and `docs/ARCHITECTURE.md` §2/§3.
 *
 * Responsibilities:
 * - connect with the `smartmirror.v0.1` subprotocol and send `join {role:"sender"}`;
 * - pair with `pair-pin` (PIN or QR) and surface `attemptsRemaining`/`retryAfterMs`;
 * - create one Unified Plan peer connection with one H.264 video track (and an audio
 *   track when capture can supply one), send `create-offer` with advisory media;
 * - relay SDP/ICE, queueing remote candidates until `setRemoteDescription` resolves;
 * - echo `ping` as `pong`, never use `ts` for timing;
 * - `bye` on stop, `leave` to close the socket.
 *
 * Threading: everything that mutates state runs on the main looper. OkHttp and WebRTC
 * callbacks only post to it, so message handling and SDP/ICE ordering are serialized.
 */
class RtcClient(
    private val appContext: Context,
    private val eglBase: EglBase,
    private val profile: VideoProfile,
    private val device: DeviceInfo,
    private val listener: Listener,
    private val audioBridge: PlaybackAudioBridge,
    /** Offer only the photo channel: nothing is captured. */
    private val photosOnly: Boolean = false,
) {
    interface Listener : PhotoChannel.Listener {
        fun onStateChanged(state: ConnectionState)
        fun onWelcome(welcome: Welcome)
        fun onPairResult(result: PairResult)
        fun onPeerJoined(peer: PeerRef?)
        fun onPeerLeft(info: PeerLeft)
        fun onServerError(error: ServerError, fatal: Boolean)

        /** Unrecoverable: the client is closed. */
        fun onFatalError(message: String)

        /** Network trouble: socket and media are gone, capture tracks are kept. [connect] retries. */
        fun onConnectionLost()
    }

    companion object {
        private const val TAG = "RtcClient"
        private const val STREAM_ID = "smartmirror"
        private const val SUBPROTOCOL_HEADER = "Sec-WebSocket-Protocol"
        private val FATAL_CODES = setOf("BAD_VERSION", "TOO_LARGE")
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sendLock = Any()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // long-lived socket
        .writeTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    @Volatile
    var state: ConnectionState = ConnectionState.IDLE
        private set

    /** True while a WebSocket object exists (opening or open). */
    val isConnected: Boolean
        get() = webSocket != null

    private var webSocket: WebSocket? = null
    private var peerId: String? = null
    private var closing = false

    /** Bumped when a peer connection is closed, so its late callbacks are ignored. */
    private var generation = 0

    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var videoTrack: VideoTrack? = null

    /** Null until negotiation starts, and again after the connection drops. */
    var photos: PhotoChannel? = null
        private set
    private var audioTrack: AudioTrack? = null
    private var tracksAttached = false

    private var offerSent = false
    private var localDescriptionSet = false
    private var remoteDescriptionSet = false
    private var endOfCandidatesSent = false
    private val pendingLocalIce = ArrayDeque<IcePayload?>()
    private val remoteIceQueue = IceCandidateQueue()

    // ---------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------

    fun connect(host: String, port: Int = Protocol.PORT) {
        if (webSocket != null) {
            Log.w(TAG, "already connected; call stop() first")
            return
        }
        closing = false
        val request = Request.Builder()
            .url(Protocol.websocketUrl(host, port))
            // OkHttp has no first-class subprotocol API; the header is what the server
            // validates (server replies BAD_VERSION/1008 without it).
            .header(SUBPROTOCOL_HEADER, Protocol.SUBPROTOCOL)
            .build()
        Log.i(TAG, "connecting to ${request.url}")
        webSocket = httpClient.newWebSocket(request, socketListener)
        setState(ConnectionState.IDLE)
    }

    /** §6.3 PIN method. */
    fun pairWithPin(roomId: String, pin: String) {
        if (!requireJoined("pair-pin")) return
        send("pair-pin", ClientMessages.pairPin(roomId, pin))
    }

    /** §6.3 QR method — `code` comes from the scanned URI. */
    fun pairWithQr(roomId: String, code: String) {
        if (!requireJoined("pair-pin")) return
        send("pair-pin", ClientMessages.pairQr(roomId, code))
    }

    /** Hand the capture tracks to the client. When pairing already happened, the offer
     * is created immediately (protocol `OFFER_DEADLINE` is 30 s). When negotiation was
     * interrupted by `peer-left`, the tracks are reused on the next pairing.
     */
    fun attachCapture(tracks: CaptureEncoder.Tracks) {
        videoTrack = tracks.video
        audioTrack = tracks.audio
        if (state == ConnectionState.PAIRED) startNegotiation()
    }

    /** The factory that owns the video encoder; capture tracks must be created from it. */
    fun peerConnectionFactory(): PeerConnectionFactory = ensureFactory()

    /** §6.10: `bye` ends the session, `leave` closes the socket. */
    fun stop(reason: String = ByeReasons.USER_STOPPED) {
        if (closing) return
        closing = true
        mainHandler.removeCallbacks(heartbeat)
        if (webSocket != null && state != ConnectionState.CLOSED) {
            send("bye", ClientMessages.bye(reason))
            send("leave", ClientMessages.leave())
            mainHandler.postDelayed({ closeSocket() }, 250)
        } else {
            closeSocket()
        }
        closePeerConnection()
        setState(ConnectionState.CLOSED)
    }

    /** Immediate teardown without signaling (capture revoked, service destroyed). */
    fun shutdown() {
        closing = true
        mainHandler.removeCallbacks(heartbeat)
        closeSocket()
        closePeerConnection()
        factory?.dispose()
        factory = null
        setState(ConnectionState.CLOSED)
    }

    // ---------------------------------------------------------------------
    // WebSocket
    // ---------------------------------------------------------------------

    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            Log.i(TAG, "socket open (subprotocol=${response.header(SUBPROTOCOL_HEADER)})")
            send("join", ClientMessages.join(device))
            mainHandler.postDelayed(heartbeat, Protocol.HEARTBEAT_INTERVAL_MS)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            mainHandler.post {
                if (!closing && this@RtcClient.webSocket === webSocket) handleEnvelope(text)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            mainHandler.post { onSocketGone(webSocket, "socket closed ($code $reason)") }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            mainHandler.post { onSocketGone(webSocket, "socket failed: $t") }
        }
    }

    private fun onSocketGone(socket: WebSocket, reason: String) {
        if (closing || webSocket !== socket) return
        webSocket = null
        mainHandler.removeCallbacks(heartbeat)
        // Media does not traverse the signaling server: a live stream survives a dead
        // socket (ARCHITECTURE §6) and is given up only when the media fails too.
        if (state == ConnectionState.STREAMING) Log.w(TAG, "$reason; media still up") else connectionLost(reason)
    }

    /**
     * Drops socket and peer connection without `bye`: the receiver keeps its room for
     * RECONNECT_GRACE, so the same PIN/code pairs again.
     */
    private fun connectionLost(reason: String) {
        if (closing) return
        Log.w(TAG, "connection lost: $reason")
        mainHandler.removeCallbacks(heartbeat)
        resetNegotiation()
        closeSocket()
        setState(ConnectionState.IDLE)
        listener.onConnectionLost()
    }

    private fun handleEnvelope(raw: String) {
        val envelope = EnvelopeCodec.decode(raw)
        if (envelope == null) {
            Log.w(TAG, "ignoring malformed frame")
            return
        }
        if (!Protocol.isSupportedVersion(envelope.v)) {
            val error = ServerError("BAD_VERSION", "unsupported protocol ${envelope.v}", false, null)
            listener.onServerError(error, true)
            failClosed("incompatible protocol version")
            return
        }

        when (envelope.type) {
            "welcome" -> handleWelcome(envelope.payload)
            "pair-result" -> handlePairResult(envelope.payload)
            "answer" -> handleAnswer(envelope.payload)
            "ice" -> handleRemoteIce(envelope.payload)
            "peer-joined" -> listener.onPeerJoined(ServerMessages.peerJoined(envelope.payload).peer)
            "peer-left" -> handlePeerLeft(envelope.payload)
            "ping" -> handlePing(envelope.payload)
            "pong" -> Unit
            "error" -> handleError(envelope.payload)
            else -> Log.i(TAG, "ignoring '${envelope.type}' (unknown or receiver-only)")
        }
    }

    private fun handleWelcome(payload: JSONObject) {
        val welcome = ServerMessages.welcome(payload)
        peerId = welcome.peerId
        if (welcome.roomId != null) {
            // A sender must never receive a room of its own (§6.2). Keep going, but log.
            Log.w(TAG, "welcome carried roomId for a sender; ignoring")
        }
        setState(ConnectionState.JOINED)
        listener.onWelcome(welcome)
    }

    private fun handlePairResult(payload: JSONObject) {
        val result = ServerMessages.pairResult(payload)
        if (!result.ok) {
            // §10.3: a failed pairing must not drop the socket. Stay JOINED so the user
            // can retry; the UI shows attemptsRemaining / retryAfterMs.
            Log.w(TAG, "pairing failed: ${result.reason} attempts=${result.attemptsRemaining}")
            listener.onPairResult(result)
            return
        }
        Log.i(TAG, "paired session=${result.sessionId}")
        setState(ConnectionState.PAIRED)
        listener.onPairResult(result)
        startNegotiation()
    }

    private fun handlePeerLeft(payload: JSONObject) {
        val info = ServerMessages.peerLeft(payload)
        Log.i(TAG, "peer left: ${info.reason}")
        resetNegotiation()
        setState(ConnectionState.JOINED)
        listener.onPeerLeft(info)
    }

    /** Drop the current negotiation but keep the capture tracks reusable for a re-pair. */
    private fun resetNegotiation() {
        closePeerConnection()
        remoteIceQueue.reset()
        offerSent = false
        localDescriptionSet = false
        remoteDescriptionSet = false
        endOfCandidatesSent = false
        pendingLocalIce.clear()
    }

    private fun handleAnswer(payload: JSONObject) {
        val sdp = ServerMessages.answerSdp(payload)
        if (sdp == null) {
            Log.w(TAG, "ignoring malformed answer")
            return
        }
        val connection = peerConnection ?: run {
            failClosed("answer received before offer")
            return
        }
        val owner = generation
        val remote = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        connection.setRemoteDescription(object : SdpObserverAdapter() {
            override fun onSetSuccess() {
                onMain(owner) {
                    remoteDescriptionSet = true
                    remoteIceQueue.markRemoteDescriptionSet().forEach { candidate ->
                        if (candidate != null) applyRemoteIce(candidate)
                    }
                    setState(ConnectionState.NEGOTIATING)
                }
            }

            override fun onSetFailure(error: String?) {
                onMain(owner) { failClosed("setRemoteDescription failed: $error") }
            }
        }, remote)
    }

    private fun handleRemoteIce(payload: JSONObject) {
        when (val remote = ServerMessages.remoteIce(payload)) {
            null -> Log.w(TAG, "ignoring malformed ice payload")
            RemoteIce.EndOfCandidates -> Log.i(TAG, "remote ICE gathering complete")
            is RemoteIce.Candidate -> {
                if (remoteDescriptionSet) {
                    applyRemoteIce(remote.payload)
                } else {
                    // §6.7: queue until setRemoteDescription resolves, then flush.
                    remoteIceQueue.offer(remote.payload)
                }
            }
        }
    }

    private fun handlePing(payload: JSONObject) {
        // §10.6: echo `t` verbatim; never interpret it.
        val pong = if (payload.has("t")) ClientMessages.pong(payload.optLong("t")) else JSONObject()
        send("pong", pong)
    }

    private fun handleError(payload: JSONObject) {
        val error = ServerMessages.error(payload)
        val fatal = error.code in FATAL_CODES
        if (!fatal && (error.code == "NOT_PAIRED" || error.code == "PEER_GONE")) {
            // The server dropped the pairing (e.g. the 30 s offer deadline). Return
            // to JOINED so the user can pair again instead of being stuck forever.
            resetNegotiation()
            setState(ConnectionState.JOINED)
        }
        listener.onServerError(error, fatal)
        if (fatal) failClosed("server error ${error.code}")
    }

    private fun requireJoined(operation: String): Boolean {
        if (state != ConnectionState.JOINED) {
            Log.w(TAG, "$operation requires the joined state (current: ${state.name})")
            return false
        }
        return true
    }

    private val heartbeat = object : Runnable {
        override fun run() {
            if (closing || webSocket == null) return
            send("ping", ClientMessages.ping(System.currentTimeMillis()))
            mainHandler.postDelayed(this, Protocol.HEARTBEAT_INTERVAL_MS)
        }
    }

    private fun send(type: String, payload: JSONObject) {
        val text = EnvelopeCodec.encode(type, payload)
        val bytes = text.toByteArray(Charsets.UTF_8).size
        if (bytes > Protocol.MAX_MESSAGE_BYTES) {
            Log.e(TAG, "outbound '$type' exceeds ${Protocol.MAX_MESSAGE_BYTES} bytes")
            return
        }
        synchronized(sendLock) {
            val socket = webSocket
            if (socket == null) {
                Log.w(TAG, "dropping '$type': socket closed")
                return
            }
            if (!socket.send(text)) {
                Log.w(TAG, "failed to enqueue '$type'")
            }
        }
    }

    private fun closeSocket() {
        synchronized(sendLock) {
            webSocket?.close(1000, "bye")
            webSocket = null
        }
    }

    // ---------------------------------------------------------------------
    // Peer connection / SDP
    // ---------------------------------------------------------------------

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions(),
        )
        // Playback-capture input when the OS/permission allow it; otherwise keep the
        // stock microphone ADM so the video path is bit-for-bit the v0.1 behavior.
        val audioDeviceModule: AudioDeviceModule =
            PlaybackAudioDeviceModule.create(appContext, audioBridge) ?: stockAudioDeviceModule()
        val created = PeerConnectionFactory.builder()
            .setOptions(PeerConnectionFactory.Options())
            .setAudioDeviceModule(audioDeviceModule)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
            .createPeerConnectionFactory()
        factory = created
        return created
    }

    private fun stockAudioDeviceModule(): AudioDeviceModule {
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        return JavaAudioDeviceModule.builder(appContext)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setAudioAttributes(audioAttributes)
            .createAudioDeviceModule()
    }

    private fun ensurePeerConnection(): PeerConnection {
        peerConnection?.let { return it }
        val connectionFactory = ensureFactory()
        val configuration = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            // Host candidates only: no STUN/TURN (ARCHITECTURE §2). Both peers are on the
            // same subnet, so a direct UDP path exists.
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            candidateNetworkPolicy = PeerConnection.CandidateNetworkPolicy.ALL
            enableDscp = true
        }
        val connection = connectionFactory.createPeerConnection(configuration, ConnectionObserver(generation))
            ?: throw IllegalStateException("PeerConnectionFactory returned null")
        peerConnection = connection
        tracksAttached = false
        photos = connection.createDataChannel(PhotoChannel.LABEL, DataChannel.Init())?.let { PhotoChannel(it, listener) }
        return connection
    }

    /**
     * The offer's `b=AS`/`max-fr` are hints; enforce the same caps on the sender's
     * RTP encoding so the encoder actually respects the video profile.
     */
    private fun applySenderLimits(connection: PeerConnection) {
        val sender = connection.senders.firstOrNull { it.track() === videoTrack } ?: return
        val parameters = sender.parameters ?: return
        if (parameters.encodings.isEmpty()) return
        val safe = profile.normalized()
        for (encoding in parameters.encodings) {
            encoding.maxBitrateBps = safe.maxBitrateKbps * 1000
            encoding.maxFramerate = safe.fps
        }
        // Default for photos and text: under pressure drop frames, never sharpness.
        parameters.degradationPreference = if (profile.preferMotion) {
            RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
        } else {
            RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        }
        if (!sender.setParameters(parameters)) {
            Log.w(TAG, "video sender rejected the bitrate/framerate limits")
        }
    }

    private fun attachTracks(connection: PeerConnection) {
        if (tracksAttached) return
        videoTrack?.let { connection.addTrack(it, listOf(STREAM_ID)) }
        audioTrack?.let { connection.addTrack(it, listOf(STREAM_ID)) }
        tracksAttached = true
    }

    private fun startNegotiation() {
        if (offerSent) return
        if (videoTrack == null && !photosOnly) {
            Log.i(TAG, "paired; waiting for capture before sending an offer")
            return
        }
        val connection = ensurePeerConnection()
        attachTracks(connection)
        val owner = generation
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }
        connection.createOffer(object : SdpObserverAdapter() {
            override fun onCreateSuccess(description: SessionDescription?) {
                if (description == null) {
                    onMain(owner) { failClosed("createOffer returned null") }
                    return
                }
                val munged = SdpMunger.forceH264ConstrainedBaseline(description.description, profile)
                val local = SessionDescription(SessionDescription.Type.OFFER, munged)
                connection.setLocalDescription(object : SdpObserverAdapter() {
                    override fun onSetSuccess() {
                        onMain(owner) {
                            localDescriptionSet = true
                            applySenderLimits(connection)
                            flushLocalIce()
                            send(
                                "create-offer",
                                ClientMessages.createOffer(
                                    munged,
                                    if (photosOnly) null else profile.toMediaDescription(audio = audioTrack != null),
                                ),
                            )
                            offerSent = true
                            setState(ConnectionState.NEGOTIATING)
                        }
                    }

                    override fun onSetFailure(error: String?) {
                        onMain(owner) { failClosed("setLocalDescription failed: $error") }
                    }
                }, local)
            }

            override fun onCreateFailure(error: String?) {
                onMain(owner) { failClosed("createOffer failed: $error") }
            }
        }, constraints)
    }

    private fun sendLocalIce(candidate: IcePayload?) {
        if (!localDescriptionSet) {
            if (candidate == null && pendingLocalIce.contains(null)) return
            pendingLocalIce.addLast(candidate)
            return
        }
        send("ice", ClientMessages.ice(candidate))
    }

    private fun flushLocalIce() {
        while (pendingLocalIce.isNotEmpty()) {
            send("ice", ClientMessages.ice(pendingLocalIce.removeFirst()))
        }
    }

    private fun applyRemoteIce(candidate: IcePayload) {
        val connection = peerConnection ?: return
        val iceCandidate = IceCandidate(
            candidate.sdpMid ?: "0",
            candidate.sdpMLineIndex ?: 0,
            candidate.candidate,
        )
        if (!connection.addIceCandidate(iceCandidate)) {
            Log.w(TAG, "addIceCandidate rejected")
        }
    }

    private fun closePeerConnection() {
        generation++
        photos?.close()
        photos = null
        peerConnection?.let { connection ->
            try {
                connection.close()
            } catch (exception: Exception) {
                Log.w(TAG, "close failed", exception)
            }
            connection.dispose()
        }
        peerConnection = null
        tracksAttached = false
        remoteDescriptionSet = false
    }

    private fun failClosed(message: String) {
        Log.e(TAG, "closing: $message")
        closing = true
        mainHandler.removeCallbacks(heartbeat)
        // Conformance §10.8: an unrecoverable error still ends the room politely.
        if (webSocket != null) {
            send("bye", ClientMessages.bye(ByeReasons.ERROR))
            send("leave", ClientMessages.leave())
        }
        closePeerConnection()
        closeSocket()
        setState(ConnectionState.CLOSED)
        listener.onFatalError(message)
    }

    private fun setState(newState: ConnectionState) {
        if (state == newState) return
        state = newState
        listener.onStateChanged(newState)
    }

    // ---------------------------------------------------------------------
    // WebRTC callbacks
    // ---------------------------------------------------------------------

    /** Runs [block] on the main looper unless its peer connection was closed meanwhile. */
    private fun onMain(owner: Int, block: () -> Unit) {
        mainHandler.post { if (owner == generation) block() }
    }

    private inner class ConnectionObserver(private val owner: Int) : PeerConnection.Observer {
        override fun onSignalingChange(newState: PeerConnection.SignalingState?) = Unit

        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
            onMain(owner) {
                when (newState) {
                    PeerConnection.IceConnectionState.CHECKING -> {
                        if (state == ConnectionState.PAIRED) setState(ConnectionState.NEGOTIATING)
                    }
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED,
                    -> setState(ConnectionState.STREAMING)
                    PeerConnection.IceConnectionState.FAILED -> connectionLost("ICE failed")
                    else -> Unit
                }
            }
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
            onMain(owner) {
                when (newState) {
                    PeerConnection.PeerConnectionState.CONNECTED -> setState(ConnectionState.STREAMING)
                    PeerConnection.PeerConnectionState.DISCONNECTED -> {
                        // ICE may recover by itself, unless the receiver is already gone.
                        if (webSocket == null) connectionLost("media interrupted, no signaling")
                    }
                    PeerConnection.PeerConnectionState.FAILED,
                    PeerConnection.PeerConnectionState.CLOSED,
                    -> connectionLost("peer connection $newState")
                    else -> Unit
                }
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {
            if (newState != PeerConnection.IceGatheringState.COMPLETE) return
            onMain(owner) {
                if (!endOfCandidatesSent) {
                    // §10.5: candidate:null ends gathering. Queued if the local
                    // description is not applied yet, then flushed in order.
                    endOfCandidatesSent = true
                    sendLocalIce(null)
                }
            }
        }

        override fun onIceCandidate(candidate: IceCandidate?) {
            if (candidate == null) return
            val payload = IcePayload(
                candidate = candidate.sdp,
                sdpMid = candidate.sdpMid,
                sdpMLineIndex = candidate.sdpMLineIndex,
            )
            onMain(owner) { sendLocalIce(payload) }
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit

        override fun onAddStream(stream: MediaStream?) = Unit

        override fun onRemoveStream(stream: MediaStream?) = Unit

        override fun onDataChannel(channel: DataChannel?) = Unit

        override fun onRenegotiationNeeded() = Unit

        override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) = Unit
    }
}

/** No-op SDP observer; each call site overrides only what it needs. */
private abstract class SdpObserverAdapter : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription?) = Unit
    override fun onSetSuccess() = Unit
    override fun onCreateFailure(error: String?) = Unit
    override fun onSetFailure(error: String?) = Unit
}
