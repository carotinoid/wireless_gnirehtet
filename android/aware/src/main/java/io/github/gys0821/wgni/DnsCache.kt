package io.github.gys0821.wgni

import android.os.SystemClock
import java.io.Closeable
import java.net.InetAddress

// Lightweight B-side IPv4 UDP/53 DNS cache and in-flight duplicate query coalescer.
// Only ordinary recursive queries and option-free EDNS0 are eligible. Keep
// questions and responses in memory for the lifetime of this LE Coded link.
internal class DnsCache(
    servers: List<InetAddress>,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() }
) : Closeable {
    internal sealed class QueryAction {
        object Forward : QueryAction()
        object Coalesced : QueryAction()
        class Cached(val packet: ByteArray) : QueryAction()
    }

    private data class DnsKey(val serverIp: Int, val question: String, val cd: Boolean)

    private data class Waiter(val clientIp: Int, val clientPort: Int, val serverIp: Int, val txId: Int)

    private class CacheEntry(
        val payload: ByteArray, val ednsLimit: Int, val expiresAt: Long, val ttlOffsets: List<Int>
    )

    private class InFlight(val createdAt: Long, val ednsLimit: Int, first: Waiter) {
        var lastForwardedAt = createdAt
        val waiters = linkedSetOf(first)
        val forwarded = mutableSetOf(first)
    }

    private val addresses = servers.mapNotNull { addr ->
        addr.address.takeIf { it.size == 4 }?.let(::packIp)
    }.toHashSet()

    // Bounded LRU cache (access-order LinkedHashMap).
    private val cache = object : LinkedHashMap<DnsKey, CacheEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DnsKey, CacheEntry>?): Boolean =
            size > MAX_ENTRIES
    }

    private val inFlight = LinkedHashMap<DnsKey, InFlight>()
    private var nextIpId = 1
    private var closed = false

    @Volatile var hits = 0L
        private set
    @Volatile var coalesced = 0L
        private set

    fun onQuery(packet: ByteArray, size: Int): QueryAction {
        if (addresses.isEmpty() || !isDnsUdp(packet, size, reply = false)) return QueryAction.Forward
        val dstIp = packIp(packet, 16)
        if (dstIp !in addresses) return QueryAction.Forward

        val flags = word(packet, 30)
        // RD, optionally CD. Forward requests with other flags or EDNS options unchanged.
        if (flags != 0x0100 && flags != 0x0110) return QueryAction.Forward
        if (word(packet, 32) != 1 || word(packet, 34) != 0 || word(packet, 36) != 0) return QueryAction.Forward
        val end = questionEnd(packet, size) ?: return QueryAction.Forward
        val ednsLimit = when (word(packet, 38)) {
            0 -> if (end == size) 0 else return QueryAction.Forward
            1 -> basicEdnsLimit(packet, end, size) ?: return QueryAction.Forward
            else -> return QueryAction.Forward
        }
        val key = keyFor(dstIp, packet, end, flags)
        val waiter = Waiter(
            clientIp = packIp(packet, 12),
            clientPort = word(packet, 20),
            serverIp = dstIp,
            txId = word(packet, 28)
        )

        return synchronized(this) {
            if (closed) return@synchronized QueryAction.Forward
            val now = clock()

            val cached = cache[key]
            if (cached != null) {
                if (now >= cached.expiresAt) {
                    cache.remove(key)
                } else if (cached.ednsLimit == ednsLimit) {
                    hits++
                    val remaining = ((cached.expiresAt - now) / 1_000L).toInt()
                    return@synchronized QueryAction.Cached(
                        synthesize(waiter, cached.payload, cached.ttlOffsets, remaining)
                    )
                }
            }

            pruneInFlight(now)
            val existing = inFlight[key]
            if (existing != null) {
                if (existing.ednsLimit != ednsLimit) return@synchronized QueryAction.Forward
                if (existing.waiters.size >= MAX_WAITERS && waiter !in existing.waiters) {
                    return@synchronized QueryAction.Forward
                }
                existing.waiters.add(waiter)
                // Allow a retry through if the previous upstream query has been silent too long.
                if (now - existing.lastForwardedAt >= REFORWARD_MS) {
                    existing.lastForwardedAt = now
                    existing.forwarded.add(waiter)
                    return@synchronized QueryAction.Forward
                }
                coalesced++
                return@synchronized QueryAction.Coalesced
            }

            if (inFlight.size < MAX_IN_FLIGHT) {
                inFlight[key] = InFlight(now, ednsLimit, waiter)
            }
            QueryAction.Forward
        }
    }

    fun onReply(packet: ByteArray, size: Int): List<ByteArray> {
        if (addresses.isEmpty() || !isDnsUdp(packet, size, reply = true)) return emptyList()
        val srcIp = packIp(packet, 12)
        if (srcIp !in addresses) return emptyList()

        val flags = word(packet, 30)
        // Standard response: QR=1, OPCODE=0; single question.
        if ((flags and 0xf800) != 0x8000) return emptyList()
        if (word(packet, 32) != 1) return emptyList()

        val end = questionEnd(packet, size) ?: return emptyList()
        val key = keyFor(srcIp, packet, end, flags)
        val incoming = Waiter(
            clientIp = packIp(packet, 16),
            clientPort = word(packet, 22),
            serverIp = srcIp,
            txId = word(packet, 28)
        )
        return synchronized(this) {
            if (closed) return@synchronized emptyList()
            val flight = inFlight[key] ?: return@synchronized emptyList()
            if (incoming !in flight.forwarded) return@synchronized emptyList()
            inFlight.remove(key)
            val now = clock()
            if (now - flight.createdAt >= IN_FLIGHT_EXPIRE_MS) return@synchronized emptyList()
            if (size - 28 > maxOf(CLASSIC_DNS_MAX, flight.ednsLimit)) return@synchronized emptyList()
            val dnsPayload = packet.copyOfRange(28, size)
            // TC or nonzero RCODE: deliver to waiters, never reuse for later queries.
            if ((flags and 0x020f) == 0 && size <= MAX_CACHED_PACKET) {
                cacheEntry(packet, end, size, dnsPayload, flight.ednsLimit, now)?.let { cache[key] = it }
            }
            val extras = ArrayList<ByteArray>(flight.waiters.size)
            for (waiter in flight.waiters) {
                if (waiter != incoming) {
                    extras.add(synthesize(waiter, dnsPayload))
                }
            }
            extras
        }
    }

    private fun pruneInFlight(now: Long) {
        if (inFlight.isEmpty()) return
        val it = inFlight.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value.createdAt >= IN_FLIGHT_EXPIRE_MS) it.remove()
        }
    }

    private fun synthesize(
        waiter: Waiter, dnsPayload: ByteArray, ttlOffsets: List<Int> = emptyList(), remainingTtl: Int = 0
    ): ByteArray {
        val total = 28 + dnsPayload.size
        val udpLen = 8 + dnsPayload.size
        val out = ByteArray(total)

        // IPv4 header
        out[0] = 0x45
        putWord(out, 2, total)
        putWord(out, 4, nextIpId++)
        out[8] = 64
        out[9] = 17
        putIp(out, 12, waiter.serverIp)
        putIp(out, 16, waiter.clientIp)
        putWord(out, 10, checksum(out, 0, 20))

        // UDP header
        putWord(out, 20, 53)
        putWord(out, 22, waiter.clientPort)
        putWord(out, 24, udpLen)

        // DNS payload with caller's transaction ID
        dnsPayload.copyInto(out, 28)
        putWord(out, 28, waiter.txId)
        // Reuse the entire answer only until the first record expires.
        for (offset in ttlOffsets) {
            putWord(out, offset, 0)
            putWord(out, offset + 2, remainingTtl)
        }

        // UDP checksum (IPv4 pseudo-header + UDP header + payload)
        val udpSum = checksum(out, 12, total, 17 + udpLen)
        putWord(out, 26, if (udpSum == 0) 0xffff else udpSum)
        return out
    }

    @Synchronized override fun close() {
        closed = true
        cache.clear()
        inFlight.clear()
    }

    private companion object {
        const val MAX_ENTRIES = 512
        const val MAX_IN_FLIGHT = 128
        const val MAX_WAITERS = 16
        const val REFORWARD_MS = 8_000L
        const val IN_FLIGHT_EXPIRE_MS = 30_000L
        const val MAX_TTL_S = 300
        const val CLASSIC_DNS_MAX = 512
        const val MAX_CACHED_PACKET = 1500

        fun isDnsUdp(packet: ByteArray, size: Int, reply: Boolean): Boolean {
            if (size !in 40..packet.size || packet[0] != 0x45.toByte() || packet[9] != 17.toByte()) return false
            if (word(packet, 2) != size || (word(packet, 6) and 0x3fff) != 0) return false
            if (word(packet, 24) != size - 20) return false
            return word(packet, if (reply) 20 else 22) == 53
        }

        // One byte per character keeps label boundaries, exact case (including
        // randomized case), QTYPE and QCLASS intact when the TUN buffer is reused.
        fun keyFor(serverIp: Int, packet: ByteArray, end: Int, flags: Int) =
            DnsKey(serverIp, String(packet, 40, end - 40, Charsets.ISO_8859_1), (flags and 0x10) != 0)

        fun questionEnd(packet: ByteArray, size: Int): Int? {
            var pos = 40
            while (pos < size) {
                val len = packet[pos++].toInt() and 0xff
                if (len == 0) return if (pos - 40 <= 255 && pos + 4 <= size) pos + 4 else null
                if (len > 63) return null // compressed or reserved
                pos += len
            }
            return null
        }

        // A single root OPT record with extended RCODE, version, flags and RDLEN all zero.
        fun basicEdnsLimit(packet: ByteArray, start: Int, end: Int): Int? {
            if (start + 11 != end || packet[start] != 0.toByte() || word(packet, start + 1) != 41) return null
            if (word(packet, start + 5) != 0 || word(packet, start + 7) != 0 || word(packet, start + 9) != 0) return null
            return maxOf(CLASSIC_DNS_MAX, word(packet, start + 3))
        }

        // Cache only complete positive answers. NODATA and NXDOMAIN would need
        // separate SOA-based negative caching. Include authority and additional
        // records when bounding the lifetime, and never age OPT's flag bytes.
        fun cacheEntry(
            packet: ByteArray, start: Int, end: Int, payload: ByteArray, ednsLimit: Int, now: Long
        ): CacheEntry? {
            val answers = word(packet, 34)
            if (answers == 0) return null
            val additional = word(packet, 38)
            val count = answers + word(packet, 36) + additional
            val offsets = mutableListOf<Int>()
            var pos = start
            var minTtl = MAX_TTL_S
            var answered = false
            for (i in 0 until count) {
                val name = pos
                pos = skipName(packet, pos, end) ?: return null
                if (pos + 10 > end) return null
                val type = word(packet, pos)
                if (type == 41) {
                    if (ednsLimit == 0 || additional == 0 || i != count - 1) return null
                    if (basicEdnsLimit(packet, name, end) == null) return null
                    pos = end
                    break
                }
                if (i < answers && type == word(packet, start - 4) && word(packet, pos + 2) == word(packet, start - 2)) {
                    answered = true
                }
                val ttl = (word(packet, pos + 4) shl 16) or word(packet, pos + 6)
                if (ttl <= 0) return null // Includes TTLs with the reserved high bit set.
                minTtl = minOf(minTtl, ttl)
                offsets.add(pos + 4)
                val length = word(packet, pos + 8)
                if ((type == 1 && length != 4) || (type == 28 && length != 16)) return null
                pos += 10 + length
                if (pos > end) return null
            }
            if (!answered || pos != end) return null
            return CacheEntry(payload, ednsLimit, now + minTtl * 1_000L, offsets)
        }

        fun skipName(packet: ByteArray, start: Int, end: Int): Int? {
            var pos = start
            while (pos < end && pos - start < 255) {
                val len = packet[pos].toInt() and 0xff
                if (len == 0) return pos + 1
                if ((len and 0xc0) == 0xc0) {
                    if (pos + 2 > end) return null
                    val target = 28 + (word(packet, pos) and 0x3fff)
                    return if (target in 40 until start) pos + 2 else null
                }
                if (len > 63) return null
                pos += 1 + len
            }
            return null
        }

        fun word(b: ByteArray, at: Int) = ((b[at].toInt() and 0xff) shl 8) or (b[at + 1].toInt() and 0xff)

        fun putWord(b: ByteArray, at: Int, value: Int) {
            b[at] = (value ushr 8).toByte()
            b[at + 1] = value.toByte()
        }

        fun packIp(b: ByteArray, at: Int = 0): Int =
            ((b[at].toInt() and 0xff) shl 24) or
                ((b[at + 1].toInt() and 0xff) shl 16) or
                ((b[at + 2].toInt() and 0xff) shl 8) or
                (b[at + 3].toInt() and 0xff)

        fun putIp(b: ByteArray, at: Int, ip: Int) {
            b[at] = (ip ushr 24).toByte()
            b[at + 1] = (ip ushr 16).toByte()
            b[at + 2] = (ip ushr 8).toByte()
            b[at + 3] = ip.toByte()
        }

        fun checksum(b: ByteArray, start: Int, end: Int, seed: Int = 0): Int {
            var sum = seed.toLong()
            var i = start
            while (i + 1 < end) {
                sum += word(b, i)
                i += 2
            }
            if (i < end) sum += (b[i].toInt() and 0xff) shl 8
            while (sum > 0xffff) sum = (sum and 0xffffL) + (sum ushr 16)
            return sum.toInt() xor 0xffff
        }
    }
}
