package io.github.gys0821.wgni

import java.io.BufferedInputStream
import java.io.DataInputStream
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

    fun serviceId(transport: Transport, code: String, fixed: Boolean): UUID {
        val bytes = hmac(code.toByteArray(), (domain(transport, fixed) + "service/").toByteArray())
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
        val local = header(host) + ByteArray(32).also(random::nextBytes)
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
        return PeerStream(peer.socket, records.input(key(!host)), records.output(key(host)), buffered = true)
    }

    // Each direction has its own implicit sequence number. Only the big-endian
    // length is sent in clear. Both sequence and length are authenticated.
    private class Direction(private val key: SecretKeySpec, private val mode: Int) {
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private val aad = ByteArray(14)
        private val header = ByteBuffer.wrap(aad)
        private var sequence = 0L

        fun next(size: Int): Cipher {
            if (sequence >= 1L shl 32) throw IOException("Bluetooth key exhausted")
            header.putLong(4, sequence++)
            header.putShort(12, size.toShort())
            cipher.init(mode, key, GCMParameterSpec(TAG_BYTES * 8, aad, 0, 12))
            cipher.updateAAD(aad)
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
            private val wire = DataInputStream(BufferedInputStream(raw.input, MAX_RECORD + TAG_BYTES + 2))
            private val encrypted = ByteArray(MAX_RECORD + TAG_BYTES)
            private val packet = ByteArray(MAX_RECORD)
            private var offset = 0
            private var limit = 0

            private fun fill() {
                if (offset < limit) return
                val size = wire.readUnsignedShort()
                if (size !in 1..MAX_RECORD) throw IOException("Bluetooth record length")
                wire.readFully(encrypted, 0, size + TAG_BYTES)
                // Release nothing until the whole record passes authentication.
                limit = receive.next(size).doFinal(encrypted, 0, size + TAG_BYTES, packet, 0)
                offset = 0
            }

            override fun available() = synchronized(receive) { if (failed) 0 else limit - offset }

            override fun read() = synchronized(receive) {
                guarded {
                    fill()
                    packet[offset++].toInt() and 255
                }
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
                if (len == 0) return 0
                return synchronized(receive) {
                    guarded {
                        fill()
                        val count = minOf(len, limit - offset)
                        packet.copyInto(b, off, offset, offset + count)
                        offset += count
                        count
                    }
                }
            }
        }

        fun output(key: SecretKeySpec) = object : OutputStream() {
            private val send = Direction(key, Cipher.ENCRYPT_MODE)
            private val frame = ByteArray(2 + MAX_RECORD + TAG_BYTES)
            private val single = ByteArray(1)

            override fun write(b: Int) = synchronized(send) {
                single[0] = b.toByte()
                write(single, 0, 1)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
                synchronized(send) {
                    var offset = off
                    while (offset < off + len) {
                        val size = minOf(MAX_RECORD, off + len - offset)
                        guarded {
                            frame[0] = (size ushr 8).toByte()
                            frame[1] = size.toByte()
                            val encrypted = send.next(size).doFinal(b, offset, size, frame, 2)
                            raw.output.write(frame, 0, 2 + encrypted)
                        }
                        offset += size
                    }
                }
            }

            override fun flush() = synchronized(send) { guarded { raw.output.flush() } }
        }
    }
}
