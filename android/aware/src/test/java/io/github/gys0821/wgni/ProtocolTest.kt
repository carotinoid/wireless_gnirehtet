package io.github.gys0821.wgni

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    private fun datagram(ip: String) = ByteArray(28).apply {
        this[0] = 0x45
        this[3] = 28
        this[9] = 17
        InetAddress.getByName(ip).address.copyInto(this, 16)
        this[25] = 8
    }

    private fun frame(ip: String, port: Int, tcp: Boolean): ByteArray {
        val packet = datagram(ip).copyOf(40)
        packet[3] = 40
        packet[22] = (port ushr 8).toByte()
        packet[23] = port.toByte()
        if (tcp) {
            packet[9] = 6
            packet[32] = 0x50
        } else {
            packet[25] = 20
        }
        return packet
    }

    @Test fun privateAndSharedDestinationsAreForwardedOnEveryPort() {
        for (ip in listOf("100.80.12.34", "100.64.0.1", "100.127.255.255", "100.100.100.100",
            "10.0.0.1", "172.16.1.1", "172.31.255.1", "192.168.1.1")) {
            for (tcp in listOf(false, true)) {
                for (port in listOf(22, 53, 80, 443, 853, 8080)) {
                    val packet = frame(ip, port, tcp)
                    assertTrue(ip, Frames.allowed(packet, packet.size))
                }
                val broken = frame(ip, 443, tcp)
                broken[6] = 0x20
                assertFalse(Frames.allowed(broken, broken.size))
            }
        }
    }

    @Test fun localExclusionsStillApply() {
        for (ip in listOf("0.0.0.0", "10.0.0.2", "10.0.2.2", "127.0.0.1", "169.254.1.1",
            "224.0.0.1", "255.255.255.255")) {
            for (tcp in listOf(false, true)) {
                val packet = frame(ip, 53, tcp)
                assertFalse(ip, Frames.allowed(packet, packet.size))
            }
        }
    }

    @Test fun codeAndDiscoveryName() {
        val code = PairCode.generate()
        assertEquals(16, code.length)
        assertEquals(code, PairCode.parse(code.lowercase().chunked(4).joinToString(" ")))
        assertNull(PairCode.parse("0000000000000000"))
        assertNull(PairCode.parse("abcd"))
        val name = PairCode.serviceName(code)
        assertFalse(name.contains(code, ignoreCase = true))
        assertEquals(name, PairCode.serviceName(code))
        assertNotEquals(name, PairCode.serviceName(PairCode.generate()))
    }

    @Test fun fixedAndOneTimeCodesUseDifferentDiscoveryNames() {
        val code = "ABCDEFGHJKLMNPQR"
        assertEquals("wgni-a0f0aac9a46e32435ab4b825", PairCode.serviceName(code))
        assertNotEquals(PairCode.serviceName(code), PairCode.serviceName(code, fixed = true))
        assertEquals("ABCD0123EFGHIJKL", PairCode.parseFixed("aBcd 0123 efgh IJKL"))
        assertNull(PairCode.parse("aBcd 0123 efgh IJKL"))
        assertNull(PairCode.parseFixed("ABCD0123EFGHIJK"))
        assertNull(PairCode.parseFixed("ABCD0123EFGHIJKL0"))
        assertNull(PairCode.parseFixed("ABCD0123EFGHIJK!"))
        assertNull(PairCode.parseFixed("ABCD0123EFGHIJK汉"))
    }

    @Test fun dropsLocalAndMalformedPackets() {
        for (ip in listOf("10.0.2.2", "10.0.0.2", "127.0.0.1", "169.254.1.1", "224.0.0.1")) {
            assertFalse(Frames.allowed(datagram(ip), 28))
        }
        val packet = datagram("8.8.8.8")
        assertTrue(Frames.allowed(packet, 28))
        assertFalse(Frames.allowed(packet, 27))
        packet[25] = 9
        assertFalse(Frames.allowed(packet, 28))
        packet[9] = 6
        assertFalse(Frames.allowed(packet, 28))
        packet[3] = 0
        assertThrows(IOException::class.java) {
            Frames.read(DataInputStream(packet.inputStream()), ByteArray(65535))
        }
    }

    @Test fun validatesTcpHeaders() {
        val tcp = datagram("1.1.1.1").copyOf(40)
        tcp[3] = 40
        tcp[9] = 6
        tcp[32] = 0x50
        assertTrue(Frames.allowed(tcp, 40))
        tcp[33] = 0x10 // Pure ACK
        assertTrue(Frames.isUrgent(tcp, 40))
        tcp[33] = 0x02 // SYN
        assertTrue(Frames.isUrgent(tcp, 40))
        tcp[33] = 0x11 // FIN+ACK must not overtake payload
        assertFalse(Frames.isUrgent(tcp, 40))
        val payload = tcp.copyOf(44).apply { this[3] = 44; this[33] = 0x18 }
        assertFalse(Frames.isUrgent(payload, 44))
        val dns = frame("8.8.8.8", 53, false)
        assertTrue(Frames.isUrgent(dns, dns.size))
        assertFalse(Frames.isUrgent(frame("8.8.8.8", 443, false), 40))
        tcp[32] = 0x60
        assertFalse(Frames.allowed(tcp, 40))
        tcp[32] = 0x50
        tcp[6] = 0x20
        assertFalse(Frames.allowed(tcp, 40))
    }

    @Test fun loopbackBridgeForwardsIdFiltersPacketsAndReturnsReplies() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val faults = LinkedBlockingQueue<Fault>()
        val bridge = Transfer({ false }, { null }, {}, { fault, _ -> faults.add(fault) })
        try {
            ServerSocket(0, 1, loopback).use { listener ->
                listener.soTimeout = 3000
                Socket(loopback, listener.localPort).use { client ->
                    client.soTimeout = 3000
                    listener.accept().use { fromClient ->
                        bridge.bridge(fromClient, listener.localPort)
                        listener.accept().use { relay ->
                            relay.soTimeout = 3000
                            relay.getOutputStream().write(byteArrayOf(0, 0, 0, 7))
                            val incoming = DataInputStream(client.getInputStream())
                            assertEquals(7, incoming.readInt())
                            val packet = datagram("8.8.4.4")
                            val web = frame("100.80.12.34", 443, true)
                            val udpDns = frame("100.80.12.34", 53, false)
                            val tcpDns = frame("192.168.1.1", 53, true)
                            client.getOutputStream().apply {
                                write(datagram("10.0.2.2"))
                                write(frame("10.0.2.2", 53, false))
                                write(web)
                                write(udpDns)
                                write(tcpDns)
                                write(packet, 0, 9)
                                write(packet, 9, 19)
                            }
                            val expected = web + udpDns + tcpDns + packet
                            val received = ByteArray(expected.size)
                            DataInputStream(relay.getInputStream()).readFully(received)
                            assertArrayEquals(expected, received)
                            relay.getOutputStream().write(packet + packet)
                            val buf = ByteArray(65535)
                            repeat(2) {
                                assertEquals(packet.size, Frames.read(incoming, buf))
                                assertArrayEquals(packet, buf.copyOf(packet.size))
                            }
                            client.shutdownOutput()
                            assertEquals(Fault.PEER_READ, faults.poll(3, TimeUnit.SECONDS))
                        }
                    }
                }
            }
        } finally {
            bridge.close()
        }
    }

    @Test fun receiverBindsAndProtectsSameSocketBeforeConnectingAndReadingRelayId() {
        val events = LinkedBlockingQueue<String>()
        val loopback = InetAddress.getByName("::1")
        var bound: Socket? = null
        Transfer(
            protect = { socket ->
                events.add("protect")
                socket === bound && !socket.isConnected
            },
            establish = { events.add("establish"); null },
            active = { events.add("unexpected active") },
            failure = { fault, _ -> events.add(fault.name) }
        ).use { receiver ->
            ServerSocket(0, 1, loopback).use { listener ->
                listener.soTimeout = 3000
                receiver.connect(InetSocketAddress(loopback, listener.localPort)) { socket ->
                    socket.bind(InetSocketAddress(loopback, 0))
                    bound = socket
                    events.add("bind")
                }
                assertEquals("bind", events.poll(3, TimeUnit.SECONDS))
                assertEquals("protect", events.poll(3, TimeUnit.SECONDS))
                listener.accept().use { provider ->
                    provider.getOutputStream().write(byteArrayOf(0, 0, 0, 1))
                    assertEquals("establish", events.poll(3, TimeUnit.SECONDS))
                    assertEquals("VPN_START", events.poll(3, TimeUnit.SECONDS))
                }
            }
        }
    }

    @Test fun protectionFailureStopsBeforeConnecting() {
        val failures = LinkedBlockingQueue<Fault>()
        var bound: Socket? = null
        Transfer({ false }, { null }, {}, { fault, _ -> failures.add(fault) }).use { receiver ->
            receiver.connect(InetSocketAddress("127.0.0.1", 1)) { bound = it }
            assertEquals(Fault.VPN_PROTECT, failures.poll(3, TimeUnit.SECONDS))
            val socket = requireNotNull(bound)
            assertTrue(socket.isClosed)
            assertFalse(socket.isConnected)
        }
    }

    @Test fun bindFailureIsDistinctFromProtectionFailure() {
        val failures = LinkedBlockingQueue<Fault>()
        Transfer({ false }, { null }, {}, { fault, _ -> failures.add(fault) }).use { receiver ->
            receiver.connect(InetSocketAddress("127.0.0.1", 1)) { throw IOException() }
            assertEquals(Fault.NETWORK_BIND, failures.poll(3, TimeUnit.SECONDS))
        }
    }

    @Test fun incompleteRelayIdNeverStartsVpn() {
        val events = LinkedBlockingQueue<String>()
        val loopback = InetAddress.getByName("127.0.0.1")
        Transfer({ true }, { events.add("unexpected VPN"); null }, {}, { fault, _ -> events.add(fault.name) })
            .use { receiver ->
                ServerSocket(0, 1, loopback).use { listener ->
                    listener.soTimeout = 3000
                    receiver.connect(InetSocketAddress(loopback, listener.localPort)) {}
                    listener.accept().use { it.getOutputStream().write(byteArrayOf(1, 2, 3)) }
                    assertEquals("RECEIVE_ID", events.poll(3, TimeUnit.SECONDS))
                }
            }
    }
}
