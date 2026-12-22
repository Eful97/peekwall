package dev.smartmirror.protocol

/**
 * Receives photos in binary chunks from the "photos" data channel (§6.12) and holds the
 * last few, still compressed, so that the next one is already here when it is asked for.
 * A new header drops an unfinished photo: the user has already swiped past it.
 */
class PhotoInbox {
    /** [show]: display it now, instead of only holding it. */
    class Photo(val bytes: ByteArray, val show: Boolean)

    private val held = LinkedHashMap<Int, ByteArray>()
    private var buffer: ByteArray? = null
    private var received = 0
    private var id: Int? = null
    private var show = true

    /** @return false if [size] is not acceptable; its chunks are then ignored. */
    fun begin(size: Int, id: Int? = null, show: Boolean = true): Boolean {
        received = 0
        this.id = id
        this.show = show
        buffer = if (size in 1..MAX_BYTES) ByteArray(size) else null
        return buffer != null
    }

    /** @return the whole photo once its last chunk is in, otherwise null. */
    fun append(chunk: ByteArray): Photo? {
        val target = buffer ?: return null
        if (chunk.size > target.size - received) {
            buffer = null
            return null
        }
        chunk.copyInto(target, received)
        received += chunk.size
        if (received < target.size) return null
        buffer = null
        id?.let { hold(it, target) }
        return Photo(target, show)
    }

    fun held(id: Int): ByteArray? = held[id]

    fun clear() {
        held.clear()
        buffer = null
    }

    /** The phone counts the same way, so it knows what is still here without asking. */
    private fun hold(id: Int, bytes: ByteArray) {
        held.remove(id)
        held[id] = bytes
        if (held.size > MAX_HELD) held.remove(held.keys.first())
    }

    companion object {
        const val MAX_BYTES = 24 * 1024 * 1024
        const val MAX_HELD = 4

        /**
         * Longest side worth sending to a TV with this much memory. A decoded photo takes
         * 4 bytes per pixel: 11 MB at 1920, 28 MB at 3072. Every size fills a Full HD screen.
         */
        fun maxSide(totalMemory: Long, lowRam: Boolean): Int = when {
            lowRam || totalMemory < 1_600_000_000L -> 1920 // Fire TV Stick, Lite, HD, 4K
            totalMemory < 2_600_000_000L -> 2560
            else -> 3072
        }
    }
}
