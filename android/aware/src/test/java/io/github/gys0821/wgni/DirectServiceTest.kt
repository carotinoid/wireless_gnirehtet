package io.github.gys0821.wgni

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_SCAN
import android.bluetooth.*
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Network
import android.os.Looper
import android.os.ParcelUuid
import java.io.Closeable
import java.time.Duration
import javax.crypto.KeyGenerator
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowVpnService
import org.robolectric.util.ReflectionHelpers.getField
import org.robolectric.util.ReflectionHelpers.setField

// B uses the real WG03 handshake and packet pump. Only the Android radios,
// provider endpoint and VPN descriptor are substituted.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [BluetoothServiceTest.Routes::class])
class DirectServiceTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = shadowOf(Looper.getMainLooper())
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val device = adapter.getRemoteDevice("22:33:44:55:66:77")
    private val code = PairCode.generate()
    private val session = StandbySession()
    private val tun = TestTun()
    private val intent = Intent(app, LinkService::class.java)
        .putExtra("transport", "CLASSIC").putExtra("code", code)
    private val controller = Robolectric.buildService(LinkService::class.java, intent)
    private val service get() = controller.get()
    private val history get() = ConnectionLog(app).entries().asReversed()
    private val routes get() = Shadow.extract<BluetoothServiceTest.Routes>(service).updates

    @Before fun prepare() {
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

    private fun PeerStream.control(): Int {
        val raw = shadowOf(socket as BluetoothSocket)
        await { raw.outputStreamSink.available() > 0 }
        return input.readUnsignedByte()
    }

    private fun handshake(socket: BluetoothSocket, method: Transport, key: String, fixed: Boolean): PeerStream {
        val raw = shadowOf(socket)
        await { raw.outputStreamSink.available() > 0 }
        val peer = BluetoothProtocol.authenticate(PeerStream(socket, raw.outputStreamSink, raw.inputStreamFeeder),
            true, method, key, fixed)
        peer.output.apply {
            writeInt(0x57473033)
            writeLong(17)
            writeByte(6) // CLASSIC and CODED.
            write(session.bytes())
            flush()
        }
        assertEquals(1, peer.control()) // WINDOW_ACK on this radio.
        peer.output.writeInt(42)
        peer.output.flush()
        assertEquals(2, peer.control()) // WINDOW_READY only after TUN attachment.
        await { Link.message == R.string.active && Link.transport == method }
        return peer
    }

    private fun classic(fixed: Boolean = false): PeerStream {
        if (fixed) {
            val key = KeyGenerator.getInstance("AES").generateKey()
            val codes = FixedCodes(app) { key }
            codes.save(false, code)
            setField(service, "codes", codes)
            intent.putExtra("fixed", true)
        }
        service.onStartCommand(intent, 0, 1)
        getField<TunnelSession>(service, "tunnel").attempt().use { it.attach({ tun }) { _, _ -> } }
        shadowOf(device).setFetchUuidsWithSdpResult(true)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_FOUND).putExtra(BluetoothDevice.EXTRA_DEVICE, device))
        main.idle()
        adapter.cancelDiscovery()
        app.sendBroadcast(Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED))
        main.idle()
        val id = BluetoothProtocol.serviceId(Transport.CLASSIC, code, fixed)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_UUID).putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_UUID, arrayOf(ParcelUuid(id))))
        await { Link.inspect?.invoke()?.stage == Stage.TRANSFER }
        val task = getField<Transfer>(service, "transfer")
        val socket = synchronized(task) {
            getField<List<Closeable>>(task, "resources").filterIsInstance<BluetoothSocket>().single()
        }
        val peer = handshake(socket, Transport.CLASSIC, code, fixed)
        assertEquals(LogEvent.CONNECTED, history.last().event)
        assertEquals(setOf(Transport.CLASSIC, Transport.CODED), Link.switchOptions)
        assertNotNull(Link.switchTransport)
        return peer
    }

    private fun ping(peer: PeerStream) {
        peer.output.writeByte(1)
        peer.output.flush()
        // An optional BOOST hint has no acknowledgement. No WG02 request
        // or response is exchanged on this connection.
        var signal = peer.control()
        while (signal == 7) signal = peer.control()
        assertEquals(2, signal)
    }

    private fun lose(peer: PeerStream) {
        shadowOf(peer.socket as BluetoothSocket).inputStreamFeeder.close()
        await { Link.message == R.string.direct_recovery }
        assertFalse(tun.closed)
        assertNotNull(Link.switchTransport)
        assertEquals(emptyList<Network>(), routes.single())
    }

    private fun selectCoded(): CodedLink {
        requireNotNull(Link.switchTransport)(Transport.CODED)
        assertEquals(R.string.direct_switching, Link.message)
        assertEquals(Transport.CLASSIC, Link.transport)
        assertNull(Link.switchTransport)
        val move = getField<Any>(service, "receiverMove")
        val radio = getField<DirectReceiver>(move, "radio")
        assertEquals(Transport.CODED, radio.method)
        return getField(radio, "link")
    }

    private fun completeCoded(link: CodedLink) {
        val tunnel = getField<TunnelSession>(service, "tunnel")
        val socket = device.createInsecureL2capChannel(0x81)
        socket.connect()
        getField<() -> Unit>(link, "progress")()
        getField<(BluetoothSocket) -> Unit>(link, "ready")(socket)
        val key = session.secret(Transport.CODED)
        val peer = handshake(socket, Transport.CODED, key, false)
        assertSame(tunnel, getField<TunnelSession>(service, "tunnel"))
        assertEquals(LogEvent.SWITCHED, history.last().event)
        assertEquals(Transport.CODED, history.last().transport)
        assertTrue(history.all { it.session == history.first().session })
        assertTrue(history.any { it.event == LogEvent.DIRECT_REQUEST && it.transport == Transport.CODED })
        assertFalse(LogText(app).export(history).contains(key))
        assertFalse(tun.closed)
        val packet = ByteArray(28).apply { this[0] = 0x45; this[3] = 28; this[9] = 17; this[25] = 8 }
        peer.output.write(packet)
        peer.output.flush()
        await { tun.incoming.isNotEmpty() }
        assertArrayEquals(packet, tun.incoming.remove())
        main.idleFor(Duration.ofSeconds(91))
        assertEquals(R.string.active, Link.message)
        assertEquals(Transport.CODED, Link.transport)
    }

    @Test fun liveReceiverKeepsClassicUntilCodedIsReadyWithoutOldPathAck() {
        val peer = classic()
        val stale = getField<(Fault, Exception?) -> Unit>(getField<ClassicLink>(service, "link"), "fail")
        val link = selectCoded()
        ping(peer)
        assertTrue(routes.isEmpty())
        completeCoded(link)
        assertNull(routes.single())
        val current = requireNotNull(Link.switchTransport)
        stale(Fault.BT_LOST, null)
        assertSame(current, Link.switchTransport)
        assertEquals(R.string.active, Link.message)
    }

    @Test fun receiverSelectsCodedAfterClassicHasAlreadyDisconnected() {
        val peer = classic()
        val stale = requireNotNull(Link.switchTransport)
        lose(peer)
        val current = requireNotNull(Link.switchTransport)
        stale(Transport.CODED)
        assertSame(current, Link.switchTransport)
        completeCoded(selectCoded())
        assertEquals(listOf(emptyList<Network>(), null), routes)
    }

    @Test fun classicLossDuringCodedDiscoveryKeepsThePendingChoice() {
        val peer = classic()
        val link = selectCoded()
        shadowOf(peer.socket as BluetoothSocket).inputStreamFeeder.close()
        await { routes.isNotEmpty() }
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(R.string.direct_switching, Link.message)
        assertNull(Link.switchTransport)
        assertFalse(tun.closed)
        completeCoded(link)
        assertEquals(listOf(emptyList<Network>(), null), routes)
    }

    @Test fun silentDestinationTimesOutWithoutDetachingHealthyClassic() {
        val peer = classic()
        val since = requireNotNull(Link.activeSince)
        val first = getField<Transfer>(service, "transfer")
        val stale = requireNotNull(Link.switchTransport)
        val link = selectCoded()
        main.idleFor(Duration.ofSeconds(46))
        assertEquals(R.string.active, Link.message)
        assertEquals(Transport.CLASSIC, Link.transport)
        assertEquals(LogEvent.SWITCH_FAILED, history.last().event)
        val current = requireNotNull(Link.switchTransport)
        stale(Transport.CODED)
        assertSame(current, Link.switchTransport)
        assertEquals(since, Link.activeSince)
        assertSame(first, getField<Transfer>(service, "transfer"))
        assertTrue(routes.isEmpty())
        assertFalse(tun.closed)
        val late = device.createInsecureL2capChannel(0x81)
        late.connect()
        getField<(BluetoothSocket) -> Unit>(link, "ready")(late)
        assertFalse(late.isConnected)
        ping(peer)
    }

    @Test fun oneTimeRecoveryDeadlineClosesVpn() {
        lose(classic())
        main.idleFor(Duration.ofSeconds(89))
        assertFalse(tun.closed)
        main.idleFor(Duration.ofSeconds(1))
        assertTrue(tun.closed)
        assertNull(Link.provider)
        assertNull(Link.switchTransport)
        assertEquals(R.string.switch_failed, Link.message)
        assertEquals(LogEvent.LOST, history.last().event)
    }

    @Test fun fixedRecoveryDeadlineRestoresOrdinaryRetriesAndKeepsVpn() {
        lose(classic(fixed = true))
        main.idleFor(Duration.ofSeconds(90))
        assertNull(getField<StandbySession?>(service, "direct"))
        assertNull(Link.switchTransport)
        assertEquals(R.string.recovering, Link.message)
        assertTrue(Link.fixed)
        assertFalse(tun.closed)
        assertTrue(history.any { it.event == LogEvent.SWITCH_FAILED })
        assertEquals(LogEvent.RETRY, history.last().event)
    }
}
