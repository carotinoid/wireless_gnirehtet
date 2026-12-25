package io.github.carotinoid.wgni

import android.net.NetworkCapabilities

// A VPN can hide its underlying transports or lack Android validation.
// INTERNET describes its advertised capability. Termux has its own UID
// and its actual egress still depends on the VPN's per-app routing rules.
internal class ProviderRoute(caps: NetworkCapabilities?) {
    val route = Route.from(caps)
    val usable = when (route) {
        Route.CELLULAR -> true
        Route.VPN -> caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        else -> false
    }
}
