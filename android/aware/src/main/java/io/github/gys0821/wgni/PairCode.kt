package io.github.gys0821.wgni

import java.security.MessageDigest
import java.security.SecureRandom

internal object PairCode {
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val random = SecureRandom()
    fun generate() = buildString { repeat(16) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }

    fun parse(input: String) = input.replace(" ", "").uppercase()
        .takeIf { it.length == 16 && it.all { c -> c in ALPHABET } }

    // Discovery names are public. Only the encrypted Aware data path uses the code itself.
    fun serviceName(secret: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest("wgni-v2/$secret".toByteArray())
        return "wgni-" + hash.take(12).joinToString("") { "%02x".format(it) }
    }
}
