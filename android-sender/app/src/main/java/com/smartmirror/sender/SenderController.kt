package com.smartmirror.sender

import android.content.Context
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import androidx.annotation.StringRes
import com.smartmirror.sender.capture.AudioStatus
import com.smartmirror.sender.capture.CaptureEncoder
import com.smartmirror.sender.capture.PlaybackAudioBridge
import com.smartmirror.sender.capture.PlaybackAudioBridges
import com.smartmirror.sender.pairing.PinValidation
import com.smartmirror.sender.pairing.PinValidator
import com.smartmirror.sender.pairing.QrPairingUri
import com.smartmirror.sender.protocol.ByeReasons
import com.smartmirror.sender.protocol.DeviceInfo
import com.smartmirror.sender.protocol.PeerLeft
import com.smartmirror.sender.protocol.PairResult
import com.smartmirror.sender.protocol.PeerRef
import com.smartmirror.sender.protocol.Protocol
import com.smartmirror.sender.protocol.RoomSummary
import com.smartmirror.sender.protocol.ServerError
import com.smartmirror.sender.protocol.Welcome
import com.smartmirror.sender.rtc.RtcClient
import com.smartmirror.sender.rtc.VideoProfile
import com.smartmirror.sender.state.ConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.webrtc.EglBase

/** What the user asked to stream: a room + PIN, or a scanned QR target. */
data class StreamRequest(
    val host: String,
    val port: Int = Protocol.PORT,
    val roomId: String? = null,
    val pin: String? = null,
    val qrCode: String? = null,
)

/** Everything the UI renders. Messages are string resources so they stay localized. */
data class SenderUiState(
    val connection: ConnectionState = ConnectionState.IDLE,
    val rooms: List<RoomSummary> = emptyList(),
    val selectedRoomId: String? = null,
    val peerName: String? = null,
    val audioStatus: AudioStatus = AudioStatus.UNKNOWN,
    val audioStreaming: Boolean = false,
    val captureReady: Boolean = false,
    val rttMs: Long? = null,
    @param:StringRes val messageRes: Int? = null,
    val messageArgs: List<String> = emptyList(),
)

/**
 * Process-wide session owner shared by [MainActivity] and [ScreenCaptureService].
 *
 * The service exists for capture lifetime + foreground notification; signaling and the
 * peer connection live here so the UI can keep observing while capture runs. All methods
 * are called on the main thread (activity/service callbacks), and RtcClient already
 * marshals its callbacks to the main looper.
 */
object SenderController {
    private const val TAG = "SenderController"
    private const val APP_VERSION = "0.1.0"

    private val _state = MutableStateFlow(SenderUiState())
    val state: StateFlow<SenderUiState> = _state.asStateFlow()

    // Above the protocol's 720p default: photos need the pixels, and the link is a LAN.
    val profile: VideoProfile = VideoProfile(
        width = VideoProfile.MAX_WIDTH,
        height = VideoProfile.MAX_HEIGHT,
        maxBitrateKbps = VideoProfile.MAX_BITRATE_KBPS,
    )

    private var eglBase: EglBase? = null
    private var rtc: RtcClient? = null
    private var capture: CaptureEncoder? = null
    private var audioBridge: PlaybackAudioBridge? = null
    private var currentHost: String? = null
    private var currentPort: Int = Protocol.PORT
    private var pendingPairing: PendingPairing? = null

    private data class PendingPairing(
        val roomId: String,
        val pin: String? = null,
        val code: String? = null,
    )

    fun connect(context: Context, host: String, port: Int = Protocol.PORT) {
        val normalizedHost = host.trim()
        if (normalizedHost.isEmpty()) {
            message(R.string.error_invalid_host)
            return
        }
        if (port !in 1..65535) {
            message(R.string.error_invalid_port)
            return
        }

        val existing = rtc
        if (existing != null &&
            existing.state != ConnectionState.CLOSED &&
            existing.isConnected &&
            currentHost == normalizedHost &&
            currentPort == port
        ) {
            return
        }
        // Never dispose the factory under live capture tracks: stop capture first.
        releaseCapture()
        existing?.shutdown()
        rtc = null
        currentHost = normalizedHost
        currentPort = port
        _state.update { it.copy(connection = ConnectionState.IDLE, rooms = emptyList(), selectedRoomId = null) }

        val client = ensureClient(context)
        client.connect(normalizedHost, port)
    }

    fun selectRoom(roomId: String) {
        _state.update { it.copy(selectedRoomId = roomId) }
    }

    fun pairWithPin(context: Context, pin: String) {
        val roomId = _state.value.selectedRoomId
        if (roomId == null) {
            message(R.string.error_select_room)
            return
        }
        when (PinValidator.validate(pin)) {
            PinValidation.NotFourDigits -> {
                message(R.string.error_invalid_pin)
                return
            }
            PinValidation.Trivial -> {
                message(R.string.error_trivial_pin)
                return
            }
            PinValidation.Valid -> Unit
        }
        val client = rtc
        if (client == null || client.state != ConnectionState.JOINED) {
            message(R.string.error_connection, "not joined yet")
            return
        }
        message(R.string.pairing_with_pin)
        client.pairWithPin(roomId, pin)
    }

    /** QR flow: the URI is authoritative for host/port/room/code (§7.1). */
    fun pairWithQr(context: Context, uri: QrPairingUri) {
        pendingPairing = PendingPairing(uri.roomId, code = uri.code)
        val client = rtc
        // Reuse a working connection when it already talks to this server (which the
        // room list proves even if the QR uses an IP and we connected by hostname).
        val alreadyOnServer = client != null &&
            client.state == ConnectionState.JOINED &&
            (currentHost == uri.host && currentPort == uri.port ||
                _state.value.rooms.any { it.roomId == uri.roomId })
        if (alreadyOnServer) {
            client?.let(::pairPending)
            return
        }
        connect(context, uri.host, uri.port)
    }

    /** Start capture from a service-owned MediaProjection token. */
    fun startCapture(context: Context, projection: MediaProjection): Boolean {
        capture?.stop()
        capture = null

        val client = ensureClient(context)
        val encoder = CaptureEncoder(
            context = context.applicationContext,
            eglBase = ensureEglBase(),
            profile = profile,
            audioBridge = ensureAudioBridge(context),
            listener = object : CaptureEncoder.Listener {
                override fun onAudioStatus(status: AudioStatus) {
                    _state.update { it.copy(audioStatus = status) }
                }

                override fun onError(message: String) {
                    _state.update { state ->
                        state.copy(messageRes = R.string.error_connection, messageArgs = listOf(message))
                    }
                }
            },
        )

        return try {
            val tracks = encoder.start(projection, client.peerConnectionFactory())
            capture = encoder
            _state.update {
                it.copy(
                    captureReady = true,
                    audioStatus = encoder.audioStatus,
                    audioStreaming = encoder.isAudioStreaming,
                )
            }
            client.attachCapture(tracks)
            true
        } catch (exception: Exception) {
            Log.e(TAG, "capture start failed", exception)
            encoder.stop()
            message(R.string.error_capture_denied)
            false
        }
    }

    /**
     * Called once the projection token exists: connects if needed, then pairs.
     *
     * Capture is already attached, so `pair-result.ok` leads straight to `create-offer`
     * inside the 30 s offer deadline.
     */
    fun startSession(context: Context, request: StreamRequest) {
        val sameTarget = currentHost == request.host && currentPort == request.port
        var client = rtc
        if (client == null || client.state == ConnectionState.CLOSED || !sameTarget || !client.isConnected) {
            // The capture (if any) was created from the old client's factory, so stop
            // it before the factory is disposed, then reconnect to the new target.
            // A STREAMING client whose socket died must also be recreated: reusing it
            // would keep offerSent/peerConnection from the dead session.
            releaseCapture()
            rtc?.shutdown()
            rtc = null
            client = null
        }
        if (client == null) {
            currentHost = request.host
            currentPort = request.port
            client = ensureClient(context)
        }
        if (!client.isConnected) {
            client.connect(request.host, request.port)
        }

        pendingPairing = when {
            request.qrCode != null && request.roomId != null ->
                PendingPairing(request.roomId, code = request.qrCode)
            request.pin != null && request.roomId != null ->
                PendingPairing(request.roomId, pin = request.pin)
            else -> pendingPairing
        }
        request.roomId?.let { roomId ->
            _state.update { it.copy(selectedRoomId = roomId) }
        }
        if (_state.value.connection == ConnectionState.JOINED) {
            rtc?.let(::pairPending)
        }
    }

    fun stop(reason: String = ByeReasons.USER_STOPPED) {
        pendingPairing = null
        rtc?.stop(reason)
        releaseCapture()
        _state.update {
            it.copy(
                connection = ConnectionState.CLOSED,
                captureReady = false,
                audioStreaming = false,
                peerName = null,
                rttMs = null,
                messageRes = R.string.stopped,
                messageArgs = emptyList(),
            )
        }
    }

    fun onScreenChanged(orientation: Int) {
        capture?.resize(orientation)
    }

    /** Capture revoked / service destroyed: stop capture, keep the signaling state. */
    fun releaseCapture() {
        capture?.stop()
        capture = null
        _state.update { it.copy(captureReady = false, audioStreaming = false) }
    }

    /** Defensive teardown when the service disappears without a user stop. */
    fun onServiceDestroyed() {
        releaseCapture()
        rtc?.shutdown()
        rtc = null
        currentHost = null
        _state.update { it.copy(connection = ConnectionState.CLOSED) }
    }

    fun shutdown() {
        pendingPairing = null
        releaseCapture()
        rtc?.shutdown()
        rtc = null
        eglBase?.release()
        eglBase = null
        audioBridge = null
        currentHost = null
        _state.value = SenderUiState()
    }

    // ---------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------

    private fun ensureEglBase(): EglBase =
        eglBase ?: EglBase.create().also { eglBase = it }

    /**
     * One bridge per process session: the ADM (built with the peer connection factory)
     * and the capture pipeline must share the same PCM queue.
     */
    private fun ensureAudioBridge(context: Context): PlaybackAudioBridge =
        audioBridge ?: PlaybackAudioBridges.create(context.applicationContext).also { audioBridge = it }

    private fun ensureClient(context: Context): RtcClient {
        rtc?.let { existing ->
            if (existing.state != ConnectionState.CLOSED) return existing
            // Dispose a stopped client (and its factory/ADM) only after its capture
            // tracks are gone; otherwise the next factory would own orphan tracks.
            releaseCapture()
            existing.shutdown()
            rtc = null
        }
        val client = RtcClient(
            appContext = context.applicationContext,
            eglBase = ensureEglBase(),
            profile = profile,
            device = deviceInfo(),
            audioBridge = ensureAudioBridge(context),
            listener = clientListener,
        )
        rtc = client
        return client
    }

    private fun pairPending(client: RtcClient) {
        val pending = pendingPairing ?: return
        pendingPairing = null
        when {
            pending.code != null -> {
                message(R.string.pairing_with_qr)
                client.pairWithQr(pending.roomId, pending.code)
            }
            pending.pin != null -> {
                message(R.string.pairing_with_pin)
                client.pairWithPin(pending.roomId, pending.pin)
            }
        }
    }

    private fun deviceInfo(): DeviceInfo {
        val model = Build.MODEL.trim().ifEmpty { "Android phone" }
        return DeviceInfo(
            name = model.take(64),
            platform = "android",
            appVersion = APP_VERSION,
            model = Build.DEVICE?.take(64),
        )
    }

    private fun message(@StringRes resource: Int, vararg args: String) {
        _state.update { it.copy(messageRes = resource, messageArgs = args.toList()) }
    }

    private val clientListener = object : RtcClient.Listener {
        override fun onStateChanged(state: ConnectionState) {
            _state.update { current ->
                val updated = current.copy(connection = state)
                when (state) {
                    ConnectionState.PAIRED -> updated.copy(messageRes = R.string.pairing_success)
                    ConnectionState.STREAMING -> updated.copy(messageRes = R.string.streaming_started)
                    else -> updated
                }
            }
        }

        override fun onWelcome(welcome: Welcome) {
            _state.update {
                it.copy(rooms = welcome.rooms, selectedRoomId = it.selectedRoomId ?: welcome.roomId ?: welcome.rooms.singleOrNull()?.roomId)
            }
            rtc?.let { client ->
                if (pendingPairing != null) pairPending(client)
            }
        }

        override fun onPairResult(result: PairResult) {
            if (!result.ok) {
                val attempts = result.attemptsRemaining ?: 0
                if (result.reason == "PIN_LOCKED") {
                    val retry = ((result.retryAfterMs ?: 0L) / 1000L).toInt()
                    _state.update {
                        it.copy(messageRes = R.string.error_pairing_locked, messageArgs = listOf(retry.toString()))
                    }
                } else {
                    _state.update {
                        it.copy(
                            messageRes = R.string.error_pairing_format,
                            messageArgs = listOf(result.reason ?: "UNKNOWN", attempts.toString()),
                        )
                    }
                }
                return
            }
            _state.update {
                it.copy(peerName = result.peer?.device?.name ?: result.peer?.role)
            }
        }

        override fun onPeerJoined(peer: PeerRef?) {
            _state.update { it.copy(peerName = peer?.device?.name ?: peer?.role ?: it.peerName) }
        }

        override fun onPeerLeft(info: PeerLeft) {
            _state.update {
                it.copy(peerName = null, connection = ConnectionState.JOINED)
            }
        }

        override fun onServerError(error: ServerError, fatal: Boolean) {
            if (fatal) {
                _state.update { it.copy(messageRes = R.string.error_protocol_version, messageArgs = emptyList()) }
            } else if (error.code != "PIN_LOCKED") {
                // PIN_LOCKED also arrives as pair-result with retryAfterMs; keep that
                // more useful message instead of overwriting it with a generic error.
                _state.update {
                    it.copy(
                        messageRes = R.string.error_connection,
                        messageArgs = listOf("${error.code}: ${error.message ?: ""}"),
                    )
                }
            }
        }

        override fun onTransportError(message: String) {
            _state.update {
                it.copy(messageRes = R.string.error_connection, messageArgs = listOf(message))
            }
        }

        override fun onRttMeasured(rttMs: Long) {
            _state.update { it.copy(rttMs = rttMs) }
        }
    }
}
