package com.smartmirror.sender.protocol

/**
 * ICE candidate payload as carried in `ice.payload.candidate` (§6.7).
 *
 * `sdpMid` / `sdpMLineIndex` are nullable because the wire allows null and some
 * implementations omit them for end-of-candidates handling.
 */
data class IcePayload(
    val candidate: String,
    val sdpMid: String? = null,
    val sdpMLineIndex: Int? = null,
    val usernameFragment: String? = null,
) {
    fun toJson(): org.json.JSONObject = org.json.JSONObject().apply {
        put("candidate", candidate)
        if (sdpMid != null) put("sdpMid", sdpMid)
        if (sdpMLineIndex != null) put("sdpMLineIndex", sdpMLineIndex)
        if (usernameFragment != null) put("usernameFragment", usernameFragment)
    }

    companion object {
        fun fromJson(json: org.json.JSONObject?): IcePayload? {
            if (json == null) return null
            val candidate = json.optString("candidate")
            if (candidate.isEmpty()) return null
            val mid = json.optString("sdpMid").ifEmpty { null }
            val index = if (json.has("sdpMLineIndex") && !json.isNull("sdpMLineIndex")) {
                json.optInt("sdpMLineIndex", -1).takeIf { it >= 0 }
            } else {
                null
            }
            val ufrag = json.optString("usernameFragment").ifEmpty { null }
            return IcePayload(candidate, mid, index, ufrag)
        }
    }
}

/** Remote candidate or the explicit end-of-candidates marker (§6.7). */
sealed interface RemoteIce {
    data class Candidate(val payload: IcePayload) : RemoteIce
    data object EndOfCandidates : RemoteIce
}
