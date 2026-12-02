package me.neko.nzhelper.core.database

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.neko.nzhelper.NzApplication
import me.neko.nzhelper.core.database.entity.AiConfigEntity
import me.neko.nzhelper.core.datastore.BackupSettings
import me.neko.nzhelper.core.datastore.TagSettings
import me.neko.nzhelper.core.model.BackupModules
import me.neko.nzhelper.core.model.Session
import me.neko.nzhelper.core.model.WebDavBackupPayload
import me.neko.nzhelper.core.security.BackupCipher
import me.neko.nzhelper.core.security.BackupPasswordUnavailableException
import me.neko.nzhelper.core.security.PhotoCipher
import me.neko.nzhelper.core.util.PhotoDebugLog
import me.neko.nzhelper.core.util.SafFolder
import me.neko.nzhelper.core.util.SessionPhotoManager
import me.neko.nzhelper.core.webdav.WebDavSettings
import me.neko.nzhelper.core.worker.PhotoSyncWorker
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import java.text.SimpleDateFormat
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

object BackupRepository {

    private const val WEBDAV_BACKUP_FILENAME = "nzHelper_backup.nz"
    private const val BACKUP_FILENAME_PREFIX = "nzHelper_backup_"
    private val BACKUP_FILENAME_PATTERN =
        Regex("""nzHelper_backup_(auto|manual)_(\d{8}_\d{6}_\d{3})\.nz""")
    private const val CONNECT_TIMEOUT = 15_000L
    private const val READ_TIMEOUT = 30_000L

    private const val PHOTO_DIR_NAME = "image"
    private const val PHOTO_FILE_EXT = ".nzimg"
    private const val META_FILE_EXT = ".meta"
    private const val PHOTO_REGISTRY_PREFS = "webdav_photo_registry"
    private const val PHOTO_CLEANUP_TIME_KEY = "last_photo_cleanup"
    private const val PHOTO_CLEANUP_INTERVAL = 24 * 60 * 60 * 1000L

    enum class BackupType { AUTO, MANUAL }

    data class WebDavBackupFile(
        val fileName: String,
        val type: BackupType?,
        val timestamp: Long,
        val size: Long,
        val legacy: Boolean
    )

    private val gson = NzApplication.gson

    /** 全局复用的 OkHttpClient 单例，避免每次请求创建新实例 */
    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT, TimeUnit.MILLISECONDS)
            .writeTimeout(READ_TIMEOUT, TimeUnit.MILLISECONDS)
            .build()
    }

    private fun buildAuthHeader(context: Context): String? {
        val user = WebDavSettings.getUsername(context)
        val pass = WebDavSettings.getPassword(context)
        if (user.isBlank()) return null
        val credentials = "$user:$pass"
        return "Basic " + Base64.encodeToString(
            credentials.toByteArray(),
            Base64.NO_WRAP
        )
    }

    private fun encodeWebDavPath(path: String): String {
        if (path.isBlank()) return ""
        val normalized = if (path.startsWith("/")) path else "/$path"
        return normalized.split("/").filter { it.isNotBlank() }.joinToString("/") { segment ->
            java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }.let { if (it.isBlank()) "" else "/$it" }
    }

    private fun buildFullUrl(context: Context, fileName: String): String {
        val baseUrl = WebDavSettings.getUrl(context).trimEnd('/')
        val remotePath = WebDavSettings.getRemotePath(context).trimEnd('/')
        val encodedPath = encodeWebDavPath(remotePath)
        val finalFileName = if (fileName.startsWith("/")) fileName else "/$fileName"
        return "$baseUrl$encodedPath$finalFileName"
    }

    private fun backupFileName(type: BackupType, timeMillis: Long): String {
        val timeStr = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
            .format(Date(timeMillis))
        return "${BACKUP_FILENAME_PREFIX}${type.name.lowercase(Locale.US)}_$timeStr.nz"
    }

    private fun parseTimestampedFileName(fileName: String): Pair<BackupType, Long>? {
        val match = BACKUP_FILENAME_PATTERN.matchEntire(fileName) ?: return null
        val type = if (match.groupValues[1] == "auto") BackupType.AUTO else BackupType.MANUAL
        val timestamp = try {
            SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
                .parse(match.groupValues[2])?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
        return type to timestamp
    }

    private fun deleteRemoteFile(url: String, auth: String): Boolean {
        val request = Request.Builder()
            .url(url)
            .delete()
            .header("Authorization", auth)
            .build()
        return try {
            okHttpClient.newCall(request).execute().use { it.isSuccessful || it.code == 404 }
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    private fun ensureRemoteDirectory(context: Context): Boolean =
        ensureRemotePath(context, emptyList())

    private fun ensureRemotePath(context: Context, extraSegments: List<String>): Boolean {
        val baseUrl = WebDavSettings.getUrl(context).trimEnd('/')
        val remotePath = WebDavSettings.getRemotePath(context).trim().trimEnd('/')
        val auth = buildAuthHeader(context) ?: return false
        val client = okHttpClient

        val segments = remotePath.split("/").filter { it.isNotBlank() } + extraSegments
        if (segments.isEmpty()) return true
        var currentUrl = baseUrl

        for (segment in segments) {
            val encodedSegment = java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
            currentUrl = "$currentUrl/$encodedSegment"

            val mkcolRequest = Request.Builder()
                .url(currentUrl)
                .method("MKCOL", null)
                .header("Authorization", auth)
                .build()

            try {
                client.newCall(mkcolRequest).execute().use { resp ->
                    if (!(resp.code == 201 || resp.code == 405 || resp.code == 301)) {
                        return false
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                return false
            }
        }
        return true
    }

    private fun tryPut(
        url: String,
        auth: String,
        bytes: ByteArray,
        mediaType: okhttp3.MediaType?
    ): Int {
        val body = bytes.toRequestBody(mediaType)
        val request = Request.Builder()
            .url(url)
            .put(body)
            .header("Authorization", auth)
            .header("Content-Type", "application/octet-stream")
            .build()

        return okHttpClient.newCall(request).execute().use { it.code }
    }

    suspend fun exportNzBytes(
        context: Context,
        modules: BackupModules = BackupModules.ALL
    ): ByteArray = withContext(Dispatchers.IO) {
        val aiConfigMap = if (modules.aiConfig) {
            val db = AppDatabase.get(context)
            val entries = db.aiConfigDao().getAll()
            entries.associate { it.key to it.value }
        } else emptyMap()

        val payload = WebDavBackupPayload(
            version = 4,
            exportedAt = System.currentTimeMillis(),
            sessions = if (modules.sessions) {
                val all = SessionRepository.loadSessions(context)
                if (modules.images) all else all.map { it.copy(photos = emptyList()) }
            } else emptyList(),
            recycleBin = if (modules.recycleBin) {
                val all = RecycleRepository.loadRecycleBin(context)
                if (modules.images) all else all.map {
                    it.copy(session = it.session.copy(photos = emptyList()))
                }
            } else emptyList(),
            categories = if (modules.taxonomy) TagSettings.getCategories(context) else emptyList(),
            tagGroups = if (modules.taxonomy) TagSettings.getGroups(context) else emptyList(),
            tags = if (modules.taxonomy) TagSettings.getTags(context) else emptyList(),
            archivedTags = if (modules.taxonomy) TagSettings.getArchivedTags(context) else emptyList(),
            aiConfig = aiConfigMap,
            imageKey = if (modules.images) PhotoCipher.getImageKeyBase64(context) else null
        )
        val json = gson.toJson(payload)
        BackupCipher.encrypt(context, json.toByteArray(Charsets.UTF_8))
    }

    private suspend fun applyPayload(
        context: Context,
        payload: WebDavBackupPayload,
        modules: BackupModules
    ): Pair<Int, Int> {
        var addedSessions = 0
        var addedRecycle = 0

        if (modules.sessions) {
            val currentSessions = SessionRepository.loadSessions(context)
            val mergedSessions = (currentSessions + payload.sessions.orEmpty())
                .distinctBy { Mappers.sessionKey(it) }
                .map { TagSettings.migrateLegacySession(context, it) }
            SessionRepository.saveSessions(context, mergedSessions, triggerAutoBackup = false)
            addedSessions = mergedSessions.size - currentSessions.size
        }

        if (modules.recycleBin) {
            val currentRecycle = RecycleRepository.loadRecycleBin(context)
            val mergedRecycle = (currentRecycle + payload.recycleBin.orEmpty())
                .distinctBy { Mappers.sessionKey(it.session) }
                .map { it.copy(session = TagSettings.migrateLegacySession(context, it.session)) }
            RecycleRepository.saveRecycleBin(context, mergedRecycle)
            addedRecycle = mergedRecycle.size - currentRecycle.size
        }

        if (modules.taxonomy) {
            TagSettings.mergeTaxonomy(
                context,
                payload.categories,
                payload.tagGroups,
                payload.tags
            )
            TagSettings.mergeArchivedTags(context, payload.archivedTags.orEmpty())
        }

        if (modules.aiConfig && !payload.aiConfig.isNullOrEmpty()) {
            val aiDao = AppDatabase.get(context).aiConfigDao()
            for ((key, value) in payload.aiConfig) {
                aiDao.upsert(AiConfigEntity(key, value))
            }
        }

        return addedSessions to addedRecycle
    }

    data class BackupPreview(
        val payload: WebDavBackupPayload,
        val legacySessionsOnly: Boolean = false
    ) {
        val sessionCount: Int get() = payload.sessions.orEmpty().size
        val recycleCount: Int get() = payload.recycleBin.orEmpty().size
        val taxonomyCount: Int
            get() = payload.categories.orEmpty().size +
                    payload.tagGroups.orEmpty().size +
                    payload.tags.orEmpty().size
        val aiConfigCount: Int get() = payload.aiConfig?.size ?: 0
        val imageCount: Int
            get() = payload.sessions.orEmpty().sumOf { it.photos.size } +
                    payload.recycleBin.orEmpty().sumOf { it.session.photos.size }
    }

    suspend fun previewNzBytes(
        context: Context,
        data: ByteArray
    ): Pair<BackupPreview?, String> = withContext(Dispatchers.IO) {
        val plain = try {
            BackupCipher.decrypt(context, data)
        } catch (e: BackupPasswordUnavailableException) {
            return@withContext null to (e.message ?: "备份密码不可用")
        } ?: return@withContext null to "备份密码不匹配或文件已损坏"
        decodeNzPlainBytes(plain)
    }

    suspend fun previewFromUriWithPassword(
        context: Context,
        uri: Uri,
        password: String
    ): Pair<BackupPreview?, String> = withContext(Dispatchers.IO) {
        val bytes = readBytes(context, uri) ?: return@withContext null to "无法读取文件"
        if (BackupCipher.isNzFile(bytes)) {
            val plain = BackupCipher.decryptWithPassword(password, bytes)
                ?: return@withContext null to "备份密码不正确"
            return@withContext decodeNzPlainBytes(plain)
        }
        decodePlainBackup(String(bytes, Charsets.UTF_8))
    }

    suspend fun previewFromUri(
        context: Context,
        uri: Uri
    ): Pair<BackupPreview?, String> = withContext(Dispatchers.IO) {
        val bytes = readBytes(context, uri) ?: return@withContext null to "无法读取文件"
        if (BackupCipher.isNzFile(bytes)) {
            return@withContext previewNzBytes(context, bytes)
        }
        decodePlainBackup(String(bytes, Charsets.UTF_8))
    }

    private fun readBytes(context: Context, uri: Uri): ByteArray? = try {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    } catch (e: Exception) {
        e.printStackTrace()
        null
    }

    private fun decodeNzPlainBytes(plain: ByteArray): Pair<BackupPreview?, String> {
        val payload = try {
            gson.fromJson(String(plain, Charsets.UTF_8), WebDavBackupPayload::class.java)
                .normalized()
        } catch (_: Exception) {
            null
        } ?: return null to "备份内容格式无效"
        return BackupPreview(payload) to ""
    }

    private fun decodePlainBackup(text: String): Pair<BackupPreview?, String> {
        val payload = try {
            gson.fromJson(text, WebDavBackupPayload::class.java).normalized()
        } catch (_: Exception) {
            null
        }
        if (payload != null && payload.version > 0) {
            return BackupPreview(payload) to ""
        }
        val listType = com.google.gson.reflect.TypeToken
            .getParameterized(
                List::class.java,
                me.neko.nzhelper.core.model.Session::class.java
            ).type
        val sessions = try {
            gson.fromJson<List<me.neko.nzhelper.core.model.Session>>(text, listType)
        } catch (_: Exception) {
            null
        } ?: return null to "无法识别的备份格式"
        return BackupPreview(
            payload = WebDavBackupPayload(
                version = 1,
                exportedAt = 0L,
                sessions = sessions
            ),
            legacySessionsOnly = true
        ) to ""
    }

    suspend fun applyPreview(
        context: Context,
        preview: BackupPreview,
        modules: BackupModules
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val effective = if (preview.legacySessionsOnly) {
            BackupModules(
                sessions = modules.sessions,
                recycleBin = false,
                taxonomy = false,
                aiConfig = false,
                images = false
            )
        } else {
            modules
        }
        if (effective.images) {
            PhotoCipher.adoptImageKeyIfAbsent(context, preview.payload.imageKey)
        }
        PhotoDebugLog.log(
            context,
            "apply: modules=$effective legacy=${preview.legacySessionsOnly} " +
                    "imageKey=${preview.payload.imageKey != null} photos=${preview.imageCount} " +
                    "sessions=${preview.sessionCount} recycle=${preview.recycleCount}"
        )
        val (addedS, addedR) = applyPayload(context, preview.payload, effective)
        val parts = mutableListOf<String>()
        if (effective.sessions) parts += "记录 +$addedS"
        if (effective.recycleBin) parts += "回收站 +$addedR"
        if (effective.taxonomy) parts += "标签体系已合并"
        true to if (parts.isEmpty()) "未选择任何模块" else "恢复成功：${parts.joinToString("，")}"
    }

    suspend fun backupToWebDav(
        context: Context,
        modules: BackupModules = BackupModules.ALL,
        type: BackupType = BackupType.MANUAL
    ): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (!WebDavSettings.isConfigured(context)) {
                return@withContext false to "未配置 WebDAV 服务器"
            }
            try {
                val backupName = backupFileName(type, System.currentTimeMillis())
                PhotoDebugLog.log(context, "backup start: type=$type modules=$modules name=$backupName")
                val imageSessions = if (modules.images) {
                    buildList {
                        if (modules.sessions) addAll(SessionRepository.loadSessions(context))
                        if (modules.recycleBin) {
                            addAll(RecycleRepository.loadRecycleBin(context).map { it.session })
                        }
                    }.distinctBy { safeRecordKey(it) }
                } else emptyList()

                if (modules.images) {
                    uploadPhotosToWebDav(context, imageSessions)
                    uploadBackupMeta(context, backupName, imageSessions)
                }

                val data = exportNzBytes(context, modules)
                val mediaType = "application/octet-stream".toMediaTypeOrNull()

                val url = buildFullUrl(context, backupName)
                val auth = buildAuthHeader(context)
                    ?: return@withContext false to "未配置 WebDAV 服务器"

                var respCode = tryPut(url, auth, data, mediaType)

                if (respCode == 409) {
                    if (ensureRemoteDirectory(context)) {
                        deleteRemoteFile(url, auth)
                        respCode = tryPut(url, auth, data, mediaType)
                    } else {
                        return@withContext false to "无法创建远程目录"
                    }
                }

                if (respCode in 200..299) {
                    val currentTime = System.currentTimeMillis()
                    WebDavSettings.setLastBackupTime(context, currentTime)
                    pruneOldBackups(context, type)

                    if (modules.images) {
                        maybeCleanupOrphanPhotos(context, type)
                    }

                    val timeStr = SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss", Locale.getDefault()
                    ).format(Date(currentTime))
                    true to "备份成功 ($timeStr)"
                } else {
                    false to "备份失败: HTTP $respCode"
                }
            } catch (e: Exception) {
                e.printStackTrace()
                false to "备份失败: ${e.message ?: "未知错误"}"
            }
        }

    suspend fun previewFromWebDav(
        context: Context,
        fileName: String = WEBDAV_BACKUP_FILENAME
    ): Pair<BackupPreview?, String> = withContext(Dispatchers.IO) {
        if (!WebDavSettings.isConfigured(context)) {
            return@withContext null to "未配置 WebDAV 服务器"
        }
        try {
            val url = buildFullUrl(context, fileName)
            val auth = buildAuthHeader(context)
                ?: return@withContext null to "未配置 WebDAV 服务器"

            val request = Request.Builder()
                .url(url)
                .get()
                .header("Authorization", auth)
                .build()

            okHttpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val msg = when (resp.code) {
                        404, 403, 405 -> "恢复失败: 服务器上未找到备份文件 (HTTP ${resp.code})"
                        401 -> "恢复失败: 认证失败 (HTTP 401)"
                        else -> "恢复失败: HTTP ${resp.code}"
                    }
                    return@withContext null to msg
                }
                val body = resp.body.bytes()

                if (BackupCipher.isNzFile(body)) {
                    val result = previewNzBytes(context, body)
                    result.first?.let { p ->
                        PhotoDebugLog.log(
                            context,
                            "cloud preview $fileName imageKey=${p.payload.imageKey != null} " +
                                    "photos=${p.imageCount} sessions=${p.sessionCount} " +
                                    "recycle=${p.recycleCount} legacy=${p.legacySessionsOnly}"
                        )
                    }
                    return@withContext result
                }

                val text = String(body, Charsets.UTF_8)
                val legacyPayload = try {
                    gson.fromJson(text, WebDavBackupPayload::class.java).normalized()
                } catch (_: Exception) {
                    null
                }
                if (legacyPayload != null && legacyPayload.version > 0) {
                    return@withContext BackupPreview(legacyPayload) to ""
                }
                val remoteSessions = SessionRepository.parseSessionsJson(context, text)
                BackupPreview(
                    payload = WebDavBackupPayload(
                        version = 1,
                        exportedAt = 0L,
                        sessions = remoteSessions
                    ),
                    legacySessionsOnly = true
                ) to ""
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null to "恢复失败: ${e.message ?: "未知错误"}"
        }
    }

    suspend fun listWebDavBackups(
        context: Context
    ): Pair<List<WebDavBackupFile>, String> = withContext(Dispatchers.IO) {
        if (!WebDavSettings.isConfigured(context)) {
            return@withContext emptyList<WebDavBackupFile>() to "未配置 WebDAV 服务器"
        }
        try {
            val baseUrl = WebDavSettings.getUrl(context).trimEnd('/')
            val encodedPath = encodeWebDavPath(WebDavSettings.getRemotePath(context).trimEnd('/'))
            val auth = buildAuthHeader(context)
                ?: return@withContext emptyList<WebDavBackupFile>() to "未配置 WebDAV 服务器"

            val propfindBody = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                    "<d:propfind xmlns:d=\"DAV:\">" +
                    "<d:prop><d:getcontentlength/><d:getlastmodified/><d:resourcetype/></d:prop>" +
                    "</d:propfind>"

            val request = Request.Builder()
                .url("$baseUrl$encodedPath/")
                .method(
                    "PROPFIND",
                    propfindBody.toRequestBody("application/xml".toMediaTypeOrNull())
                )
                .header("Authorization", auth)
                .header("Depth", "1")
                .build()

            okHttpClient.newCall(request).execute().use { resp ->
                if (!(resp.isSuccessful || resp.code == 207)) {
                    val msg = when (resp.code) {
                        401 -> "获取备份列表失败: 认证失败 (HTTP 401)"
                        else -> "获取备份列表失败: HTTP ${resp.code}"
                    }
                    return@withContext emptyList<WebDavBackupFile>() to msg
                }
                val body = resp.body.bytes()
                parseBackupFileList(body).sortedByDescending { it.timestamp } to ""
            }
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList<WebDavBackupFile>() to "获取备份列表失败: ${e.message ?: "未知错误"}"
        }
    }

    private fun parseBackupFileList(body: ByteArray): List<WebDavBackupFile> {
        val files = mutableListOf<WebDavBackupFile>()
        try {
            val parser = android.util.Xml.newPullParser()
            parser.setInput(body.inputStream(), "UTF-8")
            var eventType = parser.eventType
            var href: String? = null
            var lastModified: String? = null
            var length = -1L
            var collection = false
            var inHref = false
            var inLastModified = false
            var inLength = false

            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "response" -> {
                            href = null
                            lastModified = null
                            length = -1L
                            collection = false
                        }

                        "href" -> inHref = true
                        "getlastmodified" -> inLastModified = true
                        "getcontentlength" -> inLength = true
                        "collection" -> collection = true
                    }

                    XmlPullParser.TEXT -> {
                        if (inHref) href = parser.text
                        if (inLastModified) lastModified = parser.text
                        if (inLength) length = parser.text.toLongOrNull() ?: -1L
                    }

                    XmlPullParser.END_TAG -> when (parser.name) {
                        "href" -> inHref = false
                        "getlastmodified" -> inLastModified = false
                        "getcontentlength" -> inLength = false
                        "response" -> {
                            if (!collection && !href.isNullOrBlank()) {
                                val fileName = decodeFileNameFromHref(href)
                                if (fileName != null) {
                                    val timestamped = parseTimestampedFileName(fileName)
                                    val file = if (timestamped != null) {
                                        WebDavBackupFile(
                                            fileName = fileName,
                                            type = timestamped.first,
                                            timestamp = timestamped.second,
                                            size = length,
                                            legacy = false
                                        )
                                    } else if (fileName == WEBDAV_BACKUP_FILENAME) {
                                        WebDavBackupFile(
                                            fileName = fileName,
                                            type = null,
                                            timestamp = parseLastModified(lastModified),
                                            size = length,
                                            legacy = true
                                        )
                                    } else {
                                        null
                                    }
                                    file?.let { files.add(it) }
                                }
                            }
                        }
                    }
                }
                eventType = parser.next()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return files
    }

    private fun decodeFileNameFromHref(href: String): String? {
        val raw = href.substringAfterLast('/').trim()
        if (raw.isBlank()) return null
        val decoded = try {
            java.net.URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
        } catch (_: Exception) {
            raw
        }
        return decoded.trimEnd('/').ifBlank { null }
    }

    private fun parseLastModified(text: String?): Long {
        if (text.isNullOrBlank()) return 0L
        return try {
            ZonedDateTime.parse(text.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant().toEpochMilli()
        } catch (_: Exception) {
            0L
        }
    }

    private suspend fun pruneOldBackups(context: Context, type: BackupType) {
        val keepCount = when (type) {
            BackupType.AUTO -> BackupSettings.getAutoKeepCount(context)
            BackupType.MANUAL -> BackupSettings.getManualKeepCount(context)
        }
        val (files, _) = listWebDavBackups(context)
        val candidates = files
            .filter { !it.legacy && it.type == type }
            .sortedByDescending { it.timestamp }
        if (candidates.size <= keepCount) return
        val auth = buildAuthHeader(context) ?: return
        candidates.drop(keepCount).forEach { file ->
            val url = buildFullUrl(context, file.fileName)
            if (!deleteRemoteFile(url, auth)) {
                Log.w("BackupRepository", "清理过期备份失败: ${file.fileName}")
            }
            deleteRemoteFile(buildFullUrl(context, metaFileName(file.fileName)), auth)
        }
    }

    suspend fun testWebDavConnection(
        url: String,
        username: String,
        password: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val cleanUrl = url.trimEnd('/')
            val credentials = "$username:$password"
            val auth = "Basic " + Base64.encodeToString(
                credentials.toByteArray(), Base64.NO_WRAP
            )

            val request = Request.Builder()
                .url("$cleanUrl/")
                .method("PROPFIND", "".toRequestBody("application/xml".toMediaTypeOrNull()))
                .header("Authorization", auth)
                .header("Depth", "0")
                .build()

            okHttpClient.newCall(request).execute().use { resp ->
                when {
                    resp.isSuccessful || resp.code == 207 -> true to "连接成功"
                    resp.code == 401 -> false to "用户名或密码错误"
                    resp.code == 403 -> false to "无访问权限"
                    else -> false to "连接失败: HTTP ${resp.code}"
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            false to "连接失败: ${e.message ?: "未知错误"}"
        }
    }

    suspend fun autoBackupIfNeeded(context: Context) {
        if (!WebDavSettings.isAutoBackupEnabled(context)) return
        if (!WebDavSettings.isConfigured(context)) return
        backupToWebDav(context, BackupModules.ALL, BackupType.AUTO)
    }

    // ── 图片备份：本地文件夹导出/导入 ──

    private fun safeRecordKey(session: Session): String =
        Mappers.sessionKey(session).replace(':', '-')

    private fun photoUrlPath(recordKey: String, photoId: String): String =
        "$PHOTO_DIR_NAME/$recordKey/$photoId$PHOTO_FILE_EXT"

    private fun metaFileName(backupFileName: String): String =
        backupFileName.removeSuffix(".nz") + META_FILE_EXT

    private suspend fun collectPhotoSessions(
        context: Context,
        modules: BackupModules
    ): List<Session> = buildList {
        if (modules.sessions) addAll(SessionRepository.loadSessions(context))
        if (modules.recycleBin) {
            addAll(RecycleRepository.loadRecycleBin(context).map { it.session })
        }
    }.distinctBy { safeRecordKey(it) }

    suspend fun exportToFolder(
        context: Context,
        treeUri: Uri,
        modules: BackupModules
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val folder = SafFolder(context, treeUri)
            if (folder.listChildren().isNotEmpty()) {
                return@withContext false to "所选文件夹不为空，请选择空文件夹"
            }
            val dataName = backupFileName(BackupType.MANUAL, System.currentTimeMillis())
            val dataEntry = folder.createFile(
                folder.rootDocId(),
                dataName,
                "application/octet-stream"
            ) ?: return@withContext false to "无法创建备份文件"
            if (!folder.writeBytes(dataEntry, exportNzBytes(context, modules))) {
                return@withContext false to "无法写入备份文件"
            }

            var photoCount = 0
            if (modules.images) {
                val imagesDir = folder.createDirectory(folder.rootDocId(), PHOTO_DIR_NAME)
                if (imagesDir != null) {
                    for (session in collectPhotoSessions(context, modules)) {
                        if (session.photos.isEmpty()) continue
                        val recordDir = folder.createDirectory(
                            imagesDir.docId,
                            safeRecordKey(session)
                        ) ?: continue
                        for (photo in session.photos) {
                            val source = SessionPhotoManager.photoFile(context, photo.id)
                            if (!source.exists()) continue
                            val encrypted = try {
                                PhotoCipher.encrypt(context, source.readBytes())
                            } catch (e: Exception) {
                                e.printStackTrace()
                                continue
                            }
                            val entry = folder.createFile(
                                recordDir.docId,
                                photo.id + PHOTO_FILE_EXT,
                                "application/octet-stream"
                            ) ?: continue
                            if (folder.writeBytes(entry, encrypted)) photoCount++
                        }
                    }
                }
            }
            true to if (photoCount > 0) {
                "导出成功（含 $photoCount 张图片）"
            } else {
                "导出成功"
            }
        } catch (e: Exception) {
            e.printStackTrace()
            false to "导出失败: ${e.message ?: "未知错误"}"
        }
    }

    suspend fun previewFromFolder(
        context: Context,
        treeUri: Uri
    ): Pair<BackupPreview?, String> = withContext(Dispatchers.IO) {
        try {
            val folder = SafFolder(context, treeUri)
            val dataEntry = folder.listChildren()
                .filter { !it.isDir && it.name.endsWith(".nz") }
                .maxByOrNull { it.name }
            if (dataEntry == null) {
                return@withContext null to "所选文件夹中没有备份数据文件"
            }
            val bytes = folder.readBytes(dataEntry)
                ?: return@withContext null to "无法读取备份文件"
            previewNzBytes(context, bytes)
        } catch (e: Exception) {
            e.printStackTrace()
            null to "读取备份失败: ${e.message ?: "未知错误"}"
        }
    }

    suspend fun restorePhotosFromFolder(
        context: Context,
        treeUri: Uri,
        preview: BackupPreview,
        modules: BackupModules
    ): Int = withContext(Dispatchers.IO) {
        if (!modules.images || preview.legacySessionsOnly) return@withContext 0
        PhotoCipher.adoptImageKeyIfAbsent(context, preview.payload.imageKey)
        val key = try {
            Base64.decode(PhotoCipher.getImageKeyBase64(context), Base64.NO_WRAP)
        } catch (_: Exception) {
            return@withContext 0
        }
        val folder = SafFolder(context, treeUri)
        val imagesDir = folder.listChildren()
            .firstOrNull { it.isDir && it.name == PHOTO_DIR_NAME }
            ?: return@withContext 0

        val filesById = mutableMapOf<String, SafFolder.Entry>()
        folder.listChildren(imagesDir.docId).filter { it.isDir }.forEach { recordDir ->
            folder.listChildren(recordDir.docId).forEach { file ->
                if (!file.isDir && file.name.endsWith(PHOTO_FILE_EXT)) {
                    filesById[file.name.removeSuffix(PHOTO_FILE_EXT)] = file
                }
            }
        }

        val sessions = buildList {
            if (modules.sessions) addAll(preview.payload.sessions.orEmpty())
            if (modules.recycleBin) {
                addAll(preview.payload.recycleBin.orEmpty().map { it.session })
            }
        }
        var restored = 0
        var failed = 0
        sessions.forEach { session ->
            session.photos.forEach inner@{ photo ->
                val target = SessionPhotoManager.photoFile(context, photo.id)
                if (target.exists()) return@inner
                val entry = filesById[photo.id] ?: run {
                    failed++
                    return@inner
                }
                val bytes = folder.readBytes(entry) ?: run {
                    failed++
                    return@inner
                }
                val plain = PhotoCipher.decryptWithKey(key, bytes) ?: run {
                    failed++
                    return@inner
                }
                if (runCatching { target.outputStream().use { it.write(plain) } }.isSuccess) {
                    restored++
                } else {
                    failed++
                }
            }
        }
        PhotoDebugLog.log(
            context,
            "folder restore: dirFiles=${filesById.size} sessions=${sessions.size} " +
                    "restored=$restored failed=$failed"
        )
        if (restored > 0) SessionPhotoManager.notifyPhotosChanged()
        restored
    }

    // ── 图片备份：WebDAV 增量上传与清理 ──

    private fun registryPrefs(context: Context) =
        context.getSharedPreferences(PHOTO_REGISTRY_PREFS, Context.MODE_PRIVATE)

    private fun photoRegistryIdentity(context: Context): String =
        "${WebDavSettings.getUrl(context)}|${WebDavSettings.getRemotePath(context)}|" +
                WebDavSettings.getUsername(context)

    private fun loadUploadedPhotoKeys(context: Context): MutableSet<String> =
        (registryPrefs(context)
            .getStringSet(photoRegistryIdentity(context), emptySet()) ?: emptySet())
            .toMutableSet()

    private fun saveUploadedPhotoKeys(context: Context, keys: Set<String>) {
        registryPrefs(context).edit()
            .putStringSet(photoRegistryIdentity(context), keys)
            .apply()
    }

    private suspend fun uploadPhotosToWebDav(context: Context, sessions: List<Session>) {
        if (sessions.isEmpty()) return
        val auth = buildAuthHeader(context) ?: return
        if (!ensureRemotePath(context, listOf(PHOTO_DIR_NAME))) return
        val uploaded = loadUploadedPhotoKeys(context)
        val mediaType = "application/octet-stream".toMediaTypeOrNull()
        var changed = false
        var uploadedCount = 0
        var failedCount = 0

        for (session in sessions) {
            val recordKey = safeRecordKey(session)
            for (photo in session.photos) {
                val registryKey = "$recordKey/${photo.id}"
                if (registryKey in uploaded) continue
                val file = SessionPhotoManager.photoFile(context, photo.id)
                if (!file.exists()) continue
                val encrypted = try {
                    PhotoCipher.encrypt(context, file.readBytes())
                } catch (e: Exception) {
                    e.printStackTrace()
                    continue
                }
                val url = buildFullUrl(context, photoUrlPath(recordKey, photo.id))
                var code = tryPut(url, auth, encrypted, mediaType)
                if (code == 409) {
                    code = if (ensureRemotePath(context, listOf(PHOTO_DIR_NAME, recordKey))) {
                        tryPut(url, auth, encrypted, mediaType)
                    } else {
                        -1
                    }
                }
                if (code in 200..299) {
                    uploaded += registryKey
                    changed = true
                    uploadedCount++
                } else {
                    failedCount++
                }
            }
        }
        if (changed) saveUploadedPhotoKeys(context, uploaded)
        if (uploadedCount > 0 || failedCount > 0) {
            PhotoDebugLog.log(
                context,
                "upload: new=$uploadedCount failed=$failedCount"
            )
        }
    }

    private fun uploadBackupMeta(
        context: Context,
        backupName: String,
        sessions: List<Session>
    ): Boolean {
        val auth = buildAuthHeader(context) ?: return false
        val records = sessions.map { safeRecordKey(it) }.distinct()
        val json = gson.toJson(mapOf("records" to records))
        val encrypted = try {
            PhotoCipher.encrypt(context, json.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            e.printStackTrace()
            return false
        }
        val mediaType = "application/octet-stream".toMediaTypeOrNull()
        val url = buildFullUrl(context, metaFileName(backupName))
        var code = tryPut(url, auth, encrypted, mediaType)
        if (code == 409) {
            code = if (ensureRemoteDirectory(context)) {
                tryPut(url, auth, encrypted, mediaType)
            } else {
                -1
            }
        }
        val ok = code in 200..299
        if (!ok) PhotoDebugLog.log(context, "meta upload fail code=$code")
        return ok
    }

    private suspend fun maybeCleanupOrphanPhotos(context: Context, type: BackupType) {
        val last = registryPrefs(context).getLong(PHOTO_CLEANUP_TIME_KEY, 0L)
        val now = System.currentTimeMillis()
        if (type != BackupType.MANUAL && now - last < PHOTO_CLEANUP_INTERVAL) return
        registryPrefs(context).edit().putLong(PHOTO_CLEANUP_TIME_KEY, now).apply()
        try {
            cleanupOrphanPhotos(context)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private data class RemoteChild(val name: String, val isDir: Boolean)

    private fun parseRemoteChildren(body: ByteArray): List<RemoteChild> {
        val result = mutableListOf<RemoteChild>()
        try {
            val parser = android.util.Xml.newPullParser()
            parser.setInput(body.inputStream(), "UTF-8")
            var eventType = parser.eventType
            var href: String? = null
            var inHref = false
            var isCollection = false
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "response" -> {
                            href = null
                            isCollection = false
                        }

                        "href" -> inHref = true
                        "collection" -> isCollection = true
                    }

                    XmlPullParser.TEXT -> if (inHref) href = parser.text
                    XmlPullParser.END_TAG -> when (parser.name) {
                        "href" -> inHref = false
                        "response" -> {
                            val name = href?.let { decodeFileNameFromHref(it) }
                            if (!name.isNullOrBlank()) {
                                result += RemoteChild(name, isCollection)
                            }
                        }
                    }
                }
                eventType = parser.next()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return result
    }

    private fun listRemoteChildren(
        context: Context,
        auth: String,
        relativePath: String
    ): List<RemoteChild> {
        val normalized = relativePath.trim('/')
        val url = buildFullUrl(context, if (normalized.isEmpty()) "/" else "$normalized/")
        val propfindBody = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<d:propfind xmlns:d=\"DAV:\">" +
                "<d:prop><d:resourcetype/></d:prop>" +
                "</d:propfind>"
        val request = Request.Builder()
            .url(url)
            .method("PROPFIND", propfindBody.toRequestBody("application/xml".toMediaTypeOrNull()))
            .header("Authorization", auth)
            .header("Depth", "1")
            .build()
        return try {
            okHttpClient.newCall(request).execute().use { resp ->
                if (!(resp.isSuccessful || resp.code == 207)) return emptyList()
                parseRemoteChildren(resp.body.bytes())
            }.filter { child ->
                child.name.isNotBlank() &&
                        child.name != normalized.substringAfterLast('/')
            }
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    private fun deleteRemoteFolder(
        context: Context,
        auth: String,
        relativePath: String
    ): Boolean {
        val normalized = relativePath.trim('/')
        var ok = true
        listRemoteChildren(context, auth, normalized).forEach { child ->
            val childPath = "$normalized/${child.name}"
            val url = buildFullUrl(context, if (child.isDir) "$childPath/" else childPath)
            if (!deleteRemoteFile(url, auth)) ok = false
        }
        val folderUrl = buildFullUrl(context, "$normalized/")
        return deleteRemoteFile(folderUrl, auth) && ok
    }

    private suspend fun cleanupOrphanPhotos(context: Context) {
        val (files, _) = listWebDavBackups(context)
        val backups = files.filter { !it.legacy }
        if (backups.isEmpty()) {
            PhotoDebugLog.log(context, "cleanup: no current backups, skip")
            return
        }
        val auth = buildAuthHeader(context) ?: return
        val key = try {
            Base64.decode(PhotoCipher.getImageKeyBase64(context), Base64.NO_WRAP)
        } catch (_: Exception) {
            return
        }

        val referenced = mutableSetOf<String>()
        for (file in backups) {
            val request = Request.Builder()
                .url(buildFullUrl(context, metaFileName(file.fileName)))
                .get()
                .header("Authorization", auth)
                .build()
            val body = try {
                okHttpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        PhotoDebugLog.log(
                            context,
                            "cleanup: meta missing ${file.fileName} code=${resp.code}"
                        )
                        return
                    }
                    resp.body.bytes()
                }
            } catch (e: Exception) {
                PhotoDebugLog.logThrowable(context, "cleanup: meta error ${file.fileName}", e)
                return
            }
            val plain = PhotoCipher.decryptWithKey(key, body)
            if (plain == null) {
                PhotoDebugLog.log(context, "cleanup: meta decrypt fail ${file.fileName}")
                return
            }
            val records = try {
                JsonParser.parseString(String(plain, Charsets.UTF_8))
                    .asJsonObject.getAsJsonArray("records")
                    ?.mapNotNull { it.asString }
                    ?: return
            } catch (e: Exception) {
                PhotoDebugLog.log(context, "cleanup: meta parse fail ${file.fileName}")
                return
            }
            referenced += records
        }

        val uploaded = loadUploadedPhotoKeys(context)
        var registryChanged = false
        var deletedFolders = 0
        listRemoteChildren(context, auth, "$PHOTO_DIR_NAME/")
            .filter { it.isDir && it.name !in referenced }
            .forEach { folder ->
                deleteRemoteFolder(context, auth, "$PHOTO_DIR_NAME/${folder.name}")
                deletedFolders++
                if (uploaded.removeAll { it.startsWith(folder.name + "/") }) {
                    registryChanged = true
                }
            }
        if (registryChanged) saveUploadedPhotoKeys(context, uploaded)
        PhotoDebugLog.log(
            context,
            "cleanup: backups=${backups.size} referenced=${referenced.size} deleted=$deletedFolders"
        )
    }

    // ── 图片备份：WebDAV 恢复下载 ──

    fun queuePhotoDownload(context: Context) {
        PhotoSyncWorker.enqueue(context)
    }

    suspend fun downloadMissingPhotosFromWebDav(context: Context): Int =
        withContext(Dispatchers.IO) {
            WebDavSettings.preload(context)
            if (!WebDavSettings.isConfigured(context)) {
                PhotoDebugLog.log(context, "download: not configured")
                return@withContext 0
            }
            val auth = buildAuthHeader(context) ?: run {
                PhotoDebugLog.log(context, "download: no auth header")
                return@withContext 0
            }
            val key = try {
                Base64.decode(PhotoCipher.getImageKeyBase64(context), Base64.NO_WRAP)
            } catch (_: Exception) {
                PhotoDebugLog.log(context, "download: image key unavailable")
                return@withContext 0
            }
            val sessions = buildList {
                addAll(SessionRepository.loadSessions(context))
                addAll(RecycleRepository.loadRecycleBin(context).map { it.session })
            }.distinctBy { safeRecordKey(it) }

            val totalPhotos = sessions.sumOf { it.photos.size }
            val missing = sessions.sumOf { session ->
                session.photos.count { !SessionPhotoManager.photoFile(context, it.id).exists() }
            }
            PhotoDebugLog.log(
                context,
                "download: sessions=${sessions.size} photos=$totalPhotos missing=$missing"
            )

            var restored = 0
            var failed = 0
            for (session in sessions) {
                val recordKey = safeRecordKey(session)
                for (photo in session.photos) {
                    val target = SessionPhotoManager.photoFile(context, photo.id)
                    if (target.exists()) continue
                    val request = Request.Builder()
                        .url(buildFullUrl(context, photoUrlPath(recordKey, photo.id)))
                        .get()
                        .header("Authorization", auth)
                        .build()
                    val (plain, code) = try {
                        okHttpClient.newCall(request).execute().use { resp ->
                            if (!resp.isSuccessful) {
                                null to resp.code
                            } else {
                                val bytes = resp.body.bytes()
                                PhotoCipher.decryptWithKey(key, bytes) to resp.code
                            }
                        }
                    } catch (e: Exception) {
                        PhotoDebugLog.logThrowable(context, "download error $recordKey/${photo.id}", e)
                        null to -1
                    }
                    if (plain == null) {
                        failed++
                        PhotoDebugLog.log(
                            context,
                            "download fail $recordKey/${photo.id} code=$code"
                        )
                        continue
                    }
                    if (runCatching { target.outputStream().use { it.write(plain) } }.isSuccess) {
                        restored++
                        if (restored % 5 == 0) SessionPhotoManager.notifyPhotosChanged()
                    } else {
                        failed++
                        PhotoDebugLog.log(context, "download write fail $recordKey/${photo.id}")
                    }
                }
            }
            if (restored > 0) SessionPhotoManager.notifyPhotosChanged()
            PhotoDebugLog.log(context, "download done: restored=$restored failed=$failed")
            restored
        }
}
