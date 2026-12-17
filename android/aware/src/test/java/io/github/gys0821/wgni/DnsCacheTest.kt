package io.github.gys0821.wgni

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class DnsCacheTest {
    private val primary = InetAddress.getByName("1.1.1.1")
    private val secondary = InetAddress.getByName("1.0.0.1")
    private val other = InetAddress.getByName("8.8.8.8")
    private val client = InetAddress.getByName("10.0.0.2")
    private var now = 1_000L

    private fun newCache() = DnsCache(listOf(primary, secondary)) { now }

    private fun encodeName(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (label in name.split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
        return out.toByteArray()
    }

    private fun udpIpv4(src: InetAddress, dst: InetAddress, srcPort: Int, dstPort: Int, payload: ByteArray): ByteArray {
        val total = 28 + payload.size
        val udpLen = 8 + payload.size
        val out = ByteArray(total)
        val buf = ByteBuffer.wrap(out)
        buf.put(0x45).put(0).putShort(total.toShort()).putShort(1).putShort(0).put(64).put(17).putShort(0)
        buf.put(src.address).put(dst.address)
        buf.putShort(srcPort.toShort()).putShort(dstPort.toShort()).putShort(udpLen.toShort()).putShort(0)
        buf.put(payload)
        buf.putShort(10, ipChecksum(out, 0, 20).toShort())
        val udpSum = udpChecksum(out)
        buf.putShort(26, (if (udpSum == 0) 0xffff else udpSum).toShort())
        return out
    }

    private fun query(
        name: String,
        qtype: Int = 1,
        txId: Int = 0x1234,
        clientPort: Int = 51000,
        server: InetAddress = primary,
        edns: Boolean = false,
        cd: Boolean = false
    ): ByteArray {
        val dns = ByteArrayOutputStream()
        val flags = 0x0100 or if (cd) 0x0010 else 0
        dns.write(byteArrayOf(
            (txId ushr 8).toByte(), txId.toByte(),
            (flags ushr 8).toByte(), flags.toByte(),
            0, 1, 0, 0, 0, 0, 0, if (edns) 1 else 0
        ))
        dns.write(encodeName(name))
        dns.write(byteArrayOf((qtype ushr 8).toByte(), qtype.toByte(), 0, 1))
        if (edns) {
            // Minimal OPT RR (root name 0, type 41, class 1232, ttl 0, rdlen 0)
            dns.write(byteArrayOf(0, 0, 41, 0x04, 0xd0.toByte(), 0, 0, 0, 0, 0, 0))
        }
        return udpIpv4(client, server, clientPort, 53, dns.toByteArray())
    }

    private fun reply(
        name: String,
        qtype: Int = 1,
        txId: Int = 0x1234,
        clientPort: Int = 51000,
        server: InetAddress = primary,
        rcode: Int = 0,
        ttl: Int = 120,
        tc: Boolean = false,
        cd: Boolean = false,
        extraPad: Int = 0
    ): ByteArray {
        val dns = ByteArrayOutputStream()
        val flags = 0x8180 or (if (tc) 0x0200 else 0) or (if (cd) 0x0010 else 0) or (rcode and 0x0f)
        val anCount = if (rcode == 0) 1 else 0
        dns.write(byteArrayOf(
            (txId ushr 8).toByte(), txId.toByte(),
            (flags ushr 8).toByte(), flags.toByte(),
            0, 1, 0, anCount.toByte(), 0, 0, 0, 0
        ))
        dns.write(encodeName(name))
        dns.write(byteArrayOf((qtype ushr 8).toByte(), qtype.toByte(), 0, 1))
        if (anCount == 1) {
            // Pointer to question name at offset 12 (0xc00c)
            val rdLen = 4 + extraPad
            dns.write(byteArrayOf(
                0xc0.toByte(), 0x0c,
                (qtype ushr 8).toByte(), qtype.toByte(),
                0, 1,
                (ttl ushr 24).toByte(), (ttl ushr 16).toByte(), (ttl ushr 8).toByte(), ttl.toByte(),
                (rdLen ushr 8).toByte(), rdLen.toByte(),
                93, 184.toByte(), 216.toByte(), 34
            ))
            if (extraPad > 0) dns.write(ByteArray(extraPad) { 0x42 })
        }
        return udpIpv4(server, client, 53, clientPort, dns.toByteArray())
    }

    private fun ipChecksum(b: ByteArray, start: Int, end: Int): Int {
        var sum = 0
        var i = start
        while (i + 1 < end) {
            sum += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
            i += 2
        }
        if (i < end) sum += (b[i].toInt() and 0xff) shl 8
        while (sum > 0xffff) sum = (sum and 0xffff) + (sum ushr 16)
        return sum xor 0xffff
    }

    private fun udpChecksum(packet: ByteArray): Int {
        val udpLen = packet.size - 20
        val pseudo = ByteBuffer.allocate(12 + udpLen)
            .put(packet, 12, 8).put(0).put(17).putShort(udpLen.toShort())
            .put(packet, 20, udpLen)
            .array()
        return ipChecksum(pseudo, 0, pseudo.size)
    }

    private fun word(b: ByteArray, at: Int) = ((b[at].toInt() and 0xff) shl 8) or (b[at + 1].toInt() and 0xff)

    @Test fun cachesValidReplyWithCaseInsensitiveKeyClampedTtlAndValidChecksums() {
        val cache = newCache()
        val q1 = query("Example.COM", txId = 0x1111, clientPort = 50001)
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q1, q1.size))

        val r1 = reply("Example.COM", txId = 0x1111, clientPort = 50001, ttl = 10)
        assertTrue(cache.onReply(r1, r1.size).isEmpty())

        // Case-insensitive match from another client port and secondary resolver
        val q2 = query("example.com", txId = 0x2222, clientPort = 50002, server = secondary)
        val hit = cache.onQuery(q2, q2.size) as DnsCache.QueryAction.Cached
        assertEquals(1L, cache.hits)
        val out = hit.packet
        assertEquals(0, ipChecksum(out, 0, 20))
        assertEquals(0, udpChecksum(out))
        assertArrayEquals(secondary.address, out.copyOfRange(12, 16))
        assertArrayEquals(client.address, out.copyOfRange(16, 20))
        assertEquals(53, word(out, 20))
        assertEquals(50002, word(out, 22))
        assertEquals(0x2222, word(out, 28))

        // Low TTL (10s) was clamped to 60s minimum.
        now += 59_000
        assertTrue(cache.onQuery(q2, q2.size) is DnsCache.QueryAction.Cached)
        now += 1_000
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q2, q2.size))
    }

    @Test fun coalescesInFlightDuplicatesAcrossResolversAndFansOutReplies() {
        val cache = newCache()
        val q1 = query("api.example.org", txId = 0x0001, clientPort = 52001, server = primary)
        val q2 = query("API.EXAMPLE.ORG", txId = 0x0002, clientPort = 52002, server = secondary)
        val q2Dup = query("api.example.org", txId = 0x0002, clientPort = 52002, server = secondary)

        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q1, q1.size))
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q2, q2.size))
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q2Dup, q2Dup.size))
        assertEquals(2L, cache.coalesced)

        val r1 = reply("api.example.org", txId = 0x0001, clientPort = 52001, server = primary, ttl = 600)
        val extras = cache.onReply(r1, r1.size)
        // Deduplicated: only 1 extra reply for q2 (not q1, and not twice for q2Dup).
        assertEquals(1, extras.size)
        val synth = extras.single()
        assertEquals(0, ipChecksum(synth, 0, 20))
        assertEquals(0, udpChecksum(synth))
        assertArrayEquals(secondary.address, synth.copyOfRange(12, 16))
        assertEquals(52002, word(synth, 22))
        assertEquals(0x0002, word(synth, 28))

        // High TTL (600s) clamped to 300s max.
        now += 299_000
        assertTrue(cache.onQuery(q2, q2.size) is DnsCache.QueryAction.Cached)
        now += 1_000
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q2, q2.size))
    }

    @Test fun allowsReforwardAfterSilenceAndNotifiesOriginalLeaderWhenRetryAnswers() {
        val cache = newCache()
        val q1 = query("slow.example.net", txId = 0x0010, clientPort = 53001, server = primary)
        val q2 = query("slow.example.net", txId = 0x0020, clientPort = 53002, server = secondary)

        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q1, q1.size))
        now += 7_000
        assertSame(DnsCache.QueryAction.Coalesced, cache.onQuery(q2, q2.size))
        now += 1_000 // 8s elapsed since leader -> allow one re-forward
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q2, q2.size))

        // Reply arrives for q2; q1 (original leader) receives synthesized fan-out reply.
        val r2 = reply("slow.example.net", txId = 0x0020, clientPort = 53002, server = secondary)
        val extras = cache.onReply(r2, r2.size)
        assertEquals(1, extras.size)
        assertArrayEquals(primary.address, extras.single().copyOfRange(12, 16))
        assertEquals(53001, word(extras.single(), 22))
        assertEquals(0x0010, word(extras.single(), 28))
    }

    @Test fun cachesNxdomainBrieflyAndNeverCachesServerErrorsOrTruncatedReplies() {
        val cache = newCache()
        val qNx = query("missing.example.test", txId = 1)
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(qNx, qNx.size))
        val rNx = reply("missing.example.test", txId = 1, rcode = 3)
        cache.onReply(rNx, rNx.size)
        assertTrue(cache.onQuery(qNx, qNx.size) is DnsCache.QueryAction.Cached)
        now += 30_000
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(qNx, qNx.size))

        for ((name, bad) in listOf(
            "servfail.example.test" to reply("servfail.example.test", txId = 2, rcode = 2),
            "refused.example.test" to reply("refused.example.test", txId = 2, rcode = 5),
            "trunc.example.test" to reply("trunc.example.test", txId = 2, rcode = 0, tc = true)
        )) {
            val q = query(name, txId = 2)
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
            cache.onReply(bad, bad.size)
            assertSame(DnsCache.QueryAction.Forward, cache.onQuery(q, q.size))
        }
    }

    @Test fun respectsEdnsPayloadSizeAndIgnoresOtherServersAndClosedCache() {
        val cache = newCache()
        val bigQueryEdns = query("big.example.com", txId = 7, edns = true)
        val bigQueryPlain = query("big.example.com", txId = 8, edns = false)
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(bigQueryEdns, bigQueryEdns.size))
        val bigReply = reply("big.example.com", txId = 7, extraPad = 600)
        cache.onReply(bigReply, bigReply.size)

        assertTrue(cache.onQuery(bigQueryEdns, bigQueryEdns.size) is DnsCache.QueryAction.Cached)
        // Non-EDNS client must not receive >512B DNS payload from cache.
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(bigQueryPlain, bigQueryPlain.size))

        val otherServer = query("example.com", server = other)
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(otherServer, otherServer.size))

        cache.close()
        assertSame(DnsCache.QueryAction.Forward, cache.onQuery(bigQueryEdns, bigQueryEdns.size))
        assertTrue(cache.onReply(bigReply, bigReply.size).isEmpty())
    }
}
