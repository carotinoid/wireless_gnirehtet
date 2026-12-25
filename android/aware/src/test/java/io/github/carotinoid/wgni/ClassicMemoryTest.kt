package io.github.carotinoid.wgni

import android.Manifest.permission.BLUETOOTH_CONNECT
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.util.AtomicFile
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
    private val forkList = AtomicFile(app.noBackupFilesDir.resolve("classic.providers"))
    private val forkSingle = AtomicFile(app.noBackupFilesDir.resolve("classic.provider"))
    private var now = 1_800_000_000_000L
    private val memory = ClassicMemory(app, codes) { now }

    @Before fun setup() {
        shadowOf(app).grantPermissions(BLUETOOTH_CONNECT)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
    }

    @Test fun onlyAnExistingReceiverCodeCanOwnAnAddress() {
        val unsavedCode = PairCode.generate()
        memory.save(unsavedCode, device)
        codes.save(true, code)
        memory.save(code, device)
        assertFalse(file.exists())
        codes.save(false, code)
        memory.save(unsavedCode, other)
        assertFalse(file.exists())
        memory.save(code, device)
        assertNull(memory.load(unsavedCode))
        codes.forget(true)
        codes.save(false, code.lowercase())
        assertEquals(device, memory.load(code))
        memory.forget()
        assertFalse(file.exists())
        assertNull(memory.load(code))
        assertEquals(code, codes.read(false))
    }

    @Test fun encryptedHintsSurviveReopeningAndLastVerifiedAddressIsSelected() {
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
        assertEquals(listOf(other.address, device.address), memory.devices().map { it.address })
    }

    @Test fun formerSingleRecordSupportsEncryptedAliasesAndIndividualExpiration() {
        codes.save(false, code)
        val previous = now.toString(16).padStart(16, '0') + device.address
        codes.encrypt(AtomicFile(file), byteArrayOf(1, 3) + code.toByteArray(), previous)
        assertEquals(device, memory.load(code))
        now += TimeUnit.DAYS.toMillis(1)
        memory.add(other.address.lowercase(), "보조 기기")
        memory.select(device.address)
        memory.rename(device.address, "  Main\nPhone\t")
        assertEquals("Main Phone", memory.devices().first().alias)
        assertEquals(device, memory.load(code))
        assertFalse(file.readBytes().decodeToString().contains("Main Phone"))
        now += TimeUnit.DAYS.toMillis(6)
        assertEquals(other, memory.load(code))
        assertEquals("보조 기기", memory.devices().single().alias)
        memory.save(code, other)
        assertEquals("보조 기기", memory.devices().single().alias)
        memory.useSaved = false
        assertNull(ClassicMemory(app, codes) { now }.load(code))
        assertEquals(other.address, memory.devices().single().address)
        memory.useSaved = true
        assertEquals(other, memory.load(code))
        memory.remove(other.address)
        assertFalse(file.exists())
        assertEquals(code, codes.read(false))
    }

    private fun saveForkList() {
        codes.encrypt(forkSingle, byteArrayOf(1, 3), "88:99:AA:BB:CC:DD")
        codes.encrypt(forkList, byteArrayOf(1, 4), listOf(
            device.address.lowercase(), other.address + "\t보조 기기", "invalid\tIgnore",
            device.address + "\t Primary\tPhone ", device.address.lowercase() + "\tDuplicate"
        ).joinToString("\n"))
    }

    @Test fun importsSelectedForkProviderAndAliasesOnceWithoutChangingTheSavedConnectionChoice() {
        codes.save(false, code)
        saveForkList()
        assertNull(memory.load(replacement))
        assertFalse(file.exists())
        memory.useSaved = false
        assertNull(memory.load(code))
        val saved = memory.devices()
        assertEquals(listOf(device.address, other.address), saved.map { it.address })
        assertEquals(listOf("Primary Phone", "보조 기기"), saved.map { it.alias })
        assertTrue(saved.all { it.savedAt == now })
        assertFalse(forkList.baseFile.exists() || forkSingle.baseFile.exists())
        val ciphertext = file.readBytes().decodeToString()
        for (hint in saved) {
            assertFalse(ciphertext.contains(hint.address) || ciphertext.contains(hint.alias))
            assertFalse(hint.toString().contains(hint.address) || hint.toString().contains(hint.alias))
        }
        val reopened = ClassicMemory(app, FixedCodes(app) { key }) { now }
        assertFalse(reopened.useSaved)
        reopened.useSaved = true
        assertEquals(device, reopened.load(code))
        assertEquals(saved, reopened.devices())
        now += TimeUnit.DAYS.toMillis(7) - 1
        reopened.rename(device.address.lowercase(), "Updated")
        reopened.select(other.address)
        assertEquals(other, reopened.load(code))
        reopened.select(" " + device.address.lowercase())
        assertEquals("Updated", reopened.devices().first().alias)
        now++
        assertTrue(memory.devices().isEmpty())
        assertFalse(file.exists())
    }

    @Test fun migratesTheSingleForkHintOnlyAfterTheCodeIsVerifiedAndTheNewWriteSucceeds() {
        codes.save(false, code)
        codes.encrypt(forkSingle, byteArrayOf(1, 3), device.address)
        // Read the code and legacy hint, then simulate a locked key at re-encryption.
        var calls = 0
        val locked = FixedCodes(app) { check(++calls < 3); key }
        assertNull(ClassicMemory(app, locked) { now }.load(code))
        assertTrue(forkSingle.baseFile.exists())
        assertFalse(file.exists())
        assertEquals(device, memory.load(code))
        assertFalse(forkSingle.baseFile.exists())
        assertEquals("", memory.devices().single().alias)
        val migrated = file.readBytes()
        codes.save(false, replacement)
        file.writeBytes(migrated)
        assertNull(memory.load(replacement))
    }

    @Test fun newestStoreWinsAndDeletingItsFinalDeviceCannotRestoreAStaleHint() {
        codes.save(false, code)
        memory.add(device.address, "Current")
        saveForkList()
        assertEquals("Current", memory.devices().single().alias)
        memory.remove(device.address.lowercase())
        assertFalse(file.exists() || forkList.baseFile.exists() || forkSingle.baseFile.exists())
        assertNull(memory.load(code))

        saveForkList()
        val bytes = forkList.baseFile.readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        forkList.baseFile.writeBytes(bytes)
        assertNull(memory.load(code))
        memory.add(other.address, "Replacement")
        assertEquals(other, memory.load(code))
        assertFalse(forkList.baseFile.exists() || forkSingle.baseFile.exists())
    }

    @Test fun clearingOrReplacingAReceiverCodeDropsUnmigratedForkHintsToo() {
        saveForkList()
        assertTrue(memory.devices().isEmpty())
        codes.save(false, code)
        assertFalse(forkList.baseFile.exists() || forkSingle.baseFile.exists())
        saveForkList()
        codes.save(true, replacement)
        codes.forget(true)
        codes.save(false, code.lowercase())
        assertTrue(forkList.baseFile.isFile && forkSingle.baseFile.isFile)
        codes.save(false, replacement)
        assertTrue(memory.devices().isEmpty())
        assertFalse(forkList.baseFile.exists() || forkSingle.baseFile.exists())
        saveForkList()
        codes.forget(false)
        assertFalse(forkList.baseFile.exists() || forkSingle.baseFile.exists())
    }

    @Test fun providerListIsBoundedAndErasedWithTheReceiverCode() {
        codes.save(false, code)
        assertThrows(IllegalArgumentException::class.java) { memory.add("invalid", "") }
        repeat(33) {
            memory.add("22:33:44:55:66:" + it.toString(16).padStart(2, '0'), "가".repeat(40))
        }
        val saved = memory.devices()
        assertEquals(32, saved.size)
        assertEquals("22:33:44:55:66:20", saved.first().address)
        assertEquals("22:33:44:55:66:01", saved.last().address)
        assertTrue(saved.all { it.alias == "가".repeat(32) })
        memory.remove(saved.first().address)
        assertEquals(saved[1].address, memory.load(code)?.address)
        codes.save(false, replacement)
        assertFalse(file.exists())
        assertTrue(memory.devices().isEmpty())
        memory.add(device.address, "Primary")
        codes.forget(false)
        assertFalse(file.exists())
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
