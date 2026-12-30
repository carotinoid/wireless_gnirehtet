package io.github.carotinoid.wgni

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

internal object PairCode {
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val random = SecureRandom()
    fun generate() = buildString { repeat(16) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }

    fun parseFixed(input: String): String? {
        val compact = input.replace(" ", "")
        if (compact.length != 16 || !compact.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }) return null
        return compact.uppercase(Locale.ROOT)
    }

    // Discovery names are public. Only the encrypted Aware data path uses the code itself.
    fun serviceName(secret: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest("wgni-fixed-v1/$secret".toByteArray())
        return "wgni-" + hash.take(12).joinToString("") { "%02x".format(it) }
    }
}
