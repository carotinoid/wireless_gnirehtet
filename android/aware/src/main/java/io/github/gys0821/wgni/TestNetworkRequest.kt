package io.github.gys0821.wgni

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Test networks are torn down when the last matching request is released.
// Register in WGNI's UID before the shell publishes the network. Never use
// an arbitrary network from getAllNetworks or bind the process default.
internal class TestNetworkRequest(context: Context, private val lost: () -> Unit) : Closeable {
    private val cm = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val signal = CountDownLatch(1)
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var registered = false
    private var closed = false
    private var matched: Network? = null

    // Android 11..16 use transport 7 for TRANSPORT_TEST (a system SDK
    // constant). The string overload builds the release's matching specifier.
    @SuppressLint("WrongConstant") // TRANSPORT_TEST is intentionally absent from the public IntDef.
    @Suppress("DEPRECATION")
    fun acquire(iface: String, activate: () -> Boolean): Network {
        require(iface.matches(Regex("testtun[0-9]+")))
        val request = NetworkRequest.Builder().clearCapabilities()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .addTransportType(TEST_TRANSPORT)
            .setNetworkSpecifier(iface)
            .build()
        val listener = object : ConnectivityManager.NetworkCallback() {
            private var verified: Network? = null

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (!caps.hasTransport(TEST_TRANSPORT) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    ended()
                    return
                }
                verified = network
            }

            // Android delivers initial capabilities before link properties.
            override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) {
                if (verified != network || props.interfaceName != iface) return ended()
                synchronized(this@TestNetworkRequest) {
                    if (closed || matched == network) return
                    if (matched == null) {
                        matched = network
                        signal.countDown()
                        return
                    }
                }
                ended()
            }

            override fun onUnavailable() = ended()
            override fun onLost(network: Network) = ended()
        }
        synchronized(this) {
            check(!closed && callback == null)
            callback = listener
        }
        cm.requestNetwork(request, listener)
        val cancelled = synchronized(this) {
            registered = !closed
            closed
        }
        if (cancelled) {
            cm.unregisterNetworkCallback(listener)
            throw IOException("Request cancelled")
        }
        try {
            if (activate() && signal.await(8, TimeUnit.SECONDS)) {
                synchronized(this) { if (!closed) matched?.let { return it } }
            }
            throw IOException("No matching test network")
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    private fun ended() {
        if (release()) lost()
    }

    private fun release(): Boolean {
        val remove = synchronized(this) {
            if (closed) return false
            closed = true
            signal.countDown()
            callback.takeIf { registered }
        }
        if (remove != null) runCatching { cm.unregisterNetworkCallback(remove) }
        return true
    }

    override fun close() { release() }

    private companion object {
        const val TEST_TRANSPORT = 7
    }
}
