package me.neko.nzhelper.ui.component.photo

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import me.neko.nzhelper.core.model.SessionVideo
import me.neko.nzhelper.core.service.TimerCaptureSession
import me.neko.nzhelper.core.service.VideoImportTask
import me.neko.nzhelper.core.util.SessionVideoManager
import java.io.File

internal class VideoImport(
    val record: (() -> Unit)?,
    val pick: () -> Unit,
    val busy: Boolean,
    val progress: Int?,
    val cancel: () -> Unit
)

private const val URI_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or
    Intent.FLAG_GRANT_WRITE_URI_PERMISSION

internal fun videoCaptureIntent(output: Uri): Intent =
    Intent(MediaStore.ACTION_VIDEO_CAPTURE).apply {
        putExtra(MediaStore.EXTRA_DURATION_LIMIT, (SessionVideoManager.MAX_DURATION_MS / 1000).toInt())
        putExtra(MediaStore.EXTRA_SIZE_LIMIT, SessionVideoManager.MAX_SOURCE_BYTES)
        putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 1)
        putExtra(MediaStore.EXTRA_OUTPUT, output)
        clipData = ClipData.newRawUri("video", output)
        addFlags(URI_FLAGS)
    }

/** 转码跟随表单的导航条目，屏幕旋转期间保留结果，不持有 Activity 或已销毁的表单。 */
private class FormVideoImport(private val app: Context) : ViewModel() {
    val result = MutableStateFlow<SessionVideo?>(null)
    val task = VideoImportTask(app, viewModelScope) { result.compareAndSet(null, it) }

    fun discard() {
        task.cancel()
        result.value?.let { SessionVideoManager.delete(app, it.id) }
        result.value = null
    }

    override fun onCleared() = discard()
}

@Composable
internal fun rememberVideoImport(onVideo: (SessionVideo) -> Boolean): VideoImport {
    val app = LocalContext.current.applicationContext
    val owner = viewModel { FormVideoImport(app) }
    val pending by owner.result.collectAsState()
    LaunchedEffect(pending) {
        owner.result.value?.let { video ->
            if (!onVideo(video)) SessionVideoManager.delete(app, video.id)
            owner.result.value = null
        }
    }
    val importer = rememberVideoImport(owner.task)
    return VideoImport(
        record = importer.record,
        pick = importer.pick,
        busy = importer.busy || pending != null,
        progress = importer.progress,
        cancel = {
            importer.cancel()
            owner.discard()
        }
    )
}

@Composable
internal fun rememberVideoImport(
    task: VideoImportTask?,
    timer: TimerCaptureSession? = null
): VideoImport {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val progress = task?.progress?.collectAsState()?.value
    val canRecord = remember(context) {
        Intent(MediaStore.ACTION_VIDEO_CAPTURE).resolveActivity(context.packageManager) != null
    }
    var pendingFile by rememberSaveable { mutableStateOf<String?>(null) }
    var captureId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingResult by rememberSaveable { mutableStateOf<Uri?>(null) }
    val directory = remember(context) { File(context.cacheDir, "video_capture") }
    fun captureUri(file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    // 录像返回时 Activity 可能刚刚重建，等计时服务绑定完成再交接原片。
    LaunchedEffect(task, pendingResult, timer) {
        val source = pendingResult ?: return@LaunchedEffect
        if (task != null) {
            val file = pendingFile?.let { File(directory, it) }
            if (timer == null || timer.accepts(captureId)) {
                task.start(source, file)
            } else {
                file?.delete()
                Toast.makeText(context, "原计时已结束，未添加录像", Toast.LENGTH_SHORT).show()
            }
            pendingFile = null
            captureId = null
            pendingResult = null
        }
    }

    val camera = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val file = pendingFile?.let { File(directory, it) } ?: return@rememberLauncherForActivityResult
        runCatching { context.revokeUriPermission(captureUri(file), URI_FLAGS) }
        if (result.resultCode != Activity.RESULT_OK) {
            pendingFile = null
            captureId = null
            file.delete()
            return@rememberLauncherForActivityResult
        }
        // 兼容相机未写入 EXTRA_OUTPUT、仅返回 content URI 的情况。
        val source = if (file.length() > 0) Uri.fromFile(file) else {
            result.data?.data?.takeIf { it.scheme == "content" }
        }
        if (source != null) {
            pendingResult = source
        } else {
            pendingFile = null
            captureId = null
            file.delete()
            Toast.makeText(context, "相机未返回有效视频", Toast.LENGTH_SHORT).show()
        }
    }
    val gallery = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri -> pendingResult = uri }

    fun unavailable() = task == null || task.progress.value != null ||
            pendingFile != null || pendingResult != null

    fun launch(fromCamera: Boolean) {
        if (unavailable()) return
        val sessionId = timer?.id
        scope.launch {
            if (!SessionVideoManager.isSupported()) {
                Toast.makeText(context, "当前设备不支持 MOV 封装", Toast.LENGTH_LONG).show()
                return@launch
            }
            if (unavailable() || (timer != null && !timer.accepts(sessionId))) return@launch
            try {
                if (fromCamera) {
                    directory.mkdirs()
                    val file = File.createTempFile("capture_", ".mp4", directory)
                    captureId = sessionId
                    pendingFile = file.name
                    camera.launch(videoCaptureIntent(captureUri(file)))
                } else {
                    gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                }
            } catch (_: Exception) {
                pendingFile?.let { File(directory, it).delete() }
                pendingFile = null
                captureId = null
                Toast.makeText(context, "无法打开${if (fromCamera) "相机" else "相册"}", Toast.LENGTH_SHORT).show()
            }
        }
    }
    return VideoImport(
        record = if (canRecord) ({ launch(true) }) else null,
        pick = { launch(false) },
        busy = progress != null || pendingResult != null,
        progress = progress?.percent,
        cancel = {
            pendingFile?.let { File(directory, it).delete() }
            pendingFile = null
            captureId = null
            pendingResult = null
            task?.cancel()
        }
    )
}

@Composable
internal fun VideoImportProgress(videoImport: VideoImport) {
    if (!videoImport.busy) return
    val progress = videoImport.progress
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (progress == null) "正在处理视频…" else "正在处理视频  $progress%",
                style = MaterialTheme.typography.labelLarge
            )
            TextButton(onClick = videoImport.cancel) { Text("取消") }
        }
        if (progress == null) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
        }
    }
}
