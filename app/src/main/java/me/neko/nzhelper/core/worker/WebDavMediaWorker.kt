package me.neko.nzhelper.core.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.neko.nzhelper.core.database.BackupRepository
import me.neko.nzhelper.core.database.UploadHttpException
import me.neko.nzhelper.core.webdav.WebDavSettings

/** A manual check never publishes a snapshot or advances the last backup time. */
class WebDavMediaWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val context = applicationContext
        val endpoint = inputData.getString(ENDPOINT) ?: return@withContext Result.failure()
        val check = inputData.getBoolean(CHECK, false)
        val action = if (check) "检查" else "清理"
        fun failed(message: String) = Result.failure(workDataOf(MESSAGE to message))

        if (!WebDavSettings.isConfigured(context) || WebDavSettings.endpoint(context) != endpoint) {
            return@withContext failed("备份目标已更改，本次${action}已停止")
        }
        try {
            val message = if (check) {
                // A full download of retained media may take longer than an ordinary job.
                setForeground(checkNotification())
                BackupRepository.checkWebDavMedia(context, endpoint) { progress ->
                    currentCoroutineContext().ensureActive()
                    setProgress(workDataOf(MESSAGE to progress))
                }
            } else {
                BackupRepository.maintainWebDavMedia(
                    context, endpoint, inputData.getBoolean(MANUAL, false), inputData.getBoolean(SCAN, false)
                )
            }
            currentCoroutineContext().ensureActive()
            if (WebDavSettings.endpoint(context) != endpoint) {
                return@withContext failed("备份目标已更改，本次${action}已停止")
            }
            // Only store the aggregate report returned by the repository. Cancelled checks
            // leave the previous complete report and its original timestamp intact.
            val key = tag(endpoint, check)
            val saved = context.getSharedPreferences(REPORTS, Context.MODE_PRIVATE).edit()
                .putString(key, message)
                .putLong("$key/time", System.currentTimeMillis())
                .commit()
            if (saved) Result.success() else failed("${action}已结束，报告未能保存")
        } catch (e: CancellationException) {
            throw e
        } catch (e: UploadHttpException) {
            if (e.code == 401 || e.code == 403) failed("WebDAV 登录或访问权限异常，${action}未完成")
            else failed("${action}未完成（HTTP ${e.code}）")
        } catch (_: Exception) {
            failed("${action}未完成，请检查网络、WebDAV 配置和备份密码")
        }
    }

    private fun checkNotification(): ForegroundInfo {
        val context = applicationContext
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, "云端备份检查", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("正在检查云端备份")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消检查",
                WorkManager.getInstance(context).createCancelPendingIntent(id))
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(NOTIFICATION, notification)
    }

    internal data class Report(val timestamp: Long, val message: String)

    companion object {
        private const val REPORTS = "webdav_media_reports"
        private const val CHANNEL = "webdav_media_check"
        private const val NOTIFICATION = 1002
        private const val ENDPOINT = "endpoint"
        private const val CHECK = "check"
        private const val MANUAL = "manual"
        private const val SCAN = "scan"
        internal const val MESSAGE = "message"

        internal fun tag(endpoint: String, check: Boolean) =
            if (check) "webdav_check/$endpoint" else "webdav_maintenance/$endpoint"

        internal fun lastReport(context: Context, endpoint: String, check: Boolean): Report? {
            val prefs = context.getSharedPreferences(REPORTS, Context.MODE_PRIVATE)
            val key = tag(endpoint, check)
            val message = prefs.getString(key, null) ?: return null
            return Report(prefs.getLong("$key/time", 0), message)
        }

        fun check(context: Context, endpoint: String) {
            enqueue(context, endpoint, check = true, manual = true, scanMedia = true)
        }

        fun maintain(context: Context, endpoint: String, manual: Boolean, scanMedia: Boolean = true) {
            enqueue(context, endpoint, check = false, manual, scanMedia)
        }

        private fun enqueue(
            context: Context, endpoint: String, check: Boolean, manual: Boolean, scanMedia: Boolean
        ) {
            val tag = tag(endpoint, check)
            // An in-flight retention-only run cannot replace a requested media scan.
            val name = if (check) tag else "$tag/$manual/$scanMedia"
            val request = OneTimeWorkRequestBuilder<WebDavMediaWorker>()
                .addTag(tag)
                .addTag(WebDavBackupWorker.CREATED + System.currentTimeMillis())
                .setInputData(workDataOf(
                    ENDPOINT to endpoint, CHECK to check, MANUAL to manual, SCAN to scanMedia
                ))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request)
        }
    }
}
