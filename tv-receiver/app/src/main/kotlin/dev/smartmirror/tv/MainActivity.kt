package dev.smartmirror.tv

import android.app.Activity
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import dev.smartmirror.protocol.PeerLeftReason
import dev.smartmirror.protocol.Platform
import dev.smartmirror.protocol.Protocol
import dev.smartmirror.protocol.ReceiverState
import dev.smartmirror.protocol.SignalingHub
import org.webrtc.VideoTrack

/**
 * Single activity for both flavors. It owns the view tree and the lifetime of
 * [RtcReceiver]; the player core itself stays flavor-agnostic (ARCHITECTURE §1.1).
 */
class MainActivity : Activity(), RtcReceiver.Listener {

    private lateinit var player: PlayerScreen
    private lateinit var photo: PhotoView
    private lateinit var pairing: PairingScreen
    private lateinit var stats: StatsOverlay

    private var receiver: RtcReceiver? = null
    private var streaming = false
    private lateinit var server: TvSignalingServer
    private lateinit var advertiser: TvAdvertiser
    private var lanIp: String? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        // The TV can boot before the Wi-Fi is up, or change address: redraw the QR.
        override fun onAvailable(network: Network) = runOnUiThread { receiver?.requestQrRefresh() ?: Unit }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersive()

        buildUi()
        pairing.onRotateRequested = { receiver?.rotateQr() }
        advertiser = TvAdvertiser(this)
        lanIp = TvSignalingServer.lanAddress()
        pairing.updateServer(lanIp.orEmpty(), Protocol.SIGNALING_PORT)
        pairing.clearPairing(getString(R.string.preparing_code))

        val hub = SignalingHub(
            qrUri = { room, code ->
                TvSignalingServer.lanAddress()?.let {
                    QrRenderer.buildPairUri(it, Protocol.SIGNALING_PORT, room, code, BuildInfo.deviceName(this))
                }
            },
            schedule = { delayMs, task -> window.decorView.postDelayed(task, delayMs) },
        )
        server = TvSignalingServer(
            hub,
            onReady = { runOnUiThread { if (!isDestroyed) startReceiver() } },
            onFailed = {
                runOnUiThread {
                    pairing.setStatus(getString(R.string.server_failed), isError = true)
                }
            },
        )
        server.start()
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
    }

    override fun onStart() {
        super.onStart()
        advertiser.start()
    }

    /** Home or another app: nobody is watching, so the phone must stop capturing. */
    override fun onStop() {
        advertiser.stop()
        receiver?.endSessionIfActive()
        super.onStop()
    }

    private fun buildUi() {
        player = PlayerScreen(this)
        photo = PhotoView(this)
        pairing = PairingScreen(this)
        stats = StatsOverlay(this)

        val root = FrameLayout(this)
        root.setBackgroundColor(UiKit.BACKGROUND)
        root.addView(player, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        // Over the video: photos can also be shown while the screen is being mirrored.
        root.addView(photo, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        root.addView(pairing, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        root.addView(stats, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END,
        ).apply {
            topMargin = UiKit.dp(this@MainActivity, 20)
            marginEnd = UiKit.dp(this@MainActivity, 24)
        })
        setContentView(root)
    }

    // -----------------------------------------------------------------------
    // Receiver lifecycle
    // -----------------------------------------------------------------------

    private fun startReceiver() {
        receiver?.release()
        stats.detach()
        // The old receiver's EglBase is gone; the renderer must be re-initialised.
        player.release()
        streaming = false
        pairing.visibility = View.VISIBLE
        player.visibility = View.GONE

        val platform = Platform.fromWire(FlavorConfig.PLATFORM_NAME) ?: Platform.ANDROID

        val created = RtcReceiver(
            context = this,
            listener = this,
            serverHost = "127.0.0.1",
            serverPort = Protocol.SIGNALING_PORT,
            deviceName = BuildInfo.deviceName(this),
            platform = platform,
            appVersion = BuildInfo.version(this),
            model = Build.MODEL,
        )
        receiver = created
        created.start()

        pairing.firstFocusView().requestFocus()
    }

    // -----------------------------------------------------------------------
    // RtcReceiver.Listener (always invoked on the main thread)
    // -----------------------------------------------------------------------

    override fun onPairing(info: RtcReceiver.PairingInfo) {
        pairing.visibility = View.VISIBLE
        lanIp = TvSignalingServer.lanAddress()
        pairing.updateServer(lanIp.orEmpty(), Protocol.SIGNALING_PORT)
        pairing.updatePairing(info)
        if (lanIp == null) pairing.setStatus(getString(R.string.no_network), isError = true)
    }

    override fun onPairingCleared(status: String) {
        if (!streaming) pairing.visibility = View.VISIBLE
        pairing.clearPairing(status)
    }

    override fun onStateChanged(state: ReceiverState, detail: String) {
        pairing.setStatus(detail, isError = state == ReceiverState.CLOSED)
        when (state) {
            ReceiverState.STREAMING -> showPlayer(true)
            ReceiverState.CLOSED -> showPlayer(false)
            else -> Unit
        }
    }

    override fun onPeerJoined(deviceName: String) {
        // Trust boundary (ARCHITECTURE §1): name the device that just paired.
        pairing.setStatus(getString(R.string.connected_to, deviceName))
        player.showPlaceholder(getString(R.string.waiting_video_from, deviceName))
    }

    override fun onPeerLeft(reason: PeerLeftReason?) {
        showPlayer(false)
        pairing.setStatus(getString(R.string.ended))
    }

    override fun onVideoTrack(track: VideoTrack?) {
        if (track == null) {
            // Release now: the next session gets a new EglBase and must re-init.
            player.release()
            stats.detach()
            showPlayer(false)
            return
        }
        player.initRenderer(receiver?.eglContext())
        player.attach(track)
        stats.attach(receiver?.peerConnectionForStats())
        showPlayer(true)
    }

    override fun onPhotosReady() {
        if (!player.hasVideo) player.showPlaceholder(getString(R.string.waiting_photo))
    }

    override fun onPhoto(photo: Bitmap?) = this.photo.show(photo)

    override fun onPhotoView(scale: Float, x: Float, y: Float) = photo.setView(scale, x, y)

    override fun onError(message: String, fatal: Boolean) {
        pairing.setStatus(message, isError = true)
        if (fatal) showPlayer(false)
    }

    private fun showPlayer(show: Boolean) {
        streaming = show
        player.visibility = if (show) View.VISIBLE else View.GONE
        pairing.visibility = if (show) View.GONE else View.VISIBLE
        if (!show) {
            stats.detach()
            pairing.firstFocusView().requestFocus()
        }
    }

    // -----------------------------------------------------------------------
    // DPAD
    // -----------------------------------------------------------------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (streaming && if (photo.isShown) handlePhotoKey(keyCode) else handleZoomKey(keyCode)) return true
        when (keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                if (streaming) {
                    receiver?.endSession()
                    showPlayer(false)
                    pairing.setStatus(getString(R.string.ended_new_code))
                    return true
                }
            }

            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                stats.toggle()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** Left and right change photo, unless zoomed in: then the arrows move around it. */
    private fun handlePhotoKey(keyCode: Int): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> photo.cycleZoom()
            KeyEvent.KEYCODE_DPAD_LEFT -> if (photo.isZoomed()) photo.pan(-1, 0) else receiver?.stepPhoto(-1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (photo.isZoomed()) photo.pan(1, 0) else receiver?.stepPhoto(1)
            KeyEvent.KEYCODE_DPAD_UP -> photo.pan(0, -1)
            KeyEvent.KEYCODE_DPAD_DOWN -> photo.pan(0, 1)
            KeyEvent.KEYCODE_BACK -> return photo.resetZoom()
            else -> return false
        }
        return true
    }

    /** Back leaves the zoom first; a second Back ends the session. */
    private fun handleZoomKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
            player.cycleZoom()
            true
        }
        KeyEvent.KEYCODE_DPAD_LEFT -> player.pan(-1, 0)
        KeyEvent.KEYCODE_DPAD_RIGHT -> player.pan(1, 0)
        KeyEvent.KEYCODE_DPAD_UP -> player.pan(0, -1)
        KeyEvent.KEYCODE_DPAD_DOWN -> player.pan(0, 1)
        KeyEvent.KEYCODE_BACK -> player.resetZoom()
        else -> false
    }

    override fun onDestroy() {
        // Tear the renderer down first: it holds an EGL surface on the context
        // owned by RtcReceiver.
        player.release()
        receiver?.release()
        receiver = null
        stats.detach()
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        // stop() blocks while the worker threads end: not on the main thread.
        val closing = server
        Thread { closing.stop(500) }.start()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun enterImmersive() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

}
