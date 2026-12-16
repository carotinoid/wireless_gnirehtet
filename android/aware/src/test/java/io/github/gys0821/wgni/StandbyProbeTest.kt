package io.github.gys0821.wgni

import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

class StandbyProbeTest {
    private val session = StandbySession()
    private val legacy = StandbySession(ByteArray(32) { it.toByte() })
    private val window = 347L
    private val local = InetAddress.getByName("127.0.0.1")
    private val a = LinkedBlockingQueue<String>()
    private val b = LinkedBlockingQueue<String>()
    private fun server() = ServerSocket(0, 2, local).apply { soTimeout = 3000 }
    private fun hello(token: StandbySession = session, id: Long = window) = ByteBuffer.allocate(45)
        .putInt(0x57473033).putLong(id).put(1).put(token.bytes()).array()

    private fun host(token: StandbySession = session, direct: Boolean = true) = Transfer(
        { false }, { null }, { a.add("active") }, { fault, _ -> a.add(fault.name) },
        enhanced = true, window = window, standby = token, offers = setOf(Transport.AWARE),
        admit = { a.add("admitted"); true },
        onProbe = if (direct) ({ target -> a.add(target.name) }) else null
    )

    private fun guest(token: StandbySession? = session, vpn: TunnelSession? = null) = Transfer(
        { true }, { b.add("established"); null }, { b.add("active") }, { fault, _ -> b.add(fault.name) },
        enhanced = true, window = window, standby = token, tunnel = vpn, probeTarget = Transport.CODED,
        accepted = { b.add("window") }, onOffers = { b.add("offers") }, onStandby = { b.add("token") },
        onProbeReady = { b.add("ready") }
    )

    @Test fun capabilityMarkerDoesNotRewriteOldOrReceivedTokens() {
        assertTrue(session.supportsProbe)
        assertEquals(32, session.bytes().size)
        assertArrayEquals("WGP1".toByteArray(), session.bytes().copyOf(4))
        assertTrue(StandbySession(session.bytes()).supportsProbe)
        assertFalse(legacy.supportsProbe)
        assertArrayEquals(ByteArray(32) { it.toByte() }, legacy.bytes())
    }

    @Test fun encryptedProbeCanRequestAnUnavailableRadioWithoutClaimingRelayOrVpn() {
        for (method in listOf(Transport.CLASSIC, Transport.CODED)) {
            TunnelSession { fault, _ -> b.add(fault.name) }.use { vpn ->
                val tun = TestTun()
                val current = vpn.attempt()
                current.attach({ tun }) { _, _ -> b.add("existing") }
                guest(vpn = vpn).use { receiver ->
                    host().use { provider ->
                        server().use { server ->
                            val key = session.secret(method)
                            val socket = Socket(local, server.localPort)
                            receiver.bluetooth(PeerStream(socket), false, method, key, true)
                            provider.bluetooth(PeerStream(server.accept()), true, method, key, true, server.localPort)
                            assertEquals("CODED", a.poll(3, SECONDS))
                            assertEquals("ready", b.poll(3, SECONDS))
                            assertFalse(receiver.boost())
                            assertNull(provider.lastResponseMs())
                            assertEquals(0L, receiver.sample().received)
                            assertEquals(0L, provider.sample().sent)
                            server.soTimeout = 100
                            assertThrows(SocketTimeoutException::class.java) { server.accept() }
                        }
                    }
                }
                assertFalse(tun.closed)
                tun.send(byteArrayOf(1))
                assertEquals("existing", b.poll(3, SECONDS))
                assertNull(a.poll())
                assertNull(b.poll())
            }
        }
    }

    @Test fun onlyTheDistinctReplySucceedsAndNoStopOrReadyFollows() {
        for (reply in listOf(1, 2, 9)) {
            guest().use { receiver ->
                server().use { server ->
                    receiver.connect(InetSocketAddress(local, server.localPort)) {}
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        socket.getOutputStream().write(hello())
                        val input = socket.getInputStream()
                        assertEquals(8, input.read())
                        assertEquals(4, input.read())
                        socket.getOutputStream().write(reply)
                        if (reply == 9) {
                            assertEquals("ready", b.poll(3, SECONDS))
                            assertEquals(-1, input.read())
                        } else assertEquals("PEER_READ", b.poll(3, SECONDS))
                        assertNull(b.poll())
                    }
                }
            }
        }
    }

    @Test fun receiverRequiresThePinnedProbeCapableWindowAndToken() {
        for (token in listOf(null, legacy)) {
            guest(token).use { receiver ->
                server().use { server ->
                    receiver.connect(InetSocketAddress(local, server.localPort)) {}
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        assertEquals("WINDOW_CHANGED", b.poll(3, SECONDS))
                        assertEquals(-1, socket.getInputStream().read())
                    }
                }
            }
        }
        for (bytes in listOf(hello(id = window + 1), hello(StandbySession()), hello(legacy))) {
            guest().use { receiver ->
                server().use { server ->
                    receiver.connect(InetSocketAddress(local, server.localPort)) {}
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        socket.getOutputStream().write(bytes)
                        assertEquals("WINDOW_CHANGED", b.poll(3, SECONDS))
                        assertEquals(-1, socket.getInputStream().read())
                    }
                }
            }
        }
    }

    @Test fun primaryListenerLegacySessionAndInvalidTargetCannotAcceptProbes() {
        fun rejected(target: Int, direct: Boolean = true, token: StandbySession = session) {
            host(token, direct).use { provider ->
                server().use { server ->
                    Socket(local, server.localPort).use { socket ->
                        socket.soTimeout = 3000
                        provider.bridge(server.accept(), server.localPort)
                        val input = DataInputStream(socket.getInputStream())
                        assertArrayEquals(hello(token), ByteArray(45).also(input::readFully))
                        socket.getOutputStream().write(byteArrayOf(8, target.toByte()))
                        assertEquals("PEER_READ", a.poll(3, SECONDS))
                        assertNull(a.poll())
                    }
                }
            }
        }
        rejected(4, direct = false)
        rejected(4, token = legacy)
        for (invalid in listOf(0, 3, 8, 255)) rejected(invalid)
    }
}
