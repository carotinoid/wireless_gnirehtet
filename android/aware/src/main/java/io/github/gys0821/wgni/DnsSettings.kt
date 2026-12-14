package io.github.gys0821.wgni

import android.content.SharedPreferences

internal enum class DnsPreset(vararg addresses: String) {
    DEFAULT("8.8.8.8"),
    GOOGLE("8.8.8.8", "8.8.4.4"),
    CLOUDFLARE("1.1.1.1", "1.0.0.1"),
    QUAD9("9.9.9.9", "149.112.112.112"),
    ADGUARD("94.140.14.14", "94.140.15.15"),
    CUSTOM;

    val servers = addresses.toList()
}

internal data class DnsSettings(
    val preset: DnsPreset = DnsPreset.DEFAULT,
    val primary: String = "",
    val secondary: String = ""
) {
    fun servers(): List<String>? {
        if (preset != DnsPreset.CUSTOM) return preset.servers
        val first = normalize(primary) ?: return null
        if (secondary.isBlank()) return listOf(first)
        val second = normalize(secondary) ?: return null
        return listOf(first, second).distinct()
    }

    fun save(options: SharedPreferences) {
        val servers = requireNotNull(servers())
        val edit = options.edit().putString(PRESET, preset.name)
        if (preset == DnsPreset.CUSTOM) {
            edit.putString(PRIMARY, servers.first()).putString(SECONDARY, servers.getOrNull(1))
        }
        edit.apply()
    }

    companion object {
        private const val PRESET = "dns_preset"
        private const val PRIMARY = "dns_primary"
        private const val SECONDARY = "dns_secondary"

        fun load(options: SharedPreferences): DnsSettings {
            val values = options.all
            // Pre-0.4 installations use the original DNS. An invalid saved choice
            // must prompt for correction instead of silently choosing another resolver.
            // 从 0.4 以前的版本升级时沿用原有 DNS。若已保存的设置无效，提示用户修正，不自动改用其他解析器。
            if (PRESET !in values && PRIMARY !in values && SECONDARY !in values) return DnsSettings()
            val preset = DnsPreset.entries.find { it.name == values[PRESET] }
                ?: return DnsSettings(DnsPreset.CUSTOM)
            if (preset == DnsPreset.CUSTOM && SECONDARY in values && values[SECONDARY] !is String) {
                return DnsSettings(DnsPreset.CUSTOM)
            }
            return DnsSettings(preset, values[PRIMARY] as? String ?: "", values[SECONDARY] as? String ?: "")
        }

        fun validAddress(value: String) = normalize(value) != null

        private fun normalize(value: String): String? {
            // Parse every octet as decimal before handing it to Android. Never
            // resolve user input or let a leading zero select an octal parser.
            // 将地址交给 Android 前，按十进制解析每一段。不要对输入做域名解析，也不要因前导零而改用八进制。
            val ip = value.trim()
            if (ip.length !in 7..15) return null
            val parts = ip.split('.')
            if (parts.size != 4) return null
            val octets = parts.map { part ->
                if (part.length !in 1..3 || part.any { it !in '0'..'9' }) return null
                part.toInt().takeIf { it <= 255 } ?: return null
            }
            val (a, b, c, d) = octets
            if (!Frames.allowedDestination(a, b, c, d)) return null
            return octets.joinToString(".")
        }
    }
}
