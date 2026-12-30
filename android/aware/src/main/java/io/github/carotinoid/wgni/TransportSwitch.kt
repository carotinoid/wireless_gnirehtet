package io.github.carotinoid.wgni

import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// Only the current authenticated peers know both the sharing code and the
// random window. During a switch a new receiver with the same fixed code must
// not take the place of B. Both the destination and rollback use this secret.
internal class TransportSwitch(val from: Transport, val to: Transport, code: String, window: Long) {
    val methods = setOf(from, to)
    val secret: String
    init {
        require(from != to && Transport.AUTO !in methods)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(code.toByteArray(), mac.algorithm))
        val bytes = mac.doFinal("WG02/switch/${from.name}/${to.name}/$window".toByteArray())
        // 43 printable characters, suitable for a Wi-Fi Aware passphrase.
        secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
