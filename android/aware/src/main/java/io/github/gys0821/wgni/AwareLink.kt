package io.github.gys0821.wgni

import android.annotation.SuppressLint
import android.content.Context
import android.net.*
import android.net.wifi.aware.*
import android.os.Build
import android.os.Handler
import java.io.Closeable
import java.net.Inet6Address

internal const val DATA_PORT = 31417

// Discovery is public. Advertise only a protocol version, never the allowance
// identifier. Older peers use the original one-byte request and response.
// 发现信息是公开的，只公布协议版本，不公布连接许可 ID。旧版设备仍使用单字节请求和响应。
internal object PeerProtocol {
    val capability get() = byteArrayOf(1)
    fun request(enhanced: Boolean) = if (enhanced) byteArrayOf(1, 1) else byteArrayOf(1)
    fun reply(enhanced: Boolean) = if (enhanced) byteArrayOf(2, 1) else byteArrayOf(2)
}

// All discovery callbacks and cleanup are serialized on the main handler.
// 所有发现回调和清理操作都由主线程的 Handler 串行执行。
internal class AwareLink(
    context: Context,
    private val main: Handler,
    private val host: Boolean,
    private val code: String,
    private val fixed: Boolean,
    private val frequencies: (List<Int>) -> Unit,
    private val progress: () -> Unit,
    private val rediscover: () -> Unit,
    private val ready: (Network, Inet6Address, Inet6Address) -> Unit,
    private val fail: (Int) -> Unit,
    private val disconnected: (Fault) -> Unit
) : Closeable {
    private val cm = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val aware = requireNotNull(context.getSystemService(WifiAwareManager::class.java))
    private var session: WifiAwareSession? = null
    private var discovery: DiscoverySession? = null
    private var selected: PeerHandle? = null
    private var requested = false
    private var delivered = false
    var enhanced = false
        private set
    private var closed = false
    private var local: Inet6Address? = null
    private var remote: Inet6Address? = null

    // A rapid reconnect can discover the publisher of the previous session
    // while A is still tearing it down. Do not wait on that peer for two minutes.
    // 快速重连时，A 可能还在关闭上次会话，B 仍能发现旧的发布端。无需为此等待两分钟。
    private val replyTimeout = Runnable {
        if (!closed && !requested) rediscover()
    }

    private fun guarded(action: () -> Unit) {
        if (closed) return
        try {
            action()
        } catch (_: SecurityException) {
            fail(R.string.permission)
        } catch (_: RuntimeException) {
            fail(R.string.failed)
        }
    }

    @SuppressLint("MissingPermission")
    fun start() = guarded {
        aware.attach(object : AttachCallback() {
            override fun onAttachFailed() = guarded { fail(R.string.unavailable) }
            override fun onAwareSessionTerminated() = guarded { disconnected(Fault.AWARE_SESSION) }
            override fun onAttached(value: WifiAwareSession) {
                if (closed) {
                    value.close()
                    return
                }
                session = value
                guarded {
                    val name = PairCode.serviceName(code, fixed)
                    if (host) {
                        val config = PublishConfig.Builder().setServiceName(name)
                            .setServiceSpecificInfo(PeerProtocol.capability)
                            .setPublishType(PublishConfig.PUBLISH_TYPE_SOLICITED).build()
                        value.publish(config, events, main)
                    } else {
                        val config = SubscribeConfig.Builder().setServiceName(name)
                            .setSubscribeType(SubscribeConfig.SUBSCRIBE_TYPE_ACTIVE).build()
                        value.subscribe(config, events, main)
                    }
                }
            }
        }, main)
    }

    private val events = object : DiscoverySessionCallback() {
        private fun opened(value: DiscoverySession) {
            if (closed) value.close() else discovery = value
        }
        override fun onPublishStarted(value: PublishDiscoverySession) = opened(value)
        override fun onSubscribeStarted(value: SubscribeDiscoverySession) = opened(value)
        override fun onSessionConfigFailed() = guarded { fail(R.string.failed) }
        override fun onSessionTerminated() = guarded {
            // Discovery may end while the established data path still works.
            // Once delivered, monitor the data path and the peer socket directly.
            // 发现会话结束后，已建立的数据路径可能仍然可用。路径就绪后直接监控该路径和对端套接字。
            if (!delivered) disconnected(Fault.DISCOVERY_ENDED)
        }
        override fun onMessageSendFailed(messageId: Int) = guarded {
            // The reply timer covers a lost request.
            // 请求丢失时由响应计时器处理。
            if (fixed && !host) return@guarded
            if (!delivered) fail(R.string.failed)
        }

        override fun onServiceDiscovered(peer: PeerHandle, info: ByteArray?, filters: List<ByteArray>?) = guarded {
            if (!host && selected == null) {
                selected = peer
                if (fixed) main.postDelayed(replyTimeout, 5000)
                enhanced = PeerProtocol.capability.contentEquals(info)
                discovery!!.sendMessage(peer, 1, PeerProtocol.request(enhanced))
            }
        }

        override fun onMessageReceived(peer: PeerHandle, message: ByteArray) = guarded {
            if (requested || (selected != null && selected != peer)) return@guarded
            if (host) {
                enhanced = when {
                    message.contentEquals(PeerProtocol.request(true)) -> true
                    message.contentEquals(PeerProtocol.request(false)) -> false
                    else -> return@guarded
                }
                selected = peer
                // Install the responder's network request before allowing B to initiate.
                // 先注册响应方的网络请求，再让 B 发起连接。
                request(peer)
                discovery!!.sendMessage(peer, 2, PeerProtocol.reply(enhanced))
            } else if (selected == peer && message.contentEquals(PeerProtocol.reply(enhanced))) {
                request(peer)
            }
        }
    }

    private fun request(peer: PeerHandle) {
        main.removeCallbacks(replyTimeout)
        val specifier = WifiAwareNetworkSpecifier.Builder(requireNotNull(discovery), peer)
            .setPskPassphrase(code)
        if (host) specifier.setPort(DATA_PORT).setTransportProtocol(6)
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier.build()).build()
        cm.requestNetwork(req, callback, main, 30000)
        requested = true
        progress()
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onUnavailable() = guarded { disconnected(Fault.DATA_UNAVAILABLE) }
        override fun onLost(network: Network) = guarded { disconnected(Fault.DATA_LOST) }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = guarded {
            val info = caps.transportInfo as? WifiAwareNetworkInfo ?: return@guarded
            if (Build.VERSION.SDK_INT >= 33) {
                frequencies(info.channelInfoList.orEmpty().map { it.channelFrequencyMhz }
                    .filter { it > 0 }.distinct())
            }
            remote = info.peerIpv6Addr?.takeIf { it.isLinkLocalAddress }
            dispatch(network)
        }

        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) = guarded {
            local = props.linkAddresses.map { it.address }.filterIsInstance<Inet6Address>()
                .firstOrNull { it.isLinkLocalAddress }
            dispatch(network)
        }

        private fun dispatch(network: Network) {
            val peer = remote ?: return
            val self = local ?: return
            if (delivered) return
            // LinkAddresses can lose their zone when parcelled. Use the scope of the
            // Aware peer, supplied by Android for this exact data path.
            // LinkAddress 经 Parcel 传递时可能丢失作用域。使用 Android 为当前路径提供的 Aware 对端作用域。
            val scope = peer.scopeId.takeIf { it > 0 } ?: self.scopeId
            if (scope <= 0) return
            delivered = true
            ready(network, Inet6Address.getByAddress(null, self.address, scope),
                Inet6Address.getByAddress(null, peer.address, scope))
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(replyTimeout)
        if (requested) runCatching { cm.unregisterNetworkCallback(callback) }
        runCatching { discovery?.close() }
        runCatching { session?.close() }
    }
}
