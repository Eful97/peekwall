package com.smartmirror.sender

import android.content.Context
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.StringRes
import com.smartmirror.sender.capture.AudioStatus
import com.smartmirror.sender.capture.CaptureEncoder
import com.smartmirror.sender.capture.PlaybackAudioBridge
import com.smartmirror.sender.capture.PlaybackAudioBridges
import com.smartmirror.sender.protocol.ByeReasons
import com.smartmirror.sender.protocol.DeviceInfo
import com.smartmirror.sender.protocol.PairResult
import com.smartmirror.sender.protocol.PeerLeft
import com.smartmirror.sender.protocol.PeerRef
import com.smartmirror.sender.protocol.Protocol
import com.smartmirror.sender.protocol.RoomSummary
import com.smartmirror.sender.protocol.ServerError
import com.smartmirror.sender.protocol.Welcome
import com.smartmirror.sender.rtc.PhotoChannel
import com.smartmirror.sender.rtc.PhotoViewport
import com.smartmirror.sender.rtc.RtcClient
import com.smartmirror.sender.rtc.VideoProfile
import com.smartmirror.sender.state.ConnectionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.webrtc.EglBase

/** Where to stream: a PIN typed by the user, or the room and code of a scanned QR. */
data class StreamRequest(
    val host: String,
    val port: Int = Protocol.PORT,
    /** Null: use the only screen that server offers, or ask. */
    val roomId: String? = null,
    val pin: String? = null,
    val qrCode: String? = null,
    val screenName: String? = null,
    /** Show chosen photos instead of the phone's screen. */
    val photos: Boolean = false,
)

enum class Phase {
    IDLE,

    /** Connecting and checking the PIN or code. */
    CONNECTING,

    /** Paired: Android's screen-capture consent is next. */
    CONSENT,

    /** Capturing; the video is not on the screen yet. */
    STARTING,
    LIVE,

    /** The network dropped; capture is kept while the session is re-established. */
    RECONNECTING,
}

/** Everything the UI renders. Messages are string resources so they stay localized. */
data class SenderUiState(
    val phase: Phase = Phase.IDLE,
    val screenName: String? = null,
    /** Only the chosen photos are sent: no capture. */
    val photosOnly: Boolean = false,
    /** The screen can show photos right now, also during a mirroring session. */
    val photosReady: Boolean = false,
    val audioStatus: AudioStatus = AudioStatus.UNKNOWN,
    val audioStreaming: Boolean = false,
    @param:StringRes val messageRes: Int? = null,
    val messageArg: Int? = null,
    val isError: Boolean = false,
    /** Several screens behind one address: the user has to pick. */
    val roomChoices: List<RoomSummary> = emptyList(),
    /** Set after a wrong PIN, so the UI can ask again for the same screen. */
    val pinRetry: StreamRequest? = null,
)

/**
 * Process-wide session owner shared by [MainActivity], [ScreenCaptureService] and the
 * quick settings tile.
 *
 * Pairing comes before the capture consent: a wrong PIN never starts a capture, and every
 * way a session can end goes through [stop], which also ends the capture service.
 * All methods run on the main thread; RtcClient marshals its callbacks to it.
 */
object SenderController {
    private const val TAG = "SenderController"
    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val START_TIMEOUT_MS = 30_000L
    private const val RETRY_DELAY_MS = 2_000L

    /** A connected screen says at once that it can show photos; older versions stay silent. */
    private const val PHOTOS_TIMEOUT_MS = 6_000L

    private val _state = MutableStateFlow(SenderUiState())
    val state: StateFlow<SenderUiState> = _state.asStateFlow()

    /** Set by the service while it holds the projection: the session is over. */
    var onStopped: (() -> Unit)? = null

    /** Set by the photo viewer: the TV remote asks for the next or previous photo. */
    var onPhotoStep: ((Int) -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private var eglBase: EglBase? = null
    private var rtc: RtcClient? = null
    private var capture: CaptureEncoder? = null
    private var audioBridge: PlaybackAudioBridge? = null
    private var target: StreamRequest? = null

    private val connectTimeout = Runnable { fail(R.string.error_unreachable) }
    private val reconnectTimeout = Runnable { fail(R.string.error_connection_lost) }
    private val photosTimeout = Runnable { fail(R.string.error_photos_unsupported) }
    private val retry = Runnable {
        val request = target ?: return@Runnable
        val client = rtc ?: return@Runnable
        if (client.isConnected) pair() else client.connect(request.host, request.port)
    }

    /** Connects and pairs. On success the phase becomes [Phase.CONSENT]. */
    fun begin(context: Context, request: StreamRequest) {
        if (_state.value.phase != Phase.IDLE) return
        releaseCapture()
        rtc?.shutdown()
        target = request
        _state.value = SenderUiState(phase = Phase.CONNECTING, screenName = request.screenName, photosOnly = request.photos)

        val appContext = context.applicationContext
        val client = RtcClient(
            appContext = appContext,
            eglBase = ensureEglBase(),
            profile = Settings.profile(appContext),
            device = deviceInfo(appContext),
            audioBridge = ensureAudioBridge(appContext),
            listener = clientListener,
            photosOnly = request.photos,
        )
        rtc = client
        handler.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
        client.connect(request.host, request.port)
    }

    fun chooseRoom(roomId: String) {
        target = target?.copy(roomId = roomId) ?: return
        _state.update { it.copy(roomChoices = emptyList()) }
        pair()
    }

    fun pinRetryShown() = _state.update { it.copy(pinRetry = null) }

    fun messageShown() = _state.update { it.copy(messageRes = null) }

    /** Start capture from a service-owned MediaProjection token. */
    fun startCapture(context: Context, projection: MediaProjection): Boolean {
        val client = rtc
        if (client == null || _state.value.phase != Phase.CONSENT) return false
        val encoder = CaptureEncoder(
            context = context.applicationContext,
            eglBase = ensureEglBase(),
            profile = Settings.profile(context),
            audioBridge = ensureAudioBridge(context),
            listener = object : CaptureEncoder.Listener {
                override fun onAudioStatus(status: AudioStatus) {
                    _state.update { it.copy(audioStatus = status) }
                }

                override fun onError(message: String) {
                    Log.w(TAG, message)
                    _state.update { it.copy(audioStreaming = false) }
                }
            },
        )
        return try {
            val tracks = encoder.start(projection, client.peerConnectionFactory())
            capture = encoder
            _state.update {
                it.copy(
                    phase = Phase.STARTING,
                    audioStatus = encoder.audioStatus,
                    audioStreaming = encoder.isAudioStreaming,
                )
            }
            handler.postDelayed(reconnectTimeout, START_TIMEOUT_MS)
            client.attachCapture(tracks)
            // The consent dialog outlived the offer deadline: pair again.
            if (client.state == ConnectionState.JOINED) pair()
            true
        } catch (exception: Exception) {
            Log.e(TAG, "capture start failed", exception)
            encoder.stop()
            false
        }
    }

    /** Shows the first one; the others are the likely next ones. */
    fun showPhotos(photos: List<PhotoChannel.Photo>) {
        rtc?.photos?.show(photos)
    }

    fun setPhotoViewport(viewport: PhotoViewport) {
        rtc?.photos?.setViewport(viewport)
    }

    fun hidePhoto() {
        rtc?.photos?.hide()
    }

    /** The single way out of a session, whoever ends it. */
    fun stop(
        reason: String = ByeReasons.USER_STOPPED,
        @StringRes messageRes: Int? = null,
        messageArg: Int? = null,
        pinRetry: StreamRequest? = null,
    ) {
        handler.removeCallbacksAndMessages(null)
        target = null
        rtc?.stop(reason)
        releaseCapture()
        _state.value = SenderUiState(
            messageRes = messageRes,
            messageArg = messageArg,
            isError = messageRes != null && messageRes != R.string.ended_by_screen,
            pinRetry = pinRetry,
        )
        onStopped?.invoke()
    }

    fun onScreenChanged(orientation: Int) {
        capture?.resize(orientation)
    }

    /** Defensive teardown when the service disappears without a stop. */
    fun onServiceDestroyed() {
        if (capture != null) stop(ByeReasons.ERROR)
    }

    // ---------------------------------------------------------------------
    // Internals
    // ---------------------------------------------------------------------

    private fun fail(@StringRes messageRes: Int, messageArg: Int? = null) =
        stop(ByeReasons.ERROR, messageRes, messageArg)

    /** Worth keeping through a network drop: something is, or is about to be, on the screen. */
    private fun isUnderway() =
        capture != null || (_state.value.photosOnly && _state.value.phase >= Phase.STARTING)

    private fun releaseCapture() {
        capture?.stop()
        capture = null
    }

    private fun pair() {
        val request = target ?: return
        val client = rtc ?: return
        val roomId = request.roomId ?: return
        if (request.qrCode != null) {
            client.pairWithQr(roomId, request.qrCode)
        } else {
            client.pairWithPin(roomId, request.pin.orEmpty())
        }
    }

    /** Same room, same secret: the screen keeps both for RECONNECT_GRACE. */
    private fun reconnect() {
        if (_state.value.phase != Phase.RECONNECTING) {
            _state.update { it.copy(phase = Phase.RECONNECTING, photosReady = false) }
            handler.removeCallbacks(photosTimeout)
            handler.removeCallbacks(reconnectTimeout)
            handler.postDelayed(reconnectTimeout, Protocol.RECONNECT_GRACE_MS)
        }
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, RETRY_DELAY_MS)
    }

    private fun ensureEglBase(): EglBase =
        eglBase ?: EglBase.create().also { eglBase = it }

    /**
     * One bridge per process: the ADM (built with the peer connection factory) and the
     * capture pipeline must share the same PCM queue.
     */
    private fun ensureAudioBridge(context: Context): PlaybackAudioBridge =
        audioBridge ?: PlaybackAudioBridges.create(context.applicationContext).also { audioBridge = it }

    private fun deviceInfo(context: Context): DeviceInfo = DeviceInfo(
        name = Build.MODEL.trim().ifEmpty { "Android phone" }.take(64),
        platform = "android",
        appVersion = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0",
        model = Build.DEVICE?.take(64),
    )

    private val clientListener = object : RtcClient.Listener {
        override fun onStateChanged(state: ConnectionState) {
            if (state != ConnectionState.STREAMING) return
            if (_state.value.photosOnly && !_state.value.photosReady) {
                // Live only once the screen says it can show photos.
                handler.removeCallbacks(photosTimeout)
                handler.postDelayed(photosTimeout, PHOTOS_TIMEOUT_MS)
            }
            if (capture == null) return
            handler.removeCallbacks(retry)
            handler.removeCallbacks(reconnectTimeout)
            _state.update { it.copy(phase = Phase.LIVE) }
        }

        override fun onWelcome(welcome: Welcome) {
            handler.removeCallbacks(connectTimeout)
            val request = target ?: return
            if (request.roomId != null) return pair()
            val free = welcome.rooms.filter { !it.busy }
            when {
                free.size == 1 -> chooseRoom(free.single().roomId)
                free.isNotEmpty() -> _state.update { it.copy(roomChoices = free) }
                welcome.rooms.isNotEmpty() -> fail(R.string.error_screen_busy)
                else -> fail(R.string.error_no_screen)
            }
        }

        override fun onPairResult(result: PairResult) {
            val phase = _state.value.phase
            if (result.ok) {
                val photosStarting = _state.value.photosOnly && phase == Phase.CONNECTING
                if (photosStarting) handler.postDelayed(reconnectTimeout, START_TIMEOUT_MS)
                _state.update {
                    it.copy(
                        phase = when {
                            photosStarting -> Phase.STARTING
                            capture == null && !it.photosOnly -> Phase.CONSENT
                            else -> phase
                        },
                        screenName = it.screenName ?: result.peer?.device?.name,
                    )
                }
                return
            }
            when (result.reason) {
                // The screen has not noticed yet that our old connection is dead.
                "ALREADY_PAIRED" -> if (phase == Phase.RECONNECTING) reconnect() else fail(R.string.error_screen_busy)
                "PIN_LOCKED" -> fail(R.string.error_pin_locked, ((result.retryAfterMs ?: 0L) / 1000L).toInt())
                "BAD_PIN" -> stop(
                    ByeReasons.ERROR,
                    R.string.error_wrong_pin,
                    result.attemptsRemaining ?: 0,
                    pinRetry = target?.copy(pin = null),
                )
                "BAD_CODE", "ROOM_NOT_FOUND" -> fail(R.string.error_code_expired)
                else -> fail(R.string.error_generic)
            }
        }

        override fun onPeerJoined(peer: PeerRef?) = Unit

        override fun onPeerLeft(info: PeerLeft) = stop(messageRes = R.string.ended_by_screen)

        override fun onServerError(error: ServerError, fatal: Boolean) {
            when {
                fatal -> fail(R.string.error_protocol_version)
                // Offer deadline: startCapture() pairs again, or we do if already capturing.
                error.code == "NOT_PAIRED" || error.code == "PEER_GONE" -> if (isUnderway()) reconnect()
                else -> Log.w(TAG, "server error ${error.code}: ${error.message}")
            }
        }

        override fun onPhotosReady() {
            _state.update { it.copy(photosReady = true) }
            if (!_state.value.photosOnly) return
            handler.removeCallbacks(photosTimeout)
            handler.removeCallbacks(retry)
            handler.removeCallbacks(reconnectTimeout)
            _state.update { it.copy(phase = Phase.LIVE) }
        }

        override fun onPhotoStep(by: Int) {
            this@SenderController.onPhotoStep?.invoke(by)
        }

        override fun onFatalError(message: String) = fail(R.string.error_generic)

        override fun onConnectionLost() {
            if (isUnderway()) {
                reconnect()
            } else {
                fail(
                    if (_state.value.phase == Phase.CONNECTING) R.string.error_unreachable else R.string.error_connection_lost,
                )
            }
        }
    }
}
