package io.github.carotinoid.wgni

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

// IPv4 UDP/53 with a foo.net question. Some queue tests pad the answer to
// exercise the exact size limit. The scheduler never parses the DNS payload.
internal fun codedDnsPacket(reply: Boolean, id: Int = 0x1234, size: Int = if (reply) 69 else 53): ByteArray {
    val client = 0x0a000002
    val server = 0x08080808
    val port = 51234.toShort()
    val ip = ByteBuffer.allocate(size)
        .put(0x45).put(0).putShort(size.toShort()).putShort(1111).putShort(0x4000)
        .put(64).put(17).putShort(0)
    if (reply) ip.putInt(server).putInt(client).putShort(53).putShort(port)
    else ip.putInt(client).putInt(server).putShort(port).putShort(53)
    ip.putShort((size - 20).toShort()).putShort(0).putShort(id.toShort())
        .putShort(if (reply) 0x8180.toShort() else 0x0100)
        .putShort(1).putShort(if (reply) 1 else 0).putInt(0)
        .put(3).put("foo".toByteArray()).put(3).put("net".toByteArray()).put(0).putShort(1).putShort(1)
    if (reply) ip.putShort(0xc00c.toShort()).putShort(1).putShort(1).putInt(60).putShort(4).putInt(0xc0000201.toInt())
    var sum = (0 until 20 step 2).sumOf { ip.getShort(it).toInt() and 65535 }
    while (sum > 65535) sum = (sum and 65535) + (sum ushr 16)
    return ip.putShort(10, sum.inv().toShort()).array()
}

class CodedDnsQueriesTest {
    private var now = 0L
    private val queries = CodedDnsQueries { now }
    private fun observe(packet: ByteArray) = queries.observe(packet, packet.size)
    private fun consume(packet: ByteArray) = queries.consume(packet, packet.size)

    @Test fun onlyOneResponseMatchesTheReversedTupleAndIdDespiteBufferReuse() {
        val query = codedDnsPacket(false)
        val buf = query.copyOf(65535)
        val reply = codedDnsPacket(true)
        assertFalse(consume(reply))
        queries.observe(buf, query.size)
        buf.fill(0)
        for (i in (12..23) + (28..29)) {
            assertFalse(consume(reply.clone().apply { this[i] = (this[i] + 1).toByte() }))
        }
        reply.copyInto(buf)
        assertTrue(queries.consume(buf, reply.size))
        assertFalse(consume(reply))
    }

    @Test fun invalidLengthsFragmentsAndWrongDirectionsDoNotCreateOrConsumeMatches() {
        val query = codedDnsPacket(false)
        val reply = codedDnsPacket(true)
        fun malformed(packet: ByteArray) = listOf(0, 3, 6, 7, 9, 25, 30).map { at ->
            val mask = if (at == 30) 128 else 1
            packet.clone().apply { this[at] = (this[at].toInt() xor mask).toByte() }
        }
        malformed(query).forEach(::observe)
        assertFalse(consume(reply))
        observe(query)
        for (bad in malformed(reply)) assertFalse(consume(bad))
        assertTrue(consume(reply))
    }

    @Test fun capacityAndExpiryRespectRetransmissionsAndAttemptLifetime() {
        repeat(128) { observe(codedDnsPacket(false, it)) }
        now = 10_000
        observe(codedDnsPacket(false, 0))
        observe(codedDnsPacket(false, 128))
        assertFalse(consume(codedDnsPacket(true, 1)))
        assertTrue(consume(codedDnsPacket(true, 2)))
        now = 30_000
        assertFalse(consume(codedDnsPacket(true, 3)))
        assertTrue(consume(codedDnsPacket(true, 0)))
        queries.clear()
        assertFalse(consume(codedDnsPacket(true, 128)))
    }

    @Test fun priorityWindowCovers512DnsBytesAndLargerRepliesConsumeTheMatch() {
        val query = codedDnsPacket(false, size = 540)
        assertTrue(CodedDnsQueries.isQuery(query, 540))
        assertFalse(CodedDnsQueries.isQuery(query, 539))
        assertFalse(CodedDnsQueries.isQuery(codedDnsPacket(false, size = 541), 541))
        assertFalse(CodedDnsQueries.isQuery(codedDnsPacket(true, size = 540), 540))
        for (byte in listOf(0, 6, 9, 22, 23, 25, 30)) {
            val bad = query.clone().apply { this[byte] = (this[byte].toInt() xor 128).toByte() }
            assertFalse(CodedDnsQueries.isQuery(bad, bad.size))
        }
        observe(query)
        assertTrue(consume(codedDnsPacket(true, size = 540)))
        observe(query)
        assertFalse(consume(codedDnsPacket(true, size = 541)))
        assertFalse(consume(codedDnsPacket(true)))
    }
}
