package io.github.gys0821.wgni

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// The SDP / LE service UUID is public. Authenticate the code and encrypt all
// application data even when the Bluetooth link itself is unpaired.
internal object BluetoothProtocol {
    private val random = SecureRandom()
    private val codingPrefix = "WGCOD1".toByteArray()
    private const val MAX_RECORD = 16384
    private const val TAG_BYTES = 16

    private fun domain(transport: Transport, fixed: Boolean): String {
        require(transport.isBluetooth)
        val mode = if (fixed) "fixed" else "once"
        return "WGB2/${transport.name}/$mode/"
    }

    private fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, algorithm))
        doFinal(data)
    }

    fun serviceId(transport: Transport, code: String, fixed: Boolean): UUID =
        identifier(code, domain(transport, fixed) + "service/")

    // Neither the public forward SDP record nor a BLE advertisement can derive
    // the reverse listener's UUID. WG03 uses the current standby secret here.
    fun reverseId(code: String, fixed: Boolean) = identifier(code, domain(Transport.CLASSIC, fixed) + "reverse/")
    fun beaconId(code: String, fixed: Boolean) = identifier(code, domain(Transport.CLASSIC, fixed) + "beacon/")

    private fun identifier(code: String, label: String): UUID {
        val bytes = hmac(code.toByteArray(), label.toByteArray())
        // RFC 9562 UUIDv8
        bytes[6] = (bytes[6].toInt() and 0x0f or 0x80).toByte()
        bytes[8] = (bytes[8].toInt() and 0x3f or 0x80).toByte()
        return ByteBuffer.wrap(bytes).run { UUID(long, long) }
    }

    fun authenticate(
        peer: PeerStream, host: Boolean, transport: Transport, code: String, fixed: Boolean
    ): PeerStream {
        val context = domain(transport, fixed)
        val secret = code.toByteArray()
        fun header(provider: Boolean) = (if (provider) "WGB2A" else "WGB2B").toByteArray()
        fun proof(sender: ByteArray, receiver: ByteArray) =
            hmac(secret, (context + "proof/").toByteArray() + sender + receiver)

        // Sender first in each proof prevents reflection. Read exactly the
        // handshake because the first encrypted record may already be queued.
        // Older WGB2 peers accept any 32-byte challenge. On LE only, signal
        // coding support inside the proof-bound challenge, leaving 208 random bits.
        val challenge = ByteArray(32).also(random::nextBytes)
        val coded = transport == Transport.CODED
        if (coded) codingPrefix.copyInto(challenge)
        val local = header(host) + challenge
        peer.output.write(local)
        peer.output.flush()
        val remote = ByteArray(local.size).also(peer.input::readFully)
        val expected = header(!host)
        if (!remote.copyOf(expected.size).contentEquals(expected)) throw IOException("Bluetooth hello")
        peer.output.write(proof(local, remote))
        peer.output.flush()
        val received = ByteArray(32).also(peer.input::readFully)
        if (!MessageDigest.isEqual(proof(remote, local), received)) throw IOException("Bluetooth proof")

        // RFC 5869 HKDF-SHA256. Extract with both fresh hellos in A,B order
        // as salt. Each directional AES-256 key needs one expansion block.
        val salt = if (host) local + remote else remote + local
        val prk = hmac(salt, secret)
        fun key(senderIsA: Boolean): SecretKeySpec {
            val direction = if (senderIsA) "A-to-B" else "B-to-A"
            val info = (context + "AES-256-GCM/" + direction).toByteArray()
            return SecretKeySpec(hmac(prk, info + 1.toByte()), "AES")
        }
        val records = Records(peer)
        val hints = coded && codingPrefix.indices.all { remote[expected.size + it] == codingPrefix[it] }
        return PeerStream(peer.socket, records.input(key(!host)), records.output(key(host)), codedHints = hints)
    }

    // Each direction has its own implicit sequence number. Only the big-endian
    // length is sent in clear. Both sequence and length are authenticated.
    private class Direction(private val key: SecretKeySpec, private val mode: Int) {
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var sequence = 0L

        fun next(size: Int): Cipher {
            if (sequence >= 1L shl 32) throw IOException("Bluetooth key exhausted")
            val nonce = ByteBuffer.allocate(12).putInt(0).putLong(sequence++).array()
            cipher.init(mode, key, GCMParameterSpec(TAG_BYTES * 8, nonce))
            cipher.updateAAD(nonce)
            cipher.updateAAD(byteArrayOf((size ushr 8).toByte(), size.toByte()))
            return cipher
        }
    }

    private class Records(private val raw: PeerStream) {
        @Volatile private var failed = false

        // Any partial write, invalid tag or truncation ends both directions.
        // An interrupted record must never be resumed or retried with the same IV.
        private inline fun <T> guarded(block: () -> T): T {
            if (failed) throw IOException("Bluetooth stream failed")
            return try {
                block()
            } catch (e: Exception) {
                failed = true
                runCatching { raw.socket.close() }
                if (e is IOException) throw e
                throw IOException("Bluetooth record", e)
            }
        }

        fun input(key: SecretKeySpec) = object : InputStream() {
            private val receive = Direction(key, Cipher.DECRYPT_MODE)
            private var packet = ByteArray(0)
            private var offset = 0

            private fun fill() {
                if (offset < packet.size) return
                val size = raw.input.readUnsignedShort()
                if (size !in 1..MAX_RECORD) throw IOException("Bluetooth record length")
                val encrypted = ByteArray(size + TAG_BYTES).also(raw.input::readFully)
                // Release nothing until the whole record passes authentication.
                packet = receive.next(size).doFinal(encrypted)
                offset = 0
            }

            override fun available() = packet.size - offset

            override fun read() = guarded {
                fill()
                packet[offset++].toInt() and 255
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
                if (len == 0) return 0
                return guarded {
                    fill()
                    val count = minOf(len, available())
                    packet.copyInto(b, off, offset, offset + count)
                    offset += count
                    count
                }
            }
        }

        fun output(key: SecretKeySpec) = object : OutputStream() {
            private val send = Direction(key, Cipher.ENCRYPT_MODE)

            override fun write(b: Int) = write(byteArrayOf(b.toByte()))

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
                var offset = off
                while (offset < off + len) {
                    val size = minOf(MAX_RECORD, off + len - offset)
                    guarded {
                        val frame = ByteArray(2 + size + TAG_BYTES)
                        frame[0] = (size ushr 8).toByte()
                        frame[1] = size.toByte()
                        send.next(size).doFinal(b, offset, size, frame, 2)
                        raw.output.write(frame)
                    }
                    offset += size
                }
            }

            override fun flush() = guarded { raw.output.flush() }
        }
    }
}
