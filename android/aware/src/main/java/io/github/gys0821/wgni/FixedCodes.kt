package io.github.gys0821.wgni

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class SavedClassicProvider(val address: String, val alias: String = "") {
    fun label(): String = if (alias.isNotBlank()) "$alias ($address)" else address
}

// Separate encrypted credentials for each role, the relay PIN and saved
// Bluetooth Classic provider devices. No secret, discovery hash or peer
// address is stored in preferences, Intent extras, logs or backup-eligible files.
internal class FixedCodes(
    context: Context,
    private val key: () -> SecretKey = ::deviceKey
) {
    private val dir = context.noBackupFilesDir
    private fun file(host: Boolean) = AtomicFile(File(dir, if (host) "provider.code" else "receiver.code"))
    private fun contextBytes(host: Boolean) = if (host) byteArrayOf(1, 1) else byteArrayOf(1, 0)

    fun exists(host: Boolean) = file(host).baseFile.isFile

    private val pin = AtomicFile(File(dir, "relay.pin"))
    private val pinContext = byteArrayOf(1, 2)

    private val legacyClassicProvider = AtomicFile(File(dir, "classic.provider"))
    private val legacyClassicContext = byteArrayOf(1, 3)

    private val classicProviders = AtomicFile(File(dir, "classic.providers"))
    private val classicProvidersContext = byteArrayOf(1, 4)

    fun validPin(input: String) = input.length == 8 && input.all { it in '0'..'9' }
    fun hasPin() = pin.baseFile.isFile
    fun savePin(input: String) {
        require(validPin(input))
        encrypt(pin, pinContext, input)
    }
    fun readPin() = decrypt(pin, pinContext, 8).also { check(validPin(it)) }
    fun forgetPin() {
        pin.delete()
        check(!hasPin())
    }

    private data class ClassicStore(val selected: String?, val devices: List<SavedClassicProvider>)

    private fun sanitizeAlias(raw: String) =
        raw.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(32)

    private fun readClassicStore(): ClassicStore {
        if (classicProviders.baseFile.isFile) {
            val decoded = runCatching { decryptVariable(classicProviders, classicProvidersContext) }.getOrNull()
                ?: return ClassicStore(null, emptyList())
            val lines = decoded.split('\n')
            val selected = lines.firstOrNull()?.trim()?.uppercase()
                ?.takeIf { BluetoothAdapter.checkBluetoothAddress(it) }
            val seen = linkedSetOf<String>()
            val list = mutableListOf<SavedClassicProvider>()
            for (line in lines.drop(1)) {
                if (line.isBlank()) continue
                val tab = line.indexOf('\t')
                val addr = (if (tab >= 0) line.substring(0, tab) else line).trim().uppercase()
                if (!BluetoothAdapter.checkBluetoothAddress(addr) || !seen.add(addr)) continue
                val alias = if (tab >= 0) sanitizeAlias(line.substring(tab + 1)) else ""
                list.add(SavedClassicProvider(addr, alias))
            }
            val effectiveSelected = selected?.takeIf { it in seen } ?: list.firstOrNull()?.address
            return ClassicStore(effectiveSelected, list)
        }
        if (legacyClassicProvider.baseFile.isFile) {
            val addr = runCatching {
                decrypt(legacyClassicProvider, legacyClassicContext, 17).also {
                    check(BluetoothAdapter.checkBluetoothAddress(it))
                }
            }.getOrNull()
            if (addr != null) {
                val migrated = ClassicStore(addr, listOf(SavedClassicProvider(addr)))
                runCatching {
                    writeClassicStore(migrated)
                    legacyClassicProvider.delete()
                }
                return migrated
            }
        }
        return ClassicStore(null, emptyList())
    }

    private fun writeClassicStore(store: ClassicStore) {
        if (store.devices.isEmpty()) {
            classicProviders.delete()
            legacyClassicProvider.delete()
            return
        }
        val selected = store.selected?.takeIf { addr -> store.devices.any { it.address == addr } }
            ?: store.devices.first().address
        val payload = buildString {
            append(selected)
            for (device in store.devices) {
                append('\n').append(device.address).append('\t').append(sanitizeAlias(device.alias))
            }
        }
        encrypt(classicProviders, classicProvidersContext, payload)
        if (legacyClassicProvider.baseFile.isFile) legacyClassicProvider.delete()
    }

    fun hasClassicProvider() = readClassicStore().devices.isNotEmpty()

    fun readClassicProviders(): List<SavedClassicProvider> = readClassicStore().devices

    fun readSelectedClassicProvider(): SavedClassicProvider? {
        val store = readClassicStore()
        val addr = store.selected ?: return null
        return store.devices.firstOrNull { it.address == addr } ?: store.devices.firstOrNull()
    }

    fun readClassicProvider(): String? = readSelectedClassicProvider()?.address

    fun saveClassicProvider(address: String, alias: String? = null, select: Boolean = true) {
        val normalized = address.trim().uppercase()
        require(BluetoothAdapter.checkBluetoothAddress(normalized))
        val store = readClassicStore()
        val list = store.devices.toMutableList()
        val existingIndex = list.indexOfFirst { it.address == normalized }
        if (existingIndex >= 0) {
            val current = list[existingIndex]
            val nextAlias = if (alias != null) sanitizeAlias(alias) else current.alias
            list[existingIndex] = current.copy(alias = nextAlias)
        } else {
            if (list.size >= 32) {
                val dropIndex = list.indexOfFirst { it.address != store.selected }.takeIf { it >= 0 } ?: 0
                list.removeAt(dropIndex)
            }
            list.add(SavedClassicProvider(normalized, alias?.let(::sanitizeAlias).orEmpty()))
        }
        val nextSelected = if (select || store.selected == null) normalized else store.selected
        writeClassicStore(ClassicStore(nextSelected, list))
    }

    fun selectClassicProvider(address: String) {
        val normalized = address.trim().uppercase()
        val store = readClassicStore()
        if (store.devices.none { it.address == normalized }) return
        writeClassicStore(store.copy(selected = normalized))
    }

    fun renameClassicProvider(address: String, alias: String) {
        val normalized = address.trim().uppercase()
        val store = readClassicStore()
        val list = store.devices.map {
            if (it.address == normalized) it.copy(alias = sanitizeAlias(alias)) else it
        }
        if (list == store.devices) return
        writeClassicStore(store.copy(devices = list))
    }

    fun removeClassicProvider(address: String) {
        val normalized = address.trim().uppercase()
        val store = readClassicStore()
        val list = store.devices.filterNot { it.address == normalized }
        val nextSelected = if (store.selected == normalized) list.firstOrNull()?.address else store.selected
        writeClassicStore(ClassicStore(nextSelected, list))
    }

    fun forgetClassicProvider() {
        classicProviders.delete()
        legacyClassicProvider.delete()
        check(!hasClassicProvider())
    }

    fun save(host: Boolean, input: String) {
        encrypt(file(host), contextBytes(host), requireNotNull(PairCode.parseFixed(input)))
    }

    fun read(host: Boolean) =
        requireNotNull(PairCode.parseFixed(decrypt(file(host), contextBytes(host), 16)))

    private fun encrypt(target: AtomicFile, aad: ByteArray, code: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(aad)
        val iv = cipher.iv
        check(iv.size == 12)
        val encrypted = iv + cipher.doFinal(code.toByteArray())
        val stream = target.startWrite()
        try {
            stream.write(encrypted)
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
        // AtomicFile may only log an error if its final rename failed.
        check(target.readFully().contentEquals(encrypted))
    }

    private fun decrypt(target: AtomicFile, aad: ByteArray, size: Int): String {
        val bytes = target.readFully()
        check(bytes.size == 12 + 16 + size)
        return decryptBytes(bytes, aad)
    }

    private fun decryptVariable(target: AtomicFile, aad: ByteArray): String {
        val bytes = target.readFully()
        check(bytes.size >= 12 + 16)
        return decryptBytes(bytes, aad)
    }

    private fun decryptBytes(bytes: ByteArray, aad: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(aad)
        val plain = cipher.doFinal(bytes, 12, bytes.size - 12)
        return plain.decodeToString()
    }

    fun forget(host: Boolean) {
        file(host).delete()
        check(!exists(host))
    }
}

private fun deviceKey(): SecretKey {
    val alias = "wgni.fixed.v1"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(alias, null) as? SecretKey)?.let { return it }
    val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build()
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(spec)
        generateKey()
    }
}
