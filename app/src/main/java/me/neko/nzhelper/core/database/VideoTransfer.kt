package me.neko.nzhelper.core.database

import me.neko.nzhelper.core.model.Session
import me.neko.nzhelper.core.security.MediaMatch
import me.neko.nzhelper.core.util.SessionVideoManager
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

internal class UploadHttpException(val stage: String, val code: Int) :
    IOException("$stage (HTTP $code)")

internal data class MediaResult(
    val match: MediaMatch,
    val tag: String?,
    val uploaded: Boolean = false
)

internal object VideoTransfer {
    private val recordPattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}-[0-9]{2}(-[0-9]{2}([.][0-9]+)?)?")
    private val filePattern = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}[.]nzvid")

    fun isRecord(name: String) = recordPattern.matches(name)

    fun isOrphan(record: String, file: String, retained: Set<String>): Boolean =
        isRecord(record) && filePattern.matches(file) && "$record/$file" !in retained

    fun retry(attempt: Int, enabled: Boolean): Boolean = enabled && attempt < 4

    fun merge(current: Session, incoming: Session?, includeVideos: Boolean): Session {
        if (!includeVideos || incoming == null || current.videos.isNotEmpty()) return current
        return current.copy(videos = incoming.videos.orEmpty())
    }

    private val strongTagPattern = Regex("\"[!#-~]+\"")
    fun strongTag(tag: String?) = tag?.takeIf(strongTagPattern::matches)

    private val Request.mediaName: String
        get() = if (url.encodedPath.endsWith(".nzimg")) "图片" else "视频"

    /** Null means the resource is missing. An unknown probe always needs a complete GET. */
    fun inspect(
        client: OkHttpClient,
        request: Request,
        length: Long?,
        previousTag: String? = null,
        guard: () -> Unit = {},
        verify: (InputStream) -> MediaMatch
    ): MediaResult? {
        guard()
        val remote = WebDavVideoProperties.fetch(client, request)
        guard()
        if (remote == WebDavVideoProperties.Missing) return null
        val file = remote as? WebDavVideoProperties.File
        val tag = strongTag(file?.etag)
        if (tag != null && tag == previousTag && file?.length == length) {
            return MediaResult(MediaMatch.MATCH, tag)
        }

        // A different size can also indicate an authenticated but conflicting image.
        // Only trust the PROPFIND validator if the server supplies that same version.
        val get = request.newBuilder().get().apply {
            if (tag != null) header("If-Match", tag)
        }.build()
        client.newCall(get).execute().use { response ->
            guard()
            if (response.request.url != request.url) throw IOException("媒体校验地址已变化")
            when (response.code) {
                404 -> return null
                200 -> Unit
                else -> throw UploadHttpException("${request.mediaName}校验失败", response.code)
            }
            val current = strongTag(response.header("ETag") ?: tag)
            if (tag != null && current != tag) throw IOException("云端媒体版本已变化")
            if (response.header("Content-Range") != null ||
                response.body.contentType()?.subtype.equals("html", ignoreCase = true)
            ) throw IOException("媒体响应无效")
            val body = CompleteDownload(response.body.byteStream(), guard)
            val match = verify(body)
            guard()
            // A decoder may reject the header or the first segment early. A later read
            // error must prevent repair, even when the beginning was definitely corrupt.
            body.finish(response.body.contentLength(), response.header("Content-Length"))
            guard()
            return MediaResult(match, current)
        }
    }

    fun put(
        client: OkHttpClient,
        request: Request,
        body: RequestBody,
        previous: MediaResult?,
        force: Boolean = false,
        guard: () -> Unit = {}
    ): MediaResult {
        require(previous == null || previous.match == MediaMatch.CORRUPT ||
                (force && previous.match == MediaMatch.MATCH))
        val put = request.newBuilder().put(body).apply {
            if (previous != null) header("If-Match", strongTag(previous.tag) ?: "*")
            else if (!force) header("If-None-Match", "*")
        }.build()
        guard()
        client.newCall(put).execute().use { response ->
            guard()
            if (response.request.url != request.url || response.request.method != "PUT" ||
                response.code !in setOf(200, 201, 204)
            ) throw UploadHttpException("${request.mediaName}上传失败", response.code)
            return MediaResult(MediaMatch.MATCH, strongTag(response.header("ETag")), uploaded = true)
        }
    }

    private class CompleteDownload(source: InputStream, private val guard: () -> Unit) :
        FilterInputStream(source) {
        private var count = 0L
        private var nextCheck = 1024L * 1024

        private fun record(bytes: Int) {
            if (bytes > 0) count += bytes
            if (count >= nextCheck) {
                guard()
                nextCheck = count + 1024L * 1024
            }
            // The largest supported media object is a 50 MB video plus NZV1 overhead.
            if (count > SessionVideoManager.MAX_OUTPUT_BYTES + 64 * 1024) {
                throw IOException("媒体响应超出限制")
            }
        }

        override fun read() = super.read().also { if (it != -1) record(1) }

        override fun read(b: ByteArray, off: Int, len: Int) =
            super.read(b, off, len).also(::record)

        override fun close() = Unit // The response owns the underlying stream.

        fun finish(length: Long, header: String?) {
            val buffer = ByteArray(64 * 1024)
            while (read(buffer) != -1) { /* Check for late I/O failures. */ }
            if ((length >= 0 && length != count) || (header != null && header.toLongOrNull() != count)) {
                throw IOException("媒体下载不完整")
            }
        }
    }
}
