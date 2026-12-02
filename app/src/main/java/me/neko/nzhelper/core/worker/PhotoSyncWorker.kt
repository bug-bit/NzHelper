package me.neko.nzhelper.core.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import me.neko.nzhelper.core.database.BackupRepository
import me.neko.nzhelper.core.util.PhotoDebugLog

class PhotoSyncWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result {
        return try {
            PhotoDebugLog.log(applicationContext, "worker: start")
            val restored = BackupRepository.downloadMissingPhotosFromWebDav(applicationContext)
            PhotoDebugLog.log(applicationContext, "worker: done restored=$restored")
            Result.success()
        } catch (e: Exception) {
            PhotoDebugLog.logThrowable(applicationContext, "worker: exception", e)
            Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "webdav_photo_download"

        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<PhotoSyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
