package com.smartmirror.sender.state

/**
 * Connection state machine from `docs/ARCHITECTURE.md` §3.
 *
 * `idle` → `joined` → `paired` → `negotiating` → `streaming` → `closed`.
 * The wire protocol does not carry state; it is derived from socket, pairing and
 * `RTCPeerConnection` events. These are the only states the UI may render.
 */
enum class ConnectionState {
    IDLE,
    JOINED,
    PAIRED,
    NEGOTIATING,
    STREAMING,
    CLOSED;

    val isTerminal: Boolean get() = this == CLOSED

    /** Allowed outbound types per ARCHITECTURE §3 ("State machine"). */
    fun allowsPairing(): Boolean = this == JOINED

    fun allowsOffer(): Boolean = this == PAIRED

    fun allowsIce(): Boolean = this == NEGOTIATING || this == STREAMING || this == PAIRED
}
