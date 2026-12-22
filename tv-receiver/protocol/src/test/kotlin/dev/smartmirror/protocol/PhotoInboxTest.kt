package dev.smartmirror.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhotoInboxTest {
    private val inbox = PhotoInbox()

    @Test
    fun `joins chunks in order`() {
        assertTrue(inbox.begin(5))
        assertNull(inbox.append(byteArrayOf(1, 2, 3)))
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5), inbox.append(byteArrayOf(4, 5)))
        assertNull(inbox.append(byteArrayOf(6)))
    }

    @Test
    fun `a new header drops the unfinished photo`() {
        inbox.begin(4)
        inbox.append(byteArrayOf(1, 2))
        inbox.begin(2)
        assertContentEquals(byteArrayOf(8, 9), inbox.append(byteArrayOf(8, 9)))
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
}
