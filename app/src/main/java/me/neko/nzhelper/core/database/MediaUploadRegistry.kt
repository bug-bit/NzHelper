package me.neko.nzhelper.core.database

import android.content.Context
import android.content.SharedPreferences
import me.neko.nzhelper.core.database.entity.WebDavConfigEntity
import me.neko.nzhelper.core.webdav.WebDavSettings
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/** Paths include the remote image/ or video/ prefix. Calls are serialized by the backup lock. */
internal interface MediaRegistry {
    fun confirmed(path: String, length: Long?, key: String? = null): Boolean
    fun takeValidationHintAndInvalidate(path: String, length: Long, key: String? = null): String?
    fun confirm(path: String, length: Long, tag: String?, key: String? = null)
    fun invalidate(path: String)
    fun conflict(path: String): Boolean
    fun markConflict(path: String)
    fun orphanDue(path: String, now: Long): Boolean
    fun retain(path: String)
}

internal class MediaRegistryException : IOException("无法保存媒体上传登记，请检查本地存储后重试")

/** One durable result per remote path. Neither raw credentials nor media keys are persisted. */
internal class MediaUploadRegistry(
    private val data: Store,
    private val legacy: Store,
    target: WebDavConfigEntity
) : MediaRegistry {
    constructor(context: Context, target: WebDavConfigEntity) : this(
        Preferences(context.getSharedPreferences("webdav_media_registry", Context.MODE_PRIVATE)),
        Preferences(context.getSharedPreferences("webdav_photo_registry", Context.MODE_PRIVATE)),
        target
    )

    internal interface Store {
        fun read(id: String): String?
        fun commit(id: String, value: String?): Boolean
    }

    private class Preferences(private val prefs: SharedPreferences) : Store {
        override fun read(id: String) = try {
            prefs.getString(id, null)
        } catch (_: ClassCastException) {
            "" // Invalidate entries of the wrong type before replacing the file.
        }

        override fun commit(id: String, value: String?): Boolean =
            prefs.edit().putString(id, value).commit()
    }

    private val endpoint = WebDavSettings.endpoint(target)
    private val oldIdentity = "${target.url}|${WebDavSettings.remotePath(target)}|${target.username}"

    private fun id(path: String) = "v1/" + digest(endpoint, path)
    private fun orphanId(path: String) = "orphan/" + id(path)

    // Old photo sets were not bound to the encryption key or size. Never migrate them as successes.
    private fun legacyId(path: String): String? {
        if (!path.startsWith("video/")) return null
        val oldPath = "$oldIdentity/${path.removePrefix("video/")}"
        return "video-etag/" + UUID.nameUUIDFromBytes(oldPath.toByteArray())
    }

    private fun Store.write(id: String, value: String?) {
        val previous = read(id)
        if (value == previous) return
        if (commit(id, value)) return
        // A failed commit may already have modified SharedPreferences in memory. Replace
        // optimistic entries with a non-matching marker and keep conflicts blocked. Use
        // a fresh value so even a retry of a failed removal has to write to disk.
        val blocked = previous?.startsWith(CONFLICT) == true || value == CONFLICT
        val marker = if (blocked) CONFLICT else "failed"
        commit(id, "$marker/${UUID.randomUUID()}")
        throw MediaRegistryException()
    }

    private fun forgetLegacy(path: String) {
        legacyId(path)?.let { legacy.write(it, null) }
    }

    // Video ids already include the backup key. An image path can be reused under a
    // different key, so bind the confirmation (including the ETag) to that key as well.
    private fun binding(path: String, key: String?): String? = when {
        path.startsWith("image/") && !key.isNullOrBlank() -> digest(key)
        path.startsWith("video/") && key == null -> "-"
        else -> null
    }

    private data class Entry(val tag: String?)

    private fun entry(path: String, length: Long?, key: String?): Entry? {
        val fields = data.read(id(path))?.split('\t') ?: return null
        if (fields.size != 4 || fields[2] != binding(path, key)) return null
        val stored = fields[0].toLongOrNull() ?: return null
        if (stored <= 0 || (fields[1].toLongOrNull() ?: 0L) <= 0) return null
        // The size can be missing on photos in older snapshots.
        if (length == null && !path.startsWith("image/")) return null
        if (length != null && stored != length) return null
        val tag = fields[3].takeIf(String::isNotEmpty)
        if (tag != VideoTransfer.strongTag(tag)) return null
        return Entry(tag)
    }

    override fun confirmed(path: String, length: Long?, key: String?) = entry(path, length, key) != null

    override fun takeValidationHintAndInvalidate(path: String, length: Long, key: String?): String? {
        val hint = if (data.read(id(path)) == null && length > 0 && key == null) {
            VideoTransfer.strongTag(legacyId(path)?.let(legacy::read))
        } else entry(path, length, key)?.tag
        invalidate(path)
        return hint
    }

    override fun confirm(path: String, length: Long, tag: String?, key: String?) {
        require(length > 0)
        val keyHash = requireNotNull(binding(path, key))
        val strongTag = VideoTransfer.strongTag(tag).orEmpty()
        forgetLegacy(path)
        retain(path)
        data.write(id(path), "$length\t${System.currentTimeMillis()}\t$keyHash\t$strongTag")
    }

    override fun invalidate(path: String) {
        if (!conflict(path)) data.write(id(path), null)
        forgetLegacy(path)
    }

    override fun conflict(path: String): Boolean = data.read(id(path))?.startsWith(CONFLICT) == true

    override fun markConflict(path: String) {
        data.write(id(path), CONFLICT)
        forgetLegacy(path)
    }

    override fun orphanDue(path: String, now: Long): Boolean {
        if (conflict(path)) return false
        val id = orphanId(path)
        val first = data.read(id)?.toLongOrNull()
        if (first == null || first < 0 || first > now) {
            data.write(id, now.toString())
            return false
        }
        return now - first >= GRACE_PERIOD_MS
    }

    override fun retain(path: String) = data.write(orphanId(path), null)

    private companion object {
        const val CONFLICT = "conflict"
        const val GRACE_PERIOD_MS = 24 * 60 * 60 * 1000L

        fun digest(vararg parts: String): String {
            val hash = MessageDigest.getInstance("SHA-256")
            for (part in parts) {
                val bytes = part.toByteArray()
                hash.update("${bytes.size}:".toByteArray())
                hash.update(bytes)
            }
            return Base64.getEncoder().encodeToString(hash.digest())
        }
    }
}
