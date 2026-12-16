package io.github.gys0821.wgni

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.util.concurrent.TimeUnit

// B's last verified Classic address is only a connection hint. Even on a hit,
// both devices must authenticate with fresh nonces before opening the relay.
internal class ClassicMemory(
    private val context: Context,
    private val codes: FixedCodes = FixedCodes(context),
    private val now: () -> Long = System::currentTimeMillis
) {
    companion object {
        private const val TIME_DIGITS = 16
        private const val ADDRESS_LENGTH = 17
        private val lifetime = TimeUnit.DAYS.toMillis(7)
        private fun file(dir: File) = AtomicFile(File(dir, "receiver.classic"))

        internal fun clear(dir: File) {
            val record = file(dir)
            record.delete()
            check(!record.baseFile.exists())
        }
    }

    // Serialize with FixedCodes edits across instances. A delayed save from
    // an old connection must not repopulate a forgotten or replaced code.
    private fun associatedData(code: String): ByteArray? {
        val normalized = PairCode.parseFixed(code) ?: return null
        if (!codes.exists(false) || codes.read(false) != normalized) return null
        return byteArrayOf(1, 3) + normalized.toByteArray()
    }

    fun load(code: String): BluetoothDevice? = synchronized(ClassicMemory) {
        try {
            val dir = context.noBackupFilesDir
            val record = file(dir)
            if (!record.baseFile.isFile) return@synchronized null
            val aad = associatedData(code) ?: return@synchronized null
            val value = codes.decrypt(record, aad, TIME_DIGITS + ADDRESS_LENGTH)
            val saved = value.take(TIME_DIGITS).toLong(16)
            val time = now()
            if (saved !in 0..time || time - saved >= lifetime) {
                clear(dir)
                return@synchronized null
            }
            context.getSystemService(BluetoothManager::class.java)?.adapter
                ?.getRemoteDevice(value.drop(TIME_DIGITS))
        } catch (_: Exception) {
            null
        }
    }

    fun save(code: String, device: BluetoothDevice) = synchronized(ClassicMemory) {
        try {
            val address = device.address
            if (!BluetoothAdapter.checkBluetoothAddress(address)) return@synchronized
            val aad = associatedData(code) ?: return@synchronized
            val time = now().toString(16).padStart(TIME_DIGITS, '0')
            codes.encrypt(file(context.noBackupFilesDir), aad, time + address)
        } catch (_: Exception) {
            // An unavailable keystore or disk cannot interrupt a live tunnel.
        }
    }

    fun forget() = synchronized(ClassicMemory) { clear(context.noBackupFilesDir) }
}
