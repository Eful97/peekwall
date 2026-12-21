package dev.smartmirror.protocol

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SignalingHubTest {

    private class FakePeer(override val isLoopback: Boolean = false) : HubPeer {
        val received = ArrayList<Envelope>()
        var closeCode: Int? = null
        override fun send(text: String) {
            received += (Envelope.parse(text) as EnvelopeParseResult.Success).envelope
        }
        override fun close(code: Int, reason: String) {
            closeCode = code
        }
        fun last(type: String) = received.last { it.type == type }.payload
    }

    private var now = 1_000L
    private val scheduled = ArrayList<() -> Unit>()
    private val hub = SignalingHub(
        clock = { now },
        qrUri = { room, code -> "uri:$room:$code" },
        schedule = { _, task -> scheduled += task },
    )

    private fun message(type: String, vararg fields: Pair<String, JsonValue>) =
        Envelope.client(type, jsonObject(*fields)).toJsonString()

    private fun connect(role: String, loopback: Boolean = false): FakePeer {
        val peer = FakePeer(loopback)
        hub.onOpen(peer)
        val device = jsonObject(
            "name" to jsonString("x"),
            "platform" to jsonString("android"),
            "appVersion" to jsonString("1"),
        )
        hub.onMessage(peer, message("join", "role" to jsonString(role), "device" to device))
        return peer
    }

    private fun tv() = connect("receiver", loopback = true)

    private fun pairByPin(phone: FakePeer, roomId: String, pin: String) = hub.onMessage(
        phone,
        message("pair-pin", "method" to jsonString("pin"), "roomId" to jsonString(roomId), "pin" to jsonString(pin)),
    )

    private fun paired(): Pair<FakePeer, FakePeer> {
        val tv = tv()
        val phone = connect("sender")
        val welcome = tv.last("welcome")
        pairByPin(phone, welcome.string("roomId")!!, welcome.string("pin")!!)
        return tv to phone
    }

    @Test
    fun `receiver gets valid room, code and QR, sender sees the room`() {
        val welcome = tv().last("welcome")
        assertTrue(Codes.isValidRoomId(welcome.string("roomId")!!))
        assertTrue(Codes.isValidCode(welcome.string("code")!!))
        assertEquals("uri:${welcome.string("roomId")}:${welcome.string("code")}", welcome.string("qr"))
        assertEquals(1, connect("sender").last("welcome").array("rooms")!!.items.size)
    }

    @Test
    fun `a LAN device cannot act as receiver`() {
        val intruder = connect("receiver")
        assertEquals("ROLE_CONFLICT", intruder.last("error").string("code"))
    }

    @Test
    fun `pairing by QR code, then offer, answer and ice are relayed with from`() {
        val tv = tv()
        val phone = connect("sender")
        val welcome = tv.last("welcome")
        hub.onMessage(
            phone,
            message(
                "pair-pin",
                "method" to jsonString("qr"),
                "roomId" to jsonString(welcome.string("roomId")!!),
                "code" to jsonString(welcome.string("code")!!.lowercase()),
            ),
        )
        assertTrue(phone.last("pair-result").boolean("ok")!!)
        tv.last("peer-joined")

        hub.onMessage(phone, message("create-offer", "sdp" to jsonString("o")))
        hub.onMessage(tv, message("answer", "sdp" to jsonString("a")))
        hub.onMessage(phone, message("ice", "candidate" to jsonNull()))

        assertEquals("o", tv.last("create-offer").string("sdp"))
        assertEquals("a", phone.last("answer").string("sdp"))
        assertEquals(Role.SENDER, tv.received.last { it.type == "ice" }.from!!.role)
    }

    @Test
    fun `fifth wrong PIN locks the room and pushes new secrets to the TV`() {
        val tv = tv()
        val phone = connect("sender")
        val welcome = tv.last("welcome")
        val roomId = welcome.string("roomId")!!
        repeat(5) { pairByPin(phone, roomId, "0000") }
        assertEquals("PIN_LOCKED", phone.last("pair-result").string("reason"))
        assertNotEquals(welcome.string("code"), tv.last("qr-payload").string("code"))

        pairByPin(phone, roomId, tv.last("qr-payload").string("pin")!!)
        assertEquals("PIN_LOCKED", phone.last("pair-result").string("reason"))

        now += Protocol.PIN_LOCKOUT_MS
        pairByPin(phone, roomId, tv.last("qr-payload").string("pin")!!)
        assertTrue(phone.last("pair-result").boolean("ok")!!)
    }

    @Test
    fun `a second phone is refused while one is paired`() {
        val (tv, _) = paired()
        val other = connect("sender")
        pairByPin(other, tv.last("welcome").string("roomId")!!, tv.last("welcome").string("pin")!!)
        assertEquals("ALREADY_PAIRED", other.last("pair-result").string("reason"))
        hub.onMessage(other, message("ice", "candidate" to jsonNull()))
        assertEquals("NOT_PAIRED", other.last("error").string("code"))
    }

    @Test
    fun `a dropped phone leaves the room usable`() {
        val (tv, phone) = paired()
        hub.onClose(phone)
        assertEquals("disconnect", tv.last("peer-left").string("reason"))
        hub.onMessage(tv, message("qr", "action" to jsonString("request")))
        assertEquals(tv.last("welcome").string("pin"), tv.last("qr-payload").string("pin"))
    }

    @Test
    fun `bye then leave from the phone tells the TV and closes normally`() {
        val (tv, phone) = paired()
        hub.onMessage(phone, message("bye", "reason" to jsonString("user-stopped")))
        hub.onMessage(phone, message("leave"))
        assertEquals("bye", tv.last("peer-left").string("reason"))
        assertEquals(1000, phone.closeCode)
    }

    @Test
    fun `the late close of an old receiver socket keeps the new room`() {
        val old = tv()
        val fresh = tv()
        hub.onClose(old)
        val rooms = connect("sender").last("welcome").array("rooms")!!.items
        assertEquals(fresh.last("welcome").string("roomId"), (rooms.single() as JsonValue.Obj).string("roomId"))
    }

    @Test
    fun `ping is answered and the first message must be join`() {
        val phone = connect("sender")
        hub.onMessage(phone, message("ping", "t" to jsonInt(7)))
        assertEquals(7, phone.last("pong").integral("t"))
        val silent = FakePeer()
        hub.onOpen(silent)
        hub.onMessage(silent, message("ping"))
        assertEquals("BAD_MESSAGE", silent.last("error").string("code"))
    }

    @Test
    fun `a phone that never offers is dropped and the same PIN still works`() {
        val (tv, phone) = paired()
        scheduled[0]()
        assertEquals("NOT_PAIRED", phone.last("error").string("code"))
        assertEquals("timeout", tv.last("peer-left").string("reason"))

        val welcome = tv.last("welcome")
        pairByPin(phone, welcome.string("roomId")!!, welcome.string("pin")!!)
        assertTrue(phone.last("pair-result").boolean("ok")!!)
    }

    @Test
    fun `the offer deadline leaves a started session and later sessions alone`() {
        val (tv, phone) = paired()
        hub.onMessage(phone, message("create-offer", "sdp" to jsonString("o")))
        scheduled[0]()
        assertTrue(tv.received.none { it.type == "peer-left" })

        hub.onClose(phone)
        val other = connect("sender")
        val welcome = tv.last("welcome")
        pairByPin(other, welcome.string("roomId")!!, welcome.string("pin")!!)
        scheduled[0]()
        assertTrue(other.received.none { it.type == "error" })
    }
}
