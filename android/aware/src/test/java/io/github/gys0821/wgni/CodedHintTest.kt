package io.github.gys0821.wgni

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class CodedHintTest {
    private val code = "ABCDEFGHJKLMNPQR"
    private val packet = ByteArray(32).apply {
        this[0] = 0x45
        this[3] = size.toByte()
        byteArrayOf(8, 2, 8, 8).copyInto(this, 28)
    }

    private fun <T> worker(action: () -> T) = FutureTask<T> { action() }.also { task ->
        thread(isDaemon = true) { task.run() }
    }

    private fun sockets(test: (PeerStream, PeerStream) -> Unit) {
        val address = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, address).use { listener ->
            Socket(address, listener.localPort).use { b ->
                listener.accept().use { a ->
                    a.soTimeout = 3000
                    b.soTimeout = 3000
                    test(PeerStream(a), PeerStream(b))
                }
            }
        }
    }

    @Test fun codedPeersExchangeHintsOnlyFromBAndKeepPacketsIntactInBothDirections() = sockets { a, b ->
        val accept = worker { BluetoothProtocol.authenticate(a, true, Transport.CODED, code, true) }
        val receiver = BluetoothProtocol.authenticate(b, false, Transport.CODED, code, true)
        val provider = accept.get(3, SECONDS)
        assertTrue(provider.codedHints)
        assertTrue(receiver.codedHints)
        val hints = LinkedBlockingQueue<Int>()
        PeerWire(provider, {}, { throw it }, host = true, onCoding = { hints.add(it) }).use { host ->
            PeerWire(receiver, {}, { throw it }, onCoding = { fail("Unexpected hint from A") }).use { guest ->
                assertFalse(guest.requestCoding(2))
                host.start()
                guest.start()
                assertFalse(host.requestCoding(2))
                assertFalse(guest.requestCoding(4))
                val buf = ByteArray(packet.size)
                val read = worker { host.read(buf) }
                for (coding in listOf(2, 8, 2)) {
                    assertTrue(guest.requestCoding(coding))
                    assertEquals(coding, hints.poll(3, SECONDS))
                }
                assertEquals(packet.size, guest.write(packet, packet.size))
                assertEquals(packet.size, read.get(3, SECONDS))
                assertArrayEquals(packet, buf)
                assertEquals(packet.size, host.write(packet, packet.size))
                buf.fill(0)
                assertEquals(packet.size, guest.read(buf))
                assertArrayEquals(packet, buf)
                assertTrue(hints.isEmpty())
                provider.output.write(byteArrayOf(8, 2) + packet)
                assertThrows(IOException::class.java) { guest.read(buf) }
                guest.close()
                assertFalse(guest.requestCoding(8))
            }
        }
    }

    // Reproduce the original WGB2 exchange independently. The legacy endpoint
    // treats the new prefix as random bytes in an unchanged 37-byte greeting.
    private fun legacy(method: Transport, host: Boolean, alterPrefix: Boolean = false) = sockets { a, b ->
        val result = worker { runCatching { BluetoothProtocol.authenticate(a, host, method, code, false) } }
        val remote = ByteArray(37).also(b.input::readFully)
        val prefix = "WGCOD1".toByteArray()
        if (method == Transport.CODED) assertArrayEquals(prefix, remote.copyOfRange(5, 5 + prefix.size))
        val local = (if (host) "WGB2B" else "WGB2A").toByteArray() + ByteArray(32)
        // Even matching bytes in a Classic challenge must not enable the control.
        if (method == Transport.CLASSIC || alterPrefix) prefix.copyInto(local, 5)
        b.output.write(local)
        fun proof(first: ByteArray, second: ByteArray) = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(code.toByteArray(), algorithm))
            doFinal("WGB2/${method.name}/once/proof/".toByteArray() + first + second)
        }
        assertArrayEquals(proof(remote, local), ByteArray(32).also(b.input::readFully))
        if (alterPrefix) local[5]++
        b.output.write(proof(local, remote))
        val authenticated = result.get(3, SECONDS)
        if (alterPrefix) assertTrue(authenticated.exceptionOrNull() is IOException)
        else {
            val peer = authenticated.getOrThrow()
            assertFalse(peer.codedHints)
            PeerWire(peer, {}, { throw it }, host = host, onCoding = { fail() }).use { wire ->
                wire.start()
                assertFalse(wire.requestCoding(8))
            }
        }
    }

    @Test fun bothRolesRemainCompatibleWithLegacyAndAuthenticateThePrefix() {
        for (host in listOf(true, false)) {
            legacy(Transport.CODED, host)
            legacy(Transport.CLASSIC, host)
            legacy(Transport.CODED, host, alterPrefix = true)
        }
    }

    @Test fun unnegotiatedMalformedAndUnconsumedHintsFailClosed() {
        fun reject(bytes: ByteArray, negotiated: Boolean = true, callback: ((Int) -> Unit)? = { fail() }) {
            val peer = PeerStream(Closeable {}, bytes.inputStream(), ByteArrayOutputStream(), negotiated)
            PeerWire(peer, {}, { throw it }, host = true, onCoding = callback).use {
                it.start()
                assertThrows(IOException::class.java) { it.read(ByteArray(40)) }
            }
        }
        reject(byteArrayOf(8, 2) + packet, negotiated = false)
        reject(byteArrayOf(8, 8) + packet, callback = null)
        reject(byteArrayOf(8))
        for (invalid in listOf<Byte>(0, 1, 3, 4, -1)) reject(byteArrayOf(8, invalid) + packet)
    }

    @Test fun repeatedHintsAreLimitedButTheLatestChangeIsAlwaysDelivered() {
        val bytes = byteArrayOf(8, 2, 8, 2, 8, 8, 8, 8, 8, 2) + packet + byteArrayOf(8, 2) + packet
        val peer = PeerStream(Closeable {}, bytes.inputStream(), ByteArrayOutputStream(), true)
        val hints = mutableListOf<Int>()
        var now = 0L
        PeerWire(peer, {}, { throw it }, clock = { now }, host = true, onCoding = { hints.add(it) }).use {
            it.start()
            assertEquals(packet.size, it.read(ByteArray(40)))
            assertEquals(listOf(2, 8, 2), hints)
            now += 1000
            assertEquals(packet.size, it.read(ByteArray(40)))
            assertEquals(listOf(2, 8, 2, 2), hints)
        }
    }

    @Test fun busyWriterCoalescesHintsAndPreservesChangesDuringTheWrite() {
        val busy = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sending = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val written = LinkedBlockingQueue<ByteArray>()
        val output = object : OutputStream() {
            override fun write(b: Int) = error("Split frame")
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                if (len == packet.size) {
                    busy.countDown()
                    check(release.await(3, SECONDS))
                } else if (sending.count > 0) {
                    sending.countDown()
                    check(finish.await(3, SECONDS))
                }
                written.add(bytes.copyOfRange(off, off + len))
            }
        }
        val peer = PeerStream(Closeable {}, byteArrayOf().inputStream(), output, true)
        PeerWire(peer, {}, { throw it }, clock = { 0L }, offers = setOf(Transport.CLASSIC)).use { wire ->
            wire.start()
            val write = worker { wire.write(packet, packet.size) }
            assertTrue(busy.await(3, SECONDS))
            repeat(20) {
                assertTrue(wire.requestCoding(2))
                assertTrue(wire.requestCoding(8))
            }
            release.countDown()
            assertEquals(packet.size, write.get(3, SECONDS))
            assertTrue(sending.await(3, SECONDS))
            repeat(20) { assertTrue(wire.requestCoding(2)) }
            assertTrue(wire.requestSwitch(Transport.CLASSIC))
            finish.countDown()
            assertArrayEquals(packet, written.poll(3, SECONDS))
            assertArrayEquals(byteArrayOf(8, 8), written.poll(3, SECONDS))
            assertArrayEquals(byteArrayOf(8, 2), written.poll(3, SECONDS))
            assertArrayEquals(byteArrayOf(4, 2), written.poll(3, SECONDS))
        }
    }
}
