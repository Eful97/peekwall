package dev.smartmirror.tv

import android.util.Log
import dev.smartmirror.protocol.HubPeer
import dev.smartmirror.protocol.Protocol
import dev.smartmirror.protocol.SignalingHub
import org.java_websocket.WebSocket
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.protocols.Protocol as SubProtocol
import org.java_websocket.server.WebSocketServer
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface

/** WebSocket transport for [SignalingHub]: the TV is its own signaling server. */
class TvSignalingServer(
    private val hub: SignalingHub,
    private val onReady: () -> Unit,
    private val onFailed: () -> Unit,
) : WebSocketServer(
    InetSocketAddress(Protocol.SIGNALING_PORT),
    listOf(
        Draft_6455(emptyList(), listOf(SubProtocol(Protocol.SUBPROTOCOL)), Protocol.MAX_MESSAGE_BYTES),
    ),
) {

    init {
        isReuseAddr = true
        connectionLostTimeout = 10 // seconds: a phone that lost the Wi-Fi frees its place soon enough to come back
    }

    private class Peer(private val socket: WebSocket) : HubPeer {
        override val isLoopback = socket.remoteSocketAddress?.address?.isLoopbackAddress == true
        override fun send(text: String) {
            if (socket.isOpen) socket.send(text)
        }
        override fun close(code: Int, reason: String) = socket.close(code, reason)
    }

    override fun onStart() = onReady()

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        val peer = Peer(conn)
        conn.setAttachment(peer)
        hub.onOpen(peer)
    }

    override fun onMessage(conn: WebSocket, message: String) {
        conn.getAttachment<Peer>()?.let { hub.onMessage(it, message) }
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String, remote: Boolean) {
        conn.getAttachment<Peer>()?.let(hub::onClose)
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        Log.w("TvSignalingServer", "socket error", ex)
        if (conn == null) onFailed() // the server itself, e.g. port already in use
    }

    companion object {
        /** IPv4 of the Wi-Fi or Ethernet interface, or null when the TV is offline. */
        fun lanAddress(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback && !it.name.startsWith("tun") && !it.name.startsWith("ppp") }
                .sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
                .flatMap { it.inetAddresses.asSequence() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        }.getOrNull()
    }
}
