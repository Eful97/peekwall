package dev.smartmirror.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.smartmirror.protocol.Device
import dev.smartmirror.protocol.Envelope
import dev.smartmirror.protocol.EnvelopeParseResult
import dev.smartmirror.protocol.ErrorCode
import dev.smartmirror.protocol.IceCandidate as WireIceCandidate
import dev.smartmirror.protocol.IcePayload
import dev.smartmirror.protocol.MessageIds
import dev.smartmirror.protocol.PairResult
import dev.smartmirror.protocol.Payloads
import dev.smartmirror.protocol.PeerLeftReason
import dev.smartmirror.protocol.Platform
import dev.smartmirror.protocol.Protocol
import dev.smartmirror.protocol.QrAction
import dev.smartmirror.protocol.ReceiverState
import dev.smartmirror.protocol.ReceiverStateMachine
import dev.smartmirror.protocol.Role
import dev.smartmirror.protocol.Welcome
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate as RtcIceCandidate
import org.webrtc.audio.JavaAudioDeviceModule
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import java.util.concurrent.TimeUnit

/**
 * The receiver half of the signaling flow (docs/SIGNALING_PROTOCOL.md §4, §6).
 *
 * One instance owns:
 *  - the WebSocket to the signaling server (text JSON only, subprotocol v0.1),
 *  - the single [PeerConnection] that answers the sender's offer,
 *  - the ICE queue required by §6.7 (candidates may arrive before
 *    `setRemoteDescription` resolves),
 *  - the receiver state machine shared with the JVM tests.
 *
 * The receiver never creates an offer and never captures media.
 */
class RtcReceiver(
    context: Context,
    private val listener: Listener,
    private val serverHost: String,
    private val serverPort: Int,
    private val deviceName: String,
    platform: Platform,
    private val appVersion: String,
    private val model: String?,
) {
    interface Listener : PhotoChannel.Listener {
        fun onPairing(info: PairingInfo)
        fun onPairingCleared(status: String)
        fun onStateChanged(state: ReceiverState, detail: String)
        fun onPeerJoined(deviceName: String)
        fun onPeerLeft(reason: PeerLeftReason?)
        fun onVideoTrack(track: VideoTrack?)
        fun onError(message: String, fatal: Boolean)
    }

    data class PairingInfo(
        val roomId: String,
        val pin: String?,
        val code: String?,
        val qrUri: String?,
        val expiresInSeconds: Long?,
    )

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateMachine = ReceiverStateMachine()

    private val device = Device(
        name = deviceName,
        platform = platform,
        appVersion = appVersion,
        model = model,
    )

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        // Transport-level liveness; the protocol heartbeat (ping/pong) is separate.
        .pingInterval(Protocol.HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var reconnectAttempt = 0
    private var reconnectScheduled = false
    private var userClosed = false
    private var welcomeRoomRetries = 0

    private var factory: PeerConnectionFactory? = null
    private var eglBase: EglBase? = null
    private var peerConnection: PeerConnection? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null

    private var photoChannel: PhotoChannel? = null
    private var videoTrack: VideoTrack? = null
    private var remoteDescriptionApplied = false
    private var endOfCandidatesSent = false

    /** §6.7: buffered until setRemoteDescription resolves. */
    private val pendingRemoteCandidates = mutableListOf<WireIceCandidate>()

    val state: ReceiverState get() = stateMachine.state

    fun eglContext(): EglBase.Context? = eglBase?.eglBaseContext

    fun peerConnectionForStats(): PeerConnection? = peerConnection

    // -----------------------------------------------------------------------
    // Lifecycle
    // -----------------------------------------------------------------------

    fun start() {
        userClosed = false
        connect()
    }

    /** User pressed stop while streaming (§6.10): bye, then create a fresh room. */
    fun endSession() {
        if (stateMachine.state == ReceiverState.PAIRED ||
            stateMachine.state == ReceiverState.NEGOTIATING ||
            stateMachine.state == ReceiverState.STREAMING
        ) {
            send(Payloads.bye("user-stopped"))
        }
        teardownPeerConnection()
        stateMachine.onBye()
        listener.onPairingCleared(appContext.getString(R.string.ended_new_code))
        // bye destroys the room but keeps the old socket joined; a second join on it
        // is rejected, so a fresh room needs a fresh socket.
        reconnectForNewRoom()
    }

    /** The TV app left the screen: end whatever a phone is doing here. */
    fun endSessionIfActive() {
        if (stateMachine.state == ReceiverState.PAIRED ||
            stateMachine.state == ReceiverState.NEGOTIATING ||
            stateMachine.state == ReceiverState.STREAMING
        ) {
            endSession()
        }
    }

    fun stepPhoto(by: Int) {
        photoChannel?.step(by)
    }

    fun requestQrRefresh() {
        // Before "join" the server would reject it; while paired there is no QR.
        if (stateMachine.state != ReceiverState.JOINED) return
        send(Payloads.qr(QrAction.REQUEST))
    }

    fun rotateQr() {
        send(Payloads.qr(QrAction.ROTATE))
    }

    fun release() {
        userClosed = true
        mainHandler.removeCallbacksAndMessages(null)
        send(Payloads.bye("app-closed"))
        webSocket?.close(1000, "receiver closed")
        webSocket = null
        teardownPeerConnection()
        stateMachine.onSocketClosed()
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
    }

    // -----------------------------------------------------------------------
    // WebSocket transport
    // -----------------------------------------------------------------------

    private fun connect() {
        if (webSocket != null) return
        val url = buildString {
            append("ws://")
            append(if (serverHost.startsWith("[") || !serverHost.contains(':')) serverHost else "[$serverHost]")
            append(':').append(serverPort)
            append(Protocol.SIGNALING_PATH)
        }
        val request = Request.Builder()
            .url(url)
            // Protocol §2: the subprotocol is mandatory on every connection.
            .header("Sec-WebSocket-Protocol", Protocol.SUBPROTOCOL)
            .build()

        Log.i(TAG, "Connecting to $url")
        listener.onStateChanged(stateMachine.state, appContext.getString(R.string.preparing_code))
        webSocket = httpClient.newWebSocket(request, socketListener)
    }

    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            Log.i(TAG, "Signaling socket open")
            mainHandler.post {
                reconnectAttempt = 0
                sendJoin()
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            mainHandler.post { handleIncoming(text) }
        }

        /**
         * Protocol §2: binary frames are a protocol violation. Log and ignore;
         * the server owns close-code policy, the client must not crash on it.
         */
        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            Log.w(TAG, "Ignoring binary frame (${bytes.size} bytes); text JSON only")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            Log.i(TAG, "Signaling socket closed: $code $reason")
            mainHandler.post {
                if (webSocket !== this@RtcReceiver.webSocket) return@post
                this@RtcReceiver.webSocket = null
                if (userClosed) {
                    stateMachine.onSocketClosed()
                    listener.onStateChanged(ReceiverState.CLOSED, appContext.getString(R.string.ended))
                    return@post
                }
                if (code == 1008) {
                    // The server also uses 1008 for transient policy closes (heartbeat
                    // timeout, join timeout). Only a fatal error already recorded by
                    // onServerError()/Envelope.parse() means "update required".
                    if (stateMachine.state == ReceiverState.CLOSED) {
                        listener.onError(
                            appContext.getString(R.string.update_required),
                            fatal = true,
                        )
                        listener.onStateChanged(ReceiverState.CLOSED, appContext.getString(R.string.update_required))
                    } else {
                        scheduleReconnect("server closed the socket (1008)")
                    }
                    return@post
                }
                scheduleReconnect("socket closed ($code)")
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w(TAG, "Signaling socket failure", t)
            mainHandler.post {
                if (webSocket !== this@RtcReceiver.webSocket) return@post
                this@RtcReceiver.webSocket = null
                if (userClosed) return@post
                scheduleReconnect(t.message ?: "network error")
            }
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (reconnectScheduled || userClosed) return
        reconnectScheduled = true
        val delayMs = (1_000L shl reconnectAttempt.coerceAtMost(4)).coerceAtMost(15_000L)
        reconnectAttempt++
        listener.onStateChanged(stateMachine.state, appContext.getString(R.string.retrying, delayMs / 1000))
        mainHandler.postDelayed({
            reconnectScheduled = false
            if (!userClosed) connect()
        }, delayMs)
    }

    /**
     * A room destroyed by `bye`/`room-closed`/TTL cannot be re-joined on the same
     * WebSocket (protocol §2: `join` must be the first message). Drop the socket,
     * release the media session and let a fresh connection allocate a new room.
     */
    private fun reconnectForNewRoom() {
        if (userClosed) return
        teardownPeerConnection()
        stateMachine.onPeerLeft()
        reconnectAttempt = 0
        reconnectScheduled = false
        mainHandler.removeCallbacksAndMessages(null)
        val socket = webSocket
        webSocket = null
        try {
            socket?.close(1000, "new room")
        } catch (exception: Exception) {
            Log.w(TAG, "closing socket before rejoin failed", exception)
        }
        connect()
    }

    // -----------------------------------------------------------------------
    // Inbound messages
    // -----------------------------------------------------------------------

    private fun handleIncoming(raw: String) {
        when (val parsed = Envelope.parse(raw)) {
            is EnvelopeParseResult.Failure -> {
                Log.w(TAG, "Rejected frame: ${parsed.code.wire} ${parsed.message}")
                listener.onError(appContext.getString(R.string.generic_error), parsed.fatal)
                if (parsed.fatal) {
                    stateMachine.onFatalError()
                    listener.onStateChanged(ReceiverState.CLOSED, appContext.getString(R.string.update_required))
                    webSocket?.close(parsed.closeCode ?: 1008, "fatal")
                }
            }

            is EnvelopeParseResult.Success -> {
                val envelope = parsed.envelope
                if (!envelope.knownType) {
                    // Conformance #7: unknown types are logged and ignored.
                    Log.i(TAG, "Ignoring unknown message type '${envelope.type}'")
                    return
                }
                try {
                    dispatch(envelope)
                } catch (exception: Exception) {
                    Log.w(TAG, "Malformed payload for '${envelope.type}'", exception)
                    listener.onError(appContext.getString(R.string.generic_error), fatal = false)
                }
            }
        }
    }

    private fun dispatch(envelope: Envelope) {
        when (envelope.type) {
            "welcome" -> onWelcome(Payloads.welcome(envelope))
            "pair-result" -> onPairResult(Payloads.pairResult(envelope))
            "peer-joined" -> {
                val joined = Payloads.peerJoined(envelope)
                joined.peer?.device?.name?.let(listener::onPeerJoined)
            }

            "peer-left" -> onPeerLeft(Payloads.peerLeft(envelope).reason)
            "create-offer" -> onOffer(Payloads.offer(envelope))
            "ice" -> onRemoteIce(Payloads.ice(envelope))
            "qr-payload" -> {
                val payload = Payloads.qrPayload(envelope)
                listener.onPairing(
                    PairingInfo(
                        roomId = payload.roomId.orEmpty(),
                        pin = payload.pin,
                        code = payload.code,
                        qrUri = payload.uri,
                        expiresInSeconds = null,
                    ),
                )
            }

            "ping" -> {
                // Conformance #6: echo `t` verbatim, never use `ts` for timing.
                send(Payloads.pong(envelope.payload.integral("t")))
            }

            "pong" -> Unit
            "error" -> onServerError(envelope)
        }
    }

    private fun onWelcome(welcome: Welcome) {
        val roomId = welcome.roomId
        if (roomId == null) {
            // Conformance #2: a receiver must never accept roomId:null.
            if (welcomeRoomRetries < 1) {
                welcomeRoomRetries++
                listener.onError(appContext.getString(R.string.preparing_code), fatal = false)
                reconnectForNewRoom()
            } else {
                listener.onError(appContext.getString(R.string.server_failed), fatal = true)
                stateMachine.onFatalError()
                webSocket?.close(1008, "invalid welcome")
            }
            return
        }
        welcomeRoomRetries = 0
        // A welcome only follows a join on a new socket. If a media session from the
        // previous socket is still up (signaling reconnect), it cannot be reused with
        // this new room: end it before showing the fresh PIN/QR.
        if (stateMachine.state == ReceiverState.PAIRED ||
            stateMachine.state == ReceiverState.NEGOTIATING ||
            stateMachine.state == ReceiverState.STREAMING
        ) {
            teardownPeerConnection()
        }
        stateMachine.onJoined()
        listener.onStateChanged(ReceiverState.JOINED, appContext.getString(R.string.ready))
        listener.onPairing(
            PairingInfo(
                roomId = roomId,
                pin = welcome.pin,
                code = welcome.code,
                qrUri = welcome.qr,
                expiresInSeconds = welcome.expiresIn,
            ),
        )
    }

    private fun onPairResult(result: PairResult) {
        if (!result.ok) {
            // The receiver normally only receives ok:true; be defensive.
            Log.w(TAG, "pair-result ${result.reason}")
            listener.onError(appContext.getString(R.string.generic_error), fatal = false)
            return
        }
        stateMachine.onPairResult(ok = true)
        listener.onStateChanged(ReceiverState.PAIRED, appContext.getString(R.string.connected_to, result.peer?.device?.name ?: appContext.getString(R.string.generic_phone)))
        result.peer?.device?.name?.let(listener::onPeerJoined)
    }

    private fun onPeerLeft(reason: PeerLeftReason?) {
        listener.onPeerLeft(reason)
        teardownPeerConnection()
        stateMachine.onPeerLeft()
        listener.onPairingCleared(
            when (reason) {
                PeerLeftReason.DISCONNECT -> appContext.getString(R.string.phone_lost)
                PeerLeftReason.TIMEOUT -> appContext.getString(R.string.phone_lost)
                PeerLeftReason.BYE -> appContext.getString(R.string.phone_stopped)
                PeerLeftReason.ROOM_CLOSED -> appContext.getString(R.string.ended_new_code)
                PeerLeftReason.REPLACED -> appContext.getString(R.string.ended_new_code)
                null -> appContext.getString(R.string.ended_new_code)
            },
        )
        // bye / room-closed destroy the room: create a fresh one. disconnect and
        // timeout keep it for RECONNECT_GRACE, so re-request the same QR.
        if (reason == PeerLeftReason.BYE || reason == PeerLeftReason.ROOM_CLOSED ||
            reason == PeerLeftReason.REPLACED || reason == null
        ) {
            reconnectForNewRoom()
        } else {
            send(Payloads.qr(QrAction.REQUEST))
        }
    }

    private fun onServerError(envelope: Envelope) {
        val error = Payloads.serverError(envelope)
        val code = error.code
        val retryAfter = error.details?.integral("retryAfterMs")
        val message = when (code) {
            ErrorCode.PIN_LOCKED -> appContext.getString(R.string.too_many_attempts, (retryAfter ?: 60_000L) / 1000)
            ErrorCode.ROOM_NOT_FOUND -> appContext.getString(R.string.code_expired)
            ErrorCode.BAD_VERSION -> appContext.getString(R.string.update_required)
            else -> appContext.getString(R.string.generic_error)
        }
        Log.w(TAG, "server error ${error.rawCode}")
        listener.onError(message, fatal = code?.fatal == true)
        if (code?.fatal == true) {
            stateMachine.onFatalError()
            listener.onStateChanged(ReceiverState.CLOSED, message)
            // Use 1008 (not 1000) so the close handler does not reconnect a fatal error.
            webSocket?.close(code.closeCode ?: 1008, "fatal")
        } else if (code == ErrorCode.ROOM_NOT_FOUND) {
            reconnectForNewRoom()
        }
    }

    // -----------------------------------------------------------------------
    // SDP / ICE
    // -----------------------------------------------------------------------

    // WebRTC calls the SDP observers on its own thread; state and views live on main.

    private fun onOffer(offer: dev.smartmirror.protocol.Offer) {
        if (stateMachine.state != ReceiverState.PAIRED && stateMachine.state != ReceiverState.NEGOTIATING) {
            Log.w(TAG, "Ignoring create-offer while ${stateMachine.state}")
            return
        }
        val pc = ensurePeerConnection() ?: return
        stateMachine.onOfferReceived()
        listener.onStateChanged(ReceiverState.NEGOTIATING, appContext.getString(R.string.starting_video))

        val description = SessionDescription(SessionDescription.Type.OFFER, offer.sdp)
        pc.setRemoteDescription(
            object : SdpObserverAdapter() {
                override fun onSetSuccess() = onMain {
                    if (peerConnection !== pc) return@onMain
                    remoteDescriptionApplied = true
                    flushPendingCandidates()
                    createAnswer(pc)
                }

                override fun onSetFailure(error: String?) = onMain {
                    Log.e(TAG, "setRemoteDescription failed: $error")
                    listener.onError(appContext.getString(R.string.video_failed), fatal = false)
                }
            },
            description,
        )
    }

    private fun createAnswer(pc: PeerConnection) {
        pc.createAnswer(
            object : SdpObserverAdapter() {
                override fun onCreateSuccess(sdp: SessionDescription?) = onMain {
                    if (peerConnection !== pc) return@onMain
                    if (sdp == null) {
                        listener.onError(appContext.getString(R.string.video_failed), fatal = false)
                        return@onMain
                    }
                    pc.setLocalDescription(
                        object : SdpObserverAdapter() {
                            override fun onSetSuccess() = onMain {
                                if (peerConnection !== pc) return@onMain
                                send(Payloads.answer(sdp.description))
                                listener.onStateChanged(ReceiverState.NEGOTIATING, appContext.getString(R.string.starting_video))
                            }

                            override fun onSetFailure(error: String?) = onMain {
                                Log.e(TAG, "answer failed: $error")
                                listener.onError(appContext.getString(R.string.video_failed), fatal = false)
                            }
                        },
                        sdp,
                    )
                }

                override fun onCreateFailure(error: String?) = onMain {
                    Log.e(TAG, "answer failed: $error")
                    listener.onError(appContext.getString(R.string.video_failed), fatal = false)
                }
            },
            MediaConstraints(),
        )
    }

    private fun onRemoteIce(payload: IcePayload) {
        if (payload is IcePayload.EndOfCandidates) {
            // org.webrtc has no null-candidate overload (addIceCandidate would NPE);
            // the marker is only a gathering hint, so log and ignore it.
            Log.i(TAG, "Remote ICE gathering complete")
            return
        }
        val candidate = (payload as IcePayload.Candidate).toIceCandidate()
        // §6.7: never drop an early candidate.
        if (!remoteDescriptionApplied || peerConnection == null) {
            pendingRemoteCandidates.add(candidate)
            stateMachine.onRemoteCandidateQueued()
            Log.i(TAG, "Queued remote candidate (${pendingRemoteCandidates.size} buffered)")
            return
        }
        peerConnection?.addIceCandidate(toRtcCandidate(candidate))
    }

    private fun flushPendingCandidates() {
        val pc = peerConnection ?: return
        if (pendingRemoteCandidates.isEmpty()) return
        Log.i(TAG, "Flushing ${pendingRemoteCandidates.size} queued remote candidates")
        for (candidate in pendingRemoteCandidates) {
            pc.addIceCandidate(toRtcCandidate(candidate))
        }
        pendingRemoteCandidates.clear()
    }

    private fun toRtcCandidate(candidate: WireIceCandidate): RtcIceCandidate = RtcIceCandidate(
        candidate.sdpMid,
        candidate.sdpMLineIndex ?: 0,
        candidate.candidate,
    )

    private fun onLocalIce(candidate: RtcIceCandidate) {
        if (!stateMachine.canSend("ice")) {
            Log.i(TAG, "Dropping local candidate while ${stateMachine.state}")
            return
        }
        send(
            Payloads.ice(
                WireIceCandidate(
                    candidate = candidate.sdp,
                    sdpMid = candidate.sdpMid,
                    sdpMLineIndex = candidate.sdpMLineIndex,
                    usernameFragment = null,
                ),
            ),
        )
    }

    private fun sendEndOfCandidates() {
        if (endOfCandidatesSent || !stateMachine.canSend("ice")) return
        endOfCandidatesSent = true
        send(Payloads.ice(null))
    }

    // -----------------------------------------------------------------------
    // PeerConnection
    // -----------------------------------------------------------------------

    private fun ensurePeerConnection(): PeerConnection? {
        peerConnection?.let { return it }
        return try {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions(),
            )
            eglBase = EglBase.create()
            val adm = JavaAudioDeviceModule.builder(appContext)
                // Playback-only device: capture-side processing is not needed.
                .setUseHardwareAcousticEchoCanceler(false)
                .setUseHardwareNoiseSuppressor(false)
                .createAudioDeviceModule()
            audioDeviceModule = adm

            val created = PeerConnectionFactory.builder()
                .setAudioDeviceModule(adm)
                // Hardware H.264 decode when the SoC exposes it (RISK #1,
                // ARCHITECTURE §6) with an automatic software fallback.
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase!!.eglBaseContext))
                .createPeerConnectionFactory()
            factory = created

            val configuration = PeerConnection.RTCConfiguration(emptyList()).apply {
                // ARCHITECTURE §2: host candidates only, no TURN, and the
                // session must still connect with zero ICE servers.
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
                iceTransportsType = PeerConnection.IceTransportsType.ALL
            }

            created.createPeerConnection(configuration, peerConnectionObserver).also {
                peerConnection = it
            }
        } catch (exception: Throwable) {
            // RISK #1: if the AAR or its native libs fail to load on this
            // device, surface it instead of pretending the receiver works.
            Log.e(TAG, "PeerConnection creation failed", exception)
            listener.onError(appContext.getString(R.string.video_failed), fatal = true)
            teardownPeerConnection()
            null
        }
    }

    private val peerConnectionObserver = object : PeerConnection.Observer {
        override fun onSignalingChange(newState: PeerConnection.SignalingState?) = Unit

        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
            Log.i(TAG, "ICE connection: $newState")
            if (newState == PeerConnection.IceConnectionState.CONNECTED ||
                newState == PeerConnection.IceConnectionState.COMPLETED
            ) {
                onMain {
                    stateMachine.onConnectionConnected()
                    listener.onStateChanged(stateMachine.state, appContext.getString(R.string.live))
                }
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {
            if (newState == PeerConnection.IceGatheringState.COMPLETE) {
                onMain { sendEndOfCandidates() }
            }
        }

        override fun onIceCandidate(candidate: RtcIceCandidate?) {
            if (candidate != null) onMain { onLocalIce(candidate) }
        }

        override fun onIceCandidatesRemoved(candidates: Array<out RtcIceCandidate>?) = Unit

        override fun onAddStream(stream: MediaStream?) = Unit

        override fun onRemoveStream(stream: MediaStream?) = Unit

        override fun onDataChannel(channel: org.webrtc.DataChannel?) {
            if (channel?.label() != PhotoChannel.LABEL) return
            onMain {
                // A late callback from a torn-down connection, or a second channel.
                if (peerConnection == null || photoChannel != null) return@onMain
                photoChannel = PhotoChannel(appContext, channel, listener)
            }
        }

        override fun onRenegotiationNeeded() = Unit

        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
            Log.i(TAG, "PeerConnection state: $newState")
            onMain {
                when (newState) {
                    PeerConnection.PeerConnectionState.CONNECTED -> {
                        stateMachine.onConnectionConnected()
                        listener.onStateChanged(stateMachine.state, appContext.getString(R.string.live))
                    }

                    PeerConnection.PeerConnectionState.FAILED,
                    PeerConnection.PeerConnectionState.DISCONNECTED,
                    -> listener.onStateChanged(stateMachine.state, appContext.getString(R.string.video_interrupted))
                    else -> Unit
                }
            }
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            val track = transceiver?.receiver?.track()
            if (track is VideoTrack) {
                onMain {
                    // Ignore a callback from a peer connection that was already torn down.
                    if (peerConnection == null) return@onMain
                    videoTrack = track
                    listener.onVideoTrack(track)
                }
            }
        }
    }

    private fun teardownPeerConnection() {
        remoteDescriptionApplied = false
        endOfCandidatesSent = false
        pendingRemoteCandidates.clear()
        videoTrack = null
        photoChannel?.close()
        photoChannel = null
        listener.onPhoto(null)
        listener.onVideoTrack(null)
        peerConnection?.let { pc ->
            pc.close()
            pc.dispose()
        }
        peerConnection = null
        factory?.dispose()
        factory = null
        audioDeviceModule?.release()
        audioDeviceModule = null
        eglBase?.release()
        eglBase = null
    }

    // -----------------------------------------------------------------------
    // Outbound
    // -----------------------------------------------------------------------

    private fun sendJoin() {
        val envelope = Payloads.join(
            role = Role.RECEIVER,
            device = device,
            capabilities = CAPABILITIES,
            id = MessageIds.next(),
        )
        send(envelope)
    }

    private fun send(envelope: Envelope) {
        val socket = webSocket
        if (socket == null) {
            Log.w(TAG, "Dropping '${envelope.type}': socket not open")
            return
        }
        if (envelope.toJsonString().toByteArray(Charsets.UTF_8).size > Protocol.MAX_MESSAGE_BYTES) {
            Log.w(TAG, "Dropping oversized '${envelope.type}'")
            return
        }
        socket.send(envelope.toJsonString())
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private open class SdpObserverAdapter : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    companion object {
        private const val TAG = "RtcReceiver"

        /** SDP is authoritative; these are informational hints (§6.1). */
        val CAPABILITIES = listOf("h264", "vp8", "opus", "audio")
    }
}
