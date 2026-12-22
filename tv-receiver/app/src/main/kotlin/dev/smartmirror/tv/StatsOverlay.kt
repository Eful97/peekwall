package dev.smartmirror.tv

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.TextView
import org.webrtc.PeerConnection
import org.webrtc.RTCStatsReport
import java.util.Locale

/**
 * Diagnostics overlay: resolution, frame rate, measured bitrate, RTT and ICE
 * state, sampled from `PeerConnection.getStats` once per second.
 *
 * Kept out of the player core's control path: a missing/stale stats report only
 * hides numbers, it never changes the session.
 */
class StatsOverlay(context: Context) : TextView(context) {

    private val handler = Handler(Looper.getMainLooper())
    private var peerConnection: PeerConnection? = null
    private var running = false
    private var lastBytes = -1.0
    private var lastSampleAtMs = 0L
    private var visibleByUser = false

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            requestStats()
            handler.postDelayed(this, SAMPLE_INTERVAL_MS)
        }
    }

    init {
        setTextColor(UiKit.TEXT)
        background = UiKit.rounded(context, Color.parseColor("#D90F1216"))
        textSize = 15f
        typeface = android.graphics.Typeface.MONOSPACE
        gravity = Gravity.START
        setPadding(UiKit.dp(context, 16), UiKit.dp(context, 12), UiKit.dp(context, 16), UiKit.dp(context, 12))
        setLineSpacing(UiKit.dp(context, 3).toFloat(), 1f)
        visibility = GONE
        setText(R.string.stats_waiting)
    }

    fun attach(connection: PeerConnection?) {
        detach()
        peerConnection = connection
        running = connection != null
        lastBytes = -1.0
        lastSampleAtMs = 0L
        if (running) {
            visibility = if (visibleByUser) VISIBLE else GONE
            setText(R.string.stats_waiting)
            handler.post(tick)
        }
    }

    fun detach() {
        running = false
        handler.removeCallbacks(tick)
        peerConnection = null
        visibility = GONE
    }

    fun toggle() {
        visibleByUser = !visibleByUser
        visibility = if (visibleByUser && running) VISIBLE else GONE
    }

    fun setVisible(visible: Boolean) {
        visibleByUser = visible
        visibility = if (visible && running) VISIBLE else GONE
    }

    private fun requestStats() {
        val connection = peerConnection ?: return
        connection.getStats { report ->
            val snapshot = parse(report, System.currentTimeMillis())
            handler.post { render(snapshot) }
        }
    }

    private fun render(snapshot: Snapshot) {
        if (!running) return
        if (snapshot.width == null && snapshot.codec == null && snapshot.rttMs == null) {
            setText(R.string.stats_waiting)
            return
        }
        val lines = buildString {
            append("PEEKWALL  v${BuildInfo.version(context)}\n")
            if (snapshot.width != null && snapshot.height != null) {
                append("video   ${snapshot.width}x${snapshot.height}")
                snapshot.fps?.let { append(" @ ${format(it.toDoubleOrNull() ?: 0.0)} fps") }
                append('\n')
            }
            snapshot.bitrateKbps?.let { append("bitrate ${format(it / 1000.0)} Mbps\n") }
            append("rtt     ${snapshot.rttMs?.let { "${format(it)} ms" } ?: "n/a"}\n")
            append("ice     ${snapshot.iceState}\n")
            snapshot.codec?.let { append("codec   $it\n") }
            append("frames  ${snapshot.framesDecoded ?: 0} decoded")
        }
        text = lines
    }

    private fun format(value: Double): String = String.format(Locale.US, "%.1f", value)

    /** RTCStats members are exposed as Any; numbers may be strings or numbers. */
    private fun number(value: Any?): Double? = when (value) {
        is Number -> value.toDouble()
        is String -> value.toDoubleOrNull()
        else -> null
    }

    private fun parse(report: RTCStatsReport, nowMs: Long): Snapshot {
        var width: String? = null
        var height: String? = null
        var fps: String? = null
        var bytes: Double? = null
        var rttSeconds: Double? = null
        var framesDecoded: Long? = null
        var codec: String? = null

        for (stats in report.statsMap.values) {
            val members = stats.members
            when (stats.type) {
                "inbound-rtp" -> {
                    if (members["kind"]?.toString() == "video" || members.containsKey("frameWidth")) {
                        width = members["frameWidth"]?.toString()?.takeIf { it != "0" }
                        height = members["frameHeight"]?.toString()?.takeIf { it != "0" }
                        fps = members["framesPerSecond"]?.toString()
                        framesDecoded = number(members["framesDecoded"])?.toLong()
                        // `bytesReceived` is optional in some WebRTC builds.
                        bytes = number(members["bytesReceived"])
                        codec = members["codecId"]?.toString()?.let { codecId ->
                            report.statsMap[codecId]?.members?.get("mimeType")?.toString()
                        }
                    }
                }

                "candidate-pair" -> {
                    if (members["state"]?.toString() == "succeeded") {
                        number(members["currentRoundTripTime"])?.let { seconds ->
                            if (rttSeconds == null || seconds > 0.0) rttSeconds = seconds
                        }
                    }
                }
            }
        }

        val elapsedMs = if (lastSampleAtMs == 0L) 0L else (nowMs - lastSampleAtMs).coerceAtLeast(1L)
        val bitrateKbps = if (bytes != null && lastBytes >= 0.0 && elapsedMs > 0) {
            ((bytes - lastBytes) * 8.0 / elapsedMs.toDouble())
        } else {
            null
        }
        if (bytes != null) lastBytes = bytes
        lastSampleAtMs = nowMs

        val iceState = try {
            peerConnection?.iceConnectionState()?.name ?: "unknown"
        } catch (ignored: Throwable) {
            "unknown"
        }

        return Snapshot(
            width = width,
            height = height,
            fps = fps,
            bitrateKbps = bitrateKbps,
            rttMs = rttSeconds?.times(1000.0),
            iceState = iceState.lowercase(Locale.US),
            codec = codec,
            framesDecoded = framesDecoded,
        )
    }

    private data class Snapshot(
        val width: String?,
        val height: String?,
        val fps: String?,
        val bitrateKbps: Double?,
        val rttMs: Double?,
        val iceState: String,
        val codec: String?,
        val framesDecoded: Long?,
    )

    private companion object {
        const val SAMPLE_INTERVAL_MS = 1_000L
    }
}
