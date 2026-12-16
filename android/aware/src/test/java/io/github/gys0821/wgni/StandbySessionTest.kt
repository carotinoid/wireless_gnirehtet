package io.github.gys0821.wgni

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test

class StandbySessionTest {
    private val local = InetAddress.getByName("127.0.0.1")
    private val window = Long.MIN_VALUE + 37
    private val token = StandbySession()
    private val methods = setOf(Transport.AWARE, Transport.CLASSIC, Transport.CODED)
    private val events = LinkedBlockingQueue<String>()
    private val provider = LinkedBlockingQueue<String>()
    private fun server() = ServerSocket(0, 2, local).apply { soTimeout = 3000 }
    private fun next() = events.poll(3, SECONDS)
    private fun host() = Transfer(
        { false }, { null }, { provider.add("active") }, { fault, _ -> provider.add(fault.name) },
        enhanced = true, window = window, offers = methods, standby = token,
        onBoost = { provider.add("boost") }
    )

    private fun guest(
        tunnel: TunnelSession? = null, pin: StandbySession? = token, enhanced: Boolean = true,
        before: (() -> Boolean)? = null
    ) = Transfer(
        { true }, { events.add("unexpected VPN"); null }, { events.add("active") },
        { fault, _ -> events.add(fault.name) }, tunnel = tunnel, enhanced = enhanced,
        window = if (pin != null) window else null, accepted = { events.add("window $it") },
        standby = pin, onStandby = { events.add(if (it.matches(token)) "token" else "wrong token") },
        onOffers = { events.add(if (it == methods) "offers" else "wrong offers") }, beforeAttach = before
    )

    @Test fun secretsAreScopedStableAndKeptOutOfStrings() {
        val bytes = ByteArray(32) { it.toByte() }
        val session = StandbySession(bytes)
        val copy = StandbySession(session.bytes())
        bytes.fill(0)
        session.bytes().fill(0)
        assertTrue(session.matches(copy))
        assertFalse(session.matches(token))
        assertFalse(token.matches(StandbySession()))
        assertEquals("8OE-XOFOLXZ04x-1MwrZO_fGKIBUMiPytO16wnLpjiU", session.secret(Transport.AWARE))
        val secrets = methods.map { session.secret(it) }
        assertEquals(3, secrets.toSet().size)
        assertTrue(secrets.all { it.matches(Regex("[A-Za-z0-9_-]{43}")) })
        assertEquals("StandbySession", session.toString())
        assertThrows(IllegalArgumentException::class.java) { StandbySession(ByteArray(31)) }
        assertThrows(IllegalArgumentException::class.java) { session.secret(Transport.AUTO) }
    }

    @Test fun providerWaitsForExplicitReadyAndRejectsOtherBytes() {
        for (ready in listOf(1, 2)) {
            host().use { a ->
                server().use { server ->
                    Socket(local, server.localPort).use { peer ->
                        peer.soTimeout = 3000
                        a.bridge(server.accept(), server.localPort)
                        val input = DataInputStream(peer.getInputStream())
                        assertEquals(0x57473033, input.readInt())
                        assertEquals(window, input.readLong())
                        assertEquals(7, input.readUnsignedByte())
                        assertArrayEquals(token.bytes(), ByteArray(32).also(input::readFully))
                        peer.getOutputStream().write(1)
                        server.accept().use { relay ->
                            DataOutputStream(relay.getOutputStream()).writeInt(42)
                            assertEquals(42, input.readInt())
                            assertNull(provider.poll(100, MILLISECONDS))
                            assertNull(a.lastResponseMs())
                            peer.getOutputStream().write(ready)
                            assertEquals(if (ready == 2) "active" else "PEER_READ", provider.poll(3, SECONDS))
                            a.close()
                        }
                    }
                }
            }
        }
    }

    private fun hello(header: Int, id: Long = window, session: StandbySession = token, mask: Int = 7) =
        ByteBuffer.allocate(45).apply {
            putInt(header)
            putLong(id)
            if (header >= 0x57473032) put(mask.toByte())
            if (header == 0x57473033) put(session.bytes())
        }.run { array().copyOf(position()) }

    @Test fun receiverRejectsDowngradesWindowChangesAndTokenChangesBeforeAck() {
        val invalid = listOf(null, hello(0x57473031), hello(0x57473032),
            hello(0x57473033, window + 1), hello(0x57473033, session = StandbySession()))
        for (bytes in invalid) {
            guest(enhanced = bytes != null) { events.add("unexpected handover"); true }.use { b ->
                server().use { server ->
                    b.connect(InetSocketAddress(local, server.localPort)) {}
                    server.accept().use { a ->
                        a.soTimeout = 3000
                        if (bytes != null) a.getOutputStream().write(bytes)
                        assertEquals("WINDOW_CHANGED", next())
                        assertEquals(-1, a.getInputStream().read())
                        assertNull(events.poll())
                    }
                }
            }
        }
    }

    @Test fun newReceiverLearnsTokenAndPinnedReceiverKeepsOldVpnUntilRelayId() =
        handover(methods, providerDials = false)

    @Test fun reverseClassicUsesPinnedSessionAndKeepsOldVpnUntilRelayId() =
        handover(setOf(Transport.CLASSIC), providerDials = true)

    private fun handover(transports: Set<Transport>, providerDials: Boolean) {
        for (method in transports) {
            val tun = TestTun()
            TunnelSession { fault, _ -> events.add(fault.name) }.use { vpn ->
                val old = vpn.attempt()
                old.attach({ tun }) { _, _ -> events.add("old link") }
                val pin = if (method == Transport.AWARE) null else token
                guest(vpn, pin) {
                    events.add("handover")
                    old.close()
                    true
                }.use { b ->
                    host().use { a ->
                        server().use { server ->
                            if (method == Transport.AWARE) {
                                b.connect(InetSocketAddress(local, server.localPort)) {}
                                a.bridge(server.accept(), server.localPort)
                            } else {
                                val secret = token.secret(method)
                                val outbound = Socket(local, server.localPort)
                                val inbound = server.accept()
                                val (aSocket, bSocket) = if (providerDials) outbound to inbound else inbound to outbound
                                b.bluetooth(PeerStream(bSocket), false, method, secret, true)
                                a.bluetooth(PeerStream(aSocket), true, method, secret, true, server.localPort)
                            }
                            server.accept().use { relay ->
                                relay.soTimeout = 3000
                                tun.send(byteArrayOf(1))
                                assertEquals("old link", next())
                                DataOutputStream(relay.getOutputStream()).writeInt(42)
                                assertEquals("handover", next())
                                assertEquals("offers", next())
                                assertEquals("token", next())
                                assertEquals("window $window", next())
                                assertEquals("active", next())
                                assertEquals("active", provider.poll(3, SECONDS))
                                assertTrue(b.boost())
                                assertEquals("boost", provider.poll(3, SECONDS))
                                assertEquals(0L, a.sample().received)
                                assertEquals(0L, b.sample().sent)
                                val packet = ByteArray(28).apply {
                                    this[0] = 0x45
                                    this[3] = 28
                                    this[9] = 17
                                    this[16] = 8
                                    this[25] = 8
                                }
                                tun.send(packet)
                                assertArrayEquals(packet, ByteArray(28).also(DataInputStream(relay.getInputStream())::readFully))
                                relay.getOutputStream().write(packet)
                                assertArrayEquals(packet, tun.incoming.poll(3, SECONDS))
                                b.close()
                                a.close()
                                assertFalse(tun.closed)
                            }
                        }
                    }
                }
            }
            assertTrue(tun.closed)
            provider.clear()
        }
    }

    @Test fun reverseClassicWithStaleSessionSecretCannotTakeTheExistingVpn() {
        val tun = TestTun()
        val method = Transport.CLASSIC
        TunnelSession { fault, _ -> events.add(fault.name) }.use { vpn ->
            vpn.attempt().use { old ->
                old.attach({ tun }) { _, _ -> events.add("old link") }
                guest(vpn) { events.add("unexpected handover"); false }.use { b ->
                    host().use { a ->
                        server().use { server ->
                            val outbound = Socket(local, server.localPort)
                            a.bluetooth(PeerStream(outbound), true, method, StandbySession().secret(method),
                                true, server.localPort)
                            b.bluetooth(PeerStream(server.accept()), false, method, token.secret(method), true)
                            assertEquals("BT_AUTH", provider.poll(3, SECONDS))
                            assertEquals("BT_AUTH", next())
                            tun.send(byteArrayOf(1))
                            assertEquals("old link", next())
                            assertFalse(tun.closed)
                            server.soTimeout = 100
                            assertThrows(java.net.SocketTimeoutException::class.java) { server.accept().close() }
                        }
                    }
                }
            }
        }
        assertTrue(tun.closed)
    }

    @Test fun cancelledOrDeclinedHandoverCannotClaimTunnelOrSendReady() {
        for (cancel in listOf(false, true)) {
            val tun = TestTun()
            TunnelSession { fault, _ -> events.add(fault.name) }.use { vpn ->
                val old = vpn.attempt()
                old.attach({ tun }) { _, _ -> events.add("old link") }
                val workers = LinkedBlockingQueue<Thread>()
                val release = CountDownLatch(1)
                guest(vpn) {
                    if (cancel) old.close()
                    workers.add(Thread.currentThread())
                    // A late result after close must never attach to the free VPN.
                    if (cancel) runCatching { release.await(3, SECONDS) }
                    cancel
                }.use { b ->
                    server().use { server ->
                        b.connect(InetSocketAddress(local, server.localPort)) {}
                        server.accept().use { a ->
                            a.soTimeout = 3000
                            a.getOutputStream().write(hello(0x57473033))
                            assertEquals(1, a.getInputStream().read())
                            DataOutputStream(a.getOutputStream()).writeInt(42)
                            val worker = requireNotNull(workers.poll(3, SECONDS))
                            if (cancel) {
                                b.close()
                                release.countDown()
                            }
                            assertEquals(-1, a.getInputStream().read())
                            worker.join(3000)
                            assertFalse(worker.isAlive)
                            assertNull(events.poll())
                            if (cancel) {
                                vpn.attempt().use { it.attach({ error("new VPN") }) { _, _ -> } }
                            } else {
                                tun.send(byteArrayOf(1))
                                assertEquals("old link", next())
                            }
                        }
                    }
                }
            }
        }
    }
}
