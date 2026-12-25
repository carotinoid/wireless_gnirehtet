package io.github.carotinoid.wgni

import org.junit.Assert.*
import org.junit.Test

class DnsSettingsTest {
    @Test fun legacyDefaultAndAllPresetAddresses() {
        assertEquals(listOf("8.8.8.8"), DnsSettings().servers())
        val presets = mapOf(
            DnsPreset.GOOGLE to listOf("8.8.8.8", "8.8.4.4"),
            DnsPreset.CLOUDFLARE to listOf("1.1.1.1", "1.0.0.1"),
            DnsPreset.QUAD9 to listOf("9.9.9.9", "149.112.112.112"),
            DnsPreset.ADGUARD to listOf("94.140.14.14", "94.140.15.15")
        )
        for ((preset, addresses) in presets) {
            assertEquals(addresses, DnsSettings(preset, "8.8.8.8").servers())
            assertTrue(addresses.all { DnsSettings.validAddress(it) })
        }
    }

    private fun custom(first: String, second: String = "") =
        DnsSettings(DnsPreset.CUSTOM, first, second).servers()

    @Test fun customAcceptsReachableUnicastRangesAndNormalizesDecimalOctets() {
        assertEquals(listOf("4.2.2.2"), custom(" 4.2.2.2 ", "  "))
        assertEquals(listOf("4.2.2.2", "9.9.9.9"), custom("4.2.2.2", " 9.9.9.9"))
        assertEquals(listOf("100.80.12.34"), custom("100.80.12.034", " 100.80.12.34 "))
        assertEquals(listOf("10.8.9.1", "192.168.1.1"), custom("010.008.009.001", "192.168.1.1"))
        for (ip in listOf("100.64.0.0", "100.127.255.255", "10.0.0.1", "10.0.2.3",
            "172.16.0.1", "172.31.1.1", "192.168.0.1", "192.0.2.10", "198.18.1.1",
            "198.51.100.2", "203.0.113.1")) {
            assertEquals(listOf(ip), custom(ip))
            assertEquals(listOf("9.9.9.9", ip), custom("9.9.9.9", ip))
        }
    }

    @Test fun rejectsMalformedOrUnusableAddressesInEitherField() {
        assertNull(custom("", "1.1.1.1"))
        for (input in listOf("0.0.0.0", "0.1.2.3", "10.0.0.2", "10.0.2.2", "010.0.002.02",
            "127.0.0.1", "169.254.1.1", "224.0.0.1", "240.0.0.1",
            "255.255.255.255", "1.2.3", "1..1.1", "1.1.1.1.", "1.2.3.256", "0001.2.3.4",
            "1.2.3.-1", "+1.2.3.4", "1.1.1.1:53", "dns.google", "https://dns.google/dns-query",
            "::ffff:1.2.3.4", "2606:4700:4700::1111")) {
            assertNull(input, custom(input))
            assertNull(input, custom("1.0.0.1", input))
        }
    }
}
