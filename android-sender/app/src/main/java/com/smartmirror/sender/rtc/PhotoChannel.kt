package com.smartmirror.sender.rtc

import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject
import org.webrtc.DataChannel
import java.nio.ByteBuffer

/** What part of a photo is being looked at: [x] and [y] are the point at the centre, 0 to 1. */
data class PhotoViewport(val scale: Float = 1f, val x: Float = 0.5f, val y: Float = 0.5f)

/**
 * Phone end of the "photos" data channel (docs/SIGNALING_PROTOCOL.md §6.12). It travels
 * inside the same encrypted peer connection as the video. Used from the main thread.
 */
class PhotoChannel(private val channel: DataChannel, private val listener: Listener) : DataChannel.Observer {
    /** Called on the main thread. */
    interface Listener {
        /** The screen can show photos: older versions never say so. */
        fun onPhotosReady()

        /** The TV remote asks for the next (1) or previous (-1) photo. */
        fun onPhotoStep(by: Int)
    }

    /** [key] tells photos apart; [load] returns a JPEG within the given side, or null if unreadable. */
    class Photo(val key: Any, val load: suspend (maxSide: Int) -> ByteArray?)

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val queue = PhotoQueue()
    private val ids = HashMap<Any, Int>()
    private var loaders: Map<Int, Photo> = emptyMap()
    private var sending: Job? = null

    /** The photo being loaded or sent, and whether the TV was told to show it. */
    private var current: Int? = null
    private var currentShows = false
    private var maxSide = DEFAULT_MAX_SIDE
    private var viewport = PhotoViewport()
    private var closed = false

    init {
        channel.registerObserver(this)
    }

    /** The first photo is shown, the others are sent ahead so that the next swipe is instant. */
    fun show(photos: List<Photo>) {
        val wanted = photos.associateBy { photo -> ids.getOrPut(photo.key) { ids.size } }
        loaders = wanted
        if (wanted.keys.firstOrNull() != queue.shown) viewport = PhotoViewport()
        queue.want(wanted.keys.toList())
        Log.i(TAG, "photo ${wanted.keys.firstOrNull()} wanted")
        // Everything runs on the main thread, so a cancelled job sends nothing more.
        val useful = current?.let { queue.isUseful(it) && (!currentShows || queue.isWantedNow(it)) } == true
        if (sending?.isActive == true && useful) return
        sending?.cancel()
        sending = scope.launch { sendAll() }
    }

    fun setViewport(value: PhotoViewport) {
        viewport = value
        // Zoomed while the photo is on its way: sendAll() follows up.
        if (loaders.keys.firstOrNull() == queue.shown) sendViewport()
    }

    fun hide() {
        sending?.cancel()
        queue.clear()
        loaders = emptyMap()
        sendText(JSONObject().put("type", "hide"))
    }

    private suspend fun sendAll() {
        while (true) {
            val step = queue.next() ?: break
            when (step) {
                is PhotoQueue.Step.Show -> if (!sendText(JSONObject().put("type", "show").put("id", step.id))) return
                is PhotoQueue.Step.Send -> {
                    current = step.id
                    currentShows = false
                    val jpeg = loaders.getValue(step.id).load(maxSide)
                    if (jpeg == null) {
                        queue.onUnreadable(step.id)
                        continue
                    }
                    // The user may have swiped to it, or away from it, while it was loading.
                    val show = queue.isWantedNow(step.id)
                    currentShows = show
                    if (!sendPhoto(step.id, jpeg, show)) return
                    queue.onDone(step.copy(show = show))
                    current = null
                    if (show && viewport.scale > 1f) sendViewport()
                    continue
                }
            }
            queue.onDone(step)
            if (viewport.scale > 1f) sendViewport()
        }
    }

    private suspend fun sendPhoto(id: Int, jpeg: ByteArray, show: Boolean): Boolean {
        val type = if (show) "photo" else "preload"
        sendText(JSONObject().put("type", type).put("id", id).put("size", jpeg.size))
        var offset = 0
        while (offset < jpeg.size) {
            // Little is queued, so a swipe replaces the photo at once.
            while (!closed && channel.bufferedAmount() > MAX_BUFFERED) delay(2)
            val size = minOf(CHUNK, jpeg.size - offset)
            if (!send(DataChannel.Buffer(ByteBuffer.wrap(jpeg, offset, size).slice(), true))) return false
            offset += size
        }
        return true
    }

    fun close() {
        closed = true
        scope.cancel()
        channel.unregisterObserver()
        channel.dispose()
    }

    override fun onBufferedAmountChange(previousAmount: Long) = Unit

    override fun onStateChange() = Unit

    override fun onMessage(buffer: DataChannel.Buffer) {
        if (buffer.binary) return
        val bytes = ByteArray(buffer.data.remaining()).also(buffer.data::get)
        val message = try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (exception: JSONException) {
            Log.w(TAG, "ignoring malformed photo message", exception)
            return
        }
        main.post {
            if (closed) return@post
            when (message.optString("type")) {
                "ready" -> {
                    // A small TV asks for small photos: faster to send, decode and draw.
                    maxSide = message.optInt("maxSide", DEFAULT_MAX_SIDE).coerceIn(640, DEFAULT_MAX_SIDE)
                    queue.preload = message.optBoolean("preload")
                    listener.onPhotosReady()
                }
                "step" -> listener.onPhotoStep(message.optInt("by"))
            }
        }
    }

    private fun sendViewport() = sendText(
        JSONObject().put("type", "view")
            .put("scale", viewport.scale.toDouble())
            .put("x", viewport.x.toDouble())
            .put("y", viewport.y.toDouble()),
    )

    private fun sendText(message: JSONObject) =
        send(DataChannel.Buffer(ByteBuffer.wrap(message.toString().toByteArray()), false))

    private fun send(buffer: DataChannel.Buffer) =
        !closed && channel.state() == DataChannel.State.OPEN && channel.send(buffer)

    companion object {
        const val LABEL = "photos"
        private const val TAG = "PhotoChannel"
        /** Well above Full HD, so zooming in on the TV still finds detail. */
        const val DEFAULT_MAX_SIDE = 3072
        private const val CHUNK = 16 * 1024
        private const val MAX_BUFFERED = 256 * 1024L
    }
}
