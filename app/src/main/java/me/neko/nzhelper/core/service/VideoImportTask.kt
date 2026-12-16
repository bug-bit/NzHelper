package me.neko.nzhelper.core.service

import android.content.Context
import android.net.Uri
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.neko.nzhelper.core.model.SessionVideo
import me.neko.nzhelper.core.util.SessionVideoManager
import java.io.File

/** 计时录像跟随前台服务，表单导入跟随表单。所有入口在主线程调用。 */
internal class VideoImportTask(
    private val context: Context,
    private val scope: CoroutineScope,
    private val accept: (SessionVideo) -> Boolean
) {
    data class Progress(val percent: Int? = null)

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress = _progress.asStateFlow()
    private var job: Job? = null

    fun start(uri: Uri, captured: File? = null) {
        if (job != null) {
            captured?.delete()
            return
        }
        _progress.value = Progress()
        // 立即进入 try，确保取消时始终能清理系统相机原片。
        val work = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val video = SessionVideoManager.importVideo(context, uri, camera = captured != null) {
                    _progress.value = Progress(it)
                }
                if (!accept(video)) {
                    SessionVideoManager.delete(context, video.id)
                    Toast.makeText(context, "无法添加到当前记录", Toast.LENGTH_SHORT).show()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Toast.makeText(context, failure.message ?: "视频处理失败", Toast.LENGTH_LONG).show()
            } finally {
                captured?.delete()
                _progress.value = null
                job = null
            }
        }
        if (!work.isCompleted) job = work
    }

    fun cancel() {
        job?.cancel()
    }
}
