package io.github.gys0821.wgni

import java.security.MessageDigest
import java.security.SecureRandom

internal object PairCode {
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val random = SecureRandom()
    fun generate() = buildString { repeat(16) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }

    fun parse(input: String) = input.replace(" ", "").uppercase()
        .takeIf { it.length == 16 && it.all { c -> c in ALPHABET } }

    // Fixed codes also allow the digits 0 and 1 and the letters I and O.
    // 固定代码还允许使用数字 0、1 和字母 I、O。
    fun parseFixed(input: String): String? {
        val compact = input.replace(" ", "")
        if (compact.length != 16 || !compact.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }) return null
        return compact.uppercase()
    }

    // Discovery names are public. Only the encrypted Aware data path uses the code itself.
    // 发现服务名是公开的。只有加密的 Aware 数据路径使用代码本身。
    fun serviceName(secret: String, fixed: Boolean = false): String {
        val domain = if (fixed) "wgni-fixed-v1" else "wgni-v2"
        val hash = MessageDigest.getInstance("SHA-256").digest("$domain/$secret".toByteArray())
        return "wgni-" + hash.take(12).joinToString("") { "%02x".format(it) }
    }
}
