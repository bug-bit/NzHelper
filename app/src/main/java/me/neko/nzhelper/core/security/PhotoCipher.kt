package me.neko.nzhelper.core.security

import android.content.Context
import androidx.core.content.edit
import okio.buffer
import okio.source
import java.io.IOException
import java.io.InputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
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
    // NZI1 decrypts in memory. Bound untrusted downloads well above the app's 2560px JPEGs.
    internal const val MAX_PLAINTEXT_BYTES = 16L * 1024 * 1024

    internal fun encryptedSize(size: Long): Long = size + MAGIC.length + IV_LEN + TAG_BITS / 8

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

    fun decryptWithKey(key: ByteArray, data: ByteArray): ByteArray? = try {
        decryptBytes(key, data)
    } catch (_: GeneralSecurityException) {
        null
    }

    private fun decryptBytes(key: ByteArray, data: ByteArray): ByteArray? {
        val magic = MAGIC.toByteArray(Charsets.US_ASCII)
        if (data.size < encryptedSize(0)) return null
        for (i in magic.indices) {
            if (data[i] != magic[i]) return null
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"),
            GCMParameterSpec(TAG_BITS, data, magic.size, IV_LEN))
        val off = magic.size + IV_LEN
        return cipher.doFinal(data, off, data.size - off)
    }

    internal fun decryptFrom(key: ByteArray, source: InputStream): ByteArray? {
        require(key.size == KEY_LEN)
        val input = source.source().buffer()
        if (input.request(encryptedSize(MAX_PLAINTEXT_BYTES) + 1)) {
            throw IOException("图片超过可校验的大小")
        }
        val bytes = input.readByteArray()
        return try {
            decryptBytes(key, bytes)
        } catch (_: BadPaddingException) {
            null
        } catch (_: IllegalBlockSizeException) {
            null
        }
    }

    internal fun compare(key: ByteArray, source: InputStream, local: InputStream?): MediaMatch {
        val plain = decryptFrom(key, source) ?: return MediaMatch.CORRUPT
        if (local == null) return MediaMatch.CLOUD_ONLY
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var size = 0L
        while (true) {
            val count = local.read(buffer)
            if (count == -1) break
            size += count
            if (size > MAX_PLAINTEXT_BYTES) throw IOException("本地图片超过可校验的大小")
            digest.update(buffer, 0, count)
        }
        val localHash = digest.digest()
        return if (MessageDigest.isEqual(localHash, digest.digest(plain))) {
            MediaMatch.MATCH
        } else MediaMatch.CONFLICT
    }
}
