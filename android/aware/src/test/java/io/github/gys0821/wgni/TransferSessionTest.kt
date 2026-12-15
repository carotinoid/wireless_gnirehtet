package io.github.gys0821.wgni

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class TransferSessionTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val window = Long.MIN_VALUE + 17
    private val a = LinkedBlockingQueue<String>()
    private val b = LinkedBlockingQueue<String>()
    private val quality = LinkedBlockingQueue<Boolean>()
    private fun listener() = ServerSocket(0, 2, local).apply { soTimeout = 3000 }
    private fun <T> LinkedBlockingQueue<T>.next() = poll(3, TimeUnit.SECONDS)

    private fun provider(enhanced: Boolean) = Transfer(
        protect = { false }, establish = { null },
        active = { a.add("active") }, failure = { fault, _ -> a.add(fault.name) },
        enhanced = enhanced, window = if (enhanced) window else null
    )

    private fun receiver(enhanced: Boolean, previous: Long?, session: TunnelSession? = null) = Transfer(
        protect = { true }, establish = { b.add("unexpected VPN"); null },
        active = { b.add("active") }, failure = { fault, _ -> b.add(fault.name) },
        enhanced = enhanced, window = previous, accepted = { b.add(it.toString()) }, tunnel = session,
        checkQuality = { quality.add(true) }
    )

    // Exercise both actual TCP endpoints. Only Android's TUN and the relay's
    // Internet connection are replaced, and the same TUN survives reconnects.
    private class TestTun : TunDevice {
        private val outgoing = LinkedBlockingQueue<ByteArray>()
        private val ready = Semaphore(0)
        val incoming = LinkedBlockingQueue<ByteArray>()
        @Volatile var closed = false
        @Volatile var dropNext = 0

        fun send(packet: ByteArray) {
            outgoing.add(packet)
            ready.release()
        }

        override fun poll() = ready.tryAcquire(20, TimeUnit.MILLISECONDS)
        override fun read(packet: ByteArray): Int {
            val next = outgoing.poll() ?: return 0
            next.copyInto(packet)
            return next.size
        }
        override fun write(packet: ByteArray, size: Int): Boolean {
            if (dropNext == 0) return incoming.add(packet.copyOf(size))
            dropNext--
            return false
        }
        override fun close() { closed = true }
    }

    private val udp = ByteArray(31).apply {
        this[0] = 0x45
        this[3] = 31
        this[9] = 17
        this[16] = 8
        this[25] = 11
        // Control values inside a packet are data.
        byteArrayOf(1, 2, 3).copyInto(this, 28)
    }

    @Test fun enhancedReattachesSameWindowAndDistinguishesStopFromDisconnect() = exchange(true)
    @Test fun legacyTransfersBareIpv4WithoutHeartbeatOrWindow() = exchange(false)

    private fun exchange(enhanced: Boolean) {
        val tun = TestTun()
        TunnelSession { fault, _ -> b.add(fault.name) }.use { session ->
            session.attempt().use { it.attach({ tun }) { _, _ -> } }
            repeat(if (enhanced) 2 else 1) { round ->
                val previous = if (round == 0) null else window
                provider(enhanced).use { host ->
                    receiver(enhanced, previous, session).use { guest ->
                        listener().use { server ->
                            lateinit var outbound: Socket
                            guest.connect(InetSocketAddress(local, server.localPort)) { outbound = it }
                            val inbound = server.accept()
                            host.bridge(inbound, server.localPort)
                            server.accept().use { relay ->
                                relay.soTimeout = 3000
                                DataOutputStream(relay.getOutputStream()).writeInt(0x03020100)
                                assertEquals("active", a.next())
                                if (enhanced) assertEquals(window.toString(), b.next())
                                assertEquals("active", b.next())
                                for (socket in listOf(outbound, inbound)) {
                                    assertTrue(socket.keepAlive)
                                    assertTrue(socket.tcpNoDelay)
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
                                }
                                assertEquals(1, guest.sample().tcpAttempts)
                                assertEquals(0, host.sample().tcpAttempts)
                                tun.send(udp.copyOf().apply { this[16] = 127 })
                                tun.send(udp)
                                val received = ByteArray(udp.size)
                                DataInputStream(relay.getInputStream()).readFully(received)
                                assertArrayEquals(udp, received)
                                relay.getOutputStream().apply {
                                    write(udp, 0, 7)
                                    write(udp.copyOfRange(7, udp.size) + udp)
                                }
                                repeat(2) { assertArrayEquals(udp, tun.incoming.next()) }
                                val bytes = udp.size.toLong()
                                assertEquals(bytes, host.sample().received)
                                assertEquals(1L, guest.sample().filtered)
                                assertEquals(2 * bytes, guest.sample().received)
                                assertNotNull(guest.sample().dataAgeMs)
                                assertNull(quality.poll())

                                // A saturated TUN loses two packets. Only the first drop
                                // signals the monitor, and each transfer starts at zero.
                                tun.dropNext = 2
                                relay.getOutputStream().write(udp + udp + udp)
                                assertEquals(true, quality.next())
                                assertArrayEquals(udp, tun.incoming.next())
                                assertEquals(2L, guest.sample().dropped)
                                assertEquals(bytes, guest.sample().sent)
                                assertEquals(5 * bytes, guest.sample().received)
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

    @Test fun changedWindowCannotStartEitherEndpointOrContactRelay() {
        provider(true).use { host ->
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
}
