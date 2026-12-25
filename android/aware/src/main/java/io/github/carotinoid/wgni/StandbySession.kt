package io.github.carotinoid.wgni

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// Exchanged only on the encrypted WG03 link. Each physical method uses a
// different secret for standby discovery and authentication.
internal class StandbySession(token: ByteArray) {
    companion object {
        const val SIZE = 32
        private val random = SecureRandom()
        private val probeMarker = "WGP1".toByteArray()
        private val tuningMarker = "WGT1".toByteArray()
    }

    // A capability prefix keeps WG03 the same size for older peers. Received
    // tokens remain byte-for-byte intact, including the random suffix bytes.
    constructor(allowTuning: Boolean = false) : this(
        if (allowTuning) {
            val prefix = probeMarker + tuningMarker
            prefix + ByteArray(SIZE - prefix.size).also(random::nextBytes)
        } else {
            probeMarker + ByteArray(SIZE - probeMarker.size).also(random::nextBytes)
        }
    )

    init { require(token.size == SIZE) }
    private val token = token.copyOf()
    val supportsProbe = this.token.copyOf(probeMarker.size).contentEquals(probeMarker)
    val supportsTuning = supportsProbe &&
        this.token.copyOfRange(probeMarker.size, probeMarker.size + tuningMarker.size).contentEquals(tuningMarker)

    fun bytes() = token.copyOf()
    fun matches(other: StandbySession) = MessageDigest.isEqual(token, other.token)

    fun secret(method: Transport): String {
        require(WireMethods.bit(method) != null)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token, mac.algorithm))
        val digest = mac.doFinal("WG03/standby/${method.name}".toByteArray())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    override fun toString() = "StandbySession"
}
