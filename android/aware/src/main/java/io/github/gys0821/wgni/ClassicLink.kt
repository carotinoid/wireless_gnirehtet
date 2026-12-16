package io.github.gys0821.wgni

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass.Device.Major
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import java.io.Closeable
import java.util.UUID

// Classic inquiry finds devices, not services. Resolve the code-specific SDP
// record before opening RFCOMM. Neither a name nor a bond proves identity.
// Android's unbonded socket is used only through BluetoothProtocol in Transfer.
@SuppressLint("MissingPermission")
internal class ClassicLink(
    private val context: Context,
    private val main: Handler,
    private val host: Boolean,
    private val service: UUID,
    private val progress: () -> Unit,
    private val ready: (BluetoothSocket) -> Unit,
    private val fail: (Fault, Exception?) -> Unit
) : Closeable {
    private val adapter = requireNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
    private var connector: BluetoothConnector = newConnector()
    private val target = ParcelUuid(service)
    private val nearby = linkedSetOf<BluetoothDevice>()
    private var registered = false
    private var scanning = false
    private var ownInquiry = false
    private var closed = false
    private var fallbackScan = false
    private var probing: BluetoothDevice? = null
    var provider: BluetoothDevice? = null
        private set

    private fun onConnectorFailure(fault: Fault, error: Exception?) {
        if (fallbackScan && fault == Fault.BT_CONNECT && !closed) {
            fallbackScan = false
            provider = null
            connector = newConnector()
            beginDiscovery()
        } else fail(fault, error)
    }

    private fun newConnector(): BluetoothConnector {
        return BluetoothConnector(main, { socket ->
            if (host) progress()
            ready(socket)
        }, ::onConnectorFailure)
    }

    fun start(resume: BluetoothDevice?, fallbackToScan: Boolean = false) {
        if (closed) return
        when {
            host -> connector.listen({ adapter.listenUsingInsecureRfcommWithServiceRecord("WGNI", service) })
            // A may no longer be discoverable. This still repeats SDP lookup,
            // both code proofs and the receiver's pinned sharing-window check.
            resume != null -> {
                fallbackScan = fallbackToScan
                connect(resume)
            }
            else -> beginDiscovery()
        }
    }

    private fun beginDiscovery() {
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_UUID)
        }
        // The Bluetooth system process has its own UID. Only accept
        // SDP results for a device found and queried by this attempt.
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        else context.registerReceiver(receiver, filter)
        registered = true
        scan.run()
    }

    private fun guarded(action: () -> Unit) {
        if (closed || !registered) return
        try {
            action()
        } catch (e: SecurityException) {
            fail(Fault.BT_PERMISSION, e)
        } catch (e: RuntimeException) {
            fail(Fault.BT_SCAN, e)
        }
    }

    // Let Android finish its inquiry before starting SDP. Some stacks queue
    // service queries behind discovery. Bound both waits if broadcasts are lost.
    private val scan = Runnable {
        guarded {
            scanning = true
            ownInquiry = !adapter.isDiscovering
            if (ownInquiry && !adapter.startDiscovery()) {
                ownInquiry = false
                scanning = false
                fail(Fault.BT_SCAN, null)
            } else main.postDelayed(inquiryTimeout, 16_000)
        }
    }

    private val inquiryTimeout = Runnable {
        guarded {
            if (scanning) {
                if (ownInquiry) adapter.cancelDiscovery()
                finishScan()
            }
        }
    }

    private fun finishScan() {
        main.removeCallbacks(inquiryTimeout)
        scanning = false
        ownInquiry = false
        queryNext()
    }

    private val probeTimeout = Runnable { guarded { queryNext() } }

    private fun queryNext() {
        main.removeCallbacks(probeTimeout)
        probing = null
        while (nearby.isNotEmpty()) {
            val next = nearby.first()
            nearby.remove(next)
            if (!next.fetchUuidsWithSdp()) continue
            probing = next
            main.postDelayed(probeTimeout, 7_000)
            return
        }
        // LinkService owns the overall deadline, including repeated inquiries.
        main.postDelayed(scan, 1_000)
    }

    @Suppress("DEPRECATION")
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = guarded {
            when (intent.action) {
                BluetoothDevice.ACTION_FOUND -> if (scanning) {
                    val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                        ?: return@guarded
                    if (device.type == BluetoothDevice.DEVICE_TYPE_LE) return@guarded
                    // Limit SDP work in a busy room. Android phones and tablets
                    // may provide no class information during initial inquiry.
                    val major = intent.getParcelableExtra<android.bluetooth.BluetoothClass>(
                        BluetoothDevice.EXTRA_CLASS)?.majorDeviceClass
                    if (major == null || major == Major.UNCATEGORIZED || major == Major.PHONE ||
                        major == Major.COMPUTER || major == Major.MISC) {
                        if (nearby.size < 32) nearby.add(device)
                    }
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> if (scanning) finishScan()
                BluetoothDevice.ACTION_UUID -> {
                    val expected = probing ?: return@guarded
                    if (intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) != expected)
                        return@guarded
                    val services = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID)
                    if (services?.any { it == target } == true) connect(expected)
                    else queryNext()
                }
            }
        }
    }

    private fun connect(device: BluetoothDevice) {
        stopDiscovery()
        provider = device
        progress()
        connector.connect { device.createInsecureRfcommSocketToServiceRecord(service) }
    }

    private fun stopDiscovery() {
        if (!registered) return
        registered = false
        main.removeCallbacks(scan)
        main.removeCallbacks(inquiryTimeout)
        main.removeCallbacks(probeTimeout)
        context.unregisterReceiver(receiver)
        if (ownInquiry) runCatching { adapter.cancelDiscovery() }
        nearby.clear()
        probing = null
        scanning = false
    }

    override fun close() {
        if (closed) return
        closed = true
        stopDiscovery()
        connector.close()
    }
}
