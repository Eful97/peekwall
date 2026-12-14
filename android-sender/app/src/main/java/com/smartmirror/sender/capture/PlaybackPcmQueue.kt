package com.smartmirror.sender.capture

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Ring buffer that moves `AudioPlaybackCapture` PCM into WebRTC's audio input.
 *
 * `AudioPlaybackCapture` always produces **48 kHz stereo PCM16** ([sourceSampleRate],
 * [sourceChannels]). WebRTC calls the ADM with whatever its negotiated audio device
 * wants ([readInto]'s `destinationChannels`/`destinationSampleRate`), so this class owns
 * the two conversions that matter:
 *
 * - **channel mapping**: stereo→stereo copy, stereo→mono average, mono→stereo duplicate;
 * - **sample-rate conversion**: linear interpolation, with the fractional read cursor
 *   carried across calls so consecutive 10 ms buffers stay phase-continuous.
 *
 * An underrun (capture has not produced samples yet, or the source app is capturing
 * silence) is padded with zeros instead of stalling: WebRTC's audio thread must always
 * receive a full buffer.
 *
 * Pure JVM — no `android.*` reference — so the whole path is unit-tested in
 * `PlaybackPcmQueueTest`.
 */
class PlaybackPcmQueue(
    val sourceSampleRate: Int = 48_000,
    val sourceChannels: Int = 2,
    capacityFrames: Int = 48_000,
) {
    init {
        require(sourceSampleRate > 0) { "sourceSampleRate must be positive" }
        require(sourceChannels in 1..2) { "sourceChannels must be 1 or 2" }
        require(capacityFrames > 0) { "capacityFrames must be positive" }
    }

    private val lock = Any()
    private val frameCapacity = capacityFrames
    private val ring = ShortArray(frameCapacity * sourceChannels)

    /** Absolute index of the oldest frame still readable. */
    private var baseFrame = 0L

    /** Absolute index one past the newest written frame. */
    private var writtenFrames = 0L

    /** Absolute source-frame position of the next sample the resampler emits. */
    private var readPosition = 0.0

    /** Write captured PCM (interleaved [sourceChannels] frames). Keeps the newest data. */
    fun write(samples: ShortArray, count: Int) {
        if (count <= 0) return
        val frames = count / sourceChannels
        if (frames <= 0) return
        // Whole-buffer overrun: only the newest `frameCapacity` frames survive.
        val firstFrame = if (frames > frameCapacity) frames - frameCapacity else 0
        val framesToKeep = frames - firstFrame

        synchronized(lock) {
            for (offset in 0 until framesToKeep) {
                val sourceFrame = firstFrame + offset
                val targetFrame = (writtenFrames + offset) % frameCapacity
                val sourceBase = sourceFrame * sourceChannels
                val targetBase = targetFrame.toInt() * sourceChannels
                for (channel in 0 until sourceChannels) {
                    ring[targetBase + channel] = samples[sourceBase + channel]
                }
            }
            writtenFrames += framesToKeep
            val liveFloor = writtenFrames - frameCapacity
            if (liveFloor > baseFrame) baseFrame = liveFloor
            // Never let the resampler read data that has already been overwritten.
            if (readPosition < baseFrame.toDouble()) readPosition = baseFrame.toDouble()
        }
    }

    /**
     * Fill [destination] with [bytesRequested] bytes of PCM16 at [destinationChannels]
     * and [destinationSampleRate], padding with silence on underrun. Always writes
     * exactly [bytesRequested] bytes.
     */
    fun readInto(
        destination: ByteBuffer,
        bytesRequested: Int,
        destinationChannels: Int,
        destinationSampleRate: Int,
    ): Int {
        if (bytesRequested <= 0) return 0
        val channelsOut = destinationChannels.coerceIn(1, 2)
        val rateOut = if (destinationSampleRate > 0) destinationSampleRate else sourceSampleRate
        val bytesPerFrame = 2 * channelsOut
        val framesWanted = bytesRequested / bytesPerFrame
        val step = sourceSampleRate.toDouble() / rateOut
        var produced = 0

        destination.order(ByteOrder.LITTLE_ENDIAN)
        synchronized(lock) {
            while (produced < framesWanted) {
                val index = readPosition.toLong()
                val fraction = readPosition - index
                // Interpolation needs the next frame only when the cursor sits between
                // two whole frames; an exact frame needs just that frame.
                if (index >= writtenFrames) break
                if (fraction != 0.0 && index + 1 >= writtenFrames) break
                for (channel in 0 until channelsOut) {
                    val value = when {
                        sourceChannels == channelsOut -> interpolate(index, channel, fraction)
                        sourceChannels == 2 -> // stereo → mono
                            (interpolate(index, 0, fraction) +
                                interpolate(index, 1, fraction)) / 2
                        else -> interpolate(index, 0, fraction) // mono → stereo
                    }
                    destination.putShort(value.coerceIn(SHORT_MIN, SHORT_MAX).toShort())
                }
                readPosition += step
                produced += 1
            }
        }

        // Underrun / partial frame: the remaining bytes must still be valid PCM.
        var written = produced * bytesPerFrame
        while (written < bytesRequested) {
            destination.put(0)
            written += 1
        }
        return bytesRequested
    }

    fun reset() {
        synchronized(lock) {
            baseFrame = 0L
            writtenFrames = 0L
            readPosition = 0.0
        }
    }

    /** Frames currently buffered but not yet consumed (diagnostics and tests). */
    fun bufferedFrames(): Long = synchronized(lock) {
        (writtenFrames - readPosition.toLong()).coerceAtLeast(0L)
    }

    private fun interpolate(index: Long, channel: Int, fraction: Double): Int {
        val first = sampleAt(index, channel).toInt()
        if (fraction == 0.0) return first
        val second = sampleAt(index + 1, channel).toInt()
        return (first + (second - first) * fraction).toInt()
    }

    private fun sampleAt(frame: Long, channel: Int): Short =
        ring[(frame % frameCapacity).toInt() * sourceChannels + channel]

    private companion object {
        const val SHORT_MIN = -32_768
        const val SHORT_MAX = 32_767
    }
}
