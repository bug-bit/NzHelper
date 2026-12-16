package me.neko.nzhelper.feature.addrecord.components

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.neko.nzhelper.core.model.SessionFormState
import me.neko.nzhelper.core.model.SessionPhoto
import me.neko.nzhelper.core.util.SessionPhotoManager
import me.neko.nzhelper.core.util.SessionVideoManager
import me.neko.nzhelper.ui.component.form.SectionCard
import me.neko.nzhelper.ui.component.form.SectionLabel
import me.neko.nzhelper.ui.component.photo.PhotoGridEditor
import me.neko.nzhelper.ui.component.photo.MediaViewerDialog
import me.neko.nzhelper.ui.component.photo.MediaStrip
import me.neko.nzhelper.ui.component.photo.SessionMedia
import me.neko.nzhelper.ui.component.photo.VideoImport
import me.neko.nzhelper.ui.component.photo.VideoImportProgress
import me.neko.nzhelper.ui.component.setting.SettingsCard
import me.neko.nzhelper.ui.component.setting.SettingsItem
import me.neko.nzhelper.ui.component.setting.TrailingArrowIcon
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RemarkPage(
    formState: SessionFormState,
    videoImport: VideoImport,
    onFormStateChange: (SessionFormState) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestState by rememberUpdatedState(formState)

    var viewingIndex by remember { mutableStateOf<Int?>(null) }
    var showSourceSheet by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var pendingCameraFile by remember { mutableStateOf<File?>(null) }

    fun appendPhotos(photos: List<SessionPhoto>) {
        if (photos.isEmpty()) return
        val current = latestState.photos
        val remaining = SessionPhotoManager.MAX_PHOTOS_PER_SESSION - current.size
        if (remaining <= 0) return
        onFormStateChange(latestState.copy(photos = current + photos.take(remaining)))
    }

    fun importFromGallery(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        val available = (
                SessionPhotoManager.MAX_PHOTOS_PER_SESSION - latestState.photos.size
                ).coerceAtLeast(0)
        if (available <= 0) return
        val accepted = uris.take(available)
        if (uris.size > available) {
            Toast.makeText(
                context,
                "最多 ${SessionPhotoManager.MAX_PHOTOS_PER_SESSION} 张，已忽略多余的 ${uris.size - available} 张",
                Toast.LENGTH_SHORT
            ).show()
        }
        scope.launch {
            importing = true
            val imported = mutableListOf<SessionPhoto>()
            for (uri in accepted) {
                SessionPhotoManager.importFromUri(context, uri)?.let { imported += it }
            }
            importing = false
            if (imported.isNotEmpty()) {
                appendPhotos(imported)
            } else {
                Toast.makeText(context, "图片导入失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun importCameraPhoto(file: File) {
        scope.launch {
            importing = true
            val photo = SessionPhotoManager.importFromFile(context, file)
            importing = false
            if (photo != null) {
                appendPhotos(listOf(photo))
            } else {
                Toast.makeText(context, "图片导入失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val file = pendingCameraFile
        pendingCameraFile = null
        if (file == null) return@rememberLauncherForActivityResult
        if (!success) {
            file.delete()
            return@rememberLauncherForActivityResult
        }
        importCameraPhoto(file)
    }

    val remainingSlots = (
            SessionPhotoManager.MAX_PHOTOS_PER_SESSION - formState.photos.size
            ).coerceAtLeast(0)

    val videoLimit = SessionVideoManager.MAX_VIDEOS_PER_SESSION
    val remainingVideos = videoLimit - formState.videos.size
    val galleryMultiContract = remember(remainingSlots) {
        ActivityResultContracts.PickMultipleVisualMedia(remainingSlots.coerceAtLeast(2))
    }
    val galleryMultiLauncher = rememberLauncherForActivityResult(galleryMultiContract) { uris ->
        importFromGallery(uris)
    }
    val gallerySingleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        uri?.let { importFromGallery(listOf(it)) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        SectionCard {
            SectionLabel("备注")
            OutlinedTextField(
                value = formState.remark,
                onValueChange = {
                    onFormStateChange(formState.copy(remark = it))
                },
                placeholder = { Text("说点什么吧...") },
                modifier = Modifier.fillMaxWidth(),
                maxLines = Int.MAX_VALUE
            )
        }

        SectionCard {
            val tooltipState = rememberTooltipState(isPersistent = true)
            var tooltipDismissJob by remember { mutableStateOf<Job?>(null) }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                SectionLabel(
                    "记忆 · 照片 ${formState.photos.size}/${SessionPhotoManager.MAX_PHOTOS_PER_SESSION}" +
                            " · 视频 ${formState.videos.size}/$videoLimit"
                )
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                    tooltip = {
                        PlainTooltip {
                            Text("照片和视频经处理后保存在本应用内。视频最多 30 秒，源文件上限 200 MB。系统相机可能额外保留副本。")
                        }
                    },
                    state = tooltipState
                ) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .clickable {
                                if (!tooltipState.isVisible) {
                                    scope.launch {
                                        runCatching { tooltipState.show() }
                                    }
                                }
                                tooltipDismissJob?.cancel()
                                tooltipDismissJob = scope.launch {
                                    delay(5000)
                                    tooltipState.dismiss()
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Outlined.Info,
                            contentDescription = "查看说明",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
            PhotoGridEditor(
                photos = formState.photos,
                onAddClick = { if (!importing && !videoImport.busy) showSourceSheet = true },
                onRemove = { photo ->
                    onFormStateChange(
                        formState.copy(photos = formState.photos.filterNot { it.id == photo.id })
                    )
                },
                onPhotoClick = { viewingIndex = it }
            )
            if (formState.videos.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                MediaStrip(
                    photos = emptyList(),
                    videos = formState.videos,
                    onMediaClick = { viewingIndex = formState.photos.size + it },
                    thumbnailSize = 92.dp
                )
            }
            if (remainingSlots == 0 && remainingVideos > 0) {
                OutlinedButton(
                    onClick = { showSourceSheet = true },
                    enabled = !importing && !videoImport.busy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("添加视频")
                }
            }
            VideoImportProgress(videoImport)
            if (importing) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                )
            }
        }
    }

    viewingIndex?.let { index ->
        MediaViewerDialog(
            photos = formState.photos,
            videos = formState.videos,
            initialIndex = index,
            onDismiss = { viewingIndex = null },
            onDelete = { item ->
                when (item) {
                    is SessionMedia.Photo -> onFormStateChange(
                        formState.copy(photos = formState.photos - item.photo)
                    )
                    is SessionMedia.Video -> onFormStateChange(
                        formState.copy(videos = formState.videos - item.video)
                    )
                }
            }
        )
    }

    if (showSourceSheet) {
        @Suppress("DEPRECATION")
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showSourceSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = MaterialTheme.shapes.extraLarge
        ) {
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(
                    text = "添加记忆",
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
                )
                Spacer(Modifier.height(12.dp))
                SettingsCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                    if (remainingSlots > 0 && SessionPhotoManager.hasCameraApp(context)) {
                        item {
                            SettingsItem(
                                icon = Icons.Outlined.PhotoCamera,
                                title = "拍照",
                                subtitle = "调用系统相机拍摄新照片",
                                onClick = {
                                    showSourceSheet = false
                                    val (uri, file) = SessionPhotoManager.createCameraCapture(context)
                                    pendingCameraFile = file
                                    try {
                                        cameraLauncher.launch(uri)
                                    } catch (e: Exception) {
                                        e.printStackTrace()
                                        pendingCameraFile = null
                                        file.delete()
                                        Toast.makeText(context, "无法打开相机", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                trailingContent = { TrailingArrowIcon() }
                            )
                        }
                    }
                    if (remainingVideos > 0 && videoImport.record != null) {
                        item {
                            SettingsItem(
                                icon = Icons.Outlined.Videocam,
                                title = "录像",
                                subtitle = "调用系统相机，最多 30 秒",
                                onClick = {
                                    showSourceSheet = false
                                    videoImport.record.invoke()
                                },
                                trailingContent = { TrailingArrowIcon() }
                            )
                        }
                    }
                    if (remainingSlots > 0) item {
                        SettingsItem(
                            icon = Icons.Outlined.PhotoLibrary,
                            title = "从相册选择图片",
                            subtitle = "还可添加 $remainingSlots 张，仅保存到本应用",
                            onClick = {
                                showSourceSheet = false
                                val request = PickVisualMediaRequest(
                                    ActivityResultContracts.PickVisualMedia.ImageOnly
                                )
                                if (remainingSlots == 1) {
                                    gallerySingleLauncher.launch(request)
                                } else {
                                    galleryMultiLauncher.launch(request)
                                }
                            },
                            trailingContent = { TrailingArrowIcon() }
                        )
                    }
                    if (remainingVideos > 0) item {
                        SettingsItem(
                            icon = Icons.Outlined.VideoLibrary,
                            title = "从相册选择视频",
                            subtitle = "还可添加 $remainingVideos 个，每个最多 30 秒、200 MB",
                            onClick = {
                                showSourceSheet = false
                                videoImport.pick()
                            },
                            trailingContent = { TrailingArrowIcon() }
                        )
                    }
                }
                OutlinedButton(
                    onClick = { showSourceSheet = false },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    shape = MaterialTheme.shapes.large
                ) {
                    Text("取消")
                }
                Spacer(Modifier.navigationBarsPadding().height(16.dp))
            }
        }
    }
}
