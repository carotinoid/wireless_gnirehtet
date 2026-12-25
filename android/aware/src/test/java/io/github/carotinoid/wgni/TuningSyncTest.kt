package io.github.carotinoid.wgni

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice.PHY_LE_CODED_MASK
import android.bluetooth.BluetoothDevice.PHY_OPTION_S2
import android.bluetooth.BluetoothDevice.PHY_OPTION_S8
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [TuningSyncTest.Radio::class, TuningSyncTest.Commands::class])
class TuningSyncTest {
    @Implements(BluetoothManager::class)
    class Radio : ShadowBluetoothManager() {
        var server: BluetoothGattServer? = null
        var replay: android.bluetooth.BluetoothDevice? = null

        @Implementation fun openGattServer(context: Context, callback: BluetoothGattServerCallback): BluetoothGattServer? {
            if (server != null) replay?.let {
                callback.onConnectionStateChange(it, android.bluetooth.BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            }
            return server
        }
    }

    @Implements(BluetoothGattServer::class)
    class Commands {
        val requests = mutableListOf<List<Int>>()
        @Implementation fun setPreferredPhy(device: android.bluetooth.BluetoothDevice, tx: Int, rx: Int, option: Int) {
            requests.add(listOf(tx, rx, option))
        }
        @Implementation fun close() {}
    }

    private val local = InetAddress.getByName("127.0.0.1")
    private val window = 42L
    private val methods = setOf(Transport.AWARE, Transport.CLASSIC, Transport.CODED)

    private fun server() = ServerSocket(0, 4, local).apply { soTimeout = 3000 }

    @Test fun standbySessionTuningMarkerPreservesProbeAndLegacyCompat() {
        val legacy = StandbySession(allowTuning = false)
        assertTrue(legacy.supportsProbe)
        assertFalse(legacy.supportsTuning)
        assertEquals(StandbySession.SIZE, legacy.bytes().size)

        val tuning = StandbySession(allowTuning = true)
        assertTrue(tuning.supportsProbe)
        assertTrue(tuning.supportsTuning)
        assertEquals(StandbySession.SIZE, tuning.bytes().size)
        assertTrue(tuning.matches(StandbySession(tuning.bytes())))
    }

    @Test fun wg03TransferSyncsCustomTuningAndAppliesToProviderAndReceiver() {
        val custom = SyncTuning(
            heartbeatIdleSec = 35,
            classicBatchBytes = 2048,
            classicCoalesceTenthsMs = 5,
            codedPhy = 2,
            btMaxRecordBytes = 4096,
            awareTcpNoDelay = false,
            nonCodedDownloadSplitBytes = 1024,
            syncedVpnMtu = 1280
        )
        val token = StandbySession(allowTuning = true)
        val hostResults = LinkedBlockingQueue<Pair<SyncTuning, Boolean>>()
        val guestResults = LinkedBlockingQueue<Pair<SyncTuning, Boolean>>()
        val hostEvents = LinkedBlockingQueue<String>()
        val guestEvents = LinkedBlockingQueue<String>()
        val relay = server()
        val peerServer = server()
        val host = Transfer(
            protect = { false }, establish = { null },
            active = { hostEvents.add("active") },
            failure = { f, _ -> hostEvents.add(f.name) },
            enhanced = true, window = window, offers = methods, standby = token,
            allowTuning = true,
            onTuning = { t, s -> hostResults.add(t to s) }
        )
        val receiver = Transfer(
            protect = { true }, establish = { null },
            active = { guestEvents.add("active") },
            failure = { f, _ -> guestEvents.add(f.name) },
            enhanced = true, window = window, standby = token,
            beforeAttach = { false },
            allowTuning = true, localTuning = custom,
            onTuning = { t, s -> guestResults.add(t to s) }
        )
        try {
            val relayWorker = thread(isDaemon = true) {
                relay.accept().use { sock ->
                    DataOutputStream(sock.getOutputStream()).writeInt(99)
                    Thread.sleep(300)
                }
            }
            receiver.connect(InetSocketAddress(local, peerServer.localPort)) {}
            val accepted = peerServer.accept()
            host.bridge(accepted, relay.localPort)
            assertEquals(custom to true, guestResults.poll(3, SECONDS))
            assertEquals(custom to true, hostResults.poll(3, SECONDS))
            assertEquals(custom, receiver.activeTuning)
            assertTrue(receiver.tuningSynced)
            assertEquals(custom, host.activeTuning)
            assertTrue(host.tuningSynced)
            relayWorker.join(2000)
        } finally {
            host.close()
            receiver.close()
            relay.close()
            peerServer.close()
        }
    }

    @Test fun legacyProviderFallbackLeavesSyncedFalseWithoutError() {
        val custom = SyncTuning(codedPhy = 2, syncedVpnMtu = 1280)
        val token = StandbySession(allowTuning = false)
        val hostResults = LinkedBlockingQueue<Pair<SyncTuning, Boolean>>()
        val guestResults = LinkedBlockingQueue<Pair<SyncTuning, Boolean>>()
        val relay = server()
        val peerServer = server()
        val host = Transfer(
            protect = { false }, establish = { null },
            active = {}, failure = { _, _ -> },
            enhanced = true, window = window, offers = methods, standby = token,
            allowTuning = false,
            onTuning = { t, s -> hostResults.add(t to s) }
        )
        val receiver = Transfer(
            protect = { true }, establish = { null },
            active = {}, failure = { _, _ -> },
            enhanced = true, window = window, standby = token,
            beforeAttach = { false },
            allowTuning = true, localTuning = custom,
            onTuning = { t, s -> guestResults.add(t to s) }
        )
        try {
            thread(isDaemon = true) {
                relay.accept().use { sock ->
                    DataOutputStream(sock.getOutputStream()).writeInt(7)
                    Thread.sleep(200)
                }
            }
            receiver.connect(InetSocketAddress(local, peerServer.localPort)) {}
            host.bridge(peerServer.accept(), relay.localPort)
            assertEquals(SyncTuning.DEFAULT to false, guestResults.poll(3, SECONDS))
            assertEquals(SyncTuning.DEFAULT to false, hostResults.poll(3, SECONDS))
            assertFalse(receiver.tuningSynced)
            assertFalse(host.tuningSynced)
        } finally {
            host.close()
            receiver.close()
            relay.close()
            peerServer.close()
        }
    }

    @Test fun bluetoothAuthNegotiatesTuningMarkerAndRespectsMaxRecordCap() {
        class Pipe : OutputStream() {
            val chunks = LinkedBlockingQueue<ByteArray>()
            override fun write(b: Int) = write(byteArrayOf(b.toByte()))
            override fun write(b: ByteArray, off: Int, len: Int) {
                chunks.add(b.copyOfRange(off, off + len))
            }
            val input = object : InputStream() {
                private var current = byteArrayOf().inputStream()
                private fun ensure(): InputStream {
                    if (current.available() == 0) current = chunks.poll(2, SECONDS)!!.inputStream()
                    return current
                }
                override fun read() = ensure().read()
                override fun read(b: ByteArray, off: Int, len: Int) = ensure().read(b, off, len)
            }
        }
        val toA = Pipe()
        val toB = Pipe()
        val rawA = PeerStream(Closeable {}, toA.input, toB)
        val rawB = PeerStream(Closeable {}, toB.input, toA)
        val hostFuture = java.util.concurrent.FutureTask {
            BluetoothProtocol.authenticate(rawA, true, Transport.CODED, "ABCDEFGHJKLMNPQR", tuning = true)
        }
        thread(isDaemon = true) { hostFuture.run() }
        val b = BluetoothProtocol.authenticate(rawB, false, Transport.CODED, "ABCDEFGHJKLMNPQR", tuning = true)
        val a = hostFuture.get(3, SECONDS)
        assertTrue(a.supportsTuning)
        assertTrue(b.supportsTuning)

        a.setMaxRecord(1024)
        val data = ByteArray(2500) { it.toByte() }
        a.output.write(data)
        assertEquals(3, toB.chunks.size)
        val sizes = toB.chunks.map { it.size }
        assertTrue(sizes.all { it <= 1024 + BluetoothProtocol.RECORD_OVERHEAD })
        val received = ByteArray(2500)
        DataInputStream(b.input).readFully(received)
        assertArrayEquals(data, received)
    }

    @Test fun codedProviderPhyRespectsExplicitS2WhileDefaultStaysS8() {
        val app = RuntimeEnvironment.getApplication()
        val manager = requireNotNull(app.getSystemService(BluetoothManager::class.java))
        val radio = Shadow.extract<Radio>(manager)
        val adapter = requireNotNull(manager.adapter)
        val device = adapter.getRemoteDevice("02:00:00:00:00:09")
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(adapter).setIsLeCodedPhySupported(true)
        val server = Shadow.newInstanceOf(BluetoothGattServer::class.java)
        val cmds = Shadow.extract<Commands>(server)
        radio.server = server
        radio.replay = device
        val main = Handler(Looper.getMainLooper())
        val loop = shadowOf(main.looper)

        val reports = mutableListOf<Pair<Int, Boolean>>()
        val phy = CodedProviderPhy(app, main, device) { coding, ok -> reports.add(coding to ok) }
        try {
            phy.setPreferredCoding(2)
            phy.request(8)
            repeat(200) {
                loop.idle()
                if (reports.isNotEmpty()) return@repeat
                Thread.sleep(10)
            }
            assertEquals(listOf(2 to true), reports)
            assertEquals(listOf(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, PHY_OPTION_S2), cmds.requests.single())
        } finally {
            phy.close()
        }

        val defaultReports = mutableListOf<Pair<Int, Boolean>>()
        val cmds2 = Shadow.extract<Commands>(Shadow.newInstanceOf(BluetoothGattServer::class.java).also { radio.server = it })
        val defaultPhy = CodedProviderPhy(app, main, device) { coding, ok -> defaultReports.add(coding to ok) }
        try {
            defaultPhy.request(2)
            repeat(200) {
                loop.idle()
                if (defaultReports.isNotEmpty()) return@repeat
                Thread.sleep(10)
            }
            assertEquals(listOf(8 to true), defaultReports)
            assertEquals(listOf(PHY_LE_CODED_MASK, PHY_LE_CODED_MASK, PHY_OPTION_S8), cmds2.requests.single())
        } finally {
            defaultPhy.close()
        }
    }
}
