package me.neko.nzhelper.core.database

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.neko.nzhelper.core.model.Session
import me.neko.nzhelper.core.model.SessionVideo
import me.neko.nzhelper.core.security.VideoCipher
import me.neko.nzhelper.core.util.SafFolder
import me.neko.nzhelper.core.util.SessionVideoManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64

/** An immutable list of videos from the exact session snapshot stored in the .nz file. */
internal class VideoBackup(
    private val context: Context,
    private val key: String,
    sessions: List<Session>
) {
    private val cipher = VideoCipher(Base64.getDecoder().decode(key))

    data class Entry(val record: String, val video: SessionVideo, val remoteId: String) {
        val relativePath get() = "$record/$remoteId.nzvid"
    }

    // Two devices importing the same recording can have different local backup keys.
    // A key-scoped UUID keeps one device from overwriting the other's encrypted video.
    val entries = entries(key, sessions).distinctBy { it.relativePath }

    companion object {
        fun entries(key: String, sessions: List<Session>) = sessions.flatMap { session ->
            require(session.videos.size <= SessionVideoManager.MAX_VIDEOS_PER_SESSION)
            session.videos.map { video ->
                require(video.codec == "hevc" && video.container == "mov")
                require(minOf(video.width, video.height) in 1..1080 && maxOf(video.width, video.height) <= 1920)
                require(video.sizeBytes in 1..SessionVideoManager.MAX_OUTPUT_BYTES)
                require(video.durationMs in 1..SessionVideoManager.MAX_DURATION_MS)
                val remoteId = videoBackupId(key, video.id)
                Entry(Mappers.sessionKey(session).replace(':', '-'), video, remoteId)
            }
        }
    }

    private fun encrypt(entry: Entry, output: OutputStream) {
        val video = entry.video
        val source = SessionVideoManager.videoFile(context, video.id)
        check(source.isFile && source.length() == video.sizeBytes)
        source.inputStream().use { cipher.encrypt(video.id, video.sizeBytes, it, output) }
    }

    suspend fun export(folder: SafFolder) {
        if (entries.isEmpty()) return
        val root = checkNotNull(folder.createDirectory(folder.rootDocId(), "video"))
        for ((record, videos) in entries.groupBy { it.record }) {
            val dir = checkNotNull(folder.createDirectory(root.docId, record))
            for (entry in videos) {
                currentCoroutineContext().ensureActive()
                val file = checkNotNull(folder.createFile(
                    dir.docId, "${entry.video.id}.nzvid", "application/octet-stream"
                ))
                folder.openOutput(file).use { encrypt(entry, it) }
            }
        }
    }

    fun body(entry: Entry): RequestBody = VideoUploadBody(cipher.encryptedSize(entry.video.sizeBytes)) {
        encrypt(entry, it)
    }

    fun matchesLocal(entry: Entry, source: InputStream): Boolean {
        val video = entry.video
        val target = SessionVideoManager.videoFile(context, video.id)
        check(target.isFile && target.length() == video.sizeBytes)
        return target.inputStream().use { local ->
            cipher.matches(video.id, video.sizeBytes, source, local)
        }
    }

    // Never publish an unauthenticated prefix. A rejected backup leaves existing files untouched.
    suspend fun restore(open: (Entry) -> InputStream, apply: suspend () -> Unit) {
        restoreVideos(referencedIds = {
            val referenced = SessionRepository.loadSessions(context).flatMap { it.videos } +
                    RecycleRepository.loadRecycleBin(context).flatMap { it.session.videos }
            referenced.mapTo(mutableSetOf()) { it.id }
        }) {
            for (entry in entries.distinctBy { it.video.id }) {
                currentCoroutineContext().ensureActive()
                val video = entry.video
                val target = SessionVideoManager.videoFile(context, video.id)
                if (target.exists()) {
                    // A length match alone cannot authenticate an existing local copy or
                    // detect an incomplete backup. Verify both without replacing local data.
                    open(entry).use { check(matchesLocal(entry, it)) }
                    continue
                }
                restore(target) { output ->
                    open(entry).use { cipher.decrypt(video.id, video.sizeBytes, it, output) }
                }
            }
            VideoCipher.localKey(context, key)
            apply()
        }
    }
}

internal class VideoUploadBody(
    private val length: Long,
    private val encrypt: (OutputStream) -> Unit
) : RequestBody() {
    override fun contentType() = "application/octet-stream".toMediaType()
    override fun contentLength() = length

    // After a lost response the backup retry must probe the server before another PUT.
    override fun isOneShot() = true

    override fun writeTo(sink: BufferedSink) {
        // Tink closes its target when writing the final authentication tag. OkHttp owns the sink.
        encrypt(object : FilterOutputStream(sink.outputStream()) {
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun close() = flush()
        })
    }
}
