package dev.smartmirror.tv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.smartmirror.protocol.PhotoInbox
import org.json.JSONException
import org.json.JSONObject
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * TV end of the "photos" data channel (docs/SIGNALING_PROTOCOL.md §6.12).
 *
 * WebRTC delivers on its own thread; decoding and everything after it goes through one
 * worker, so a zoom never overtakes the photo it belongs to.
 */
class PhotoChannel(private val channel: DataChannel, private val listener: Listener) : DataChannel.Observer {
    /** Called on the main thread. */
    interface Listener {
        /** The channel is up: a phone may send photos. */
        fun onPhotosReady()

        /** Null hides the photo. */
        fun onPhoto(photo: Bitmap?)

        /** [scale] 1 is the whole photo; x and y are the point at the centre, 0 to 1. */
        fun onPhotoView(scale: Float, x: Float, y: Float)
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val inbox = PhotoInbox()

    @Volatile
    private var closed = false

    init {
        channel.registerObserver(this)
        if (channel.state() == DataChannel.State.OPEN) sendReady()
    }

    /** The remote control asks the phone for the next (1) or previous (-1) photo. */
    fun step(by: Int) = send(JSONObject().put("type", "step").put("by", by))

    fun close() {
        closed = true
        channel.unregisterObserver()
        channel.dispose()
        worker.shutdownNow()
    }

    override fun onBufferedAmountChange(previousAmount: Long) = Unit

    override fun onStateChange() {
        main.post { if (!closed && channel.state() == DataChannel.State.OPEN) sendReady() }
    }

    override fun onMessage(buffer: DataChannel.Buffer) {
        // The native buffer is only valid during this call.
        val bytes = ByteArray(buffer.data.remaining()).also(buffer.data::get)
        if (buffer.binary) {
            inbox.append(bytes)?.let { photo -> work { show(photo) } }
            return
        }
        try {
            onCommand(JSONObject(String(bytes, Charsets.UTF_8)))
        } catch (exception: JSONException) {
            Log.w(TAG, "ignoring malformed photo message", exception)
        }
    }

    private fun onCommand(message: JSONObject) {
        when (message.optString("type")) {
            "photo" -> if (!inbox.begin(message.getInt("size"))) Log.w(TAG, "photo refused: bad size")
            "view" -> {
                val scale = message.getDouble("scale").toFloat()
                val x = message.getDouble("x").toFloat()
                val y = message.getDouble("y").toFloat()
                work { onMain { listener.onPhotoView(scale, x, y) } }
            }
            "hide" -> work { onMain { listener.onPhoto(null) } }
        }
    }

    private fun show(bytes: ByteArray) {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > MAX_SIDE) options.inSampleSize *= 2
        val photo = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (error: OutOfMemoryError) {
            // Cheap sticks: a smaller photo is better than none.
            Log.w(TAG, "photo too large for this TV, halving it", error)
            options.inSampleSize *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        }
        if (photo == null) Log.w(TAG, "photo could not be decoded") else onMain { listener.onPhoto(photo) }
    }

    private fun sendReady() {
        send(JSONObject().put("type", "ready"))
        listener.onPhotosReady()
    }

    private fun send(message: JSONObject) {
        if (closed || channel.state() != DataChannel.State.OPEN) return
        channel.send(DataChannel.Buffer(ByteBuffer.wrap(message.toString().toByteArray()), false))
    }

    private fun work(task: () -> Unit) {
        if (!closed) worker.execute(task)
    }

    private fun onMain(task: () -> Unit) {
        main.post { if (!closed) task() }
    }

    companion object {
        const val LABEL = "photos"
        private const val TAG = "PhotoChannel"

        /** Largest texture every supported GPU can draw. */
        private const val MAX_SIDE = 4096
    }
}
