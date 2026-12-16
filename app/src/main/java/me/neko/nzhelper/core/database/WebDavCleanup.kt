package me.neko.nzhelper.core.database

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.neko.nzhelper.core.security.PhotoCipher
import java.io.IOException

private val mediaFile = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}[.]nz(img|vid)")

private fun validMediaPath(path: String, image: Boolean): Boolean {
    val file = path.substringAfter('/')
    return VideoTransfer.isRecord(path.substringBefore('/')) && mediaFile.matches(file) &&
            file.endsWith(if (image) ".nzimg" else ".nzvid")
}

private fun invalidManifest(): Nothing = throw IOException("备份清单不完整，已停止清理")

// Reject ambiguous or incomplete references before the first DELETE. Legacy pre-video
// backups have only records. Subsequent versions added videos and then exact image paths.
private class RetainedMedia(localPaths: Set<String>) {
    val files = localPaths.toMutableSet()
    val imageDirectories = mutableSetOf<String>()

    fun readManifest(bytes: ByteArray, key: ByteArray) {
        val plain = PhotoCipher.decryptWithKey(key, bytes) ?: invalidManifest()
        val fields = mutableMapOf<String, Set<String>>()
        try {
            JsonReader(plain.inputStream().reader()).use { reader ->
                reader.strictness = Strictness.STRICT
                reader.beginObject()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    if (name in fields || name !in setOf("records", "images", "videos")) invalidManifest()
                    reader.beginArray()
                    fields[name] = buildSet {
                        while (reader.hasNext()) {
                            if (reader.peek() != JsonToken.STRING) invalidManifest()
                            add(reader.nextString())
                        }
                    }
                    reader.endArray()
                }
                reader.endObject()
                if (reader.peek() != JsonToken.END_DOCUMENT) invalidManifest()
            }
        } catch (_: IllegalStateException) {
            invalidManifest()
        }
        val records = fields["records"] ?: invalidManifest()
        if (!records.all(VideoTransfer::isRecord)) invalidManifest()
        val images = fields["images"]
        if (images == null) {
            for (record in records) imageDirectories += "image/$record"
        } else {
            if ("videos" !in fields || images.map { it.substringBefore('/') }.toSet() != records) {
                invalidManifest()
            }
            for (path in images) {
                if (!validMediaPath(path, image = true)) invalidManifest()
                files += "image/$path"
            }
        }
        for (path in fields["videos"].orEmpty()) {
            if (!validMediaPath(path, image = false)) invalidManifest()
            files += "video/$path"
        }
    }
}

/** The directory walk only reads the server. Serialize each destructive step with publication. */
internal suspend fun cleanupWebDavMedia(
    remote: WebDavRemote,
    registry: MediaRegistry,
    backupLock: Mutex,
    backupNames: Set<String>,
    imageKey: ByteArray,
    localPaths: Set<String>,
    guardBeforeRemoval: suspend () -> Unit
): Int {
    if (backupNames.isEmpty()) return 0
    val retained = RetainedMedia(localPaths)
    for (name in backupNames) {
        currentCoroutineContext().ensureActive()
        val meta = name.removeSuffix(".nz") + ".meta"
        retained.readManifest(remote.read(meta), imageKey)
    }

    // Do not act on a partial scan, including failures in the last directory.
    val candidates = mutableMapOf<String, String?>()
    for (root in listOf("image", "video")) {
        for (record in remote.list(root, allowMissing = true)) {
            if (!record.isDir || !VideoTransfer.isRecord(record.name)) continue
            currentCoroutineContext().ensureActive()
            val directory = "$root/${record.name}"
            for (child in remote.list(directory)) {
                val relative = "${record.name}/${child.name}"
                if (child.isDir || !validMediaPath(relative, image = root == "image")) continue
                val path = "$root/$relative"
                if (directory in retained.imageDirectories) {
                    retained.files += path
                } else if (path !in retained.files) {
                    candidates[path] = VideoTransfer.strongTag(child.tag)
                }
            }
        }
    }

    backupLock.withLock {
        remote.guard()
        retained.files.forEach(registry::retain)
    }
    val now = System.currentTimeMillis()
    var deleted = 0
    for ((path, tag) in candidates) {
        currentCoroutineContext().ensureActive()
        backupLock.withLock {
            remote.guard()
            if (registry.conflict(path)) {
                registry.retain(path)
                return@withLock
            }
            if (!registry.orphanDue(path, now)) return@withLock
            guardBeforeRemoval()
            remote.guard()
            registry.invalidate(path)
            // A replacement needs a fresh grace period even if the DELETE response is lost.
            registry.retain(path)
            remote.delete(path, tag)
            deleted++
        }
    }
    return deleted
}
