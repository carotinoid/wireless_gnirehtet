package io.github.gys0821.wgni

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// The SDP / LE service UUID is public. Prove possession of the code separately
// on the encrypted Bluetooth socket before sending the sharing window or relay ID.
internal object BluetoothProtocol {
    private val random = SecureRandom()

    private fun mac(transport: Transport, code: String, fixed: Boolean, purpose: String): Mac {
        require(transport != Transport.AWARE)
        val mode = if (fixed) "fixed" else "once"
        return Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(code.toByteArray(), algorithm))
            update("WGB1/${transport.name}/$mode/$purpose/".toByteArray())
        }
    }

    fun serviceId(transport: Transport, code: String, fixed: Boolean): UUID {
        val bytes = mac(transport, code, fixed, "service").doFinal()
        // RFC 9562 UUIDv8
        bytes[6] = (bytes[6].toInt() and 0x0f or 0x80).toByte()
        bytes[8] = (bytes[8].toInt() and 0x3f or 0x80).toByte()
        return ByteBuffer.wrap(bytes).run { UUID(long, long) }
    }

    fun authenticate(
        input: InputStream, output: OutputStream, host: Boolean,
        transport: Transport, code: String, fixed: Boolean
    ) {
        fun header(provider: Boolean) = (if (provider) "WGB1A" else "WGB1B").toByteArray()
        fun proof(sender: ByteArray, receiver: ByteArray) =
            mac(transport, code, fixed, "proof").doFinal(sender + receiver)

        // Both peers write first. The sender's role and nonce always come first
        // in its proof, preventing reflection. Never read ahead into WG01.
        val stream = DataInputStream(input)
        val local = header(host) + ByteArray(32).also(random::nextBytes)
        output.write(local)
        output.flush()
        val remote = ByteArray(local.size).also(stream::readFully)
        val expected = header(!host)
        if (!remote.copyOf(expected.size).contentEquals(expected)) throw IOException("Bluetooth hello")
        output.write(proof(local, remote))
        output.flush()
        val received = ByteArray(32).also(stream::readFully)
        if (!MessageDigest.isEqual(proof(remote, local), received)) throw IOException("Bluetooth proof")
    }
}
