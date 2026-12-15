package me.neko.nzhelper.core.util

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.neko.nzhelper.core.database.DbBootstrap
import me.neko.nzhelper.NzApplication
import me.neko.nzhelper.core.database.AppDatabase
import me.neko.nzhelper.core.database.Mappers
import me.neko.nzhelper.core.model.SessionVideo
import me.neko.nzhelper.core.video.QuickTimeMuxer
import me.neko.nzhelper.core.video.VideoFormat
import me.neko.nzhelper.core.video.VideoTranscoder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

object SessionVideoManager {
    const val MAX_VIDEOS_PER_SESSION = 2
    const val MAX_DURATION_MS = 30_000L
    const val MAX_SOURCE_BYTES = 200_000_000L
    const val MAX_OUTPUT_BYTES = 50_000_000L
    const val MAX_SESSION_BYTES = MAX_OUTPUT_BYTES * MAX_VIDEOS_PER_SESSION
    private const val MIN_FREE_BYTES = 500_000_000L
    private val processing = Mutex()
    private val thumbnails = Mutex()

    fun canAdd(videos: List<SessionVideo>, video: SessionVideo): Boolean =
        videos.size < MAX_VIDEOS_PER_SESSION && videos.none { it.id == video.id } &&
            video.durationMs in 1..MAX_DURATION_MS && video.sizeBytes in 1..MAX_OUTPUT_BYTES &&
            videos.sumOf { it.sizeBytes } + video.sizeBytes <= MAX_SESSION_BYTES

    private fun path(parent: File, id: String, suffix: String): File {
        require(UUID.fromString(id).toString() == id) { "视频编号无效" }
        parent.mkdirs()
        return File(parent, id + suffix)
    }

    fun videoFile(context: Context, id: String) =
        path(File(context.noBackupFilesDir, "session_videos"), id, ".mov")

    fun thumbnailFile(context: Context, id: String) =
        path(File(context.cacheDir, "video_thumbnails"), id, ".jpg")

    suspend fun isSupported(): Boolean = withContext(Dispatchers.IO) { QuickTimeMuxer.isSupported() }

    suspend fun importVideo(
        context: Context,
        uri: Uri,
        camera: Boolean = false,
        onProgress: (Int?) -> Unit
    ): SessionVideo {
        val app = context.applicationContext
        val id = UUID.randomUUID().toString()
        try {
            return withContext(Dispatchers.IO) {
                processing.withLock {
                    check(QuickTimeMuxer.isSupported()) { "设备不支持 MOV 封装" }
                    check(app.cacheDir.usableSpace >= MIN_FREE_BYTES) { "可用空间不足，请至少保留 500 MB" }
                    val work = File(app.cacheDir, "video_transcode").apply { mkdirs() }
                    val source = File(work, "$id.source")
                    val encoded = File(work, "$id.mp4")
                    val output = File(work, "$id.mov")
                    try {
                        val resolver = app.contentResolver
                        resolver.openAssetFileDescriptor(uri, "r")?.use { asset ->
                            check(asset.length <= MAX_SOURCE_BYTES) { "原视频不能超过 200 MB" }
                            asset.createInputStream().use { input ->
                                source.outputStream().use { copyBounded(input, it, MAX_SOURCE_BYTES) }
                            }
                        } ?: error("无法读取视频")
                        val original = readVideo(source)
                        check(original.fitsDuration(MAX_DURATION_MS, camera)) { "视频不能超过 30 秒，请先裁剪" }
                        check(app.cacheDir.usableSpace >= MIN_FREE_BYTES) { "可用空间不足，请至少保留 500 MB" }
                        for (bitrate in listOf(4_000_000, 3_200_000)) {
                            val copy = original.compatible && original.withinTargetBitrate &&
                                bitrate == 4_000_000 && source.length() <= MAX_OUTPUT_BYTES
                            original.requireCodecs(!copy, bitrate)
                            if (!copy) {
                                encoded.delete()
                                VideoTranscoder.convert(app, source, encoded, original, bitrate, onProgress)
                            }
                            ensureActive()
                            QuickTimeMuxer.remux(if (copy) source else encoded, output)
                            if (output.length() <= MAX_OUTPUT_BYTES) break
                        }
                        check(output.length() in 1..MAX_OUTPUT_BYTES) {
                            "压缩后仍超过 ${MAX_OUTPUT_BYTES / 1_000_000} MB，请缩短视频"
                        }
                        val result = readVideo(output)
                        check(result.compatible && result.durationMs <= MAX_DURATION_MS &&
                            result.hasAudio == original.hasAudio) { "视频处理结果不符合要求，请选择其他视频" }
                        check(output.renameTo(videoFile(app, id))) { "保存视频失败，请检查存储空间" }
                        checkNotNull(thumbnail(app, id)) { "无法解码视频画面" }
                        ensureActive()
                        SessionVideo(id, result.size.width, result.size.height, result.durationMs,
                            videoFile(app, id).length(), result.hasAudio)
                    } finally {
                        source.delete()
                        encoded.delete()
                        output.delete()
                    }
                }
            }
        } catch (failure: Exception) {
            delete(app, id)
            when (failure) {
                is CancellationException, is IllegalStateException -> throw failure
                else -> throw IOException("无法处理视频，请检查文件和设备支持情况", failure)
            }
        }
    }

    private fun readVideo(file: File) = try {
        VideoFormat.read(file)
    } catch (e: Exception) {
        throw IllegalStateException("视频损坏或无法解码", e)
    }

    internal suspend fun copyBounded(input: InputStream, output: OutputStream, max: Long) {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            check(total <= max) { "原视频不能超过 200 MB" }
            output.write(buffer, 0, read)
        }
    }

    suspend fun thumbnail(context: Context, id: String): File? = withContext(Dispatchers.IO) {
        thumbnails.withLock {
            val video = videoFile(context, id)
            if (!video.exists()) return@withLock null
            val image = thumbnailFile(context, id)
            if (image.length() > 0) return@withLock image
            val temp = File(image.parentFile, "$id.part")
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(video.path)
                val frame = retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480)
                    ?: return@withLock null
                try {
                    temp.outputStream().use { check(frame.compress(Bitmap.CompressFormat.JPEG, 85, it)) }
                } finally {
                    frame.recycle()
                }
                if (video.exists() && temp.renameTo(image)) image else null
            } catch (_: Exception) {
                null
            } finally {
                retriever.release()
                temp.delete()
            }
        }
    }

    fun delete(context: Context, id: String) {
        videoFile(context, id).delete()
        thumbnailFile(context, id).delete()
    }

    suspend fun deleteUnreferencedVideos(context: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        withContext(Dispatchers.IO) {
            val unused = ids.toMutableSet()
            try {
                // Read both tables in a single snapshot, including during recycle/restore.
                val db = AppDatabase.get(context)
                db.withTransaction {
                    db.sessionDao().getAll().forEach { row ->
                        Mappers.entityToSession(row, NzApplication.gson).videos.forEach { unused.remove(it.id) }
                    }
                    db.recycleBinDao().getAll().forEach { row ->
                        Mappers.entityToItem(row, NzApplication.gson).session.videos.orEmpty()
                            .forEach { unused.remove(it.id) }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withContext // A failed database read cannot establish that a file is unused.
            }
            thumbnails.withLock { unused.forEach { delete(context, it) } }
        }
    }

    suspend fun cleanTemporaryFiles(context: Context) {
        // Preserve recent camera files while the external camera may still be open.
        val stale = System.currentTimeMillis() - 60 * 60 * 1000L
        File(context.noBackupFilesDir, "session_videos").listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("restore-") && file.extension == "tmp" &&
                file.lastModified() < stale) file.delete()
        }
        for (name in listOf("video_capture", "video_transcode", "video_thumbnails")) {
            File(context.cacheDir, name).listFiles()?.forEach { file ->
                if (file.isFile && file.lastModified() < stale &&
                    (name != "video_thumbnails" || file.extension == "part")) file.delete()
            }
        }
        // A process can die between moving a completed MOV into place and saving its
        // record. Give restored forms time to reclaim recent drafts after recreation.
        if (DbBootstrap.issue.value != null) return
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        val candidates = mutableSetOf<String>()
        val files = File(context.noBackupFilesDir, "session_videos")
        val covers = File(context.cacheDir, "video_thumbnails")
        for ((dir, suffix) in listOf(files to "mov", covers to "jpg")) {
            dir.listFiles()?.forEach { file ->
                val id = file.nameWithoutExtension
                if (file.isFile && file.extension == suffix && file.lastModified() < cutoff &&
                    runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false) &&
                    File(files, "$id.mov").lastModified() < cutoff &&
                    File(covers, "$id.jpg").lastModified() < cutoff
                ) candidates += id
            }
        }
        deleteUnreferencedVideos(context, candidates)
    }
}
