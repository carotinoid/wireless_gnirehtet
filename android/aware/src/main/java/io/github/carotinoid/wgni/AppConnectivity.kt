package io.github.carotinoid.wgni

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject

internal enum class CompanionState { OFF, STARTING, ACTIVE, UNAVAILABLE }

// B's view of its default network. Keep only flags, never Network objects,
// identifiers, addresses or details about other apps.
internal data class AppConnectivity(
    val state: CompanionState = CompanionState.OFF,
    val vpn: Boolean? = null,
    val internet: Boolean? = null,
    val validated: Boolean? = null,
    val legacyConnected: Boolean? = null,
    val mode: AppNetworkMode = AppNetworkMode.AWARE
) {
    fun json(): JSONObject = JSONObject()
        .put("state", state.name).put("vpn", vpn).put("internet", internet)
        .put("validated", validated).put("legacyConnected", legacyConnected)
        .put("mode", mode.name)

    companion object {
        // This legacy call reports an underlying network even when the modern
        // default is a VPN. No NetworkInfo means offline to apps using that API.
        @Suppress("DEPRECATION")
        fun legacyConnected(cm: ConnectivityManager): Boolean? = try {
            cm.activeNetworkInfo?.isConnected == true
        } catch (_: RuntimeException) {
            null
        }

        fun read(cm: ConnectivityManager, state: CompanionState,
                 mode: AppNetworkMode = AppNetworkMode.AWARE): AppConnectivity {
            val sample = AppConnectivity(state, legacyConnected = legacyConnected(cm), mode = mode)
            return try {
                val network = cm.activeNetwork ?: return sample.copy(vpn = false)
                val caps = cm.getNetworkCapabilities(network) ?: return sample
                if (!caps.canProbe(host = false)) return sample.copy(vpn = false)
                sample.copy(vpn = true,
                    internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            } catch (_: RuntimeException) {
                sample
            }
        }

        fun fromJson(data: JSONObject): AppConnectivity = with(data) {
            // Before mode was recorded, the only control link was Wi-Fi Aware.
            val mode = if (!has("mode")) AppNetworkMode.AWARE else
                AppNetworkMode.entries.firstOrNull { it.name == optString("mode") } ?: AppNetworkMode.OFF
            val state = CompanionState.entries.firstOrNull { it.name == optString("state") }
            AppConnectivity(
                state = if (mode == AppNetworkMode.OFF) CompanionState.OFF else state ?: CompanionState.OFF,
                vpn = opt("vpn") as? Boolean,
                internet = opt("internet") as? Boolean,
                validated = opt("validated") as? Boolean,
                legacyConnected = opt("legacyConnected") as? Boolean,
                mode = mode
            )
        }
    }
}
