package dev.smartmirror.protocol

/**
 * Receiver state machine from docs/ARCHITECTURE.md §3 and the outbound-type
 * table. Pure Kotlin so the transitions are unit-testable without a device.
 *
 * The receiver only ever answers: it never sends `create-offer`.
 */
enum class ReceiverState {
    IDLE,
    JOINED,
    PAIRED,
    NEGOTIATING,
    STREAMING,
    CLOSED,
}

class ReceiverStateMachine(initial: ReceiverState = ReceiverState.IDLE) {

    var state: ReceiverState = initial
        private set

    /** `join` accepted; receiver is in a room showing PIN/QR. */
    fun onJoined() {
        state = ReceiverState.JOINED
    }

    fun onPairResult(ok: Boolean) {
        if (ok) state = ReceiverState.PAIRED
    }

    /** A `create-offer` was relayed: the answer exchange begins. */
    fun onOfferReceived() {
        if (state == ReceiverState.PAIRED || state == ReceiverState.NEGOTIATING) {
            state = ReceiverState.NEGOTIATING
        }
    }

    /** A trickled candidate arrived before `setRemoteDescription` resolved. */
    fun onRemoteCandidateQueued() {
        if (state == ReceiverState.JOINED) {
            // A candidate before pair-result is legal on the wire; just count it.
            state = ReceiverState.PAIRED
        }
    }

    fun onIceComplete() {
        if (state == ReceiverState.NEGOTIATING) state = ReceiverState.STREAMING
    }

    fun onConnectionConnected() {
        if (state == ReceiverState.PAIRED || state == ReceiverState.NEGOTIATING) {
            state = ReceiverState.STREAMING
        }
    }

    /**
     * `peer-left` returns the receiver to `joined` (conformance #10): the room
     * may survive `disconnect`/`timeout` for RECONNECT_GRACE and PIN/QR must be
     * shown again.
     */
    fun onPeerLeft() {
        if (state != ReceiverState.CLOSED) state = ReceiverState.JOINED
    }

    fun onBye() {
        if (state != ReceiverState.CLOSED) state = ReceiverState.JOINED
    }

    fun onFatalError() {
        state = ReceiverState.CLOSED
    }

    fun onSocketClosed() {
        state = ReceiverState.CLOSED
    }

    /** Table in ARCHITECTURE §3; receivers additionally send `answer`. */
    fun canSend(type: String): Boolean = when (state) {
        ReceiverState.IDLE, ReceiverState.CLOSED -> false
        ReceiverState.JOINED -> type in setOf("qr", "leave", "bye", "ping", "pong")
        ReceiverState.PAIRED -> type in setOf("answer", "ice", "bye", "ping", "pong", "qr")
        ReceiverState.NEGOTIATING -> type in setOf("answer", "ice", "bye", "ping", "pong")
        ReceiverState.STREAMING -> type in setOf("ice", "bye", "ping", "pong")
    }
}
