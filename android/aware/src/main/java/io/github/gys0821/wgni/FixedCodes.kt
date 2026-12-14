package io.github.gys0821.wgni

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

// One encrypted credential per role. Neither the secret nor its discovery hash
// is stored in preferences, Intent extras, logs or backup-eligible files.
// 每个角色单独加密保存一份凭据。固定代码及用于发现服务的哈希值均不写入偏好设置、Intent 附加数据、日志或可备份的文件。
internal class FixedCodes(
    context: Context,
    private val key: () -> SecretKey = ::deviceKey
) {
    private val dir = context.noBackupFilesDir
    private fun file(host: Boolean) = AtomicFile(File(dir, if (host) "provider.code" else "receiver.code"))
    private fun contextBytes(host: Boolean) = if (host) byteArrayOf(1, 1) else byteArrayOf(1, 0)

    fun exists(host: Boolean) = file(host).baseFile.isFile

    fun save(host: Boolean, input: String) {
        val code = requireNotNull(PairCode.parseFixed(input))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(contextBytes(host))
        val iv = cipher.iv
        check(iv.size == 12)
        val encrypted = iv + cipher.doFinal(code.toByteArray())
        val target = file(host)
        val stream = target.startWrite()
        try {
            stream.write(encrypted)
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
        // AtomicFile may only log an error if its final rename failed.
        // 最后一步重命名失败时，AtomicFile 可能只记录错误日志。
        check(target.readFully().contentEquals(encrypted))
    }

    fun read(host: Boolean): String {
        val bytes = file(host).readFully()
        check(bytes.size == 12 + 16 + 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(contextBytes(host))
        val plain = cipher.doFinal(bytes, 12, bytes.size - 12)
        return requireNotNull(PairCode.parseFixed(plain.decodeToString()))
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
