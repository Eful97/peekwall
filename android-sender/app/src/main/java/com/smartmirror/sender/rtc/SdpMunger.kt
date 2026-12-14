package com.smartmirror.sender.rtc

/**
 * SDP rewriting for the v0.1 media contract (`docs/ARCHITECTURE.md` §2):
 *
 * - H.264 **Constrained Baseline**, `profile-level-id=42e028`
 * - `packetization-mode=1`
 * - no simulcast/SVC, single spatial + temporal layer
 * - send-side bandwidth via `b=AS` (kbps) and `b=TIAS` (bps)
 * - resolution/frame-rate caps via H.264 `max-fs` / `max-mbps` / `max-fr`
 *
 * The server treats SDP as opaque, so the sender is the only place this can be enforced.
 * WebRTC's offer normally lists VP8/VP9/H264; the receiver only needs H.264, so the
 * video m-line is reduced to the single H.264 payload type and every other codec's
 * `rtpmap`/`fmtp`/`rtcp-fb` lines are removed. The audio section is left untouched.
 *
 * Pure string transformation — unit-tested on the JVM.
 */
object SdpMunger {
    const val H264_PROFILE_LEVEL_ID = "42e028" // level 4.0: 3.1 stops at 720p
    const val PACKETIZATION_MODE = "1"
    const val LEVEL_ASYMMETRY_ALLOWED = "1"

    private const val RTPMAP = "a=rtpmap:"
    private const val FMTP = "a=fmtp:"
    private const val RTCP_FB = "a=rtcp-fb:"

    fun forceH264ConstrainedBaseline(sdp: String, profile: VideoProfile): String {
        val safe = profile.normalized()
        val lines = sdp.replace("\r\n", "\n").split('\n').toMutableList()
        if (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.lastIndex)

        val videoIndex = lines.indexOfFirst { it.startsWith("m=video ") }
        if (videoIndex < 0) return sdp
        val videoEnd = (videoIndex + 1 until lines.size)
            .firstOrNull { lines[it].startsWith("m=") }
            ?: lines.size

        val payloadTypes = lines[videoIndex].split(' ').drop(3).filter { it.isNotEmpty() }
        val codecs = LinkedHashMap<String, String>()
        for (index in videoIndex + 1 until videoEnd) {
            val line = lines[index]
            if (!line.startsWith(RTPMAP)) continue
            val rest = line.removePrefix(RTPMAP)
            val payloadType = rest.substringBefore(' ')
            val encoding = rest.substringAfter(' ', "").substringBefore('/')
            if (payloadType.isNotEmpty() && encoding.isNotEmpty()) {
                codecs[payloadType] = encoding
            }
        }

        val matchedPayloadType = payloadTypes.firstOrNull {
            codecs[it]?.equals("H264", ignoreCase = true) == true
        }
        // Degenerate offers without any rtpmap: assume the only payload type is H.264.
        val h264PayloadType = matchedPayloadType
            ?: if (codecs.isEmpty()) payloadTypes.firstOrNull() else null
            ?: return sdp

        val maxFs = safe.width * safe.height / 256
        val maxMbps = maxFs * safe.fps
        val fmtp = buildString {
            append(FMTP).append(h264PayloadType).append(' ')
            append("profile-level-id=").append(H264_PROFILE_LEVEL_ID)
            append(";packetization-mode=").append(PACKETIZATION_MODE)
            append(";level-asymmetry-allowed=").append(LEVEL_ASYMMETRY_ALLOWED)
            append(";max-fs=").append(maxFs)
            append(";max-mbps=").append(maxMbps)
            append(";max-fr=").append(safe.fps)
        }

        val output = ArrayList<String>(lines.size + 6)
        var sawH264Rtpmap = false

        for (index in lines.indices) {
            val line = lines[index]
            when {
                index < videoIndex -> output.add(line)

                index == videoIndex -> {
                    val prefix = line.split(' ').take(3).joinToString(" ")
                    output.add("$prefix $h264PayloadType")
                    output.add("b=AS:${safe.maxBitrateKbps}")
                    output.add("b=TIAS:${safe.maxBitrateKbps * 1000}")
                }

                index < videoEnd -> {
                    val payloadType = payloadTypeOf(line)
                    when {
                        payloadType != null && payloadType != h264PayloadType -> Unit // drop other codecs

                        line.startsWith(RTPMAP) -> {
                            output.add(line)
                            output.add(fmtp)
                            output.add("$RTCP_FB$h264PayloadType nack")
                            output.add("$RTCP_FB$h264PayloadType nack pli")
                            sawH264Rtpmap = true
                        }

                        line.startsWith(FMTP) || line.startsWith(RTCP_FB) -> Unit // canonical ones already emitted

                        line.startsWith("b=AS:") || line.startsWith("b=TIAS:") -> Unit

                        line.startsWith("a=max-fps:") -> Unit

                        else -> output.add(line)
                    }
                }

                else -> output.add(line)
            }
        }

        if (!sawH264Rtpmap) {
            val insertAt = (videoIndex + 3).coerceAtMost(output.size)
            output.addAll(
                insertAt,
                listOf(
                    "$RTPMAP$h264PayloadType H264/90000",
                    fmtp,
                    "$RTCP_FB$h264PayloadType nack",
                    "$RTCP_FB$h264PayloadType nack pli",
                ),
            )
        }

        return output.joinToString("\r\n", postfix = "\r\n")
    }

    /**
     * Payload type a line is scoped to, or `null` when the line is not PT-scoped.
     * `a=rtcp-fb:*` (wildcard) yields `*`, which never equals an H.264 PT and is dropped.
     */
    private fun payloadTypeOf(line: String): String? {
        for (prefix in listOf(RTPMAP, FMTP, RTCP_FB)) {
            if (line.startsWith(prefix)) {
                return line.removePrefix(prefix).substringBefore(' ')
            }
        }
        return null
    }
}
