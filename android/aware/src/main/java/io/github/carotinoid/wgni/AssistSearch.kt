package io.github.carotinoid.wgni

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.os.Handler
import java.io.Closeable
import java.net.Socket

// One search per requested switch. Each helper authenticates independently.
// Only the target's normal DirectReceiver can take over the VPN.
internal class AssistSearch(
    private val context: Context,
    private val main: Handler,
    private val session: StandbySession,
    private val window: Long,
    private val provider: BluetoothDevice?,
    private val target: Transport,
    private val protect: (Socket) -> Boolean,
    private val result: (Transport, Boolean) -> Unit
) : Closeable {
    private val tried = mutableSetOf<Transport>()
    private val pending = mutableMapOf<Transport, Probe>()
    private var closed = false
    val methods: Set<Transport> get() = pending.keys.toSet()
    private var completedClassic: ClassicStats? = null
    val classicStats: ClassicStats? get() = pending[Transport.CLASSIC]?.classicStats ?: completedClassic
    var scanBudget: ScanWindow? = null
    var previousService: java.util.UUID? = null
    var knownClassic: BluetoothDevice? = null
        private set

    fun start(method: Transport) {
        if (closed || method == Transport.AUTO || method == target || !tried.add(method)) return
        if (!session.supportsProbe) return result(method, false)
        val probe = Probe(method)
        pending[method] = probe
        probe.start()
    }

    fun stopBluetooth() {
        for (method in methods) {
            if (method.isBluetooth) {
                val probe = pending.remove(method) ?: continue
                if (method == Transport.CLASSIC) completedClassic = probe.classicStats ?: completedClassic
                probe.close()
            }
        }
    }

    private inner class Probe(private val method: Transport) : Closeable {
        private var transfer: Transfer? = null
        private val deadline = Runnable { finish(false) }
        private val radio = DirectReceiver(context, main, method, session.secret(method),
            if (method == Transport.CLASSIC) provider else null,
            stage = {}, frequencies = {}, open = {
                Transfer(protect = protect, establish = { null }, active = {},
                    enhanced = true, window = window, standby = session, probeTarget = target,
                    onProbeReady = { main.post { finish(true) } },
                    failure = { _, _ -> main.post { finish(false) } }
                ).also { transfer = it }
            }, failed = { _, _, _ -> finish(false) })

        val classicStats: ClassicStats? get() = radio.classicStats

        fun start() {
            if (method == Transport.CLASSIC) radio.previousService = previousService
            radio.scanBudget = scanBudget
            main.postDelayed(deadline, 28_000)
            radio.start()
        }

        private fun finish(ok: Boolean) {
            if (pending.remove(method) !== this) return
            if (method == Transport.CLASSIC) {
                completedClassic = classicStats
                if (ok) knownClassic = radio.provider
            }
            close()
            result(method, ok)
        }

        override fun close() {
            main.removeCallbacks(deadline)
            transfer?.close()
            radio.close()
        }
    }

    override fun close() {
        closed = true
        knownClassic = null
        completedClassic = null
        val running = pending.values.toList()
        pending.clear()
        running.forEach { it.close() }
    }
}
