package io.github.gys0821.wgni

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClassicMemoryTest {
    private val app = RuntimeEnvironment.getApplication()
    private val adapter = requireNotNull(app.getSystemService(BluetoothManager::class.java)?.adapter)
    private val device = adapter.getRemoteDevice("12:34:56:78:9A:BC")
    private val other = adapter.getRemoteDevice("22:33:44:55:66:77")
    private val code = "ABCD1234EFGH5678"
    private val replacement = "ABCD2345EFGH6789"
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val codes = FixedCodes(app) { key }
    private val file = app.noBackupFilesDir.resolve("receiver.classic")
    private var now = 1_800_000_000_000L
    private val memory = ClassicMemory(app, codes) { now }

    @Before fun setup() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
    }

    @Test fun onlyAnExistingReceiverCodeCanOwnAnAddress() {
        val oneTime = PairCode.generate()
        memory.save(oneTime, device)
        codes.save(true, code)
        memory.save(code, device)
        assertFalse(file.exists())
        codes.save(false, code)
        memory.save(oneTime, other)
        assertFalse(file.exists())
        memory.save(code, device)
        assertNull(memory.load(oneTime))
        codes.forget(true)
        codes.save(false, code.lowercase())
        assertEquals(device, memory.load(code))
        memory.forget()
        assertFalse(file.exists())
        assertNull(memory.load(code))
        assertEquals(code, codes.read(false))
    }

    @Test fun encryptedHintSurvivesReopeningAndOnlyLastVerifiedAddressIsKept() {
        codes.save(false, code)
        memory.save(code, device)
        val first = file.readBytes()
        assertFalse(first.decodeToString().contains(code))
        assertFalse(first.decodeToString().contains(device.address))
        val reopened = ClassicMemory(app, FixedCodes(app) { key }) { now }
        assertEquals(device, reopened.load(code))
        reopened.save(code, device)
        assertFalse(first.contentEquals(file.readBytes()))
        reopened.save(code, other)
        assertEquals(other, memory.load(code))
    }

    @Test fun delayedWritesAndRestoredRecordsCannotCrossReceiverChanges() {
        codes.save(false, code)
        memory.save(code, device)
        val old = file.readBytes()
        val editor = FixedCodes(app) { key }
        editor.save(false, replacement)
        assertFalse(file.exists())
        memory.save(code, device)
        assertFalse(file.exists())
        file.writeBytes(old)
        assertNull(memory.load(replacement))
        assertNull(memory.load(code))
        memory.save(replacement, other)
        memory.save(code, device)
        assertEquals(other, memory.load(replacement))
        editor.forget(false)
        memory.save(replacement, other)
        assertFalse(file.exists())
        assertNull(memory.load(replacement))
    }

    @Test fun readsNeverExtendSevenDayLifetimeAndFutureDatesAreRejected() {
        codes.save(false, code)
        memory.save(code, device)
        now += TimeUnit.DAYS.toMillis(7) - 1
        assertEquals(device, memory.load(code))
        now++
        assertNull(memory.load(code))
        assertFalse(file.exists())
        memory.save(code, device)
        now--
        assertNull(memory.load(code))
        assertFalse(file.exists())
    }

    @Test fun tamperingTruncationAndKeyFailureAreCacheMisses() {
        codes.save(false, code)
        memory.save(code, device)
        val locked = ClassicMemory(app, FixedCodes(app) { error("Unavailable") }) { now }
        assertNull(locked.load(code))
        locked.save(code, other)
        assertEquals(device, memory.load(code))
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertNull(memory.load(code))
        file.writeBytes(bytes.copyOf(5))
        assertNull(memory.load(code))
        assertEquals(code, codes.read(false))
    }
}
