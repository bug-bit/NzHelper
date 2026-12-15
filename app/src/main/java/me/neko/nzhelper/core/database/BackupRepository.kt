package me.neko.nzhelper.core.database

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.util.Base64
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.neko.nzhelper.NzApplication
import me.neko.nzhelper.core.database.entity.AiConfigEntity
import me.neko.nzhelper.core.datastore.BackupSettings
import me.neko.nzhelper.core.datastore.BackupSettings.VideoOption
import me.neko.nzhelper.core.datastore.TagSettings
import me.neko.nzhelper.core.model.BackupModules
import me.neko.nzhelper.core.model.RecycleBinItem
import me.neko.nzhelper.core.model.Session
import me.neko.nzhelper.core.model.WebDavBackupPayload
import me.neko.nzhelper.core.security.BackupCipher
import me.neko.nzhelper.core.security.BackupPasswordUnavailableException
import me.neko.nzhelper.core.security.MediaMatch
import me.neko.nzhelper.core.security.PhotoCipher
import me.neko.nzhelper.core.security.VideoCipher
import me.neko.nzhelper.core.util.PhotoDebugLog
import me.neko.nzhelper.core.util.SafFolder
import me.neko.nzhelper.core.util.SessionPhotoManager
import me.neko.nzhelper.core.webdav.WebDavSettings
import me.neko.nzhelper.core.worker.WebDavBackupWorker
import me.neko.nzhelper.core.worker.WebDavMediaWorker
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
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
    private const val CLEANUP_INTERVAL = 24 * 60 * 60 * 1000L

    enum class BackupType { AUTO, MANUAL }

    data class UploadResult(
        val success: Boolean,
        val message: String,
        val retryable: Boolean = false,
        val waitForUnmetered: Boolean = false
    )

    private class MeteredNetwork : Exception()

    data class WebDavBackupFile(
        val fileName: String,
        val type: BackupType?,
        val timestamp: Long,
        val size: Long,
        val legacy: Boolean
    )

    private val gson = NzApplication.gson
    private val backupLock = Mutex()
    private val maintenanceLock = Mutex()
    private val progress = MutableStateFlow<String?>(null)
    val mediaProgress = progress.asStateFlow()

    private class DestinationChanged : Exception()
    private class SettingsChanged : Exception()

    private suspend fun remote(
        expectedEndpoint: String? = null, policy: () -> Unit = {}
    ): WebDavRemote {
        val target = WebDavSettings.configuration.value
        val endpoint = WebDavSettings.endpoint(target)
        val job = currentCoroutineContext()
        if (target.url.isBlank() || target.username.isBlank() ||
            (expectedEndpoint != null && endpoint != expectedEndpoint)
        ) throw DestinationChanged()
        return WebDavRemote(okHttpClient, target) {
            job.ensureActive()
            if (target !== WebDavSettings.configuration.value &&
                WebDavSettings.endpoint(WebDavSettings.configuration.value) != endpoint
            ) throw DestinationChanged()
            policy()
        }.also { it.guard() }
    }

    /** 全局复用的 OkHttpClient 单例，避免每次请求创建新实例 */
    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT, TimeUnit.MILLISECONDS)
            .writeTimeout(READ_TIMEOUT, TimeUnit.MILLISECONDS)
            .build()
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

    suspend fun exportNzBytes(
        context: Context,
        modules: BackupModules = BackupModules.ALL
    ): ByteArray = withContext(Dispatchers.IO) {
        require(!modules.videos) { "视频需要使用文件夹备份" }
        encodePayload(context, snapshot(context, modules))
    }

    private fun encodePayload(context: Context, payload: WebDavBackupPayload) =
        BackupCipher.encrypt(context, gson.toJson(payload).toByteArray(Charsets.UTF_8))

    // A record can move between tables while we back up. Read both sets together and
    // release the transaction before mapping JSON, accessing settings or doing network IO.
    private suspend fun readRecords(context: Context, modules: BackupModules): Pair<List<Session>, List<RecycleBinItem>> {
        if (!modules.sessions && !modules.recycleBin) return emptyList<Session>() to emptyList()
        if (modules.sessions) TagSettings.ensureDefaults(context)
        val db = AppDatabase.get(context)
        val (records, bin) = db.withTransaction {
            val records = if (modules.sessions) db.sessionDao().getAll() else emptyList()
            val bin = if (modules.recycleBin) db.recycleBinDao().getAll() else emptyList()
            records to bin
        }
        return records.map { Mappers.entityToSession(it, gson) } to bin.map {
            val item = Mappers.entityToItem(it, gson)
            item.copy(session = TagSettings.migrateLegacySession(context, item.session))
        }
    }

    private suspend fun snapshot(context: Context, modules: BackupModules): WebDavBackupPayload {
        fun Session.selectedMedia() = copy(
            photos = if (modules.images) photos else emptyList(),
            videos = if (modules.videos) videos else emptyList()
        )
        val aiConfigMap = if (modules.aiConfig) {
            val db = AppDatabase.get(context)
            val entries = db.aiConfigDao().getAll()
            entries.associate { it.key to it.value }
        } else emptyMap()

        val (records, bin) = readRecords(context, modules)
        return WebDavBackupPayload(
            exportedAt = System.currentTimeMillis(),
            sessions = records.map { it.selectedMedia() },
            recycleBin = bin.map { it.copy(session = it.session.selectedMedia()) },
            categories = if (modules.taxonomy) TagSettings.getCategories(context) else emptyList(),
            tagGroups = if (modules.taxonomy) TagSettings.getGroups(context) else emptyList(),
            tags = if (modules.taxonomy) TagSettings.getTags(context) else emptyList(),
            archivedTags = if (modules.taxonomy) TagSettings.getArchivedTags(context) else emptyList(),
            aiConfig = aiConfigMap,
            imageKey = if (modules.images) PhotoCipher.getImageKeyBase64(context) else null,
            videoKey = if (modules.videos) VideoCipher.localKey(context) else null
        )
    }

    private fun WebDavBackupPayload.mediaSessions() =
        sessions.orEmpty() + recycleBin.orEmpty().map { it.session }

    private fun WebDavBackupPayload.videoBackup(context: Context) =
        VideoBackup(context, checkNotNull(videoKey), mediaSessions())

    private suspend fun applyPayload(
        context: Context,
        payload: WebDavBackupPayload,
        modules: BackupModules
    ): Pair<Int, Int> {
        // Preserve local changes while allowing a later restore to fill in omitted videos.
        fun withMedia(current: Session, incoming: Session?): Session {
            val merged = VideoTransfer.merge(current, incoming, modules.videos)
            return if (modules.images && merged.photos.isEmpty() && incoming != null && incoming.photos.isNotEmpty()) {
                merged.copy(photos = incoming.photos)
            } else merged
        }
        var addedSessions = 0
        var addedRecycle = 0

        if (modules.sessions) {
            val currentSessions = SessionRepository.loadSessions(context)
            val incoming = payload.sessions.orEmpty().associateBy(Mappers::sessionKey)
            val existing = currentSessions.map { withMedia(it, incoming[Mappers.sessionKey(it)]) }
            val mergedSessions = (existing + incoming.values)
                .distinctBy { Mappers.sessionKey(it) }
                .map { TagSettings.migrateLegacySession(context, it) }
            SessionRepository.saveSessions(context, mergedSessions, triggerAutoBackup = false)
            addedSessions = mergedSessions.size - currentSessions.size
        }

        if (modules.recycleBin) {
            val currentRecycle = RecycleRepository.loadRecycleBin(context)
            fun recycleKey(item: RecycleBinItem) = Mappers.sessionKey(item.session) to item.deletedTimestamp
            val incoming = payload.recycleBin.orEmpty().associateBy(::recycleKey)
            val existing = currentRecycle.map {
                it.copy(session = withMedia(it.session, incoming[recycleKey(it)]?.session))
            }
            val mergedRecycle = (existing + incoming.values)
                .distinctBy(::recycleKey)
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
        val legacySessionsOnly: Boolean = false,
        val sourceFile: String? = null,
        val sourceDigest: String? = null,
        val sourceEndpoint: String? = null
    ) {
        val sessionCount: Int get() = payload.sessions.orEmpty().size
        val recycleCount: Int get() = payload.recycleBin.orEmpty().size
        val taxonomyCount: Int
            get() = payload.categories.orEmpty().size +
                    payload.tagGroups.orEmpty().size +
                    payload.tags.orEmpty().size
        val aiConfigCount: Int get() = payload.aiConfig?.size ?: 0
        val videoCount: Int
            get() = payload.sessions.orEmpty().sumOf { it.videos.orEmpty().size } +
                    payload.recycleBin.orEmpty().sumOf { it.session.videos.orEmpty().size }
        val imageCount: Int
            get() = payload.sessions.orEmpty().sumOf { it.photos.orEmpty().size } +
                    payload.recycleBin.orEmpty().sumOf { it.session.photos.orEmpty().size }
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
        modules: BackupModules,
        folderUri: Uri? = null,
        fromWebDav: Boolean = false,
        expectedEndpoint: String? = preview.sourceEndpoint
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        backupLock.withLock {
            try {
                val effective = if (preview.legacySessionsOnly) {
                    BackupModules(modules.sessions, false, false, false, false, false)
                } else modules
                // Gson can leave non-null Kotlin fields null in pre-v5 payloads. Populate
                // defaults before using Session.copy(), including for old single-file backups.
                fun Session.selected(): Session {
                    val normalized = TagSettings.migrateLegacySession(context, this)
                    return normalized.copy(
                        videos = if (effective.videos) normalized.videos else emptyList(),
                        photos = if (effective.images || !fromWebDav) normalized.photos else emptyList()
                    )
                }
                val data = preview.payload.copy(
                    sessions = if (effective.sessions) {
                        preview.payload.sessions.orEmpty().map { it.selected() }
                    } else emptyList(),
                    recycleBin = if (effective.recycleBin) {
                        preview.payload.recycleBin.orEmpty().map { it.copy(session = it.session.selected()) }
                    } else emptyList()
                )
                val selected = preview.copy(payload = data)
                if (fromWebDav) {
                    val remote = remote(expectedEndpoint)
                    return@withLock restoreCloudMedia(context, remote, selected, effective)
                }
                if (selected.videoCount == 0) return@withLock applySelected(context, selected, effective)
                val videos = data.videoBackup(context)
                val folder = SafFolder(context, checkNotNull(folderUri))
                val root = checkNotNull(folder.findChild(folder.rootDocId(), "video"))
                var message = ""
                videos.restore(open = { entry ->
                    val record = checkNotNull(folder.findChild(root.docId, entry.record))
                    val file = checkNotNull(folder.findChild(record.docId, "${entry.video.id}.nzvid"))
                    folder.openInput(file)
                }) {
                    message = applySelected(context, selected, effective).second
                }
                true to "$message，视频已恢复"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false to "恢复失败，请检查备份目标、媒体文件、备份密钥和可用空间"
            }
        }
    }

    // Download from the selected snapshot with its original keys. Do not write references
    // to the database until all selected files have passed authentication.
    private suspend fun restoreCloudMedia(
        context: Context, remote: WebDavRemote, preview: BackupPreview, modules: BackupModules
    ): Pair<Boolean, String> {
        val all = WebDavMedia.entries(preview.payload)
        val registry = MediaUploadRegistry(context, remote.target)
        val createdPhotos = VideoRestore()
        val createdVideos = VideoRestore()
        try {
            for (item in all) {
                remote.guard()
                val target = item.file(context)
                try {
                    remote.open(item.path).use { input ->
                        if (target.exists()) {
                            val match = item.compare(input, target)
                            if (match == MediaMatch.CONFLICT) registry.markConflict(item.path)
                            check(match == MediaMatch.MATCH && item.readable(target))
                        } else {
                            val batch = if (item.photo) createdPhotos else createdVideos
                            batch.restore(target) { item.decrypt(input, it) }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    registry.invalidate(item.path)
                    throw e
                }
            }
            remote.guard()
            if (all.any { !it.photo }) VideoCipher.localKey(context, checkNotNull(preview.payload.videoKey))
            return applySelected(context, preview, modules)
        } finally {
            try {
                createdVideos.finish { localMediaSessions(context).flatMap { s -> s.videos.map { it.id } }.toSet() }
            } finally {
                createdPhotos.finish { localMediaSessions(context).flatMap { s -> s.photos.map { it.id } }.toSet() }
                if (all.any { it.photo }) SessionPhotoManager.notifyPhotosChanged()
            }
        }
    }

    private suspend fun localMediaSessions(context: Context): List<Session> {
        val (records, bin) = readRecords(context, BackupModules.ALL)
        return records + bin.map { it.session }
    }

    private suspend fun applySelected(
        context: Context, preview: BackupPreview, effective: BackupModules
    ): Pair<Boolean, String> {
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
        return true to if (parts.isEmpty()) "未选择任何模块" else "恢复成功：${parts.joinToString("，")}"
    }

    suspend fun backupToWebDav(
        context: Context,
        modules: BackupModules = BackupModules.ALL,
        type: BackupType = BackupType.MANUAL,
        expectedEndpoint: String? = WebDavSettings.endpoint(context)
    ): UploadResult = withContext(Dispatchers.IO) {
        if (!WebDavSettings.isConfigured(context)) return@withContext UploadResult(false, "未配置 WebDAV 服务器")
        var confirmed = 0
        var total = 0
        fun failure(message: String, retryable: Boolean = false): UploadResult {
            val detail = when {
                confirmed == 0 -> ""
                confirmed < total -> "。本次已确认 $confirmed 个媒体，还有 ${total - confirmed} 个待确认"
                else -> "。本次 $confirmed 个媒体均已确认，备份尚未发布"
            }
            return UploadResult(false, message + detail, retryable)
        }
        try {
            backupLock.withLock {
                val started = System.currentTimeMillis()
                val payload = snapshot(context, modules)
                val all = WebDavMedia.entries(payload)
                val hasVideos = all.any { !it.photo }
                val remote = remote(expectedEndpoint) {
                    if (type == BackupType.AUTO) {
                        if (!WebDavSettings.isAutoBackupEnabled(context) ||
                            (hasVideos && !BackupSettings.videoOption(context, VideoOption.AUTO))
                        ) throw SettingsChanged()
                        if (hasVideos) checkVideoNetwork(context)
                    }
                }
                val registry = MediaUploadRegistry(context, remote.target)
                val data = encodePayload(context, payload)
                val sync = MediaSync(remote, registry) { it.file(context) }
                try {
                    sync.publish(all, BackupSettings.videoOption(context, VideoOption.DEDUPLICATE),
                        backupFileName(type, started), data, encodeManifest = { manifest ->
                            val key = payload.imageKey ?: PhotoCipher.getImageKeyBase64(context)
                            PhotoCipher.encryptWithKey(Base64.decode(key, Base64.NO_WRAP), gson.toJson(manifest).toByteArray())
                        }
                    ) { done, pending ->
                        confirmed = done
                        total = pending
                        progress.value = if (done < pending) "正在确认图片和视频 $done/$pending" else "正在发布备份"
                    }
                } finally {
                    progress.value = null
                }

                // Only the final .nz PUT publishes the snapshot. Maintenance never retries it.
                val completed = System.currentTimeMillis()
                try {
                    WebDavSettings.setLastBackupTime(context, remote.target, completed)
                    if (modules == BackupModules.ALL.copy(videos = true)) {
                        WebDavBackupWorker.cancelCoveredRetry(context, type, started, remote.endpoint)
                    }
                    WebDavMediaWorker.maintain(context, remote.endpoint, type == BackupType.MANUAL,
                        modules.images || modules.videos)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@withLock UploadResult(true, "备份已上传，未能更新时间或安排后台清理")
                }
                val timeStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(completed))
                UploadResult(true, "备份成功 ($timeStr)")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: MeteredNetwork) {
            UploadResult(false, "等待非计费网络后自动备份", waitForUnmetered = true)
        } catch (_: DestinationChanged) {
            failure("WebDAV 目标已更改，本次备份已停止")
        } catch (_: SettingsChanged) {
            failure("自动备份设置已更改，本次备份已停止")
        } catch (e: MediaRegistryException) {
            failure(checkNotNull(e.message), retryable = true)
        } catch (e: MediaConflict) {
            failure(checkNotNull(e.message))
        } catch (e: MissingMedia) {
            failure(checkNotNull(e.message))
        } catch (e: UploadHttpException) {
            failure("${e.stage} (HTTP ${e.code})", e.code in 500..599 || e.code in listOf(408, 423, 429))
        } catch (_: BackupPasswordUnavailableException) {
            failure("备份密码不可用，请重新设置备份密码")
        } catch (_: IOException) {
            failure("上传失败，请检查网络连接和文件是否可读", retryable = true)
        } catch (_: Exception) {
            failure("备份失败，请检查媒体文件、密钥和服务器设置")
        }
    }

    private fun checkVideoNetwork(context: Context) {
        if (BackupSettings.videoOption(context, VideoOption.UNMETERED) &&
            context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered != false
        ) throw MeteredNetwork()
    }

    suspend fun previewFromWebDav(
        context: Context,
        fileName: String = WEBDAV_BACKUP_FILENAME,
        expectedEndpoint: String? = WebDavSettings.endpoint(context)
    ): Pair<BackupPreview?, String> = withContext(Dispatchers.IO) {
        try {
            require(fileName == WEBDAV_BACKUP_FILENAME || BACKUP_FILENAME_PATTERN.matches(fileName))
            val remote = remote(expectedEndpoint)
            val body = remote.read(fileName)
            val (preview, message) = if (BackupCipher.isNzFile(body)) {
                previewNzBytes(context, body)
            } else {
                val text = String(body, Charsets.UTF_8)
                val payload = runCatching { gson.fromJson(text, WebDavBackupPayload::class.java).normalized() }
                    .getOrNull()?.takeIf { it.version > 0 }
                if (payload != null) BackupPreview(payload) to "" else {
                    val sessions = SessionRepository.parseSessionsJson(context, text)
                    BackupPreview(WebDavBackupPayload(version = 1, exportedAt = 0L, sessions = sessions),
                        legacySessionsOnly = true) to ""
                }
            }
            remote.guard()
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(body)
            preview?.copy(sourceFile = fileName, sourceEndpoint = remote.endpoint,
                sourceDigest = java.util.Base64.getEncoder().encodeToString(digest)) to message
        } catch (e: CancellationException) {
            throw e
        } catch (e: UploadHttpException) {
            null to "无法读取备份 (HTTP ${e.code})"
        } catch (_: Exception) {
            null to "无法读取备份，请检查 WebDAV 配置和网络"
        }
    }

    suspend fun listWebDavBackups(context: Context): Pair<List<WebDavBackupFile>, String> =
        withContext(Dispatchers.IO) {
            try {
                backupFiles(remote().list()) to ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: UploadHttpException) {
                emptyList<WebDavBackupFile>() to "获取备份列表失败 (HTTP ${e.code})"
            } catch (_: Exception) {
                emptyList<WebDavBackupFile>() to "获取备份列表失败，请检查网络和服务器设置"
            }
        }

    private fun backupFiles(list: List<WebDavRemote.Child>) = list.filterNot { it.isDir }.mapNotNull { item ->
        val parsed = parseTimestampedFileName(item.name)
        when {
            parsed != null -> WebDavBackupFile(item.name, parsed.first, parsed.second, item.length, false)
            item.name == WEBDAV_BACKUP_FILENAME ->
                WebDavBackupFile(item.name, null, parseLastModified(item.lastModified), item.length, true)
            else -> null
        }
    }.sortedByDescending { it.timestamp }

    private fun parseLastModified(text: String?): Long {
        if (text.isNullOrBlank()) return 0L
        return try {
            ZonedDateTime.parse(text.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant().toEpochMilli()
        } catch (_: Exception) {
            0L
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

    suspend fun autoBackupIfNeeded(
        context: Context,
        retryInBackground: Boolean = true,
        expectedEndpoint: String = WebDavSettings.endpoint(context)
    ): UploadResult? {
        if (expectedEndpoint != WebDavSettings.endpoint(context)) {
            return UploadResult(false, "WebDAV 目标已更改，本次备份已停止")
        }
        if (!WebDavSettings.isAutoBackupEnabled(context) || !WebDavSettings.isConfigured(context)) return null
        // This upload takes a fresh snapshot and supersedes any earlier automatic retry.
        WebDavBackupWorker.cancelAutomatic(context)
        val modules = BackupModules.ALL.copy(videos = BackupSettings.videoOption(context, VideoOption.AUTO))
        val result = backupToWebDav(context, modules, BackupType.AUTO, expectedEndpoint)
        if (result.waitForUnmetered || (retryInBackground && result.retryable &&
                BackupSettings.videoOption(context, VideoOption.RETRY))) {
            if (WebDavSettings.endpoint(context) == expectedEndpoint) {
                WebDavBackupWorker.enqueue(context, expectedEndpoint = expectedEndpoint)
            }
        }
        return result
    }

    // ── 图片备份：本地文件夹导出/导入 ──

    private fun safeRecordKey(session: Session): String =
        Mappers.sessionKey(session).replace(':', '-')

    private fun metaFileName(backupFileName: String): String =
        backupFileName.removeSuffix(".nz") + META_FILE_EXT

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
            val payload = snapshot(context, modules)
            val data = encodePayload(context, payload)
            val videos = if (modules.videos) payload.videoBackup(context) else null
            videos?.export(folder)
            var photoCount = 0
            if (modules.images) {
                val imagesDir = folder.createDirectory(folder.rootDocId(), PHOTO_DIR_NAME)
                if (imagesDir != null) {
                    for (session in payload.mediaSessions()) {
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
            // Write the manifest last so interrupted video exports cannot appear complete.
            currentCoroutineContext().ensureActive()
            val dataEntry = folder.createFile(folder.rootDocId(), dataName, "application/octet-stream")
                ?: return@withContext false to "无法创建备份文件"
            if (!folder.writeBytes(dataEntry, data)) {
                return@withContext false to "无法写入备份文件"
            }
            true to "导出成功（图片 $photoCount 张，视频 ${videos?.entries?.size ?: 0} 个）"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false to "导出未完成，请检查媒体文件、备份密钥及可用空间"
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
            session.photos.orEmpty().forEach inner@{ photo ->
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

    private fun retained(remote: WebDavRemote) = remote.list().filter {
        !it.isDir && (BACKUP_FILENAME_PATTERN.matches(it.name) || it.name == WEBDAV_BACKUP_FILENAME)
    }.associateBy { it.name }

    /** Lock one snapshot or one media file at a time, so a waiting save can run between checks. */
    internal suspend fun checkWebDavMedia(
        context: Context, endpoint: String, progress: suspend (String) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val remote = remote(endpoint)
        val registry = MediaUploadRegistry(context, remote.target)
        val sync = MediaSync(remote, registry) { it.file(context) }
        val backups = backupLock.withLock { retained(remote) }
        if (backups.isEmpty()) return@withContext "没有可检查的云端备份"
        val index = MediaCheckIndex(backups.filterValues { it.tag == null }.keys)
        for ((i, path) in backups.keys.withIndex()) {
            progress("正在读取备份 ${i + 1}/${backups.size}")
            backupLock.withLock {
                remote.guard()
                try {
                    val bytes = remote.read(path)
                    // Only authenticated snapshots can authorize a repair.
                    val payload = previewNzBytes(context, bytes).first?.payload
                    if (payload == null || payload.version !in 1..5) {
                        index.skippedBackup()
                    } else {
                        index.add(path, bytes, WebDavMedia.entries(payload))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DestinationChanged) {
                    throw e
                } catch (e: UploadHttpException) {
                    if (e.code == 401 || e.code == 403) throw e
                    index.skippedBackup()
                } catch (_: Exception) {
                    index.skippedBackup()
                }
            }
        }
        val entries = index.entries
        for ((i, item) in entries.withIndex()) {
            progress("正在检查图片和视频 ${i + 1}/${entries.size}")
            backupLock.withLock {
                remote.guard()
                val result = try {
                    if (index.conflict(item)) {
                        registry.markConflict(item.path)
                        MediaCheck.CONFLICT
                    } else {
                        sync.check(item) {
                            // A concurrent backup may have pruned or replaced a source snapshot.
                            index.canRepair(item) && retained(remote) == backups &&
                                    index.unchanged(item, remote::read)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DestinationChanged) {
                    throw e
                } catch (e: MediaRegistryException) {
                    throw e
                } catch (e: UploadHttpException) {
                    if (e.code == 401 || e.code == 403) throw e
                    MediaCheck.UNCHECKED
                } catch (_: IOException) {
                    MediaCheck.UNCHECKED
                }
                index.record(result)
            }
        }
        remote.guard()
        index.report()
    }

    internal suspend fun maintainWebDavMedia(
        context: Context, endpoint: String, manual: Boolean, scanMedia: Boolean
    ): String = withContext(Dispatchers.IO) {
        val remote = remote(endpoint)
        val type = if (manual) BackupType.MANUAL else BackupType.AUTO
        val keep = if (manual) BackupSettings.getManualKeepCount(context) else BackupSettings.getAutoKeepCount(context)
        val settings = context.getSharedPreferences("webdav_media_reports", Context.MODE_PRIVATE)
        val lastScan = "last-scan/$endpoint"
        maintenanceLock.withLock {
            val listing = backupLock.withLock { retained(remote) }
            val expired = backupFiles(listing.values.toList()).filter { it.type == type }.drop(keep)
            for (file in expired) {
                backupLock.withLock {
                    remote.delete(file.fileName, listing[file.fileName]?.tag)
                    remote.delete(metaFileName(file.fileName))
                }
            }
            val status = "已清理 ${expired.size} 份过期备份"
            val elapsed = System.currentTimeMillis() - settings.getLong(lastScan, 0)
            if (!scanMedia || (!manual && elapsed in 0 until CLEANUP_INTERVAL)) return@withLock status

            val snapshots = backupLock.withLock { retained(remote) }
            if (snapshots.isEmpty() || WEBDAV_BACKUP_FILENAME in snapshots) {
                return@withLock "$status。没有完整清单，已跳过媒体清理"
            }
            suspend fun localPaths(): Set<String> {
                val media = snapshot(context, BackupModules(
                    taxonomy = false, aiConfig = false, images = true, videos = true
                ))
                return WebDavMedia.entries(media).mapTo(mutableSetOf()) { it.path }
            }
            val (local, key) = backupLock.withLock {
                localPaths() to Base64.decode(PhotoCipher.getImageKeyBase64(context), Base64.NO_WRAP)
            }
            val count = cleanupWebDavMedia(
                remote, MediaUploadRegistry(context, remote.target), backupLock, snapshots.keys, key, local
            ) {
                check(snapshots == retained(remote) && local == localPaths())
            }
            remote.guard()
            settings.edit().putLong(lastScan, System.currentTimeMillis()).apply()
            "$status，已清理 $count 个无引用媒体文件"
        }
    }

    // Only jobs enqueued by older app versions still use this path.
    suspend fun downloadMissingPhotosFromWebDav(context: Context): Int = withContext(Dispatchers.IO) {
        backupLock.withLock {
            if (!WebDavSettings.isConfigured(context)) return@withLock 0
            val remote = remote()
            val registry = MediaUploadRegistry(context, remote.target)
            val payload = snapshot(context, BackupModules(taxonomy = false, aiConfig = false))
            val batch = VideoRestore()
            var restored = 0
            try {
                for (item in WebDavMedia.entries(payload)) {
                    val target = item.file(context)
                    if (target.exists()) continue
                    try {
                        remote.open(item.path).use { input -> batch.restore(target) { item.decrypt(input, it) } }
                        restored++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        registry.invalidate(item.path)
                        throw e
                    }
                }
            } finally {
                batch.finish { localMediaSessions(context).flatMap { s -> s.photos.map { it.id } }.toSet() }
                if (restored > 0) SessionPhotoManager.notifyPhotosChanged()
            }
            restored
        }
    }
}
