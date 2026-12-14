package com.smartmirror.sender.rtc

import com.smartmirror.sender.protocol.IcePayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IceCandidateQueueTest {

    private fun candidate(index: Int) = IcePayload(
        candidate = "candidate:$index 1 udp 1677729535 192.168.1.42 5432$index typ host",
        sdpMid = "0",
        sdpMLineIndex = 0,
    )

    @Test
    fun `buffers candidates until the remote description is set`() {
        val queue = IceCandidateQueue()
        assertFalse(queue.isRemoteDescriptionSet)
        assertFalse(queue.offer(candidate(1)))
        assertFalse(queue.offer(candidate(2)))
        assertEquals(2, queue.size)
    }

    @Test
    fun `flushes in arrival order`() {
        val queue = IceCandidateQueue()
        queue.offer(candidate(1))
        queue.offer(candidate(2))
        queue.offer(candidate(3))

        val flushed = queue.markRemoteDescriptionSet()
        assertTrue(queue.isRemoteDescriptionSet)
        assertEquals(listOf(1, 2, 3), flushed.map { it!!.candidate.substringAfter("candidate:").substringBefore(' ').toInt() })
        assertEquals(0, queue.size)
        assertTrue(queue.markRemoteDescriptionSet().isEmpty())
    }

    @Test
    fun `applies candidates immediately after the remote description`() {
        val queue = IceCandidateQueue()
        queue.markRemoteDescriptionSet()
        assertTrue(queue.offer(candidate(1)))
        assertEquals(0, queue.size)
    }

    @Test
    fun `end-of-candidates is queued once and preserved at the end`() {
        val queue = IceCandidateQueue()
        assertFalse(queue.offer(candidate(1)))
        assertFalse(queue.offer(null))
        assertFalse(queue.offer(null)) // duplicate marker ignored

        val flushed = queue.markRemoteDescriptionSet()
        assertEquals(2, flushed.size)
        assertEquals(candidate(1).candidate, flushed[0]?.candidate)
        assertEquals(null, flushed[1])
    }

    @Test
    fun `reset drops buffered entries and the remote-description flag`() {
        val queue = IceCandidateQueue()
        queue.offer(candidate(1))
        queue.offer(null)
        queue.reset()

        assertEquals(0, queue.size)
        assertFalse(queue.isRemoteDescriptionSet)
        assertFalse(queue.offer(candidate(9)))
    }

    @Test
    fun `twenty candidates keep their order`() {
        val queue = IceCandidateQueue()
        repeat(20) { queue.offer(candidate(it)) }
        val flushed = queue.markRemoteDescriptionSet()
        assertEquals(20, flushed.size)
        assertEquals(0, flushed.first()!!.candidate.substringAfter("candidate:").substringBefore(' ').toInt())
        assertEquals(19, flushed.last()!!.candidate.substringAfter("candidate:").substringBefore(' ').toInt())
    }
}
