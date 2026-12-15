package io.github.gys0821.wgni

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class BluetoothProtocolTest {
    private val code = "ABCDEFGHJKLMNPQR"

    @Test fun publicServiceIdsAreStableAndScoped() {
        val id = BluetoothProtocol.serviceId(Transport.CLASSIC, code, false)
        assertEquals("d1966c48-ca37-8d12-ba2b-b9490a252831", id.toString())
        assertNotEquals(id, BluetoothProtocol.serviceId(Transport.CODED, code, false))
        assertNotEquals(id, BluetoothProtocol.serviceId(Transport.CLASSIC, code, true))
        assertNotEquals(id, BluetoothProtocol.serviceId(Transport.CLASSIC, code.reversed(), false))
    }

    // Coalesce the start of the next protocol with each proof to catch read-ahead.
    private class Sender(input: PipedInputStream, val tamper: Boolean = false) : PipedOutputStream(input) {
        val sent = ByteArrayOutputStream()
        override fun write(bytes: ByteArray, offset: Int, size: Int) {
            val chunk = bytes.copyOfRange(offset, offset + size)
            val proof = sent.size() > 0
            if (proof && tamper) chunk[0] = chunk[0].inc()
            sent.write(chunk)
            val packet = if (proof) chunk + 0x57.toByte() else chunk
            super.write(packet, 0, packet.size)
        }
    }

    private fun exchange(
        transport: Transport = Transport.CLASSIC, fixed: Boolean = false,
        peerTransport: Transport = transport, peerFixed: Boolean = fixed,
        peerCode: String = code, peerHost: Boolean = false, tamper: Boolean = false
    ): ByteArray {
        val a = PipedInputStream()
        val b = PipedInputStream()
        val fromA = Sender(b)
        val fromB = Sender(a, tamper)
        val host = FutureTask {
            runCatching { BluetoothProtocol.authenticate(a, fromA, true, transport, code, fixed) }
        }
        thread(isDaemon = true) { host.run() }
        val resultB = runCatching { BluetoothProtocol.authenticate(b, fromB, peerHost, peerTransport, peerCode, peerFixed) }
        val resultA = host.get(3, TimeUnit.SECONDS)
        val match = !peerHost && peerTransport == transport && peerFixed == fixed && peerCode == code
        if (match && !tamper) {
            resultA.getOrThrow()
            assertEquals(0x57, a.read())
        } else assertTrue(resultA.exceptionOrNull() is IOException)
        if (match) {
            resultB.getOrThrow()
            assertEquals(0x57, b.read())
        } else assertTrue(resultB.exceptionOrNull() is IOException)
        return fromB.sent.toByteArray()
    }

    @Test(timeout = 5000) fun mutualProofWorksOnBothBearersAndCannotBeReplayed() {
        for (transport in listOf(Transport.CLASSIC, Transport.CODED)) {
            for (fixed in listOf(false, true)) {
                val recorded = exchange(transport, fixed)
                assertThrows(IOException::class.java) {
                    BluetoothProtocol.authenticate(recorded.inputStream(), ByteArrayOutputStream(),
                        true, transport, code, fixed)
                }
            }
        }
    }

    @Test(timeout = 5000) fun wrongCodeModeRoleBearerAndModifiedProofAreRejected() {
        exchange(peerCode = code.reversed())
        exchange(peerFixed = true)
        exchange(peerHost = true)
        exchange(peerTransport = Transport.CODED)
        exchange(tamper = true)
    }
}
