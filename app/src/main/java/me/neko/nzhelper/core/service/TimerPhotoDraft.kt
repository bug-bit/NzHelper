package me.neko.nzhelper.core.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.neko.nzhelper.core.model.SessionPhoto
import me.neko.nzhelper.core.model.SessionVideo
import me.neko.nzhelper.core.util.SessionPhotoManager
import me.neko.nzhelper.core.util.SessionVideoManager
import java.io.File

/** 跟随本次计时，暂停和切换页面时保留。所有操作均从主线程发起。 */
internal class TimerPhotoDraft(
    private val discardVideos: (List<String>) -> Unit = {},
    private val discard: (List<String>) -> Unit
) {
    data class State(
        val photos: List<SessionPhoto> = emptyList(),
        val videos: List<SessionVideo> = emptyList(),
        val busy: Boolean = false
    ) {
        val canCapture: Boolean
            get() = !busy && photos.size < SessionPhotoManager.MAX_PHOTOS_PER_SESSION
    }

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()
    private var cameraFile: File? = null

    fun beginCapture(file: File): Boolean {
        if (!_state.value.canCapture) return false
        cameraFile = file
        _state.value = _state.value.copy(busy = true)
        return true
    }

    suspend fun finishCapture(success: Boolean, importPhoto: suspend (File) -> SessionPhoto?) {
        val file = cameraFile ?: return
        cameraFile = null
        val pending = _state.value
        try {
            if (!success) {
                file.delete()
                return
            }
            val photo = importPhoto(file) ?: return
            // 导入期间可能已经重置，旧照片不能混入新一轮计时。
            if (_state.value === pending) {
                _state.value = pending.copy(photos = pending.photos + photo, busy = false)
            } else {
                discard(listOf(photo.id))
            }
        } finally {
            if (_state.value === pending) _state.value = pending.copy(busy = false)
        }
    }

    fun removePhoto(id: String) {
        val current = _state.value
        if (current.busy || current.photos.none { it.id == id }) return
        _state.value = current.copy(photos = current.photos.filterNot { it.id == id })
        discard(listOf(id))
    }

    fun addVideo(video: SessionVideo): Boolean {
        val current = _state.value
        if (current.busy || !SessionVideoManager.canAdd(current.videos, video)) return false
        _state.value = current.copy(videos = current.videos + video)
        return true
    }

    fun removeVideo(id: String) {
        val current = _state.value
        if (current.busy || current.videos.none { it.id == id }) return
        _state.value = current.copy(videos = current.videos.filterNot { it.id == id })
        discardVideos(listOf(id))
    }

    fun clear(savedIds: List<String> = emptyList(), savedVideoIds: List<String> = emptyList()) {
        val unusedVideos = _state.value.videos.map { it.id }.filterNot { it in savedVideoIds }
        val unusedIds = _state.value.photos.map { it.id }.filterNot { it in savedIds }
        cameraFile?.delete()
        cameraFile = null
        _state.value = State()
        if (unusedIds.isNotEmpty()) discard(unusedIds)
        if (unusedVideos.isNotEmpty()) discardVideos(unusedVideos)
    }
}
