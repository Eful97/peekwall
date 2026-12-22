package dev.smartmirror.protocol

/**
 * Reassembles one photo from the binary chunks of the "photos" data channel (§6.12).
 * A new header drops an unfinished photo: the user has already swiped past it.
 */
class PhotoInbox {
    private var buffer: ByteArray? = null
    private var received = 0

    /** @return false if [size] is not acceptable; its chunks are then ignored. */
    fun begin(size: Int): Boolean {
        received = 0
        buffer = if (size in 1..MAX_BYTES) ByteArray(size) else null
        return buffer != null
    }

    /** @return the whole photo once its last chunk is in, otherwise null. */
    fun append(chunk: ByteArray): ByteArray? {
        val target = buffer ?: return null
        if (chunk.size > target.size - received) {
            buffer = null
            return null
        }
        chunk.copyInto(target, received)
        received += chunk.size
        if (received < target.size) return null
        buffer = null
        return target
    }

    companion object {
        const val MAX_BYTES = 24 * 1024 * 1024
    }
}
