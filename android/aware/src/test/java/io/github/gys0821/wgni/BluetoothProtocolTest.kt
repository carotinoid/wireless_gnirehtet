package io.github.gys0821.wgni

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class BluetoothProtocolTest {
    private val code = "ABCDEFGHJKLMNPQR"
    private val message = "WG01 confidential test payload".toByteArray()

    @Test fun publicServiceIdsAreStableAndScoped() {
        val id = BluetoothProtocol.serviceId(Transport.CLASSIC, code, false)
        assertEquals("eaae59c8-2fb3-84ab-936f-83f13cff2482", id.toString())
        assertNotEquals(id, BluetoothProtocol.serviceId(Transport.CODED, code, false))
        assertNotEquals(id, BluetoothProtocol.serviceId(Transport.CLASSIC, code, true))
        assertNotEquals(id, BluetoothProtocol.serviceId(Transport.CLASSIC, code.reversed(), false))
    }

    // A controllable byte stream. Fragment every read, even the proof and tag.
    // Tests can substitute, reorder, concatenate and truncate records in flight.
    private class Channel(val tamper: Boolean = false) : OutputStream() {
        val sent = ByteArrayOutputStream()
        val pending = LinkedBlockingQueue<ByteArray>()
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(bytes: ByteArray, offset: Int, size: Int) {
            val chunk = bytes.copyOfRange(offset, offset + size)
            if (tamper && sent.size() == 37) chunk[0] = chunk[0].inc()
            sent.write(chunk)
            pending.add(chunk)
        }

        val input = object : InputStream() {
            private var part = byteArrayOf().inputStream()
            private fun current(): InputStream {
                if (part.available() == 0) {
                    val bytes = pending.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("Missing bytes")
                    part = bytes.inputStream()
                }
                return part
            }
            override fun read() = current().read()
            override fun read(b: ByteArray, off: Int, len: Int) = current().read(b, off, minOf(3, len))
        }
    }

    private inner class Session(
        transport: Transport = Transport.CLASSIC, fixed: Boolean = false,
        peerTransport: Transport = transport, peerFixed: Boolean = fixed,
        peerCode: String = code, peerHost: Boolean = false, tamper: Boolean = false
    ) {
        val toA = Channel(tamper)
        val toB = Channel()
        var closedB = false
        val rawA = PeerStream(Closeable {}, toA.input, toB)
        val rawB = PeerStream(Closeable { closedB = true }, toB.input, toA)
        val resultA: Result<PeerStream>
        val resultB: Result<PeerStream>
        val a get() = resultA.getOrThrow()
        val b get() = resultB.getOrThrow()

        init {
            val host = FutureTask {
                runCatching { BluetoothProtocol.authenticate(rawA, true, transport, code, fixed) }
            }
            thread(isDaemon = true) { host.run() }
            resultB = runCatching { BluetoothProtocol.authenticate(rawB, peerHost, peerTransport, peerCode, peerFixed) }
            resultA = host.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun mutualProofWorksOnBothBearersAndCannotBeReplayed() {
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) {
            for (fixed in listOf(false, true)) {
                val s = Session(transport, fixed)
                assertSame(s.rawA.socket, s.a.socket)
                assertSame(s.rawB.socket, s.b.socket)
                val recorded = s.toA.sent.toByteArray()
                val replay = PeerStream(Closeable {}, recorded.inputStream(), ByteArrayOutputStream())
                assertThrows(IOException::class.java) {
                    BluetoothProtocol.authenticate(replay, true, transport, code, fixed)
                }
                s.a.output.write(message)
                s.b.output.write(message)
                val first = s.toB.pending.single()
                assertFalse(first.contentEquals(s.toA.pending.single()))
                assertFalse(s.toA.sent.toString("ISO-8859-1").contains(code))
                assertFalse(s.toB.sent.toString("ISO-8859-1").contains(message.toString(Charsets.US_ASCII)))
                assertArrayEquals(message, ByteArray(message.size).also(s.a.input::readFully))
                assertArrayEquals(message, ByteArray(message.size).also(s.b.input::readFully))
                s.a.output.write(message)
                assertFalse(first.contentEquals(s.toB.pending.single()))
            }
        }
    }

    @Test fun wrongCodeModeRoleBearerAndModifiedProofAreRejected() {
        for (s in listOf(Session(peerCode = code.reversed()), Session(peerFixed = true),
            Session(peerHost = true), Session(peerTransport = Transport.CODED))) {
            assertTrue(s.resultA.exceptionOrNull() is IOException)
            assertTrue(s.resultB.exceptionOrNull() is IOException)
        }
        assertTrue(Session(tamper = true).resultA.exceptionOrNull() is IOException)
    }

    @Test fun boundedRecordsSpanLargeWritesAndPreserveTheByteStream() {
        val s = Session()
        val bytes = ByteArray(65537) { it.toByte() }
        s.a.output.write(bytes, 1, 65535)
        assertEquals(4, s.toB.pending.size)
        assertTrue(s.toB.pending.all { it.size <= 16384 + 18 })
        s.a.output.writeByte(3)
        val combined = s.toB.pending.fold(byteArrayOf()) { result, frame -> result + frame }
        s.toB.pending.clear()
        s.toB.pending.add(combined)
        val actual = ByteArray(bytes.size)
        s.b.input.readFully(actual, 1, 65535)
        assertArrayEquals(bytes, actual)
        assertEquals(3, s.b.input.readUnsignedByte())
    }

    @Test fun badLengthCiphertextTagAndTruncationFailClosedBeforeExposingBytes() {
        for (change in listOf<(ByteArray) -> ByteArray>(
            { byteArrayOf(0, 0) }, { byteArrayOf(0x40, 1) },
            { it.apply { this[1]-- } }, { it.apply { this[2]++ } },
            { it.apply { this[lastIndex]++ } }, { it.copyOf(it.size - 1) }
        )) {
            val s = Session()
            s.a.output.write(message)
            s.toB.pending.add(change(s.toB.pending.remove()))
            s.toB.pending.add(byteArrayOf()) // EOF for truncated records
            val actual = ByteArray(message.size)
            assertThrows(IOException::class.java) { s.b.input.read(actual) }
            assertArrayEquals(ByteArray(message.size), actual)
            assertTrue(s.closedB)
            assertThrows(IOException::class.java) { s.b.input.read() }
            assertThrows(IOException::class.java) { s.b.output.write(1) }
        }
    }

    @Test fun recordsCannotBeReplayedReorderedReflectedOrMovedBetweenSessions() {
        val s = Session()
        s.a.output.write(message)
        val first = s.toB.pending.single()
        s.b.input.readFully(ByteArray(message.size))
        s.toB.pending.add(first)
        assertThrows(IOException::class.java) { s.b.input.read() }
        s.toA.pending.add(first)
        assertThrows(IOException::class.java) { s.a.input.read() }

        val next = Session()
        next.toB.pending.add(first)
        assertThrows(IOException::class.java) { next.b.input.read() }
        val skipped = Session()
        skipped.a.output.write(message)
        skipped.a.output.write(message)
        skipped.toB.pending.remove()
        assertThrows(IOException::class.java) { skipped.b.input.read() }
    }
}
