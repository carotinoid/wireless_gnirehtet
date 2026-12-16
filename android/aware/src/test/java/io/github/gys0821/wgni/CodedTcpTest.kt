package io.github.gys0821.wgni

import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

// Independent reference, folding after every byte and building the
// TCP pseudo-header explicitly, including for odd payload sizes.
private fun checksum(bytes: ByteArray): Int {
    var sum = 0
    bytes.forEachIndexed { i, b ->
        val value = b.toInt() and 255
        sum += if (i % 2 == 0) value shl 8 else value
        if (sum > 65535) sum -= 65535
    }
    return sum xor 65535
}

private fun tcpChecksum(bytes: ByteArray): Int {
    val length = bytes.size - 20
    val input = ByteBuffer.allocate(12 + length)
        .put(bytes, 12, 8).put(0).put(6).putShort(length.toShort())
        .put(bytes, 20, length)
    return checksum(input.array())
}

private fun seal(bytes: ByteArray): ByteArray {
    val buffer = ByteBuffer.wrap(bytes)
    buffer.putShort(10, 0).putShort(36, 0)
    buffer.putShort(10, checksum(bytes.copyOf(20)).toShort())
    buffer.putShort(36, tcpChecksum(bytes).toShort())
    return bytes
}

internal fun relayTcpPacket(size: Int, flags: Int = 0x18, df: Boolean = true): ByteArray {
    val buffer = ByteBuffer.allocate(size)
        .put(0x45).put(0x2e).putShort(size.toShort()).putShort(0xfffe.toShort())
        .putShort((if (df) 0x4000 else 0).toShort()).put(51).put(6).putShort(0)
        .putInt(0xcb007105.toInt()).putInt(0x0a000002)
        .putShort(443).putShort(55100.toShort()).putInt(0xffffff00.toInt()).putInt(0x89675522.toInt())
        .put(0x50).put(flags.toByte()).putShort(0xffff.toShort()).putShort(0).putShort(0)
    for (i in 40 until size) buffer.put(((i * 29 + 101) xor (i ushr 4)).toByte())
    return seal(buffer.array())
}

class CodedTcpTest {
    @Test fun splitsRelayPacketsAtMtuPreservingBytesAndWrappingSequenceAndId() {
        for (size in listOf(1501, 2959, 2960, 2961, 16383, 16384, 65535)) {
            for (flags in listOf(0x10, 0x18)) {
                val input = relayTcpPacket(size, flags, df = flags == 0x18).copyOf(65535)
                input.fill(0x5a, size)
                val original = input.clone()
                var offset = 40
                var index = 0
                val count = CodedTcp.forward(input, size) { segment, n ->
                    val end = minOf(size, offset + 1460)
                    assertEquals(40 + end - offset, n)
                    val frame = segment.copyOf(n)
                    assertEquals(0, checksum(frame.copyOf(20)))
                    assertEquals(0, tcpChecksum(frame))
                    val expected = original.copyOf(n)
                    original.copyInto(expected, 40, offset, end)
                    ByteBuffer.wrap(expected)
                        .putShort(2, n.toShort())
                        .putShort(4, (0xfffe + index).toShort())
                        .putInt(24, (0xffffff00L + offset - 40).toInt())
                        .put(33, (if (end == size) flags else 0x10).toByte())
                    assertArrayEquals(seal(expected), frame)
                    offset = end
                    index++
                }
                assertEquals((size - 40 + 1459) / 1460, count)
                if (size == 16384) assertEquals(12, count)
                assertEquals(index, count)
                assertEquals(size, offset)
                assertArrayEquals(original, input)
            }
        }
    }

    private fun unchanged(input: ByteArray, size: Int = input.size) {
        val original = input.clone()
        var calls = 0
        val count = CodedTcp.forward(input, size) { sent, n ->
            assertSame(input, sent)
            assertEquals(size, n)
            calls++
        }
        assertEquals(1, calls)
        assertEquals(1, count)
        assertArrayEquals(original, input)
    }

    @Test fun smallAndTruncatedFramesPassThrough() {
        unchanged(ByteArray(0))
        for (size in listOf(40, 1499, 1500)) unchanged(relayTcpPacket(size).copyOf(16384), size)
        unchanged(relayTcpPacket(16384), 16383)
        unchanged(relayTcpPacket(16384).copyOf(16385))
    }

    @Test fun skipsUdpFragmentsOptionsReservedBitsAndUnsupportedFlags() {
        val udp = relayTcpPacket(2001)
        ByteBuffer.wrap(udp).put(9, 17).putShort(24, 1981).putShort(26, 0)
        unchanged(seal(udp))
        for ((at, value) in listOf(
            0 to 0x46, 0 to 0x65, 6 to 0x80, 6 to 0x20, 7 to 1,
            32 to 0x60, 32 to 0x51, 32 to 0x40, 39 to 1,
            33 to 0, 33 to 8, 33 to 0x12, 33 to 0x19, 33 to 0x14,
            33 to 0x30, 33 to 0x50, 33 to 0x90
        )) {
            unchanged(seal(relayTcpPacket(2001).apply { this[at] = value.toByte() }))
        }
    }

    @Test fun doesNotRepairCorruptHeadersPayloadOrPseudoHeader() {
        for (at in listOf(10, 36, 40, 2000)) {
            unchanged(relayTcpPacket(2001).apply { this[at] = (this[at].toInt() xor 1).toByte() })
        }
        val stale = relayTcpPacket(2001)
        val buffer = ByteBuffer.wrap(stale).put(15, 7).putShort(10, 0)
        buffer.putShort(10, checksum(stale.copyOf(20)).toShort())
        unchanged(stale)
    }

    @Test fun sendFailureStopsBeforeTheNextSegment() {
        val error = IOException("closed")
        var calls = 0
        val caught = assertThrows(IOException::class.java) {
            CodedTcp.forward(relayTcpPacket(16384), 16384) { _, _ ->
                calls++
                if (calls == 2) throw error
            }
        }
        assertSame(error, caught)
        assertEquals(2, calls)
    }
}
