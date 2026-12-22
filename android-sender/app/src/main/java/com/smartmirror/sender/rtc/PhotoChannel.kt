package com.smartmirror.sender.rtc

import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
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

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var sending: Job? = null
    private var viewport = PhotoViewport()
    private var closed = false

    init {
        channel.registerObserver(this)
    }

    /** Sends a photo, dropping the one still on its way. [load] returns null if it cannot be read. */
    fun show(load: suspend () -> ByteArray?) {
        val previous = sending
        viewport = PhotoViewport()
        sending = scope.launch {
            // Its last chunk must not land after the new header.
            previous?.cancelAndJoin()
            val jpeg = load() ?: return@launch
            sendText(JSONObject().put("type", "photo").put("size", jpeg.size))
            var offset = 0
            while (offset < jpeg.size) {
                // Little is queued, so a swipe replaces the photo at once.
                while (!closed && channel.bufferedAmount() > MAX_BUFFERED) delay(2)
                val size = minOf(CHUNK, jpeg.size - offset)
                if (!send(DataChannel.Buffer(ByteBuffer.wrap(jpeg, offset, size).slice(), true))) return@launch
                offset += size
            }
            // Zoomed while the photo was on its way.
            if (viewport.scale > 1f) sendViewport()
        }
    }

    fun setViewport(value: PhotoViewport) {
        viewport = value
        if (sending?.isActive != true) sendViewport()
    }

    fun hide() {
        val previous = sending
        sending = scope.launch {
            previous?.cancelAndJoin()
            sendText(JSONObject().put("type", "hide"))
        }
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
                "ready" -> listener.onPhotosReady()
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
        private const val CHUNK = 16 * 1024
        private const val MAX_BUFFERED = 256 * 1024L
    }
}
