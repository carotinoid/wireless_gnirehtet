package io.github.gys0821.wgni

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_SCAN
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.os.Handler
import android.os.Looper
import io.github.gys0821.wgni.Transport.*
import java.io.Closeable
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers.getField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AssistSearchTest {
    private val app = RuntimeEnvironment.getApplication()
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val device = adapter.getRemoteDevice("12:34:56:78:9A:BC")
    private val main = Handler(Looper.getMainLooper())
    private val loop = shadowOf(main.looper)
    private val session = StandbySession()
    private val results = mutableListOf<Pair<Transport, Boolean>>()

    @Before fun enableBluetooth() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT, BLUETOOTH_SCAN)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
    }

    private fun search(resume: Boolean = true, token: StandbySession = session) =
        AssistSearch(app, main, token, 73L, true, if (resume) device else null, AWARE,
            protect = { error("unexpected IP socket") }) { method, ok ->
            assertSame(main.looper, Looper.myLooper())
            results.add(method to ok)
        }

    private fun connected(search: AssistSearch): Pair<Transfer, BluetoothSocket> {
        search.start(CLASSIC)
        assertFalse(adapter.isDiscovering)
        val probe = getField<Map<Transport, Any>>(search, "pending").getValue(CLASSIC)
        repeat(300) {
            loop.idle()
            val task = getField<Transfer?>(probe, "transfer")
            if (task != null) return task to getField<List<BluetoothSocket>>(task, "resources").single()
            Thread.sleep(10)
        }
        error("Missing Classic socket")
    }

    @Test fun authenticatedProbeSendsOnlyTargetAndRemembersProviderUntilClose() {
        val received = LinkedBlockingQueue<Transport>()
        val search = search()
        search.use {
            val (task, socket) = connected(search)
            assertNull(search.knownClassic)
            val streams = shadowOf(socket)
            val peer = PeerStream(Closeable {}, streams.outputStreamSink, streams.inputStreamFeeder)
            Transfer({ false }, { null }, {}, { _, _ -> }, enhanced = true, window = 73L,
                offers = setOf(CLASSIC), standby = session, onProbe = { received.add(it) }).use { host ->
                host.bluetooth(peer, true, CLASSIC, session.secret(CLASSIC), true)
                assertEquals(AWARE, received.poll(6, SECONDS))
                for (attempt in 1..300) {
                    loop.idle()
                    if (results.isNotEmpty()) break
                    Thread.sleep(10)
                }
                assertEquals(listOf(CLASSIC to true), results)
                assertEquals(device, search.knownClassic)
                assertFalse(socket.isConnected)
                assertTrue(search.methods.isEmpty())
                assertEquals(TrafficSample(), task.sample())
                assertEquals(TrafficSample(), host.sample())
            }
            search.start(CLASSIC)
            assertTrue(search.methods.isEmpty())
        }
        assertNull(search.knownClassic)
    }

    @Test fun radioFailureLeavesOtherHelperRunningUntilItsOwnDeadline() {
        search(resume = false).use { search ->
            repeat(2) {
                search.start(CLASSIC)
                search.start(CODED)
            }
            assertEquals(setOf(CLASSIC, CODED), search.methods)
            val probe = getField<Map<Transport, Any>>(search, "pending").getValue(CODED)
            val radio = getField<DirectReceiver>(probe, "radio")
            val link = getField<CodedLink>(radio, "link")
            val scans = getField<java.util.concurrent.ExecutorService>(link, "scans")
            scans.submit {}.get(3, SECONDS)
            val scanner = shadowOf(requireNotNull(adapter.bluetoothLeScanner))
            val callback = requireNotNull(scanner.activeScans.single().scanCallback())
            repeat(2) { callback.onScanFailed(3) }
            assertTrue(scans.awaitTermination(3, SECONDS))
            assertTrue(scanner.activeScans.isEmpty())
            assertEquals(setOf(CLASSIC), search.methods)
            assertTrue(adapter.isDiscovering)
            assertEquals(listOf(CODED to false), results)
            loop.idleFor(Duration.ofSeconds(28))
            assertEquals(listOf(CODED to false, CLASSIC to false), results)
            assertTrue(search.methods.isEmpty())
            assertFalse(adapter.isDiscovering)
            assertNull(search.knownClassic)
        }
    }

    @Test fun cancellationSuppressesQueuedSuccessAndAbortsBlockedAuthentication() {
        val search = search()
        search.use {
            val (task, socket) = connected(search)
            assertTrue(socket.isConnected)
            getField<() -> Unit>(task, "onProbeReady")()
            search.close()
            assertFalse(socket.isConnected)
            search.start(CODED)
            loop.idleFor(Duration.ofMinutes(1))
            assertTrue(search.methods.isEmpty())
            assertNull(search.knownClassic)
            assertTrue(results.isEmpty())
        }
    }

    @Test fun oldSessionNeverStartsInquiryOrFallsBackToOrdinaryTransfer() {
        search(false, StandbySession(ByteArray(StandbySession.SIZE))).use { search ->
            repeat(2) { search.start(CLASSIC) }
            assertTrue(search.methods.isEmpty())
            assertFalse(adapter.isDiscovering)
            assertEquals(listOf(CLASSIC to false), results)
        }
    }
}
