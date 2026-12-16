package me.neko.nzhelper.core.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import me.neko.nzhelper.core.database.BackupRepository
import me.neko.nzhelper.core.database.VideoTransfer
import me.neko.nzhelper.core.datastore.BackupSettings
import me.neko.nzhelper.core.datastore.BackupSettings.VideoOption
import me.neko.nzhelper.core.model.BackupModules
import me.neko.nzhelper.core.webdav.WebDavSettings

/** Only non-secret selection data and fingerprints go into WorkManager's database. */
class WebDavBackupWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        val automatic = inputData.getBoolean("auto", true)
        try {
            val endpoint = inputData.getString("endpoint") ?: return Result.failure()
            if (!WebDavSettings.isConfigured(context) || endpoint != WebDavSettings.endpoint(context)) {
                return Result.failure()
            }
            if (automatic && !WebDavSettings.isAutoBackupEnabled(context)) return Result.success()
            val modules = BackupModules(
                sessions = inputData.getBoolean("sessions", true),
                recycleBin = inputData.getBoolean("recycle", true),
                taxonomy = inputData.getBoolean("taxonomy", true),
                aiConfig = inputData.getBoolean("ai", true),
                images = inputData.getBoolean("images", true),
                videos = inputData.getBoolean("videos", false) &&
                        (!automatic || BackupSettings.videoOption(context, VideoOption.AUTO))
            )
            val source = inputData.getString("source")
            if (source != null) {
                val preview = BackupRepository.previewFromWebDav(context, source, expectedEndpoint = endpoint).first
                if (preview != null) {
                    // Never restore a different snapshot if retention, password, or server changed.
                    if (preview.sourceDigest == null || preview.sourceDigest != inputData.getString("digest")) {
                        return Result.failure()
                    }
                    val (ok, _) = BackupRepository.applyPreview(
                        context, preview, modules, fromWebDav = true, expectedEndpoint = endpoint
                    )
                    if (ok) return Result.success()
                }
            } else {
                val type = if (automatic) BackupRepository.BackupType.AUTO else BackupRepository.BackupType.MANUAL
                val upload = BackupRepository.backupToWebDav(context, modules, type, expectedEndpoint = endpoint)
                val outcome = workDataOf(MESSAGE to upload.message)
                if (upload.success) return Result.success(outcome)
                val retry = upload.retryable &&
                    VideoTransfer.retry(runAttemptCount, BackupSettings.videoOption(context, VideoOption.RETRY))
                return if (retry || upload.waitForUnmetered) Result.retry() else Result.failure(outcome)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Do not put file names, server details or credentials in worker output.
            if (inputData.getString("source") == null) {
                return Result.failure(workDataOf(MESSAGE to "上传失败，请检查服务器配置和本地文件"))
            }
        }
        return if (VideoTransfer.retry(runAttemptCount, true)) {
            Result.retry()
        } else Result.failure()
    }

    companion object {
        const val AUTO_WORK = "webdav_auto_upload"
        const val MANUAL_WORK = "webdav_manual_video_upload"
        const val RESTORE_WORK = "webdav_video_restore"
        const val MESSAGE = "message"
        internal const val CREATED = "created/"
        private const val DESTINATION = "destination/"

        fun cancelAutomatic(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(AUTO_WORK)
        }

        private fun created(info: WorkInfo) = info.tags.firstOrNull { it.startsWith(CREATED) }
            ?.removePrefix(CREATED)?.toLongOrNull() ?: 0L

        // A complete snapshot also covers an older retry in the other queue. Never cancel
        // a new request that arrived while this snapshot was being uploaded.
        suspend fun cancelCoveredRetry(
            context: Context, type: BackupRepository.BackupType, started: Long,
            endpoint: String = WebDavSettings.endpoint(context)
        ) {
            val manager = WorkManager.getInstance(context)
            val manual = type == BackupRepository.BackupType.AUTO
            val name = if (manual) MANUAL_WORK else AUTO_WORK
            manager.getWorkInfosForUniqueWorkFlow(name).first().forEach {
                if (matches(it, endpoint) && it.state == WorkInfo.State.ENQUEUED && created(it) < started &&
                    (!manual || it.runAttemptCount > 0)
                ) manager.cancelWorkById(it.id)
            }
        }

        // WorkManager does not guarantee that its list of historical work is sorted.
        fun latest(work: List<WorkInfo>, lastSuccess: Long = 0): WorkInfo? {
            val latest = work.maxWithOrNull(compareBy<WorkInfo> { created(it) }.thenBy { !it.state.isFinished })
            return latest?.takeUnless { it.state == WorkInfo.State.FAILED && created(it) <= lastSuccess }
        }

        // Jobs enqueued before destination tags were introduced still validate their input in doWork.
        internal fun matches(info: WorkInfo, endpoint: String): Boolean =
            info.tags.none { it.startsWith(DESTINATION) } || DESTINATION + endpoint in info.tags

        fun enqueue(
            context: Context,
            selected: BackupModules? = null,
            restore: BackupRepository.BackupPreview? = null,
            expectedEndpoint: String = WebDavSettings.endpoint(context)
        ) {
            require(restore == null || (selected != null && restore.sourceFile != null && restore.sourceDigest != null))
            val endpoint = restore?.sourceEndpoint ?: expectedEndpoint
            val automatic = selected == null
            val modules = selected ?: BackupModules.ALL.copy(
                videos = BackupSettings.videoOption(context, VideoOption.AUTO)
            )
            val unmetered = automatic && modules.videos &&
                    BackupSettings.videoOption(context, VideoOption.UNMETERED)
            val request = OneTimeWorkRequestBuilder<WebDavBackupWorker>()
                .addTag(CREATED + System.currentTimeMillis())
                .addTag(DESTINATION + endpoint)
                .setConstraints(
                    Constraints.Builder()
                        // A LAN WebDAV server may be reachable without a validated Internet connection.
                        .setRequiredNetworkType(when {
                            unmetered -> NetworkType.UNMETERED
                            restore != null -> NetworkType.CONNECTED
                            else -> NetworkType.NOT_REQUIRED
                        })
                        .build()
                )
                .setInputData(workDataOf(
                    "auto" to automatic,
                    "source" to restore?.sourceFile,
                    "digest" to restore?.sourceDigest,
                    "endpoint" to endpoint,
                    "sessions" to modules.sessions,
                    "recycle" to modules.recycleBin,
                    "taxonomy" to modules.taxonomy,
                    "ai" to modules.aiConfig,
                    "images" to modules.images,
                    "videos" to modules.videos
                ))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                when {
                    automatic -> AUTO_WORK
                    restore != null -> RESTORE_WORK
                    else -> MANUAL_WORK
                },
                if (restore == null) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                request
            )
        }
    }
}
