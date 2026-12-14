package io.github.gys0821.wgni

import android.system.ErrnoException
import android.system.OsConstants

internal enum class Fault(val message: Int) {
    AWARE_SESSION(R.string.aware_session),
    DISCOVERY_ENDED(R.string.discovery_ended),
    DATA_UNAVAILABLE(R.string.data_unavailable),
    DATA_LOST(R.string.data_lost),
    HEARTBEAT(R.string.heartbeat_timeout),
    REMOTE_STOP(R.string.remote_stop),
    WINDOW_CHANGED(R.string.window_changed),
    LISTEN(R.string.listen_error),
    ACCEPT(R.string.accept_error),
    PEER_CHECK(R.string.peer_error),
    NETWORK_BIND(R.string.bind_error),
    VPN_PROTECT(R.string.protect_error),
    TCP_CONNECT(R.string.connect_error),
    RELAY_CONNECT(R.string.relay_error),
    RELAY_ID(R.string.relay_id_error),
    RELAY_READ(R.string.relay_io_error),
    RELAY_WRITE(R.string.relay_io_error),
    SEND_ID(R.string.peer_io_error),
    RECEIVE_ID(R.string.receive_id_error),
    DNS_CONFIG(R.string.dns_config_error),
    VPN_START(R.string.vpn_start_error),
    VPN_ROUTE(R.string.vpn_route_error),
    VPN_READ(R.string.vpn_io_error),
    VPN_WRITE(R.string.vpn_io_error),
    PEER_READ(R.string.peer_io_error),
    PEER_WRITE(R.string.peer_io_error);

    // Only show the failing operation, exception type and errno. Exception messages
    // and stack traces can include IP addresses or other connection details.
    // 只显示失败的操作、异常类型和 errno。异常消息和堆栈跟踪可能包含 IP 地址或其他连接信息。
    fun diagnostic(host: Boolean, error: Exception? = null): String = buildString {
        append(if (host) "A" else "B").append(" · ").append(name)
        if (error != null) {
            append(" · ").append(error.javaClass.simpleName)
            val errno = generateSequence<Throwable>(error) { it.cause }
                .take(5).filterIsInstance<ErrnoException>().firstOrNull()?.errno
            if (errno != null) append(" · ").append(OsConstants.errnoName(errno) ?: errno)
        }
    }
}
