package io.github.gys0821.wgni

import android.os.SystemClock
import java.io.Closeable
import java.net.InetAddress

// Lightweight B-side IPv4 UDP/53 DNS cache and in-flight duplicate query coalescer.
// Eliminates redundant lookups and retry storms on slow LE Coded links while
// preserving per-client IP/port/transaction-ID tuples and RFC 1035/6891 rules.
internal class DnsCache(
    servers: List<InetAddress>,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() }
) : Closeable {
    internal sealed class QueryAction {
        object Forward : QueryAction()
        object Coalesced : QueryAction()
        class Cached(val packet: ByteArray) : QueryAction()
    }

    private data class DnsKey(val qname: String, val qtype: Int, val qclass: Int, val cd: Boolean)

    private data class Waiter(val clientIp: Int, val clientPort: Int, val serverIp: Int, val txId: Int)

    private class CacheEntry(val payload: ByteArray, val expiresAt: Long)

    private class InFlight(var lastForwardedAt: Long, val createdAt: Long, val waiters: LinkedHashSet<Waiter>)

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
        // Standard query only: QR=0, OPCODE=0, TC=0, RD=1; single question, no answers/authority.
        if ((flags and 0xfb00) != 0x0100) return QueryAction.Forward
        if (word(packet, 32) != 1 || word(packet, 34) != 0 || word(packet, 36) != 0) return QueryAction.Forward
        val hasEdns = word(packet, 38) > 0
        val cd = (flags and 0x0010) != 0

        val parsed = parseQuestion(packet, 40, size) ?: return QueryAction.Forward
        val key = DnsKey(parsed.qname, parsed.qtype, parsed.qclass, cd)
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
                if (now < cached.expiresAt) {
                    // RFC 6891: do not send >512B DNS payloads to non-EDNS0 clients.
                    if (cached.payload.size <= CLASSIC_DNS_MAX || hasEdns) {
                        hits++
                        return@synchronized QueryAction.Cached(synthesize(waiter, cached.payload))
                    }
                } else {
                    cache.remove(key)
                }
            }

            pruneInFlight(now)
            val existing = inFlight[key]
            if (existing != null) {
                if (existing.waiters.size < MAX_WAITERS) existing.waiters.add(waiter)
                // Allow a retry through if the previous upstream query has been silent too long.
                if (now - existing.lastForwardedAt >= REFORWARD_MS) {
                    existing.lastForwardedAt = now
                    return@synchronized QueryAction.Forward
                }
                coalesced++
                return@synchronized QueryAction.Coalesced
            }

            if (inFlight.size < MAX_IN_FLIGHT) {
                val waiters = LinkedHashSet<Waiter>().apply { add(waiter) }
                inFlight[key] = InFlight(lastForwardedAt = now, createdAt = now, waiters = waiters)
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

        val parsed = parseQuestion(packet, 40, size) ?: return emptyList()
        val cd = (flags and 0x0010) != 0
        val tc = (flags and 0x0200) != 0
        val rcode = flags and 0x000f
        val key = DnsKey(parsed.qname, parsed.qtype, parsed.qclass, cd)
        val incoming = Waiter(
            clientIp = packIp(packet, 16),
            clientPort = word(packet, 22),
            serverIp = srcIp,
            txId = word(packet, 28)
        )
        val dnsPayload = packet.copyOfRange(28, size)
        val ttlSeconds = if (!tc && (rcode == 0 || rcode == 3) && size <= MAX_CACHED_PACKET) {
            extractTtl(packet, parsed.nextOffset, size, word(packet, 34), word(packet, 36), rcode)
        } else null

        return synchronized(this) {
            if (closed) return@synchronized emptyList()
            val now = clock()
            if (ttlSeconds != null) {
                cache[key] = CacheEntry(dnsPayload, now + ttlSeconds * 1_000L)
            }
            val flight = inFlight.remove(key) ?: return@synchronized emptyList()
            if (now - flight.createdAt >= IN_FLIGHT_EXPIRE_MS) return@synchronized emptyList()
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

    private fun synthesize(waiter: Waiter, dnsPayload: ByteArray): ByteArray {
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

    private data class ParsedQuestion(val qname: String, val qtype: Int, val qclass: Int, val nextOffset: Int)

    private companion object {
        const val MAX_ENTRIES = 512
        const val MAX_IN_FLIGHT = 128
        const val MAX_WAITERS = 16
        const val REFORWARD_MS = 8_000L
        const val IN_FLIGHT_EXPIRE_MS = 30_000L
        const val MIN_TTL_S = 60L
        const val MAX_TTL_S = 300L
        const val MIN_NEG_TTL_S = 30L
        const val MAX_NEG_TTL_S = 120L
        const val CLASSIC_DNS_MAX = 512
        const val MAX_CACHED_PACKET = 1500

        fun isDnsUdp(packet: ByteArray, size: Int, reply: Boolean): Boolean {
            if (size !in 40..packet.size || packet[0] != 0x45.toByte() || packet[9] != 17.toByte()) return false
            if (word(packet, 2) != size || (word(packet, 6) and 0x3fff) != 0) return false
            if (word(packet, 24) != size - 20) return false
            return word(packet, if (reply) 20 else 22) == 53
        }

        fun parseQuestion(packet: ByteArray, start: Int, end: Int): ParsedQuestion? {
            var pos = start
            val name = StringBuilder(64)
            var totalLen = 0
            while (true) {
                if (pos >= end) return null
                val len = packet[pos++].toInt() and 0xff
                if (len == 0) break
                if ((len and 0xc0) != 0 || len > 63 || pos + len > end) return null
                totalLen += len + 1
                if (totalLen > 255) return null
                if (name.isNotEmpty()) name.append('.')
                for (i in 0 until len) {
                    val ch = packet[pos++].toInt() and 0xff
                    name.append(if (ch in 'A'.code..'Z'.code) (ch + 32).toChar() else ch.toChar())
                }
            }
            if (pos + 4 > end) return null
            return ParsedQuestion(name.toString(), word(packet, pos), word(packet, pos + 2), pos + 4)
        }

        fun extractTtl(
            packet: ByteArray, start: Int, end: Int, anCount: Int, nsCount: Int, rcode: Int
        ): Long {
            var pos = start
            var minTtl: Long? = null
            val totalRrs = anCount + nsCount
            for (i in 0 until totalRrs) {
                pos = skipName(packet, pos, end) ?: break
                if (pos + 10 > end) break
                val rrType = word(packet, pos)
                val ttl = ((word(packet, pos + 4).toLong() shl 16) or word(packet, pos + 6).toLong()) and 0x7fffffffL
                val rdLength = word(packet, pos + 8)
                pos += 10 + rdLength
                if (pos > end) break
                if (rrType != 41) { // Ignore EDNS0 OPT pseudo-RR
                    minTtl = if (minTtl == null) ttl else minOf(minTtl, ttl)
                }
            }
            return if (rcode == 3) {
                (minTtl ?: MIN_NEG_TTL_S).coerceIn(MIN_NEG_TTL_S, MAX_NEG_TTL_S)
            } else {
                (minTtl ?: MIN_TTL_S).coerceIn(MIN_TTL_S, MAX_TTL_S)
            }
        }

        fun skipName(packet: ByteArray, start: Int, end: Int): Int? {
            var pos = start
            var labels = 0
            while (pos < end) {
                val len = packet[pos].toInt() and 0xff
                if (len == 0) return pos + 1
                if ((len and 0xc0) == 0xc0) return if (pos + 2 <= end) pos + 2 else null
                if ((len and 0xc0) != 0) return null
                pos += 1 + len
                if (++labels > 128) return null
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
