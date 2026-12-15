package me.neko.nzhelper.core.database

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

internal fun videoBackupId(key: String, id: String): String {
    require(UUID.fromString(id).toString() == id)
    val digest = MessageDigest.getInstance("SHA-256").digest("$key/$id".toByteArray())
    return ByteBuffer.wrap(digest).run { UUID(long, long).toString() }
}

/** One restore operation owns only the new files it successfully moves into place. */
internal class VideoRestore {
    private val created = mutableListOf<File>()

    suspend fun restore(target: File, decrypt: (OutputStream) -> Unit) {
        val temp = File.createTempFile("restore-", ".tmp", checkNotNull(target.parentFile))
        try {
            temp.outputStream().use(decrypt)
            currentCoroutineContext().ensureActive()
            Files.move(temp.toPath(), target.toPath())
            created += target
        } finally {
            temp.delete()
        }
    }

    suspend fun finish(referencedIds: suspend () -> Set<String>) {
        if (created.isEmpty()) return
        // A partial merge may have already committed. Never delete a referenced file.
        withContext(NonCancellable) {
            val keep = referencedIds()
            created.filterNot { it.nameWithoutExtension in keep }.forEach { it.delete() }
        }
    }
}

internal suspend fun restoreVideos(
    referencedIds: suspend () -> Set<String>,
    operation: suspend VideoRestore.() -> Unit
) {
    val batch = VideoRestore()
    try {
        batch.operation()
    } finally {
        batch.finish(referencedIds)
    }
}
