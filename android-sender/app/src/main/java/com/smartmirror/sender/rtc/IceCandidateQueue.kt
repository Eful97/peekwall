package com.smartmirror.sender.rtc

import com.smartmirror.sender.protocol.IcePayload

/**
 * Buffers remote ICE candidates that arrive before `setRemoteDescription` has resolved.
 *
 * Protocol §6.7 / conformance item 4: dropping an early candidate is a conformance
 * failure, so candidates are queued in arrival order and flushed once the remote
 * description is applied. `candidate: null` (end-of-candidates) is queued like any
 * other entry but only once.
 *
 * Pure Kotlin, no WebRTC types — the RtcClient translates to [org.webrtc.IceCandidate]
 * when flushing.
 */
class IceCandidateQueue {
    private val pending = ArrayDeque<IcePayload?>()
    private var remoteDescriptionSet = false
    private var endOfCandidatesQueued = false

    val size: Int get() = pending.size
    val isRemoteDescriptionSet: Boolean get() = remoteDescriptionSet

    /**
     * Offer a remote candidate to the queue.
     *
     * @return `true` when the candidate can be applied immediately (remote description
     * already set), `false` when it was buffered.
     */
    fun offer(candidate: IcePayload?): Boolean {
        if (remoteDescriptionSet) return true
        if (candidate == null) {
            if (endOfCandidatesQueued) return false
            endOfCandidatesQueued = true
        }
        pending.addLast(candidate)
        return false
    }

    /** Mark the remote description as applied and return everything buffered, FIFO. */
    fun markRemoteDescriptionSet(): List<IcePayload?> {
        remoteDescriptionSet = true
        val flushed = pending.toList()
        pending.clear()
        return flushed
    }

    /** New negotiation / new peer: forget the remote description and buffered entries. */
    fun reset() {
        pending.clear()
        remoteDescriptionSet = false
        endOfCandidatesQueued = false
    }
}
