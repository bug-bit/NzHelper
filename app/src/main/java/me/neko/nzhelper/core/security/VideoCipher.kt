package me.neko.nzhelper.core.security

import android.content.Context
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import me.neko.nzhelper.core.util.SessionVideoManager
import java.io.DataInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** A failed read is an exception. Only a fully authenticated object can match or conflict. */
internal enum class MediaMatch { MATCH, CLOUD_ONLY, CORRUPT, CONFLICT }

/** NZV1: independent wrapped key, authenticated file identity and length, 1 MiB segments. */
internal class VideoCipher(key: ByteArray) {
    private val aead = AesGcmHkdfStreaming(
        key.also { require(it.size == KEY_BYTES) }, "HmacSha256", KEY_BYTES, 1 shl 20, 0
    )

    fun encryptedSize(size: Long): Long = MAGIC.size + aead.expectedCiphertextSize(size)

    private fun aad(id: String, size: Long) = "NZV1/$id/$size".toByteArray()

    fun encrypt(id: String, size: Long, source: InputStream, target: OutputStream) {
        target.write(MAGIC)
        aead.newEncryptingStream(target, aad(id, size)).use { copyExactly(source, it, size) }
    }

    fun decrypt(id: String, size: Long, source: InputStream, target: OutputStream) {
        val header = ByteArray(MAGIC.size)
        DataInputStream(source).readFully(header)
        require(header.contentEquals(MAGIC))
        aead.newDecryptingStream(source, aad(id, size)).use { copyExactly(it, target, size) }
    }

    // Tink reports malformed ciphertext and authentication failures as IOExceptions.
    // Identify transport errors at the source so they never authorize a replacement PUT.
    private class DownloadFailure(val error: IOException) : IOException(error)

    fun matches(id: String, size: Long, source: InputStream, local: InputStream): Boolean =
        compare(id, size, source, local) == MediaMatch.MATCH

    fun compare(id: String, sizeBytes: Long, source: InputStream, local: InputStream?): MediaMatch {
        require(sizeBytes in 1L..SessionVideoManager.MAX_OUTPUT_BYTES)
        val download = object : FilterInputStream(source) {
            override fun read() = guard { super.read() }
            override fun read(b: ByteArray, off: Int, len: Int) = guard { super.read(b, off, len) }
            override fun close() = Unit // The caller owns the response stream.
            private fun guard(read: () -> Int): Int = try {
                read()
            } catch (e: IOException) {
                throw DownloadFailure(e)
            }
        }
        val restored = MessageDigest.getInstance("SHA-256")
        try {
            decrypt(id, sizeBytes, download, object : OutputStream() {
                override fun write(b: Int) = restored.update(b.toByte())
                override fun write(b: ByteArray, off: Int, len: Int) = restored.update(b, off, len)
            })
        } catch (e: DownloadFailure) {
            throw e.error
        } catch (_: IOException) {
            return MediaMatch.CORRUPT
        } catch (_: IllegalArgumentException) {
            return MediaMatch.CORRUPT
        }
        if (local == null) return MediaMatch.CLOUD_ONLY
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var readBytes = 0L
        while (true) {
            val count = local.read(buffer)
            if (count < 0) break
            readBytes += count
            digest.update(buffer, 0, count)
        }
        if (readBytes != sizeBytes) throw IOException("Local video size changed")
        return if (MessageDigest.isEqual(digest.digest(), restored.digest())) {
            MediaMatch.MATCH
        } else MediaMatch.CONFLICT
    }

    // Read to authenticated EOF even after receiving the advertised number of bytes.
    private fun copyExactly(input: InputStream, output: OutputStream, size: Long) {
        require(size in 1L..SessionVideoManager.MAX_OUTPUT_BYTES)
        var remaining = size
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            remaining -= count
            require(remaining >= 0)
            output.write(buffer, 0, count)
        }
        require(remaining == 0L)
    }

    companion object {
        private val MAGIC = "NZV1".toByteArray()
        private const val KEY_BYTES = 32

        @Synchronized
        fun localKey(context: Context, importedKey: String? = null): String {
            val prefs = context.getSharedPreferences("video_backup_key", Context.MODE_PRIVATE)
            val stored = prefs.getString("key", null)
            val key = if (stored == null) {
                val raw = importedKey?.let { Base64.getDecoder().decode(it) }
                    ?: ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }
                require(raw.size == KEY_BYTES)
                check(prefs.edit().putString("key", KeystoreCrypto.encrypt(raw)).commit())
                raw
            } else {
                checkNotNull(KeystoreCrypto.decrypt(stored))
            }
            require(key.size == KEY_BYTES)
            return Base64.getEncoder().encodeToString(key)
        }
    }
}
