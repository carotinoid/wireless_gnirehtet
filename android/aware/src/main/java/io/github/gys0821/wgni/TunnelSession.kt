package io.github.gys0821.wgni

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

// poll() waits briefly. Both packet operations are nonblocking.
// poll() 会短暂等待。数据包的读写均为非阻塞操作。
internal interface TunDevice : Closeable {
    fun poll(): Boolean
    fun read(packet: ByteArray): Int
    fun write(packet: ByteArray, size: Int)
}

internal class AndroidTun(private val tun: ParcelFileDescriptor) : TunDevice {
    private val fd = tun.fileDescriptor
    private val pollSet = arrayOf(StructPollfd().apply {
        this.fd = tun.fileDescriptor
        events = OsConstants.POLLIN.toShort()
    })

    override fun poll() = try {
        Os.poll(pollSet, 500) > 0
    } catch (e: ErrnoException) {
        if (e.errno != OsConstants.EINTR) throw e
        false
    }

    override fun read(packet: ByteArray): Int {
        while (true) {
            try {
                val size = Os.read(fd, packet, 0, packet.size)
                if (size <= 0) throw IOException("VPN closed")
                return size
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EAGAIN) return 0
                if (e.errno != OsConstants.EINTR) throw e
            }
        }
    }

    override fun write(packet: ByteArray, size: Int) {
        try {
            if (Os.write(fd, packet, 0, size) != size) throw IOException("Partial VPN packet")
        } catch (e: ErrnoException) {
            // Drop a full packet if the TUN queue is full. Never split it.
            // TUN 队列已满时丢弃整个数据包，不拆包。
            if (e.errno != OsConstants.EAGAIN) throw e
        }
    }

    override fun close() = tun.close()
}

// B owns one VPN for the whole user session. Each peer connection gets a
// short-lived handle. Closing a stale handle cannot detach a later connection.
// B 在整个用户会话中使用同一个 VPN。每次连接都分配一个短期句柄，关闭旧句柄不会断开后续连接。
internal class TunnelSession(private val failure: (Fault, Exception?) -> Unit) : Closeable {
    private val state = Any()
    private val opening = Any()
    private var closed = false
    private var tun: TunDevice? = null
    private var current: Attempt? = null
    private var output: ((ByteArray, Int) -> Unit)? = null
    private var flush: CountDownLatch? = null

    fun attempt() = synchronized(state) {
        check(!closed && current == null)
        Attempt().also { current = it }
    }

    inner class Attempt : Closeable {
        private fun checkCurrent() {
            if (current !== this) throw IOException("Detached VPN")
        }

        // Only worker threads wait for a competing establish() or the reader.
        // A user stop can invalidate this handle during either operation.
        // 只有工作线程会等待并发的 establish() 调用或读取线程。用户在任一过程中停止连接都会使该句柄失效。
        fun attach(open: () -> TunDevice?, send: (ByteArray, Int) -> Unit) = synchronized(opening) {
            val first = synchronized(state) {
                checkCurrent()
                check(output == null)
                tun == null
            }
            val device = if (first) open() ?: throw IOException("VPN denied") else null
            val ready = if (first) null else CountDownLatch(1)
            synchronized(state) {
                if (current !== this) {
                    device?.close()
                    throw IOException("Detached VPN")
                }
                output = send
                flush = ready
                if (device != null) {
                    tun = device
                    thread(name = "WGNI TUN") { readPackets(device) }
                }
            }
            ready?.await()
            synchronized(state) { checkCurrent() }
        }

        fun write(packet: ByteArray, size: Int) = synchronized(state) {
            checkCurrent()
            check(output != null && flush == null)
            checkNotNull(tun).write(packet, size)
        }

        override fun close() {
            synchronized(state) {
                if (current === this) disconnect()
            }
        }
    }

    private fun readPackets(device: TunDevice) {
        val packet = ByteArray(65535)
        var dropped = 0
        try {
            while (true) {
                val readable = dropped > 0 || device.poll()
                val size: Int
                val send = synchronized(state) {
                    if (closed) return
                    val ready = flush
                    size = if (readable || ready != null) device.read(packet) else 0
                    if (ready == null) {
                        dropped = 0
                        output
                    } else {
                        // Drain any backlog before switching peers. Bound the
                        // drain so a continuously busy app cannot starve recovery.
                        // 切换对端前清理积压的数据包。限制清理数量，避免应用持续发送数据导致连接无法恢复。
                        if (size == 0 || ++dropped >= 1024) {
                            flush = null
                            dropped = 0
                            ready.countDown()
                        }
                        null
                    }
                }
                // Disconnected reads are discarded. Socket writes must never
                // block disconnect(), and can only target the original peer.
                // 断开期间丢弃读到的数据包。套接字写入只能发往原对端，且不得阻塞 disconnect()。
                if (size > 0) send?.invoke(packet, size)
            }
        } catch (e: Exception) {
            if (synchronized(state) { !closed }) {
                failure(Fault.VPN_READ, e)
                close()
            }
        }
    }

    fun disconnect() = synchronized(state) {
        current = null
        output = null
        flush?.countDown()
        flush = null
    }

    override fun close() = synchronized(state) {
        closed = true
        disconnect()
        runCatching { tun?.close() }
        tun = null
    }
}
