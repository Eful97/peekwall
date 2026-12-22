package dev.smartmirror.protocol

import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhotoInboxTest {
    private val inbox = PhotoInbox()

    private fun receive(id: Int) {
        inbox.begin(1, id, show = false)
        inbox.append(byteArrayOf(id.toByte()))
    }

    @Test
    fun `joins chunks in order`() {
        assertTrue(inbox.begin(5))
        assertNull(inbox.append(byteArrayOf(1, 2, 3)))
        val photo = inbox.append(byteArrayOf(4, 5))
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), photo?.bytes)
        assertEquals(true, photo?.show)
        assertNull(inbox.append(byteArrayOf(6)))
    }

    @Test
    fun `a new header drops the unfinished photo`() {
        inbox.begin(4, id = 1)
        inbox.append(byteArrayOf(1, 2))
        inbox.begin(2, id = 2, show = false)
        val photo = inbox.append(byteArrayOf(8, 9))
        assertContentEquals(byteArrayOf(8, 9), photo?.bytes)
        assertEquals(false, photo?.show)
        assertNull(inbox.held(1))
        assertContentEquals(byteArrayOf(8, 9), inbox.held(2))
    }

    @Test
    fun `holds the last four photos`() {
        (1..5).forEach(::receive)
        assertNull(inbox.held(1))
        (2..5).forEach { assertNotNull(inbox.held(it)) }
        inbox.clear()
        assertNull(inbox.held(5))
    }

    @Test
    fun `rejects bad sizes and overflow`() {
        assertFalse(inbox.begin(0))
        assertFalse(inbox.begin(PhotoInbox.MAX_BYTES + 1))
        assertNull(inbox.append(byteArrayOf(1)))
        inbox.begin(2)
        assertNull(inbox.append(byteArrayOf(1, 2, 3)))
        assertNull(inbox.append(byteArrayOf(1, 2)))
    }

    @Test
    fun `small TVs get smaller photos`() {
        assertEquals(1920, PhotoInbox.maxSide(980_000_000L, lowRam = false))
        assertEquals(1920, PhotoInbox.maxSide(4_000_000_000L, lowRam = true))
        assertEquals(2560, PhotoInbox.maxSide(2_000_000_000L, lowRam = false))
        assertEquals(3072, PhotoInbox.maxSide(4_000_000_000L, lowRam = false))
    }
}
