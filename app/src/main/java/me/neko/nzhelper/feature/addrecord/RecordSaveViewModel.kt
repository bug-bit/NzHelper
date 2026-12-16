package me.neko.nzhelper.feature.addrecord

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.neko.nzhelper.core.achievement.AchievementRepository
import me.neko.nzhelper.core.database.BackupRepository
import me.neko.nzhelper.core.database.SessionRepository
import me.neko.nzhelper.core.datastore.BackupSettings
import me.neko.nzhelper.core.model.Session
import me.neko.nzhelper.core.service.TimerService
import me.neko.nzhelper.core.util.SessionPhotoManager
import me.neko.nzhelper.core.util.SessionVideoManager
import me.neko.nzhelper.core.webdav.WebDavSettings
import me.neko.nzhelper.core.worker.WebDavBackupWorker

internal sealed interface RecordSaveState {
    data object Idle : RecordSaveState
    data object Saving : RecordSaveState
    data object LocalFailure : RecordSaveState
    data object Uploading : RecordSaveState
    data class UploadFailure(val message: String, val backgroundRetry: Boolean) : RecordSaveState
    data class Saved(val message: String? = null) : RecordSaveState
}

/** Owned by the form's navigation entry so rotation cannot restart a save or an upload. */
internal class RecordSaveViewModel(private val app: Application) : AndroidViewModel(app) {
    var state by mutableStateOf<RecordSaveState>(RecordSaveState.Idle)
        private set
    private lateinit var uploadEndpoint: String

    fun save(record: Session, original: Session?, fromTimer: Boolean) {
        if (state != RecordSaveState.Idle) return
        uploadEndpoint = WebDavSettings.endpoint(app)
        state = RecordSaveState.Saving
        viewModelScope.launch {
            val sessions = try {
                val updated = SessionRepository.loadSessions(app).toMutableList()
                val index = if (original == null) -1 else updated.indexOfFirst { it.timestamp == original.timestamp }
                if (index >= 0) updated[index] = record else updated.add(0, record)
                SessionRepository.saveSessions(app, updated, triggerAutoBackup = false)
                updated
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                state = RecordSaveState.LocalFailure
                return@launch
            }

            // From here on, the record is committed. Retrying must never write it again.
            if (fromTimer) afterCommit {
                app.startService(Intent(app, TimerService::class.java).apply {
                    action = TimerService.ACTION_STOP
                    putStringArrayListExtra(TimerService.EXTRA_SAVED_PHOTO_IDS, ArrayList(record.photos.map { it.id }))
                    putStringArrayListExtra(TimerService.EXTRA_SAVED_VIDEO_IDS, ArrayList(record.videos.map { it.id }))
                })
            }
            if (original != null) afterCommit {
                val removedVideos = original.videos.map { it.id } - record.videos.map { it.id }.toSet()
                val removedPhotos = original.photos.map { it.id } - record.photos.map { it.id }.toSet()
                SessionVideoManager.deleteUnreferencedVideos(app, removedVideos)
                if (removedPhotos.isNotEmpty()) SessionPhotoManager.deleteUnreferencedPhotos(app, removedPhotos)
            }
            afterCommit { AchievementRepository.checkForNewUnlocks(app, sessions) }
            upload()
        }
    }

    // A failed cleanup or achievement refresh must not interrupt the committed record's backup.
    private suspend fun afterCommit(action: suspend () -> Unit) {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            android.util.Log.w("RecordSave", "记录已保存，后续处理未完成")
        }
    }

    fun dismissLocalFailure() {
        if (state == RecordSaveState.LocalFailure) state = RecordSaveState.Idle
    }

    private suspend fun upload() {
        state = RecordSaveState.Uploading
        val result = try {
            BackupRepository.autoBackupIfNeeded(app, retryInBackground = false, expectedEndpoint = uploadEndpoint)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            state = RecordSaveState.UploadFailure("无法启动备份，请稍后重试", false)
            return
        }
        state = when {
            result == null -> RecordSaveState.Saved()
            result.success || result.waitForUnmetered -> RecordSaveState.Saved(result.message)
            else -> RecordSaveState.UploadFailure(
                result.message,
                result.retryable && BackupSettings.videoOption(app, BackupSettings.VideoOption.RETRY)
            )
        }
    }

    fun retryUpload() {
        if (state !is RecordSaveState.UploadFailure) return
        viewModelScope.launch { upload() }
    }

    fun finishLocally() {
        val failure = state as? RecordSaveState.UploadFailure ?: return
        if (failure.backgroundRetry) {
            try {
                if (uploadEndpoint != WebDavSettings.endpoint(app) || !WebDavSettings.isAutoBackupEnabled(app)) {
                    state = RecordSaveState.Saved("记录已保存到本地，WebDAV 设置已更改，已停止重试")
                    return
                }
                WebDavBackupWorker.enqueue(app, expectedEndpoint = uploadEndpoint)
            } catch (_: Exception) {
                state = RecordSaveState.Saved("记录已保存到本地，无法安排后台重试")
                return
            }
        }
        state = RecordSaveState.Saved()
    }
}
