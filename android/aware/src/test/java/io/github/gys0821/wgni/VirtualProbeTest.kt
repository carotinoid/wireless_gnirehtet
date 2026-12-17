package io.github.gys0821.wgni

import android.os.ParcelFileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VirtualProbeTest {
    private val nonce = ByteArray(16) { it.toByte() }
    private val port = 54321
    private val local = 0xc0000201.toInt()
    private val peer = 0xc0000202.toInt()

    // Known IPv4 and UDP checksums for this flow and payload.
    private fun frame(checksum: Int = 0xf48c) = ByteBuffer.allocate(44)
        .put(0x45).put(0).putShort(44).putShort(0x4567).putShort(0x4000)
        .put(64).put(17).putShort(0x7156).putInt(local).putInt(peer)
        .putShort(port.toShort()).putShort(31419).putShort(24).putShort(checksum.toShort())
        .put(nonce).array()

    @Test fun swapsOnlyTheProbeEndpointsAndCompletesOffloadedOrOmittedChecksums() {
        val expected = ByteBuffer.wrap(frame()).putInt(12, peer).putInt(16, local)
            .putShort(20, 31419).putShort(22, port.toShort()).array()
        for (checksum in listOf(0xf48c, 0x842d, 0)) {
            val buffer = frame(checksum).copyOf(45)
            val original = buffer.clone()
            val response = requireNotNull(VirtualProbe.reply(buffer, 44, port, nonce))
            assertArrayEquals(expected, response)
            assertArrayEquals(original, buffer)
            assertNull(VirtualProbe.reply(response, 44, port, nonce))
        }
    }

    @Test fun encodesAComputedZeroChecksumAsAllOnes() {
        val challenge = ByteBuffer.allocate(16).putShort(0x2ccd).array()
        val request = frame(0).also { challenge.copyInto(it, 28) }
        val response = requireNotNull(VirtualProbe.reply(request, 44, port, challenge))
        assertEquals(0xffff, ByteBuffer.wrap(response).getShort(26).toInt() and 0xffff)
    }

    @Test fun ignoresOtherApplicationsReplaysTruncationsAndCorruption() {
        val request = frame()
        assertNull(VirtualProbe.reply(request, 44, port - 1, nonce))
        assertNull(VirtualProbe.reply(request, 44, port, nonce.reversedArray()))
        assertNull(VirtualProbe.reply(request, 44, port, nonce.copyOf(15)))
        for (size in -1..43) assertNull(VirtualProbe.reply(request, size, port, nonce))
        assertNull(VirtualProbe.reply(request.copyOf(43), 44, port, nonce))
        assertNull(VirtualProbe.reply(request.copyOf(45), 45, port, nonce))
        for (at in listOf(10, 26, 43)) {
            val bad = request.clone().also { it[at] = 1 }
            assertNull(VirtualProbe.reply(bad, 44, port, nonce))
        }
    }

    @Test fun rejectsWrongFlowOptionsAndFragmentsEvenWithValidIpChecksum() {
        for ((offset, value) in listOf(
            0 to 0x65, 0 to 0x46, 3 to 43, 6 to 0x80, 6 to 0x20, 7 to 1, 8 to 0, 9 to 6,
            15 to 3, 19 to 3, 21 to 0, 23 to 0, 25 to 23, 28 to 1
        )) {
            val packet = ByteBuffer.wrap(frame(0)).put(offset, value.toByte()).putShort(10, 0)
            var sum = 0
            for (i in 0 until 20 step 2) {
                sum += packet.getShort(i).toInt() and 0xffff
                if (sum > 65535) sum -= 65535
            }
            packet.putShort(10, sum.inv().toShort())
            assertNull("Offset $offset", VirtualProbe.reply(packet.array(), 44, port, nonce))
        }
    }

    @Test fun bindsBeforeProtectionAndDefersDescriptorCloseUntilWorkerExits() {
        val network = ShadowNetwork.newInstance(78)
        val (tun, other) = ParcelFileDescriptor.createPipe()
        other.close()
        val descriptor = tun.fileDescriptor
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val probe = VirtualProbe(network, tun) { socket ->
            assertTrue(shadowOf(network).isSocketBound(socket))
            assertFalse(socket.isConnected)
            entered.countDown()
            release.await(3, SECONDS)
            false // Never send any traffic on the host.
        }
        val worker = CompletableFuture.runAsync {
            assertThrows(IOException::class.java) { probe.check() }
        }
        try {
            assertTrue(entered.await(3, SECONDS))
            assertThrows(IOException::class.java) { probe.check() }
            probe.close()
            assertTrue(descriptor.valid())
        } finally {
            release.countDown()
            worker.get(3, SECONDS)
            probe.close()
        }
        assertFalse(descriptor.valid())
        assertThrows(IOException::class.java) { probe.check() }
    }
}
