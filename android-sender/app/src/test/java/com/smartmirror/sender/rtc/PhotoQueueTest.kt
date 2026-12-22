package com.smartmirror.sender.rtc

import com.smartmirror.sender.rtc.PhotoQueue.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoQueueTest {
    private val queue = PhotoQueue().apply { preload = true }

    /** Runs every step and returns them. */
    private fun drain() = generateSequence { queue.next()?.also(queue::onDone) }.toList()

    @Test
    fun `sends the photo first, then its neighbours`() {
        queue.want(listOf(1, 2, 0))
        assertEquals(listOf(Step.Send(1, true), Step.Send(2, false), Step.Send(0, false)), drain())
    }

    @Test
    fun `a swipe only shows what the TV already holds`() {
        queue.want(listOf(1, 2, 0))
        drain()
        queue.want(listOf(2, 3, 1))
        assertEquals(listOf(Step.Show(2), Step.Send(3, false)), drain())
        assertEquals(2, queue.shown)
    }

    @Test
    fun `sends again what the TV has dropped`() {
        listOf(0, 1, 2, 3, 4).forEach { queue.want(listOf(it)); drain() }
        queue.want(listOf(0))
        assertEquals(listOf(Step.Send(0, true)), drain())
        queue.want(listOf(4))
        assertEquals(listOf(Step.Show(4)), drain())
    }

    @Test
    fun `gives up a neighbour when another photo is wanted`() {
        queue.want(listOf(1, 2, 0))
        queue.onDone(Step.Send(1, true))
        assertTrue(queue.isUseful(2))
        queue.want(listOf(2, 3, 1))
        assertTrue(queue.isUseful(2))
        assertFalse(queue.isUseful(0))
        assertFalse(queue.isUseful(3))
    }

    @Test
    fun `skips unreadable photos`() {
        queue.want(listOf(1, 2))
        queue.onUnreadable(1)
        assertEquals(listOf(Step.Send(2, false)), drain())
    }

    @Test
    fun `older TVs get one photo at a time`() {
        queue.preload = false
        queue.want(listOf(1, 2, 0))
        assertEquals(listOf(Step.Send(1, true)), drain())
        queue.want(listOf(2, 3, 1))
        drain()
        queue.want(listOf(1, 2, 0))
        assertEquals(listOf(Step.Send(1, true)), drain())
    }

    @Test
    fun `starts over after hiding`() {
        queue.want(listOf(1))
        drain()
        queue.clear()
        assertNull(queue.next())
        queue.want(listOf(1))
        assertEquals(listOf(Step.Send(1, true)), drain())
    }
}
