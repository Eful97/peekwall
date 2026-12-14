package com.smartmirror.sender.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The PCM queue is the whole playback-capture → WebRTC conversion, so it is tested
 * directly: channel mapping, sample-rate conversion, underrun padding and overflow.
 */
class PlaybackPcmQueueTest {

    private fun pcm(buffer: ByteBuffer, shorts: Int): List<Int> {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        buffer.rewind()
        return List(shorts) { buffer.short.toInt() }
    }

    private fun stereoFrames(count: Int, valueOf: (Int) -> Int): ShortArray {
        val samples = ShortArray(count * 2)
        for (frame in 0 until count) {
            samples[frame * 2] = valueOf(frame).toShort()
            samples[frame * 2 + 1] = valueOf(frame).toShort()
        }
        return samples
    }

    @Test
    fun `copies stereo pcm unchanged at the same sample rate`() {
        val queue = PlaybackPcmQueue(sourceSampleRate = 48_000, sourceChannels = 2, capacityFrames = 480)
        val samples = stereoFrames(480) { it }
        queue.write(samples, samples.size)

        val out = ByteBuffer.allocate(480 * 2 * 2)
        assertEquals(out.capacity(), queue.readInto(out, out.capacity(), 2, 48_000))

        val values = pcm(out, 480 * 2)
        for (index in values.indices) {
            assertEquals(samples[index].toInt(), values[index])
        }
    }

    @Test
    fun `downsamples 48k to 24k by one frame out of two`() {
        val queue = PlaybackPcmQueue(sourceSampleRate = 48_000, sourceChannels = 2, capacityFrames = 480)
        val samples = stereoFrames(480) { it }
        queue.write(samples, samples.size)

        val out = ByteBuffer.allocate(240 * 2 * 2)
        queue.readInto(out, out.capacity(), 2, 24_000)

        val values = pcm(out, 240 * 2)
        for (frame in 0 until 240) {
            assertEquals(frame * 2, values[frame * 2])
            assertEquals(frame * 2, values[frame * 2 + 1])
        }
    }

    @Test
    fun `upsamples 24k to 48k by interpolating between frames`() {
        val queue = PlaybackPcmQueue(sourceSampleRate = 24_000, sourceChannels = 2, capacityFrames = 480)
        // Constant source: interpolation must not introduce level changes.
        val samples = stereoFrames(241) { 1_000 }
        queue.write(samples, samples.size)

        val out = ByteBuffer.allocate(480 * 2 * 2)
        queue.readInto(out, out.capacity(), 2, 48_000)

        val values = pcm(out, 480 * 2)
        for (value in values) assertEquals(1_000, value)
    }

    @Test
    fun `downmixes stereo to mono by averaging the channels`() {
        val queue = PlaybackPcmQueue(sourceSampleRate = 48_000, sourceChannels = 2, capacityFrames = 480)
        val samples = shortArrayOf(1_000, 3_000, -1_000, 1_000)
        queue.write(samples, samples.size)

        val out = ByteBuffer.allocate(2 * 2)
        queue.readInto(out, out.capacity(), 1, 48_000)

        assertEquals(listOf(2_000, 0), pcm(out, 2))
    }

    @Test
    fun `duplicates mono into both stereo channels`() {
        val queue = PlaybackPcmQueue(sourceSampleRate = 48_000, sourceChannels = 1, capacityFrames = 480)
        val samples = shortArrayOf(500, 700)
        queue.write(samples, samples.size)

        val out = ByteBuffer.allocate(2 * 2 * 2)
        queue.readInto(out, out.capacity(), 2, 48_000)

        assertEquals(listOf(500, 500, 700, 700), pcm(out, 4))
    }

    @Test
    fun `pads an underrun with silence and still fills the buffer`() {
        val queue = PlaybackPcmQueue(sourceSampleRate = 48_000, sourceChannels = 2, capacityFrames = 480)

        val out = ByteBuffer.allocate(10 * 2 * 2)
        assertEquals(out.capacity(), queue.readInto(out, out.capacity(), 2, 48_000))

        val values = pcm(out, 10 * 2)
        for (value in values) assertEquals(0, value)
    }

    @Test
    fun `keeps the newest frames when the writer overruns capacity`() {
        val queue = PlaybackPcmQueue(sourceSampleRate = 48_000, sourceChannels = 2, capacityFrames = 4)
        queue.write(stereoFrames(10) { it }, 10 * 2)

        val out = ByteBuffer.allocate(4 * 2 * 2)
        queue.readInto(out, out.capacity(), 2, 48_000)

        assertEquals(listOf(6, 6, 7, 7, 8, 8, 9, 9), pcm(out, 8))
    }

    @Test
    fun `reset drops buffered pcm`() {
        val queue = PlaybackPcmQueue(sourceSampleRate = 48_000, sourceChannels = 2, capacityFrames = 480)
        queue.write(stereoFrames(100) { 1_500 }, 100 * 2)
        queue.reset()

        val out = ByteBuffer.allocate(100 * 2 * 2)
        queue.readInto(out, out.capacity(), 2, 48_000)
        for (value in pcm(out, 100 * 2)) assertEquals(0, value)
        assertEquals(0L, queue.bufferedFrames())
    }

    @Test
    fun `pads trailing bytes when the request is not frame aligned`() {
        val queue = PlaybackPcmQueue(sourceSampleRate = 48_000, sourceChannels = 2, capacityFrames = 480)
        queue.write(stereoFrames(1) { 123 }, 2)

        val out = ByteBuffer.allocate(5) // 4 bytes of one frame + 1 dangling byte
        assertEquals(5, queue.readInto(out, 5, 2, 48_000))

        out.rewind()
        val bytes = ByteArray(5).also { out.get(it) }
        // One complete stereo frame (L=123, R=123) plus a silence byte.
        assertArrayEquals(byteArrayOf(123, 0, 123, 0, 0), bytes)
    }

    @Test
    fun `bufferedFrames reports unconsumed frames`() {
        val queue = PlaybackPcmQueue(sourceSampleRate = 48_000, sourceChannels = 2, capacityFrames = 480)
        queue.write(stereoFrames(10) { it }, 20)
        assertEquals(10L, queue.bufferedFrames())

        val out = ByteBuffer.allocate(4 * 2 * 2)
        queue.readInto(out, out.capacity(), 2, 48_000)
        assertEquals(6L, queue.bufferedFrames())
    }
}
