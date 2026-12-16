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

// Separate encrypted credentials for each role, the relay PIN and the last
// authenticated Classic provider address. No secret, discovery hash or peer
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

    private val classicProvider = AtomicFile(File(dir, "classic.provider"))
    private val classicContext = byteArrayOf(1, 3)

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

    fun hasClassicProvider() = classicProvider.baseFile.isFile
    fun saveClassicProvider(address: String) {
        val normalized = address.uppercase()
        require(BluetoothAdapter.checkBluetoothAddress(normalized))
        encrypt(classicProvider, classicContext, normalized)
    }
    fun readClassicProvider(): String? {
        if (!hasClassicProvider()) return null
        return runCatching {
            decrypt(classicProvider, classicContext, 17).also {
                check(BluetoothAdapter.checkBluetoothAddress(it))
            }
        }.getOrNull()
    }
    fun forgetClassicProvider() {
        classicProvider.delete()
        check(!hasClassicProvider())
    }

    fun save(host: Boolean, input: String) {
        encrypt(file(host), contextBytes(host), requireNotNull(PairCode.parseFixed(input)))
        if (!host) forgetClassicProvider()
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
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(aad)
        val plain = cipher.doFinal(bytes, 12, bytes.size - 12)
        return plain.decodeToString()
    }

    fun forget(host: Boolean) {
        file(host).delete()
        check(!exists(host))
        if (!host) forgetClassicProvider()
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
