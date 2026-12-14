package dev.smartmirror.protocol

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** State machine from docs/ARCHITECTURE.md §3. */
class ReceiverStateTest {

    @Test
    fun `walks the happy path idle to streaming`() {
        val machine = ReceiverStateMachine()
        assertEquals(ReceiverState.IDLE, machine.state)
        machine.onJoined()
        assertEquals(ReceiverState.JOINED, machine.state)
        machine.onPairResult(ok = true)
        assertEquals(ReceiverState.PAIRED, machine.state)
        machine.onOfferReceived()
        assertEquals(ReceiverState.NEGOTIATING, machine.state)
        machine.onIceComplete()
        assertEquals(ReceiverState.STREAMING, machine.state)
    }

    @Test
    fun `failed pair-result keeps the receiver in joined`() {
        val machine = ReceiverStateMachine()
        machine.onJoined()
        machine.onPairResult(ok = false)
        assertEquals(ReceiverState.JOINED, machine.state)
    }

    @Test
    fun `peer-left returns to joined and never assumes the room is gone`() {
        val machine = ReceiverStateMachine()
        machine.onJoined()
        machine.onPairResult(ok = true)
        machine.onOfferReceived()
        machine.onConnectionConnected()
        assertEquals(ReceiverState.STREAMING, machine.state)
        machine.onPeerLeft()
        assertEquals(ReceiverState.JOINED, machine.state)
        assertTrue(machine.canSend("qr"))
    }

    @Test
    fun `bye returns to joined so PIN and QR are shown again`() {
        val machine = ReceiverStateMachine()
        machine.onJoined()
        machine.onPairResult(ok = true)
        machine.onBye()
        assertEquals(ReceiverState.JOINED, machine.state)
    }

    @Test
    fun `fatal error and socket close are terminal`() {
        val machine = ReceiverStateMachine()
        machine.onJoined()
        machine.onFatalError()
        assertEquals(ReceiverState.CLOSED, machine.state)
        assertFalse(machine.canSend("ice"))

        val second = ReceiverStateMachine()
        second.onJoined()
        second.onSocketClosed()
        assertEquals(ReceiverState.CLOSED, second.state)
    }

    @Test
    fun `outbound types follow the allowed table per state`() {
        val machine = ReceiverStateMachine()
        assertFalse(machine.canSend("join"))

        machine.onJoined()
        assertTrue(machine.canSend("qr"))
        assertTrue(machine.canSend("bye"))
        assertFalse(machine.canSend("answer"))
        assertFalse(machine.canSend("create-offer"))

        machine.onPairResult(ok = true)
        assertTrue(machine.canSend("answer"))
        assertTrue(machine.canSend("ice"))
        assertFalse(machine.canSend("create-offer"))

        machine.onOfferReceived()
        assertTrue(machine.canSend("answer"))
        assertTrue(machine.canSend("ice"))

        machine.onIceComplete()
        assertTrue(machine.canSend("ice"))
        assertFalse(machine.canSend("answer"))
    }

    @Test
    fun `an offer before pairing does not move the receiver into negotiating`() {
        val machine = ReceiverStateMachine()
        machine.onJoined()
        machine.onOfferReceived()
        assertEquals(ReceiverState.JOINED, machine.state)
    }

    @Test
    fun `connection state connected promotes negotiating to streaming`() {
        val machine = ReceiverStateMachine()
        machine.onJoined()
        machine.onPairResult(ok = true)
        machine.onOfferReceived()
        machine.onConnectionConnected()
        assertEquals(ReceiverState.STREAMING, machine.state)
    }
}
