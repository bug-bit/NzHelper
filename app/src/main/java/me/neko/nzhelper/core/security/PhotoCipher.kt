package me.neko.nzhelper.core.security

import android.content.Context
import androidx.core.content.edit
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 图片独立加密：密钥与备份密码解耦，并随备份数据一起保存，
 * 因此修改备份密码不会导致已上传的云端图片无法解密。
 */
object PhotoCipher {

    private const val PREFS = "photo_key_prefs"
    private const val KEY_IMAGE = "image_key"
    private const val MAGIC = "NZI1"
    private const val IV_LEN = 12
    private const val TAG_BITS = 128
    private const val KEY_LEN = 32

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun getImageKeyBase64(context: Context): String {
        val stored = prefs(context).getString(KEY_IMAGE, null)
        if (stored != null) {
            when (val result = KeystoreCrypto.unwrap(stored)) {
                is KeystoreCrypto.Unwrap.Ok -> return String(result.value, Charsets.UTF_8)
                is KeystoreCrypto.Unwrap.Err -> Unit
            }
        }
        val bytes = ByteArray(KEY_LEN).also { SecureRandom().nextBytes(it) }
        val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        prefs(context).edit { putString(KEY_IMAGE, KeystoreCrypto.encryptString(b64)) }
        return b64
    }

    /** 仅当本机还没有可用密钥时采纳备份携带的密钥（新设备恢复场景）。 */
    fun adoptImageKeyIfAbsent(context: Context, keyBase64: String?): Boolean {
        if (keyBase64.isNullOrBlank()) return false
        val stored = prefs(context).getString(KEY_IMAGE, null)
        if (stored != null && KeystoreCrypto.unwrap(stored) is KeystoreCrypto.Unwrap.Ok) {
            return false
        }
        prefs(context).edit { putString(KEY_IMAGE, KeystoreCrypto.encryptString(keyBase64)) }
        return true
    }

    private fun keyBytes(context: Context): ByteArray =
        android.util.Base64.decode(getImageKeyBase64(context), android.util.Base64.NO_WRAP)

    fun encrypt(context: Context, plaintext: ByteArray): ByteArray =
        encryptWithKey(keyBytes(context), plaintext)

    fun encryptWithKey(key: ByteArray, plaintext: ByteArray): ByteArray {
        val secret = SecretKeySpec(key, "AES")
        val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(TAG_BITS, iv))
        val ct = cipher.doFinal(plaintext)
        val magic = MAGIC.toByteArray(Charsets.US_ASCII)
        val out = ByteArray(magic.size + IV_LEN + ct.size)
        var off = 0
        System.arraycopy(magic, 0, out, off, magic.size); off += magic.size
        System.arraycopy(iv, 0, out, off, IV_LEN); off += IV_LEN
        System.arraycopy(ct, 0, out, off, ct.size)
        return out
    }

    fun decrypt(context: Context, data: ByteArray): ByteArray? =
        decryptWithKey(keyBytes(context), data)

    fun decryptWithKey(key: ByteArray, data: ByteArray): ByteArray? {
        val magic = MAGIC.toByteArray(Charsets.US_ASCII)
        if (data.size < magic.size + IV_LEN) return null
        for (i in magic.indices) {
            if (data[i] != magic[i]) return null
        }
        var off = magic.size
        val iv = data.copyOfRange(off, off + IV_LEN); off += IV_LEN
        val ct = data.copyOfRange(off, data.size)
        return try {
            val secret = SecretKeySpec(key, "AES")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(ct)
        } catch (_: Exception) {
            null
        }
    }
}
