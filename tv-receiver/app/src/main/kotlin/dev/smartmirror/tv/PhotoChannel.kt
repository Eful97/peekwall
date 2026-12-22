package dev.smartmirror.tv

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
class PhotoChannel(
    context: Context,
    private val channel: DataChannel,
    private val listener: Listener,
) : DataChannel.Observer {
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
    private val maxSide = context.getSystemService(ActivityManager::class.java).let { manager ->
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        PhotoInbox.maxSide(memory.totalMem, manager.isLowRamDevice)
    }

    /** Counts what the phone asked to see; only the WebRTC thread changes it. */
    @Volatile
    private var requests = 0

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
            inbox.append(bytes)?.let { if (it.show) show(it.bytes) }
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
            "photo", "preload" -> {
                val id = if (message.has("id")) message.getInt("id") else null
                val show = message.getString("type") == "photo"
                if (!inbox.begin(message.getInt("size"), id, show)) Log.w(TAG, "photo refused: bad size")
            }
            "show" -> inbox.held(message.getInt("id"))?.let(::show)
            "view" -> {
                val scale = message.getDouble("scale").toFloat()
                val x = message.getDouble("x").toFloat()
                val y = message.getDouble("y").toFloat()
                val request = requests
                work { if (request == requests) onMain { listener.onPhotoView(scale, x, y) } }
            }
            "hide" -> {
                requests++
                inbox.clear()
                work { onMain { listener.onPhoto(null) } }
            }
        }
    }

    /** Skips photos already swiped past, so quick swipes do not queue up on a slow TV. */
    private fun show(bytes: ByteArray) {
        val request = ++requests
        work {
            if (request != requests) return@work
            val start = SystemClock.elapsedRealtime()
            val photo = decode(bytes)
            Log.i(TAG, "photo ${photo?.width}x${photo?.height} decoded in ${SystemClock.elapsedRealtime() - start} ms")
            if (photo != null) onMain { listener.onPhoto(photo) }
        }
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > MAX_SIDE) options.inSampleSize *= 2
        // Straight into graphics memory: one copy instead of two, and no upload on the UI thread.
        options.inPreferredConfig = Bitmap.Config.HARDWARE
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: run {
                options.inPreferredConfig = Bitmap.Config.ARGB_8888
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            }
        } catch (error: OutOfMemoryError) {
            // A smaller photo is better than none.
            Log.w(TAG, "photo too large for this TV, halving it", error)
            options.inSampleSize *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        }
    }

    private fun sendReady() {
        send(JSONObject().put("type", "ready").put("maxSide", maxSide).put("preload", true))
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
