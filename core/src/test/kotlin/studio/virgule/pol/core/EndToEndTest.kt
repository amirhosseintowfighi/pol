package studio.virgule.pol.core

import studio.virgule.pol.core.client.ClientModel
import studio.virgule.pol.core.client.ClientSnapshot
import studio.virgule.pol.core.client.LinkState
import studio.virgule.pol.core.crypto.SoftwareIdentityKey
import studio.virgule.pol.core.demo.DemoGateway
import studio.virgule.pol.core.domain.DeliveryState
import studio.virgule.pol.core.domain.Direction
import studio.virgule.pol.core.domain.Sms
import studio.virgule.pol.core.link.ClientLink
import studio.virgule.pol.core.link.CloseReason
import studio.virgule.pol.core.link.GatewayLink
import studio.virgule.pol.core.link.PairingWindow
import studio.virgule.pol.core.link.ReconnectPolicy
import studio.virgule.pol.core.link.TrustedPeer
import studio.virgule.pol.core.proto.RecentIds
import studio.virgule.pol.core.proto.SmsAck
import studio.virgule.pol.core.proto.SmsNew
import studio.virgule.pol.core.proto.SmsSend
import studio.virgule.pol.core.proto.T
import studio.virgule.pol.core.proto.Wire
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Two complete peers in one process: the client's [ClientLink] + [ClientModel] on one side, the gateway's
 * [GatewayLink] + a simulated phone ([DemoGateway], wrapped with the gateway's request de-duplication) on the other,
 * joined by an in-memory byte pipe that cuts the stream into random BLE-sized pieces. Everything above the
 * Bluetooth radio runs for real: records, handshakes, AES-GCM sealing, JSON control messages and the client model.
 *
 * What this cannot cover (needs two phones): the Android/iOS Bluetooth stacks, MTU negotiation, radio loss,
 * background limits and the telephony APIs.
 */
class EndToEndTest {
    private var clock = 5_000_000L
    private val now = { clock }
    private val gwId = SoftwareIdentityKey()
    private val clId = SoftwareIdentityKey()
    private val trust = MemoryTrust()
    private val window = PairingWindow(now)

    /** The gateway side of one connection: link + simulated phone, executing each cmid at most once. */
    private inner class GatewaySide(pipe: Pipe) {
        val received = mutableListOf<String>()
        val executedSends = mutableListOf<SmsSend>()
        var closed: CloseReason? = null
        private val seen = RecentIds()
        lateinit var link: GatewayLink
        private val phone = DemoGateway({ json -> if (link.isEstablished) link.send(json) }, now)

        init {
            link = GatewayLink(gwId, pipe.gatewaySide, "Pixel", trust, window, object : GatewayLink.Listener {
                override fun onPairingRequest(sas: String, clientName: String, clientFingerprint: String) { link.confirmSas() }
                override fun onMessage(client: TrustedPeer, json: String) {
                    received += json
                    val env = Wire.decode(json) ?: return
                    if (env.t == T.SMS_SEND) {
                        val req = Wire.body(env, SmsSend.serializer()) ?: return
                        if (!seen.firstSeen("sms:${req.cmid}", now())) return // a retry after a reconnect
                        executedSends += req
                    }
                    phone.receive(json)
                }
                override fun onClosed(client: TrustedPeer?, reason: CloseReason, byPeer: Boolean) { closed = reason }
            }, now)
        }
    }

    /** The client side of one connection, driving a long-lived [ClientModel] like the apps do. */
    private inner class ClientSide(pipe: Pipe, val model: ClientModel, gateway: TrustedPeer?, onEstablished: () -> Unit) {
        var closed: CloseReason? = null
        var paired: TrustedPeer? = null
        val link: ClientLink
        init {
            val l = object : ClientLink.Listener {
                override fun onSasReady(sas: String, gatewayName: String, gatewayFingerprint: String) {}
                override fun onPaired(gateway: TrustedPeer) { paired = gateway }
                override fun onEstablished() = onEstablished()
                override fun onMessage(json: String) = model.onMessage(json)
                override fun onClosed(reason: CloseReason, byPeer: Boolean) { closed = reason }
            }
            link = if (gateway == null) ClientLink.pair(clId, pipe.clientSide, "Test phone", l, now)
            else ClientLink.resume(clId, pipe.clientSide, gateway, l, now)
        }
    }

    private var snap = ClientSnapshot()
    private var current: ClientLink? = null
    private val model = ClientModel(send = { json -> current?.takeIf { it.isEstablished }?.let { it.send(json); true } ?: false },
        onChange = { snap = it }, now = now, clientName = "Test phone")

    private fun pair(): TrustedPeer {
        window.open()
        val pipe = Pipe(Random(1))
        val gw = GatewaySide(pipe)
        val cl = ClientSide(pipe, model, null) { model.onSessionUp() }
        current = cl.link
        cl.link.start(); pipe.pump(cl.link, gw.link)
        cl.link.confirmSas(); pipe.pump(cl.link, gw.link)
        assertTrue(cl.link.isEstablished && gw.link.isEstablished)
        cl.link.close(); pipe.pump(cl.link, gw.link)
        return cl.paired!!
    }

    private fun connect(gateway: TrustedPeer, seed: Int = 2): Triple<Pipe, ClientSide, GatewaySide> {
        val pipe = Pipe(Random(seed))
        val gw = GatewaySide(pipe)
        val cl = ClientSide(pipe, model, gateway) { model.onSessionUp() }
        current = cl.link
        model.setLink(LinkState.CONNECTING)
        cl.link.start()
        return Triple(pipe, cl, gw)
    }

    @Test fun twoPeersExchangeDataBothWaysAndItArrivesIntact() {
        val gateway = pair()
        val (pipe, cl, gw) = connect(gateway)
        pipe.pump(cl.link, gw.link)
        assertEquals(LinkState.CONNECTED, snap.link)
        assertNotNull(snap.status, "gateway → client: status arrived")
        assertTrue(snap.messages.isNotEmpty() && snap.calls.isNotEmpty() && snap.contacts.isNotEmpty(), "full sync arrived")
        assertEquals(clock, snap.statusAtMs)
        assertFalse(snap.statusIsStale(clock))

        // client → gateway → client: exact bytes of a mixed-script text survive the encrypted round trip.
        val text = "سلام 👋 test ۱۲۳ " + "x".repeat(600)
        assertEquals(ClientModel.ActionResult.Ok, model.sendSms("+15555550104", text, 1))
        pipe.pump(cl.link, gw.link)
        assertEquals(text, gw.executedSends.single().body)
        val stored = snap.messages.values.single { it.body == text }
        assertEquals(DeliveryState.DELIVERED, stored.state)
        assertTrue(stored.id > 0, "the gateway's copy replaced the local bubble")

        // ping → pong measures the round trip.
        model.ping(); pipe.pump(cl.link, gw.link)
        assertNotNull(snap.pingMs)
    }

    @Test fun connectedIsShownOnlyAfterTheGatewayAnswers() {
        val gateway = pair()
        val (pipe, cl, gw) = connect(gateway)
        // Deliver everything to the gateway, but nothing back yet beyond the handshake.
        var guard = 0
        while (!cl.link.isEstablished && guard++ < 10_000) {
            pipe.toGateway.removeFirstOrNull()?.let(gw.link::onBytes)
            pipe.toClient.removeFirstOrNull()?.let(cl.link::onBytes)
        }
        assertTrue(cl.link.isEstablished)
        assertEquals(LinkState.CONNECTING, snap.link, "an established handshake alone is not 'connected'")
        assertEquals(ClientModel.ActionResult.NotConnected, model.dial("+15555550101", 1))
        pipe.pump(cl.link, gw.link)
        assertEquals(LinkState.CONNECTED, snap.link)
    }

    @Test fun halfDeadLinkTimesOutInsteadOfLookingConnected() {
        val gateway = pair()
        val (pipe, cl, gw) = connect(gateway)
        cl.link.idleTimeoutMs = 90_000
        gw.link.idleTimeoutMs = 150_000
        pipe.pump(cl.link, gw.link)
        assertEquals(LinkState.CONNECTED, snap.link)

        // Traffic keeps it alive.
        repeat(5) { clock += 60_000; model.ping(); pipe.pump(cl.link, gw.link); cl.link.tick(); gw.link.tick() }
        assertTrue(cl.link.isEstablished && gw.link.isEstablished)

        // Notifications stop getting through (the BLE link is up, nothing arrives).
        clock += 60_000; model.ping()
        pipe.toClient.clear()
        while (pipe.toGateway.isNotEmpty()) gw.link.onBytes(pipe.toGateway.removeFirst())
        pipe.toClient.clear()
        clock += 31_000
        cl.link.tick()
        assertEquals(CloseReason.TIMEOUT, cl.closed, "the client notices and reconnects instead of hanging")
        assertTrue(pipe.clientClosed)
        assertNotNull(cl.link.closeDetail)

        // The gateway also frees its connection slot when a client goes silent.
        clock += 150_000
        gw.link.tick()
        assertEquals(CloseReason.TIMEOUT, gw.closed)
    }

    @Test fun idleClockStartsWhenPairingCompletesNotWhenTheLastByteArrived() {
        window.open()
        val pipe = Pipe(Random(3))
        val gw = GatewaySide(pipe)
        val cl = ClientSide(pipe, model, null) { model.onSessionUp() }
        current = cl.link
        cl.link.idleTimeoutMs = 90_000
        cl.link.start(); pipe.pump(cl.link, gw.link)
        clock += 100_000 // the person takes 100 s to compare the codes
        cl.link.confirmSas()
        cl.link.tick()
        assertTrue(cl.link.isEstablished, "must not time out the moment pairing completes")
    }

    @Test fun dropAndReconnectResendsPendingTextExactlyOnce() {
        val gateway = pair()
        val (pipe1, cl1, gw1) = connect(gateway, seed = 4)
        pipe1.pump(cl1.link, gw1.link)
        assertEquals(LinkState.CONNECTED, snap.link)

        // The text is sealed and handed to Bluetooth, then the radio link drops before it is delivered.
        model.sendSms("+15555550101", "are you there?", 1)
        pipe1.toGateway.clear()
        cl1.link.onTransportClosed(); gw1.link.onTransportClosed()
        model.setLink(LinkState.RECONNECTING)
        assertEquals(DeliveryState.PENDING, snap.messages.values.single { it.body == "are you there?" }.state)

        // Reconnect: the client re-sends with the same cmid.
        val (pipe2, cl2, gw2) = connect(gateway, seed = 5)
        pipe2.pump(cl2.link, gw2.link)
        assertEquals(LinkState.CONNECTED, snap.link)
        assertEquals(1, gw2.executedSends.count { it.body == "are you there?" })
        assertEquals(DeliveryState.DELIVERED, snap.messages.values.single { it.body == "are you there?" }.state)

        // A second drop *after* delivery, with the request repeated by a confused client: the gateway's de-dup
        // (same RecentIds on the same gateway) still executes it once.
        val dup = gw2.executedSends.single()
        cl2.link.send(Wire.encode(T.SMS_SEND, SmsSend.serializer(), dup))
        pipe2.pump(cl2.link, gw2.link)
        assertEquals(1, gw2.executedSends.size)
    }

    @Test fun bytesFromAnOldSessionCannotCorruptTheNewOne() {
        val gateway = pair()
        val (pipe1, cl1, gw1) = connect(gateway, seed = 6)
        pipe1.pump(cl1.link, gw1.link)
        // Capture a sealed record from session 1 (a late reply still in a Bluetooth buffer).
        gw1.link.send("""{"t":"pong","b":{"ts":1}}""")
        val late = pipe1.toClient.toList().fold(ByteArray(0)) { a, b -> a + b }
        pipe1.toClient.clear()
        cl1.link.onTransportClosed(); gw1.link.onTransportClosed()

        // Delivered to the closed old link: ignored.
        cl1.link.onBytes(late)
        assertEquals(CloseReason.TRANSPORT, cl1.closed)

        // Injected into the new session: it fails authentication (other keys, wrong counter) and the session closes
        // cleanly rather than accepting it; nothing from it reaches the model.
        val (pipe2, cl2, gw2) = connect(gateway, seed = 7)
        pipe2.pump(cl2.link, gw2.link)
        val before = snap
        cl2.link.onBytes(late)
        assertEquals(CloseReason.AUTH_FAILED, cl2.closed)
        assertEquals(before.messages, snap.messages)
    }

    @Test fun cancellingAConnectionAttemptTellsTheGatewayAndStops() {
        val gateway = pair()
        val (pipe, cl, gw) = connect(gateway, seed = 8)
        // Cancel before the gateway answered.
        pipe.toGateway.removeFirstOrNull()?.let(gw.link::onBytes)
        cl.link.close()
        pipe.pump(cl.link, gw.link)
        assertEquals(CloseReason.NORMAL, cl.closed)
        assertNotNull(gw.closed, "the gateway's half closes too, freeing its slot")
        clock += 60_000
        cl.link.tick(); gw.link.tick() // no second close, no exception
        assertEquals(CloseReason.NORMAL, cl.closed)
    }

    @Test fun duplicateAndLateRepliesKeepTheModelConsistent() {
        var s = ClientSnapshot()
        val m = ClientModel(send = { true }, onChange = { s = it }, now = now)
        m.setLink(LinkState.CONNECTED)
        m.sendSms("+15555550101", "hi", 1)
        val cmid = s.messages.values.single().cmid!!
        val copy = Sms(42, 7, "+15555550101", "hi", clock, Direction.OUT, state = DeliveryState.SENT, cmid = cmid)
        val newMsg = Wire.encode(T.SMS_NEW, SmsNew.serializer(), SmsNew(copy))
        repeat(3) { m.onMessage(newMsg) } // duplicated by a retry
        assertEquals(1, s.messages.size)
        m.onMessage(Wire.encode(T.SMS_ACK, SmsAck.serializer(), SmsAck(cmid, DeliveryState.DELIVERED)))
        m.onMessage(Wire.encode(T.SMS_ACK, SmsAck.serializer(), SmsAck(cmid, DeliveryState.SENT))) // late, out of order
        assertEquals(1, s.messages.size)
        // An ack for a cmid nobody knows changes nothing.
        val before = s.messages
        m.onMessage(Wire.encode(T.SMS_ACK, SmsAck.serializer(), SmsAck("unknown-cmid-123", DeliveryState.FAILED)))
        assertEquals(before, s.messages)
    }

    @Test fun reconnectBackoffIsBoundedAndRespectsTheScanLimit() {
        var t = 0L
        val p = ReconnectPolicy({ t }, jitter = { 0 })
        val delays = (1..8).map { p.nextRetryDelayMs() }
        assertEquals(listOf(1_000L, 2_000, 5_000, 10_000, 30_000, 30_000, 30_000, 30_000), delays, "grows, then stays capped (never gives up)")
        assertTrue(p.lowPower)
        p.reset()
        assertEquals(1_000L, p.nextRetryDelayMs())
        assertFalse(p.lowPower)

        // At most 5 scan starts in any 30 s window; the 6th waits for the window instead of silently failing.
        repeat(5) { assertEquals(0L, p.nextScanDelayMs()); p.onScanStarted(); t += 1_000 }
        assertEquals(25_000L, p.nextScanDelayMs())
        t += 25_000
        assertEquals(0L, p.nextScanDelayMs())

        val jittered = ReconnectPolicy({ 0 }, jitter = { max -> max })
        assertEquals(1_100L, jittered.nextRetryDelayMs())
    }

    @Test fun statusBecomesStaleWhenDisconnectedOrOld() {
        val gateway = pair()
        val (pipe, cl, gw) = connect(gateway, seed = 9)
        pipe.pump(cl.link, gw.link)
        assertFalse(snap.statusIsStale(clock))
        assertTrue(snap.statusIsStale(clock + ClientSnapshot.STATUS_STALE_MS + 1), "old data is marked, not shown as current")
        model.setLink(LinkState.RECONNECTING)
        assertTrue(snap.statusIsStale(clock), "while not connected the last status is out of date")
        assertNotNull(snap.status, "the last known values stay visible, labelled with their time")
        assertNull(ClientSnapshot().statusAtMs)
    }
}
