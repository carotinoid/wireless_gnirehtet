package io.github.gys0821.wgni

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class TransferSessionTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val window = Long.MIN_VALUE + 17
    private val a = LinkedBlockingQueue<String>()
    private val b = LinkedBlockingQueue<String>()
    private val quality = LinkedBlockingQueue<Boolean>()
    private val methods = setOf(Transport.AWARE, Transport.CLASSIC)
    private fun listener() = ServerSocket(0, 2, local).apply { soTimeout = 3000 }
    private fun <T> LinkedBlockingQueue<T>.next() = poll(3, TimeUnit.SECONDS)

    private fun provider(
        enhanced: Boolean, offers: Set<Transport> = emptySet(), admit: () -> Boolean = { true }
    ) = Transfer(
        protect = { false }, establish = { null },
        active = { a.add("active") }, failure = { fault, _ -> a.add(fault.name) },
        enhanced = enhanced, window = if (enhanced) window else null,
        admit = admit, offers = offers, onSwitch = { a.add("request $it") }
    )

    private fun receiver(enhanced: Boolean, previous: Long?, session: TunnelSession? = null) = Transfer(
        protect = { true }, establish = { b.add("unexpected VPN"); null },
        active = { b.add("active") }, failure = { fault, _ -> b.add(fault.name) },
        enhanced = enhanced, window = previous, accepted = { b.add(it.toString()) }, tunnel = session,
        checkQuality = { quality.add(true) }, onOffers = { b.add("offers $it") },
        onSwitch = { b.add("accepted $it") }, onRejected = { b.add("rejected $it") }
    )

    private val udp = ByteArray(31).apply {
        this[0] = 0x45
        this[3] = 31
        this[9] = 17
        this[16] = 8
        this[25] = 11
        // Control values inside a packet are data.
        byteArrayOf(1, 2, 3).copyInto(this, 28)
    }
    private val tcp = ByteArray(1500).apply {
        this[0] = 0x45
        this[2] = (size ushr 8).toByte()
        this[3] = size.toByte()
        this[9] = 6
        this[16] = 8
        this[32] = 0x50
    }

    @Test fun enhancedReattachesSameWindowAndDistinguishesStopFromDisconnect() = exchange(true)
    @Test fun legacyTransfersBareIpv4WithoutHeartbeatOrWindow() = exchange(false)

    @Test fun classicAndCodedStreamsAuthenticateCountTrafficAndReattachTheSameVpn() {
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) exchange(true, transport)
    }

    @Test fun switchingFromAwareToBluetoothKeepsTheVpnAndWindow() = exchange(true, auto = true)

    private fun negotiate(host: Transfer, guest: Transfer, target: Transport) {
        assertFalse(host.requestSwitch(target))
        assertFalse(guest.requestSwitch(Transport.CODED))
        assertFalse(host.rejectSwitch(target))
        assertTrue(guest.requestSwitch(target))
        assertFalse(guest.requestSwitch(target))
        assertEquals("request $target", a.next())
        assertNull(b.poll())
        assertFalse(host.confirmSwitch(methods.single { it != target }) { a.add("wrong") })
        assertTrue(host.rejectSwitch(target))
        assertEquals("rejected $target", b.next())

        // A rejection leaves the stream usable. Only a matching ACK commits B.
        assertTrue(guest.requestSwitch(target))
        assertEquals("request $target", a.next())
        assertTrue(host.confirmSwitch(target) { a.add("sent") })
        assertEquals("sent", a.next())
        assertEquals("accepted $target", b.next())
        assertFalse(host.rejectSwitch(target))
        assertFalse(guest.requestSwitch(target))
    }

    // Expose only Bluetooth-like streams with short reads, no TCP socket options.
    private fun stream(socket: Socket) = PeerStream(Closeable { socket.close() },
        object : FilterInputStream(socket.getInputStream()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(13, len))
        }, socket.getOutputStream())

    private val code = "ABCDEFGHJKLMNPQR"

    private fun exchange(enhanced: Boolean, initial: Transport? = null, auto: Boolean = false) {
        val tun = TestTun()
        TunnelSession { fault, _ -> b.add(fault.name) }.use { session ->
            session.attempt().use { it.attach({ tun }) { _, _ -> } }
            repeat(if (enhanced) 2 else 1) { round ->
                val previous = if (round == 0) null else window
                val transport = if (auto && round == 1) Transport.CLASSIC else initial
                provider(enhanced, if (auto) methods else emptySet()).use { host ->
                    receiver(enhanced, previous, session).use { guest ->
                        listener().use { server ->
                            lateinit var outbound: Socket
                            val inbound: Socket
                            if (transport == null) {
                                guest.connect(InetSocketAddress(local, server.localPort)) { outbound = it }
                                inbound = server.accept()
                                host.bridge(inbound, server.localPort)
                            } else {
                                outbound = Socket(local, server.localPort)
                                inbound = server.accept()
                                guest.bluetooth(stream(outbound), false, transport, code, true)
                                host.bluetooth(stream(inbound), true, transport, code, true, server.localPort)
                            }
                            server.accept().use { relay ->
                                relay.soTimeout = 3000
                                DataOutputStream(relay.getOutputStream()).writeInt(0x03020100)
                                assertEquals("active", a.next())
                                if (auto) assertEquals("offers $methods", b.next())
                                if (enhanced) assertEquals(window.toString(), b.next())
                                assertEquals("active", b.next())
                                if (auto) negotiate(host, guest, if (round == 0) Transport.CLASSIC else Transport.AWARE)
                                else assertFalse(guest.requestSwitch(Transport.CLASSIC))
                                for (socket in listOf(outbound, inbound)) {
                                    assertEquals(transport == null, socket.keepAlive)
                                    assertEquals(transport == null, socket.tcpNoDelay)
                                }
                                for (transfer in listOf(host, guest)) {
                                    if (enhanced) assertTrue(requireNotNull(transfer.lastResponseMs()) >= 0)
                                    else assertNull(transfer.lastResponseMs())
                                    val sample = transfer.sample()
                                    assertEquals(enhanced, sample.peerAgeMs != null)
                                    assertNull(sample.dataAgeMs)
                                    assertEquals(0L, sample.sent)
                                    assertEquals(0L, sample.received)
                                    assertEquals(0L, sample.dropped)
                                    assertEquals(0L, sample.filtered)
                                    assertEquals(0L, sample.writeMs)
                                }
                                assertEquals(if (transport == null) 1 else 0, guest.sample().tcpAttempts)
                                assertEquals(0, host.sample().tcpAttempts)
                                tun.send(udp.copyOf().apply { this[16] = 127 })
                                tun.send(udp)
                                tun.send(tcp)
                                val received = ByteArray(udp.size + tcp.size)
                                DataInputStream(relay.getInputStream()).readFully(received)
                                assertArrayEquals(udp + tcp, received)
                                relay.getOutputStream().apply {
                                    write(udp, 0, 7)
                                    write(udp.copyOfRange(7, udp.size) + udp + tcp)
                                }
                                repeat(2) { assertArrayEquals(udp, tun.incoming.next()) }
                                assertArrayEquals(tcp, tun.incoming.next())
                                val bytes = udp.size.toLong()
                                assertEquals(bytes + tcp.size, host.sample().received)
                                assertNotNull(host.sample().dataAgeMs)
                                assertEquals(1L, guest.sample().filtered)
                                assertEquals(2 * bytes + tcp.size, guest.sample().received)
                                assertNotNull(guest.sample().dataAgeMs)
                                assertNull(quality.poll())

                                // A saturated TUN loses two packets. Only the first drop
                                // signals the monitor, and each transfer starts at zero.
                                tun.dropNext = 2
                                relay.getOutputStream().write(udp + udp + udp)
                                assertEquals(true, quality.next())
                                assertArrayEquals(udp, tun.incoming.next())
                                assertEquals(2L, guest.sample().dropped)
                                assertEquals(bytes + tcp.size, guest.sample().sent)
                                assertEquals(5 * bytes + tcp.size, guest.sample().received)
                                assertNull(quality.poll())
                                assertNull(tun.incoming.poll())
                                if (round == 1) host.requestStop()
                                host.close()
                                assertEquals(if (round == 1) "REMOTE_STOP" else "PEER_READ", b.next())
                                assertNull(a.poll())
                            }
                        }
                    }
                }
                assertFalse(tun.closed)
            }
        }
        assertTrue(tun.closed)
        assertNull(b.poll())
    }

    @Test fun deniedAdmissionClosesOnlyThatCandidateBeforeOpeningTheRelay() {
        for (enhanced in listOf(false, true)) {
            provider(enhanced, methods) { a.add("admit"); false }.use { host ->
                listener().use { server ->
                    Socket(local, server.localPort).use { socket ->
                        socket.soTimeout = 3000
                        host.bridge(server.accept(), server.localPort)
                        val input = DataInputStream(socket.getInputStream())
                        if (enhanced) {
                            assertEquals(0x57473032, input.readInt())
                            assertEquals(window, input.readLong())
                            assertEquals(3, input.readUnsignedByte())
                            assertNull(a.poll())
                            socket.getOutputStream().write(1)
                        }
                        assertEquals("admit", a.next())
                        assertEquals(-1, input.read())
                        server.soTimeout = 100
                        assertThrows(java.net.SocketTimeoutException::class.java) { server.accept() }
                        assertNull(a.poll())
                    }
                }
            }
        }
    }

    @Test fun invalidSwitchMasksCannotStartVpnOrReceiveAnAck() {
        for (invalid in listOf(0, 8, 255)) {
            receiver(true, null).use { guest ->
                listener().use { server ->
                    guest.connect(InetSocketAddress(local, server.localPort)) {}
                    server.accept().use { host ->
                        host.soTimeout = 3000
                        DataOutputStream(host.getOutputStream()).apply {
                            writeInt(0x57473032)
                            writeLong(window)
                            writeByte(invalid)
                        }
                        assertEquals("RECEIVE_ID", b.next())
                        guest.close()
                        assertEquals(-1, host.getInputStream().read())
                        assertNull(b.poll())
                    }
                }
            }
        }
    }

    @Test fun wrongBluetoothCodeFailsBeforeTheRelayOrVpnOpens() {
        provider(true, methods) { a.add("unexpected admit"); true }.use { host ->
            receiver(true, null).use { guest ->
                listener().use { server ->
                    val socket = Socket(local, server.localPort)
                    guest.bluetooth(stream(socket), false, Transport.CODED, code.reversed(), false)
                    host.bluetooth(stream(server.accept()), true, Transport.CODED, code, false, server.localPort)
                    assertEquals("BT_AUTH", a.next())
                    assertEquals("BT_AUTH", b.next())
                    server.soTimeout = 100
                    assertThrows(java.net.SocketTimeoutException::class.java) { server.accept() }
                }
            }
        }
    }

    @Test fun unencryptedWindowAckCannotOpenTheRelayAfterValidBluetoothProofs() {
        provider(true).use { host ->
            listener().use { server ->
                Socket(local, server.localPort).use { socket ->
                    socket.soTimeout = 3000
                    host.bluetooth(stream(server.accept()), true, Transport.CLASSIC, code, false, server.localPort)
                    val raw = stream(socket)
                    val secure = BluetoothProtocol.authenticate(raw, false, Transport.CLASSIC, code, false)
                    assertEquals(0x57473031, secure.input.readInt())
                    assertEquals(window, secure.input.readLong())
                    // Correct length and ACK byte, forged authentication tag.
                    raw.output.write(byteArrayOf(0, 1, 1) + ByteArray(16))
                    assertEquals("PEER_READ", a.next())
                    assertEquals(0L, host.sample().received)
                    server.soTimeout = 100
                    assertThrows(java.net.SocketTimeoutException::class.java) { server.accept() }
                }
            }
        }
    }

    @Test fun changedWindowCannotStartEitherEndpointOrContactRelay() {
        provider(true, methods) { a.add("unexpected admit"); true }.use { host ->
            receiver(true, window + 1).use { guest ->
                listener().use { server ->
                    guest.connect(InetSocketAddress(local, server.localPort)) {}
                    host.bridge(server.accept(), server.localPort)
                    assertEquals("WINDOW_CHANGED", b.next())
                    assertEquals("PEER_READ", a.next())
                    assertNull(b.poll())
                    assertNull(a.poll())
                }
            }
        }
    }

    @Test fun closeInterruptsUnacknowledgedHandshakeWithoutStartingRelay() {
        provider(true).use { host ->
            listener().use { server ->
                Socket(local, server.localPort).use { peer ->
                    peer.soTimeout = 3000
                    host.bridge(server.accept(), server.localPort)
                    val input = DataInputStream(peer.getInputStream())
                    assertEquals(0x57473031, input.readInt())
                    assertEquals(window, input.readLong())
                    host.close()
                    assertEquals(-1, input.read())
                    assertNull(a.poll())
                }
            }
        }
    }

    @Test fun bluetoothCoalescesHandshakeAndAckBursts() {
        val acks = List(20) { index ->
            ByteArray(40).apply {
                this[0] = 0x45
                this[3] = 40
                this[9] = 6
                this[16] = 8
                this[21] = index.toByte()
                this[32] = 0x50
            }
        }
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) {
            val hostRecords = java.util.Collections.synchronizedList(mutableListOf<Int>())
            val guestRecords = java.util.Collections.synchronizedList(mutableListOf<Int>())
            fun tracked(socket: Socket, records: MutableList<Int>) = PeerStream(
                Closeable { socket.close() }, socket.getInputStream(),
                object : java.io.FilterOutputStream(socket.getOutputStream()) {
                    override fun write(b: Int) {
                        records.add(1)
                        out.write(b)
                    }
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        records.add(len)
                        out.write(b, off, len)
                    }
                }
            )
            val tun = TestTun()
            TunnelSession { fault, _ -> b.add(fault.name) }.use { session ->
                session.attempt().use { it.attach({ tun }) { _, _ -> } }
                provider(true).use { host ->
                    receiver(true, null, session).use { guest ->
                        listener().use { server ->
                            val outbound = Socket(local, server.localPort)
                            val inbound = server.accept()
                            guest.bluetooth(tracked(outbound, guestRecords), false, transport, code, true)
                            host.bluetooth(tracked(inbound, hostRecords), true, transport, code, true, server.localPort)
                            server.accept().use { relay ->
                                relay.soTimeout = 3000
                                DataOutputStream(relay.getOutputStream()).writeInt(0x01020304)
                                assertEquals("active", a.next())
                                assertEquals(window.toString(), b.next())
                                assertEquals("active", b.next())
                                // Hello(37) + Proof(32) + WG01&Window(2+12+16=30) + RelayId(2+4+16=22).
                                assertEquals(listOf(37, 32, 30, 22), hostRecords.toList())
                                hostRecords.clear()
                                guestRecords.clear()

                                relay.getOutputStream().write(acks.fold(byteArrayOf()) { acc, pkt -> acc + pkt })
                                for (expected in acks) assertArrayEquals(expected, tun.incoming.next())
                                assertTrue(hostRecords.size < acks.size)
                                val maxWire = (if (transport == Transport.CODED) 972 else 4932) + 18
                                assertTrue(hostRecords.all { it <= maxWire })

                                acks.forEach(tun::send)
                                val upstream = ByteArray(acks.sumOf { it.size })
                                DataInputStream(relay.getInputStream()).readFully(upstream)
                                assertArrayEquals(acks.fold(byteArrayOf()) { acc, pkt -> acc + pkt }, upstream)
                                assertTrue(guestRecords.size < acks.size)
                                assertTrue(guestRecords.all { it <= maxWire })
                                assertEquals(800L, host.sample().sent)
                                assertEquals(800L, guest.sample().sent)
                                host.requestStop()
                                host.close()
                                assertEquals("REMOTE_STOP", b.next())
                                assertNull(a.poll())
                            }
                        }
                    }
                }
            }
        }
    }
}
