package me.neko.nzhelper.core.database

import android.content.Context
import me.neko.nzhelper.core.model.WebDavBackupPayload
import me.neko.nzhelper.core.security.MediaMatch
import me.neko.nzhelper.core.security.PhotoCipher
import me.neko.nzhelper.core.security.VideoCipher
import me.neko.nzhelper.core.util.SessionPhotoManager
import me.neko.nzhelper.core.util.SessionVideoManager
import java.io.File
import java.io.InputStream
import java.util.Base64
import java.util.UUID

/** Immutable media identity from one backup snapshot. */
internal class WebDavMedia private constructor(
    val path: String,
    val id: String,
    val size: Long,
    private val key: String,
    private val cipher: VideoCipher?
) {
    val photo get() = cipher == null
    val imageKey get() = if (photo) key else null
    val directory get() = path.substringBeforeLast('/')
    val length: Long? = if (size > 0) encryptedSize(size) else null

    private fun encryptedSize(bytes: Long) = cipher?.encryptedSize(bytes) ?: PhotoCipher.encryptedSize(bytes)

    fun compatible(other: WebDavMedia) = id == other.id && key == other.key &&
            (size == other.size || size == 0L || other.size == 0L)

    fun file(context: Context): File = if (photo) SessionPhotoManager.photoFile(context, id)
    else SessionVideoManager.videoFile(context, id)

    fun readable(file: File) = file.isFile && file.canRead() && file.length() > 0 &&
            (size == 0L || file.length() == size) &&
            (!photo || file.length() <= PhotoCipher.MAX_PLAINTEXT_BYTES)

    fun localLength(file: File): Long {
        if (!readable(file)) throw MissingMedia(photo)
        return length ?: encryptedSize(file.length())
    }

    fun compare(source: InputStream, local: File?): MediaMatch = local?.inputStream().use {
        cipher?.compare(id, size, source, it) ?: PhotoCipher.compare(decode(key), source, it)
    }

    fun decrypt(source: InputStream, output: java.io.OutputStream) {
        if (cipher != null) {
            cipher.decrypt(id, size, source, output)
        } else {
            val bytes = checkNotNull(PhotoCipher.decryptFrom(decode(key), source))
            check(bytes.isNotEmpty() && (size == 0L || bytes.size.toLong() == size))
            output.write(bytes)
        }
    }

    fun body(file: File): VideoUploadBody {
        val bytes = localLength(file)
        return VideoUploadBody(bytes) { out ->
            file.inputStream().use { input ->
                if (cipher != null) {
                    cipher.encrypt(id, size, input, out)
                } else {
                    val data = input.readBytes()
                    check(encryptedSize(data.size.toLong()) == bytes)
                    out.write(PhotoCipher.encryptWithKey(decode(key), data))
                }
            }
        }
    }

    companion object {
        private fun decode(key: String) = Base64.getDecoder().decode(key).also { require(it.size == 32) }

        fun entries(payload: WebDavBackupPayload): List<WebDavMedia> {
            val sessions = payload.sessions.orEmpty() + payload.recycleBin.orEmpty().map { it.session }
            val result = linkedMapOf<String, WebDavMedia>()
            fun add(item: WebDavMedia) {
                val old = result[item.path]
                require(old == null || old.compatible(item))
                if (old == null || old.size == 0L) result[item.path] = item
            }
            if (sessions.any { it.videos.isNotEmpty() }) {
                val key = requireNotNull(payload.videoKey)
                val cipher = VideoCipher(decode(key))
                for (entry in VideoBackup.entries(key, sessions)) {
                    add(WebDavMedia("video/${entry.relativePath}", entry.video.id, entry.video.sizeBytes, key, cipher))
                }
            }
            if (sessions.any { it.photos.isNotEmpty() }) {
                val key = requireNotNull(payload.imageKey)
                decode(key)
                for (session in sessions) {
                    val record = Mappers.sessionKey(session).replace(':', '-')
                    require(session.photos.size <= SessionPhotoManager.MAX_PHOTOS_PER_SESSION)
                    for (photo in session.photos) {
                        require(UUID.fromString(photo.id).toString() == photo.id)
                        require(photo.sizeBytes in 0..PhotoCipher.MAX_PLAINTEXT_BYTES)
                        add(WebDavMedia("image/$record/${photo.id}.nzimg", photo.id, photo.sizeBytes, key, null))
                    }
                }
            }
            return result.values.toList()
        }

        fun manifest(all: List<WebDavMedia>): Map<String, List<String>> {
            val images = all.filter { it.photo }.map { it.path.removePrefix("image/") }
            return mapOf(
                "records" to images.map { it.substringBefore('/') }.distinct(),
                "images" to images,
                "videos" to all.filterNot { it.photo }.map { it.path.removePrefix("video/") }
            )
        }
    }
}

internal class MissingMedia(photo: Boolean) : Exception(
    if (photo) "本地图片缺失或大小不符，未发布备份" else "本地视频缺失或大小不符，未发布备份"
)

internal class MediaConflict : Exception("媒体内容或密钥冲突，已保留两端文件，请检查并修复云端媒体")

internal enum class MediaCheck { VERIFIED, CLOUD_ONLY, REPAIRED, UNREPAIRABLE, CONFLICT, UNCHECKED }

internal class MediaSync(
    private val remote: WebDavRemote,
    private val registry: MediaRegistry,
    private val file: (WebDavMedia) -> File
) {
    fun publish(
        all: List<WebDavMedia>, deduplicateVideos: Boolean, name: String, data: ByteArray,
        encodeManifest: (Map<String, List<String>>) -> ByteArray,
        progress: (Int, Int) -> Unit
    ) {
        fun force(item: WebDavMedia) = !item.photo && !deduplicateVideos
        val pending = all.filter {
            if (registry.conflict(it.path)) throw MediaConflict()
            force(it) || !registry.confirmed(it.path, it.length, it.imageKey)
        }
        var done = 0
        progress(done, pending.size)
        for ((directory, items) in pending.groupBy { it.directory }) {
            remote.ensureDirectory(directory)
            for (item in items) {
                remote.guard()
                val local = file(item)
                val length = item.localLength(local)
                val hint = registry.takeValidationHintAndInvalidate(item.path, length, item.imageKey)
                val request = remote.request(item.path)
                val existing = if (force(item)) null else {
                    VideoTransfer.inspect(remote.client, request, length, hint, remote.guard) {
                        item.compare(it, local)
                    }
                }
                val result = when (existing?.match) {
                    MediaMatch.MATCH -> existing
                    MediaMatch.CONFLICT -> {
                        registry.markConflict(item.path)
                        throw MediaConflict()
                    }
                    MediaMatch.CLOUD_ONLY -> throw MissingMedia(item.photo)
                    MediaMatch.CORRUPT, null -> {
                        if (existing != null && item.photo) throw MediaConflict()
                        VideoTransfer.put(remote.client, request, item.body(local), existing, force(item), remote.guard)
                    }
                }
                remote.guard()
                registry.confirm(item.path, length, result.tag, item.imageKey)
                progress(++done, pending.size)
            }
        }
        remote.guard()
        remote.publish(name.removeSuffix(".nz") + ".meta", encodeManifest(WebDavMedia.manifest(all)), "备份清单上传失败")
        remote.publish(name, data, "记录上传失败")
    }

    fun check(item: WebDavMedia, canRepair: () -> Boolean): MediaCheck {
        val local = file(item).takeIf(item::readable)
        val request = remote.request(item.path)
        fun inspect() = VideoTransfer.inspect(remote.client, request, item.length, guard = remote.guard) {
            item.compare(it, local)
        }
        fun verified(result: MediaResult, status: MediaCheck): MediaCheck {
            remote.guard()
            registry.confirm(item.path, item.localLength(checkNotNull(local)), result.tag, item.imageKey)
            return status
        }
        fun conflict(): MediaCheck {
            registry.markConflict(item.path)
            return MediaCheck.CONFLICT
        }
        val previous = inspect()
        when (previous?.match) {
            MediaMatch.MATCH -> return verified(previous, MediaCheck.VERIFIED)
            MediaMatch.CLOUD_ONLY -> {
                // Authentication alone cannot resolve a known conflict with a missing local original.
                return if (registry.conflict(item.path)) MediaCheck.CONFLICT else MediaCheck.CLOUD_ONLY
            }
            MediaMatch.CONFLICT -> return conflict()
            MediaMatch.CORRUPT, null -> registry.invalidate(item.path)
        }
        if (registry.conflict(item.path)) return MediaCheck.CONFLICT
        if (local == null || item.size == 0L) return MediaCheck.UNREPAIRABLE
        if (!canRepair()) return MediaCheck.UNCHECKED
        if (previous == null) remote.ensureDirectory(item.directory)
        VideoTransfer.put(remote.client, request, item.body(local), previous, guard = remote.guard)
        val repaired = inspect()
        return when (repaired?.match) {
            MediaMatch.MATCH -> verified(repaired, MediaCheck.REPAIRED)
            MediaMatch.CONFLICT -> conflict()
            else -> MediaCheck.UNREPAIRABLE
        }
    }
}
