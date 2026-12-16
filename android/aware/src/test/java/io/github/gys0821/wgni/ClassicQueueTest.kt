package io.github.gys0821.wgni

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_SCAN
import android.bluetooth.*
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.os.ParcelUuid
import java.io.Closeable
import java.time.Duration
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.util.ReflectionHelpers.getField

// Exercise B's real selection deadline, RFCOMM socket, WG03 exchange and TUN
// handover. Start on Coded so B has no remembered Classic device.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [BluetoothServiceTest.Routes::class])
class ClassicQueueTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = shadowOf(Looper.getMainLooper())
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val device = adapter.getRemoteDevice("22:33:44:55:66:77")
    private val code = PairCode.generate()
    private val session = StandbySession()
    private val key = session.secret(Transport.CLASSIC)
    private val uuid = ParcelUuid(BluetoothProtocol.serviceId(Transport.CLASSIC, key, false))
    private val tun = TestTun()
    private val intent = Intent(app, LinkService::class.java)
        .putExtra("transport", "CODED").putExtra("code", code)
    private val controller = Robolectric.buildService(LinkService::class.java, intent)
    private val service get() = controller.get()
    private val move get() = getField<Any>(service, "receiverMove")
    private val history get() = ConnectionLog(app).entries()

    @Before fun selectClassicFromCoded() {
        shadowOf(app.packageManager).apply {
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH, true)
            setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        }
        shadowOf(adapter).apply {
            setState(BluetoothAdapter.STATE_ON)
            setIsLeCodedPhySupported(true)
            setIsLeExtendedAdvertisingSupported(true)
        }
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        ShadowVpnService.setPrepareResult(null)
        controller.create()
        service.onStartCommand(intent, 0, 1)
        getField<TunnelSession>(service, "tunnel").attempt().use { it.attach({ tun }) { _, _ -> } }
        coded(getField(service, "link"), code)
        assertNull(getField<BluetoothDevice?>(service, "classicProvider"))
        requireNotNull(Link.switchTransport)(Transport.CLASSIC)
        assertTrue(adapter.isDiscovering)
        assertEquals(R.string.direct_switching, Link.message)
    }

    @After fun cleanup() {
        controller.destroy()
        main.idle()
        Link.transport = Transport.AWARE
        Link.show(R.string.idle)
    }

    private fun await(condition: () -> Boolean) {
        repeat(300) {
            main.idle()
            if (condition()) return
            Thread.sleep(10)
        }
        fail("State ${app.getString(Link.message)}, events ${history.map { it.event }}")
    }

    private fun handshake(socket: BluetoothSocket, method: Transport, secret: String) {
        val raw = shadowOf(socket)
        await { raw.outputStreamSink.available() > 0 }
        val peer = BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink, raw.inputStreamFeeder),
            true, method, secret, false)
        peer.output.apply {
            writeInt(0x57473033)
            writeLong(17)
            writeByte(6) // CLASSIC and CODED.
            write(session.bytes())
            flush()
        }
        await { raw.outputStreamSink.available() > 0 }
        assertEquals(1, peer.input.readUnsignedByte())
        peer.output.writeInt(42)
        peer.output.flush()
        await { raw.outputStreamSink.available() > 0 }
        assertEquals(2, peer.input.readUnsignedByte())
        await { Link.message == R.string.active && Link.transport == method }
        assertFalse(tun.closed)
    }

    private fun coded(link: CodedLink, secret: String) {
        val socket = device.createInsecureL2capChannel(0x81)
        socket.connect()
        getField<() -> Unit>(link, "progress")()
        getField<(BluetoothSocket) -> Unit>(link, "ready")(socket)
        handshake(socket, Transport.CODED, secret)
    }

    private fun broadcast(intent: Intent) {
        app.sendBroadcast(intent)
        main.idle()
    }

    private fun found(candidate: BluetoothDevice) {
        shadowOf(candidate).setFetchUuidsWithSdpResult(true)
        broadcast(Intent(BluetoothDevice.ACTION_FOUND).putExtra(BluetoothDevice.EXTRA_DEVICE, candidate))
    }

    private fun inquiry() {
        found(device)
        adapter.cancelDiscovery()
        broadcast(Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED))
    }

    private fun reply(serviceId: ParcelUuid = uuid) {
        broadcast(Intent(BluetoothDevice.ACTION_UUID).putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_UUID, arrayOf(serviceId)))
    }

    private fun finishClassic(expected: ClassicStats) {
        val candidate = move
        await { getField<Transfer?>(candidate, "task") != null }
        val task = getField<Transfer>(candidate, "task")
        val socket = synchronized(task) {
            getField<List<Closeable>>(task, "resources").filterIsInstance<BluetoothSocket>().single()
        }
        // Check the UUID actually passed to Android, including the case where
        // the discovery result contained only the previous service record.
        assertEquals(uuid, getField<ParcelUuid>(socket, "mUuid"))
        assertEquals(Transport.CODED, Link.transport)
        assertEquals(expected, Link.inspect?.invoke()?.classic)
        handshake(socket, Transport.CLASSIC, key)
        assertEquals(device, getField<BluetoothDevice?>(service, "classicProvider"))
        assertEquals(LogEvent.SWITCHED, history.first().event)
        assertEquals(expected, history.first().snapshot?.classic)
    }

    @Test fun fourthDeviceIsQueriedEvenWhenThreeEarlierDevicesNeverReply() {
        val silent = (1..3).map { adapter.getRemoteDevice("11:23:45:67:89:0$it") }
        silent.forEach(::found)
        found(device)
        // The inquiry completion broadcast also went missing.
        main.idleFor(Duration.ofMillis(20_500))
        assertEquals(listOf(1, 1, 1), silent.map { shadowOf(it).fetchUuidsWithSdpCount })
        assertEquals(1, shadowOf(device).fetchUuidsWithSdpCount)
        reply()
        finishClassic(ClassicStats(found = 4, queried = 4, matched = true))
    }

    @Test fun previousSdpRecordIsOnlyAHintForTheCurrentAuthenticatedService() {
        inquiry()
        val previous = ParcelUuid(BluetoothProtocol.serviceId(Transport.CLASSIC, code, false))
        assertNotEquals(uuid, previous)
        reply(previous)
        assertNull(getField<Transfer?>(move, "task"))
        main.idleFor(Duration.ofSeconds(2))
        finishClassic(ClassicStats(found = 1, queried = 1, missed = 1, reused = true))
    }

    @Test fun lateCurrentSdpRecordDuringSecondInquiryStillCompletesHandover() {
        inquiry()
        main.idleFor(Duration.ofSeconds(8))
        assertTrue(adapter.isDiscovering)
        reply()
        assertFalse(adapter.isDiscovering)
        finishClassic(ClassicStats(found = 1, queried = 1, timedOut = 1, matched = true, late = true))
    }

    @Test fun stalledRememberedDeviceFallsBackToInquiryWithinTheSameSelection() {
        inquiry()
        reply()
        val success = ClassicStats(found = 1, queried = 1, matched = true)
        finishClassic(success)
        requireNotNull(Link.switchTransport)(Transport.CODED)
        coded(getField(getField<DirectReceiver>(move, "radio"), "link"), session.secret(Transport.CODED))

        requireNotNull(Link.switchTransport)(Transport.CLASSIC)
        assertFalse(adapter.isDiscovering)
        val known = move
        await { getField<Transfer?>(known, "task") != null }
        assertEquals(ClassicStats(reused = true), Link.inspect?.invoke()?.classic)
        // The remembered socket never completes the mutual proof.
        main.idleFor(Duration.ofSeconds(25))
        assertNull(getField<BluetoothDevice?>(service, "classicProvider"))
        assertTrue(adapter.isDiscovering)
        assertEquals(R.string.direct_switching, Link.message)
        assertTrue(history.any { it.event == LogEvent.CLASSIC_SEARCH && it.snapshot?.classic?.reused == true })
        inquiry()
        assertEquals(2, shadowOf(device).fetchUuidsWithSdpCount)
        reply()
        finishClassic(success)
    }
}
