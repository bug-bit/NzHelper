package me.neko.nzhelper.core.database

import me.neko.nzhelper.core.database.entity.WebDavConfigEntity
import me.neko.nzhelper.core.webdav.WebDavSettings
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/** All requests in a batch share one immutable destination, including credentials. */
internal class WebDavRemote(
    client: OkHttpClient,
    val target: WebDavConfigEntity,
    val guard: () -> Unit
) {
    val client = client.newBuilder().followRedirects(false).build()
    val endpoint = WebDavSettings.endpoint(target)
    private val auth = Credentials.basic(target.username, target.password, Charsets.UTF_8)
    private val base = target.url.trimEnd('/').toHttpUrl().also {
        require(it.query == null && it.fragment == null && it.username.isEmpty() && it.password.isEmpty())
    }
    private val root = WebDavSettings.remotePath(target).split('/').filter(String::isNotBlank).also {
        require(it.all(::validSegment))
    }
    private val directories = mutableSetOf<HttpUrl>()

    data class Child(
        val name: String,
        val isDir: Boolean,
        val length: Long,
        val lastModified: String?,
        val tag: String?
    )

    private fun segments(path: String): List<String> {
        if (path.isEmpty()) return root
        val parts = path.removeSuffix("/").split('/')
        require(parts.all(::validSegment)) { "无效的备份路径" }
        return root + parts
    }

    private fun request(url: HttpUrl) = Request.Builder().url(url)
        .header("Authorization", auth)
        .build()

    fun request(path: String): Request {
        val builder = base.newBuilder()
        segments(path).forEach { builder.addPathSegment(it) }
        if (path.isEmpty() || path.endsWith('/')) builder.addPathSegment("")
        return request(builder.build())
    }

    private fun execute(request: Request): Response {
        guard()
        val response = client.newCall(request).execute()
        try {
            guard()
            if (response.request.method != request.method || response.request.url != request.url) {
                throw IOException("WebDAV 请求地址已变化")
            }
            return response
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    fun ensureDirectory(path: String) {
        val builder = base.newBuilder()
        for (segment in segments(path)) {
            val url = builder.addPathSegment(segment).build()
            if (url in directories) continue
            val create = request(url).newBuilder().method("MKCOL", null).build()
            execute(create).use { response ->
                // Some servers canonicalize an existing collection with a trailing slash.
                val canonical = response.code in listOf(301, 308) &&
                    response.header("Location")?.let(url::resolve) == url.newBuilder().addPathSegment("").build()
                if (response.code !in completed && response.code != 405 && !canonical) {
                    throw UploadHttpException("无法创建远程目录", response.code)
                }
                directories += url
            }
        }
    }

    fun publish(path: String, bytes: ByteArray, stage: String) {
        require(path.endsWith(".meta") || path.endsWith(".nz"))
        val body = bytes.toRequestBody("application/octet-stream".toMediaType())
        val put = request(path).newBuilder().put(body).build()
        var code = execute(put).use { it.code }
        if (code == 409) {
            ensureDirectory("")
            code = execute(put).use { it.code }
        }
        if (code !in completed) throw UploadHttpException(stage, code)
    }

    fun delete(path: String, tag: String? = null) {
        require(path.isNotEmpty())
        val delete = request(path).newBuilder().delete().apply {
            if (tag != null) header("If-Match", requireNotNull(VideoTransfer.strongTag(tag)))
        }.build()
        execute(delete).use {
            if (it.code != 404 && it.code !in completed) throw UploadHttpException("删除云端文件失败", it.code)
        }
    }

    fun open(path: String): InputStream {
        val response = execute(request(path))
        try {
            if (response.code != 200) throw UploadHttpException("下载备份文件失败", response.code)
            if (response.body.contentType()?.subtype.equals("html", ignoreCase = true)) {
                throw IOException("下载响应无效")
            }
            val length = response.completeLength()
            val manifest = path.endsWith(".meta")
            if (manifest && length > MAX_MANIFEST_BYTES) throw IOException("备份清单超出大小限制")
            return object : FilterInputStream(response.body.byteStream()) {
                private var count = 0L
                private var nextCheck = CHECK_INTERVAL

                private fun checkRead(n: Int) {
                    if (n > 0) count += n
                    if (manifest && count > MAX_MANIFEST_BYTES) throw IOException("备份清单超出大小限制")
                    if (length >= 0 && (count > length || (n == -1 && count != length))) {
                        throw IOException("下载内容不完整")
                    }
                    if (n == -1 || count >= nextCheck) {
                        guard()
                        nextCheck = count + CHECK_INTERVAL
                    }
                }

                override fun read() = super.read().also { checkRead(if (it == -1) -1 else 1) }
                override fun read(b: ByteArray, off: Int, len: Int) =
                    super.read(b, off, minOf(len, (nextCheck - count).toInt())).also(::checkRead)
                override fun close() = response.close()
            }
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    fun read(path: String): ByteArray = open(path).use { it.readBytes() }

    private fun Response.completeLength(): Long {
        if (header("Content-Range") != null) throw IOException("下载内容不完整")
        val actual = body.contentLength()
        val declared = header("Content-Length") ?: return actual
        val length = declared.toLongOrNull()
        if (length == null || length < 0 || (actual >= 0 && actual != length)) {
            throw IOException("下载内容不完整")
        }
        return length
    }

    fun list(path: String = "", allowMissing: Boolean = false): List<Child> {
        val folder = if (path.isEmpty() || path.endsWith('/')) path else "$path/"
        val query = request(folder).newBuilder().method("PROPFIND", listBody)
            .header("Depth", "1").build()
        return execute(query).use { response ->
            if (allowMissing && response.code == 404) return emptyList()
            if (response.code != 207) throw UploadHttpException("获取备份列表失败", response.code)
            val length = response.completeLength()
            val source = response.body.source()
            if (source.request(MAX_LIST_BYTES + 1)) incomplete()
            val bytes = source.readByteArray()
            if (length >= 0 && length != bytes.size.toLong()) incomplete()
            parseListing(query.url, bytes.toString(Charsets.UTF_8)).also { guard() }
        }
    }

    // This result can authorize deletion. Refuse a partial or ambiguous listing, even
    // if the well-formed part would have been enough to populate the backup picker.
    private fun parseListing(url: HttpUrl, xml: String): List<Child> {
        val root = parseDavMultistatus(xml) ?: incomplete()
        val responses = root.children("response")
        if (root.children("error").isNotEmpty() ||
            root.getElementsByTagNameNS("DAV:", "response").length != responses.size
        ) incomplete()
        val parent = url.pathSegments.dropLast(1)
        val children = linkedMapOf<String, Child>()
        var self = false
        for (response in responses) {
            val href = response.children("href").singleOrNull()?.textContent?.trim() ?: incomplete()
            if (href.isEmpty() || '\\' in href || illegalHref.containsMatchIn(href)) incomplete()
            val child = url.resolve(href) ?: incomplete()
            if (child.scheme != url.scheme || child.host != url.host || child.port != url.port ||
                child.username.isNotEmpty() || child.password.isNotEmpty() ||
                child.query != null || child.fragment != null
            ) incomplete()
            val segments = child.pathSegments.let { if (it.last().isEmpty()) it.dropLast(1) else it }
            val props = response.properties()
            val type = props.flatMap { it.children("resourcetype") }.singleOrNull() ?: incomplete()
            val directory = type.children("collection").isNotEmpty()
            if (!directory && (type.getElementsByTagName("*").length > 0 || type.textContent.isNotBlank())) {
                incomplete()
            }
            if (segments == parent) {
                if (self || !directory) incomplete()
                self = true
                continue
            }
            if (segments.size != parent.size + 1 || segments.dropLast(1) != parent) incomplete()
            val name = segments.last()
            if (!validSegment(name) || name in children || (!directory && child.encodedPath.endsWith('/'))) {
                incomplete()
            }
            fun optional(property: String) =
                props.flatMap { it.children(property) }.singleOrNull()?.textContent?.trim()
            children[name] = Child(
                name, directory, optional("getcontentlength")?.toLongOrNull()?.takeIf { it >= 0 } ?: -1L,
                optional("getlastmodified"), VideoTransfer.strongTag(optional("getetag"))
            )
        }
        if (!self) incomplete()
        return children.values.toList()
    }

    private fun Element.properties(): List<Element> {
        if (children("status").isNotEmpty() || children("error").isNotEmpty()) incomplete()
        return children("propstat").mapNotNull { group ->
            val prop = group.children("prop").singleOrNull() ?: incomplete()
            when (group.statusCode()) {
                200 -> prop
                404 -> if (prop.children("resourcetype").isEmpty()) null else incomplete()
                else -> incomplete()
            }
        }
    }

    private companion object {
        val completed = setOf(200, 201, 204)
        const val CHECK_INTERVAL = 64L * 1024
        const val MAX_LIST_BYTES = 8L * 1024 * 1024
        const val MAX_MANIFEST_BYTES = 8L * 1024 * 1024
        val listBody = """
            <propfind xmlns="DAV:"><prop>
                <getcontentlength/><getlastmodified/><getetag/><resourcetype/>
            </prop></propfind>
        """.trimIndent().toRequestBody("application/xml; charset=utf-8".toMediaType())
        val illegalHref = Regex("(?i)(?:^|/)(?:[.]|%2e){1,2}(?:/|$)|%2f|%5c")

        fun validSegment(name: String) = name.isNotBlank() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it.isISOControl() } && !illegalHref.containsMatchIn(name)

        fun incomplete(): Nothing = throw IOException("WebDAV 目录列表不完整")
    }
}
