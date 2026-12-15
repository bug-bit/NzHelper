package me.neko.nzhelper.feature.backup

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Recycling
import androidx.compose.material.icons.outlined.Sell
import androidx.compose.material.icons.outlined.Update
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.Switch
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberSliderState
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import me.neko.nzhelper.core.datastore.BackupSettings.VideoOption
import me.neko.nzhelper.core.worker.WebDavBackupWorker
import kotlinx.coroutines.launch
import me.neko.nzhelper.core.database.AppDatabase
import me.neko.nzhelper.core.database.BackupRepository
import me.neko.nzhelper.core.database.RecycleRepository
import me.neko.nzhelper.core.database.SessionRepository
import me.neko.nzhelper.core.datastore.BackupSettings
import me.neko.nzhelper.core.datastore.TagSettings
import me.neko.nzhelper.core.export.DocumentExporter
import me.neko.nzhelper.core.model.BackupModules
import me.neko.nzhelper.core.security.BackupCipher
import me.neko.nzhelper.core.webdav.WebDavSettings
import me.neko.nzhelper.ui.component.setting.SettingsCard
import me.neko.nzhelper.ui.component.setting.SettingsItem
import me.neko.nzhelper.ui.component.setting.TrailingArrowIcon
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BackupScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val configuration = LocalConfiguration.current
    val scrollBehavior =
        TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())

    var hasCustomBackupPassword by remember { mutableStateOf(BackupCipher.hasCustomPassword(context)) }
    var showBackupPasswordDialog by remember { mutableStateOf(false) }

    var pendingExportModules by remember { mutableStateOf<BackupModules?>(null) }
    var pendingFolderExportModules by remember { mutableStateOf<BackupModules?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var exportCounts by remember { mutableStateOf<ModuleCounts?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        val modules = pendingExportModules
        pendingExportModules = null
        uri?.let {
            scope.launch {
                try {
                    val data = BackupRepository.exportNzBytes(context, modules ?: BackupModules.ALL)
                    context.contentResolver.openOutputStream(it)?.use { os ->
                        os.write(data)
                    }
                    Toast.makeText(context, "导出成功", Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Toast.makeText(context, "导出失败: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    var showDocExportDialog by remember { mutableStateOf(false) }
    var pendingDocModules by remember { mutableStateOf<BackupModules?>(null) }
    var docExporting by remember { mutableStateOf(false) }

    val folderExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        val modules = pendingFolderExportModules
        pendingFolderExportModules = null
        if (uri == null || modules == null) return@rememberLauncherForActivityResult
        scope.launch {
            exporting = true
            val (_, msg) = BackupRepository.exportToFolder(context, uri, modules)
            exporting = false
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun writeDocument(uri: Uri?, format: DocumentExporter.Format) {
        val modules = pendingDocModules
        pendingDocModules = null
        if (uri == null || modules == null) return
        scope.launch {
            docExporting = true
            try {
                val bytes = DocumentExporter.export(context, format, modules)
                context.contentResolver.openOutputStream(uri)?.use { os ->
                    os.write(bytes)
                } ?: throw IllegalStateException("无法写入文件")
                Toast.makeText(context, "导出成功", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                e.printStackTrace()
                Toast.makeText(
                    context,
                    "导出失败: ${e.message ?: "未知错误"}",
                    Toast.LENGTH_SHORT
                ).show()
            } finally {
                docExporting = false
            }
        }
    }

    val pdfExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri: Uri? -> writeDocument(uri, DocumentExporter.Format.PDF) }

    val docxExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(DocumentExporter.Format.DOCX.mimeType)
    ) { uri: Uri? -> writeDocument(uri, DocumentExporter.Format.DOCX) }

    suspend fun loadLocalCounts(): ModuleCounts {
        val sessionList = SessionRepository.loadSessions(context)
        val recycleList = RecycleRepository.loadRecycleBin(context)
        val sessions = sessionList.size
        val recycle = recycleList.size
        val taxonomy = TagSettings.getCategories(context).size +
                TagSettings.getGroups(context).size +
                TagSettings.getTags(context).size
        val aiConfig = try {
            AppDatabase.get(context).aiConfigDao().getAll().size
        } catch (_: Exception) {
            0
        }
        val images = sessionList.sumOf { it.photos.size } +
                recycleList.sumOf { it.session.photos.size }
        val videos = sessionList.sumOf { it.videos.size } +
                recycleList.sumOf { it.session.videos.size }
        return ModuleCounts(sessions, recycle, taxonomy, aiConfig, images, videos)
    }

    var importing by remember { mutableStateOf(false) }
    var pendingImportPreview by remember { mutableStateOf<BackupRepository.BackupPreview?>(null) }
    var pendingImportFolderUri by remember { mutableStateOf<Uri?>(null) }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            importing = true
            scope.launch {
                val (preview, msg) = BackupRepository.previewFromUri(context, it)
                importing = false
                if (preview == null) {
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                } else {
                    pendingImportFolderUri = null
                    pendingImportPreview = preview
                }
            }
        }
    }

    val folderImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        uri?.let {
            importing = true
            scope.launch {
                val (preview, msg) = BackupRepository.previewFromFolder(context, it)
                importing = false
                if (preview == null) {
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                } else {
                    pendingImportFolderUri = it
                    pendingImportPreview = preview
                }
            }
        }
    }

    var showWebDavDialog by remember { mutableStateOf(false) }
    val webDavConfig by WebDavSettings.configuration.collectAsStateWithLifecycle()
    val webDavConfigured = webDavConfig.url.isNotBlank() && webDavConfig.username.isNotBlank()
    val webDavEndpoint = remember(webDavConfig) { WebDavSettings.endpoint(webDavConfig) }
    val mediaProgress by BackupRepository.mediaProgress.collectAsStateWithLifecycle()
    var webDavRestoring by remember { mutableStateOf(false) }
    val webDavLastBackup = webDavConfig.lastBackupTime

    val workManager = remember(context) { WorkManager.getInstance(context) }
    @Composable
    fun backupState(name: String): WorkInfo? {
        val work by remember(workManager, name) {
            workManager.getWorkInfosForUniqueWorkFlow(name)
        }.collectAsStateWithLifecycle(emptyList())
        return WebDavBackupWorker.latest(
            work.filter {
                WebDavBackupWorker.matches(it, webDavEndpoint) ||
                    (name == WebDavBackupWorker.RESTORE_WORK && !it.state.isFinished)
            },
            if (name == WebDavBackupWorker.RESTORE_WORK) 0 else webDavLastBackup
        )
    }
    val manualWork = backupState(WebDavBackupWorker.MANUAL_WORK)
    val automaticWork = backupState(WebDavBackupWorker.AUTO_WORK)
    val restoreWork = backupState(WebDavBackupWorker.RESTORE_WORK)
    val downloading = webDavRestoring || restoreWork?.state?.isFinished == false
    val uploading = manualWork?.state == WorkInfo.State.RUNNING

    var pendingWebDavBackupModules by remember(webDavEndpoint) { mutableStateOf<BackupModules?>(null) }
    var pendingWebDavRestorePreview by remember(webDavEndpoint) {
        mutableStateOf<BackupRepository.BackupPreview?>(
            null
        )
    }
    var webDavBackupFiles by remember(webDavEndpoint) {
        mutableStateOf<List<BackupRepository.WebDavBackupFile>?>(null)
    }

    var autoKeepCount by remember { mutableIntStateOf(BackupSettings.getAutoKeepCount(context)) }
    var manualKeepCount by remember { mutableIntStateOf(BackupSettings.getManualKeepCount(context)) }
    var showAutoKeepDialog by remember { mutableStateOf(false) }
    var showManualKeepDialog by remember { mutableStateOf(false) }

    val webDavBackupDateStr = remember(webDavLastBackup, configuration) {
        if (webDavLastBackup > 0) {
            val locale = configuration.locales[0] ?: Locale.getDefault()
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", locale)
                .format(java.util.Date(webDavLastBackup))
        } else null
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasCustomBackupPassword = BackupCipher.hasCustomPassword(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("备份与恢复") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer
                )
            )
        },
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                SettingsCard(title = "安全") {
                    item {
                        SettingsItem(
                            icon = Icons.Outlined.Key,
                            title = "备份密码",
                            subtitle = if (hasCustomBackupPassword) "已设置：换手机也能用相同密码恢复备份"
                            else "未设置：备份只能在本机恢复，换手机/重装后打不开",
                            onClick = { showBackupPasswordDialog = true }
                        )
                    }
                }
            }

            item {
                SettingsCard(title = "本地备份") {
                    item {
                        SettingsItem(
                            icon = Icons.Outlined.Upload,
                            title = "导出数据",
                            subtitle = "将所选内容加密导出，包含照片或视频时请选空文件夹",
                            onClick = {
                                if (!exporting) {
                                    scope.launch {
                                        exportCounts = loadLocalCounts()
                                        pendingExportModules = BackupModules.ALL
                                    }
                                }
                            },
                            enabled = !exporting,
                            trailingContent = {
                                if (exporting) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    TrailingArrowIcon()
                                }
                            }
                        )
                    }
                    item {
                        SettingsItem(
                            icon = Icons.Outlined.Description,
                            title = "导出文档",
                            subtitle = "导出为 PDF / Word 报告，适合查看、打印或存档",
                            onClick = {
                                scope.launch {
                                    exportCounts = loadLocalCounts()
                                    showDocExportDialog = true
                                }
                            },
                            enabled = !docExporting,
                            trailingContent = {
                                if (docExporting) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    TrailingArrowIcon()
                                }
                            }
                        )
                    }
                    item {
                        SettingsItem(
                            icon = Icons.Outlined.Download,
                            title = "导入文件夹备份",
                            subtitle = "从备份文件夹恢复记录、照片及视频",
                            onClick = {
                                folderImportLauncher.launch(null)
                            },
                            enabled = !importing,
                            trailingContent = {
                                if (importing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    TrailingArrowIcon()
                                }
                            }
                        )
                    }
                    item {
                        SettingsItem(
                            icon = Icons.Outlined.InsertDriveFile,
                            title = "导入单文件备份",
                            subtitle = "恢复旧版单文件 .nz / JSON 备份（不含照片和视频）",
                            onClick = {
                                importLauncher.launch(
                                    arrayOf(
                                        "application/octet-stream",
                                        "application/json",
                                        "text/plain"
                                    )
                                )
                            },
                            enabled = !importing,
                            trailingContent = { TrailingArrowIcon() }
                        )
                    }
                }
            }

            item {
                SettingsCard(title = "云备份") {
                    item {
                        SettingsItem(
                            icon = Icons.Outlined.Cloud,
                            title = "WebDAV 备份",
                            subtitle = if (webDavConfigured) "已配置，点击修改" else "未配置，点击设置",
                            onClick = { showWebDavDialog = true }
                        )
                    }
                    item {
                        SettingsItem(
                            icon = Icons.Outlined.CloudUpload,
                            title = "云端备份",
                            subtitle = mediaProgress?.takeIf { uploading }
                                ?: workStatus(manualWork)
                                ?: webDavBackupDateStr?.let { "上次备份成功：$it" }
                                ?: "选择要备份的内容，加密导出并上传至 WebDAV 服务器，恢复时需凭密码解锁",
                            onClick = {
                                if (webDavConfigured && !uploading) {
                                    scope.launch {
                                        exportCounts = loadLocalCounts()
                                        pendingWebDavBackupModules = BackupModules.ALL.copy(
                                            videos = BackupSettings.videoOption(context, VideoOption.AUTO)
                                        )
                                    }
                                }
                            },
                            enabled = webDavConfigured && !uploading,
                            trailingContent = {
                                if (uploading) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    TrailingArrowIcon()
                                }
                            }
                        )
                    }
                    item {
                        SettingsItem(
                            icon = Icons.Outlined.CloudDownload,
                            title = "云端恢复",
                            subtitle = when (restoreWork?.state) {
                                WorkInfo.State.BLOCKED, WorkInfo.State.ENQUEUED ->
                                    if (restoreWork.runAttemptCount > 0) "恢复未完成，等待重试" else "等待网络连接"
                                WorkInfo.State.RUNNING -> "正在后台下载并验证媒体"
                                WorkInfo.State.FAILED -> "恢复失败，请检查媒体文件、备份密码、网络和可用空间"
                                WorkInfo.State.SUCCEEDED -> "上次后台恢复已完成"
                                else -> "从云端备份历史中选择一份恢复并合并到本地"
                            },
                            onClick = {
                                if (webDavConfigured && !downloading) {
                                    webDavRestoring = true
                                    scope.launch {
                                        val (files, listMsg) = BackupRepository.listWebDavBackups(context)
                                        if (files.isEmpty()) {
                                            if (listMsg.isEmpty()) {
                                                webDavRestoring = false
                                                Toast.makeText(
                                                    context,
                                                    "云端暂无备份文件",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            } else {
                                                // 列表拉取失败时回退为直接读取旧版固定文件名
                                                val (preview, msg) =
                                                    BackupRepository.previewFromWebDav(
                                                        context, expectedEndpoint = webDavEndpoint
                                                    )
                                                webDavRestoring = false
                                                if (preview == null) {
                                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT)
                                                        .show()
                                                } else {
                                                    pendingWebDavRestorePreview = preview
                                                }
                                            }
                                        } else {
                                            webDavRestoring = false
                                            webDavBackupFiles = files
                                        }
                                    }
                                }
                            },
                            enabled = webDavConfigured && !downloading,
                            trailingContent = {
                                if (downloading) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    TrailingArrowIcon()
                                }
                            }
                        )
                    }
                    item {
                        SettingsItem(
                            icon = Icons.Outlined.Update,
                            title = "自动备份保留份数",
                            subtitle = "云端保留最近 $autoKeepCount 份自动备份，超出后自动删除最旧的",
                            onClick = { showAutoKeepDialog = true }
                        )
                    }
                    item {
                        SettingsItem(
                            icon = Icons.Outlined.History,
                            title = "手动备份保留份数",
                            subtitle = "云端保留最近 $manualKeepCount 份手动备份，超出后自动删除最旧的",
                            onClick = { showManualKeepDialog = true }
                        )
                    }
                }
            }
            item {
                SettingsCard(title = "视频云备份") {
                    item {
                        VideoBackupSetting(
                            VideoOption.AUTO, "自动备份时包含视频",
                            if (webDavConfigured && webDavConfig.autoBackup)
                                mediaProgress?.takeIf { automaticWork?.state == WorkInfo.State.RUNNING }
                                    ?: workStatus(automaticWork)
                                    ?: "保存记录时等待上传完成，手动备份可单独选择视频"
                            else "需开启 WebDAV 自动备份，手动备份可单独选择视频"
                        )
                    }
                    item { VideoBackupSetting(VideoOption.UNMETERED, "仅在非计费网络自动上传视频") }
                    item { VideoBackupSetting(VideoOption.RETRY, "后台上传失败后自动重试", "最多重试 4 次") }
                    item {
                        VideoBackupSetting(
                            VideoOption.DEDUPLICATE, "跳过已上传的视频",
                            "关闭后每次重新上传所选视频。图片始终跳过本机已确认的文件"
                        )
                    }
                }
            }
            if (webDavConfigured) {
                item { CloudMediaSettings(webDavEndpoint) }
            }
        }
    }

    pendingExportModules?.let { modules ->
        val counts = exportCounts
        if (counts != null) {
            BackupModuleDialog(
                title = "选择备份内容",
                confirmText = "导出",
                icon = Icons.Outlined.Upload,
                modules = modules,
                counts = counts,
                onConfirm = { selected ->
                    if (selected.noneSelected) {
                        Toast.makeText(context, "请至少选择一项", Toast.LENGTH_SHORT).show()
                    } else {
                        pendingExportModules = null
                        exportCounts = null
                        if (selected.images || selected.videos) {
                            pendingFolderExportModules = selected
                            folderExportLauncher.launch(null)
                        } else {
                            pendingExportModules = selected
                            exportLauncher.launch(
                                "NzHelper_Backup_${System.currentTimeMillis()}.nz"
                            )
                        }
                    }
                },
                onDismiss = {
                    pendingExportModules = null
                    exportCounts = null
                }
            )
        }
    }

    if (showDocExportDialog) {
        val counts = exportCounts
        if (counts != null) {
            DocumentExportDialog(
                sessionCount = counts.sessions,
                recycleCount = counts.recycleBin,
                taxonomyCount = counts.taxonomy,
                onConfirm = { format, modules ->
                    showDocExportDialog = false
                    exportCounts = null
                    pendingDocModules = modules
                    val fileName = format.fileName()
                    when (format) {
                        DocumentExporter.Format.PDF -> pdfExportLauncher.launch(fileName)
                        DocumentExporter.Format.DOCX -> docxExportLauncher.launch(fileName)
                    }
                },
                onDismiss = {
                    showDocExportDialog = false
                    exportCounts = null
                }
            )
        }
    }

    pendingImportPreview?.let { preview ->
        BackupModuleDialog(
            title = "选择恢复内容",
            confirmText = "恢复",
            icon = Icons.Outlined.Download,
            modules = BackupModules.ALL.copy(videos = pendingImportFolderUri != null && preview.videoCount > 0),
            videoAvailable = pendingImportFolderUri != null,
            counts = ModuleCounts(
                sessions = preview.sessionCount,
                recycleBin = preview.recycleCount,
                taxonomy = preview.taxonomyCount,
                aiConfig = preview.aiConfigCount,
                images = preview.imageCount,
                videos = preview.videoCount
            ),
            legacySessionsOnly = preview.legacySessionsOnly,
            onConfirm = { selected ->
                pendingImportPreview = null
                val folderUri = pendingImportFolderUri
                pendingImportFolderUri = null
                importing = true
                scope.launch {
                    val (ok, baseMsg) = BackupRepository.applyPreview(context, preview, selected, folderUri)
                    var msg = baseMsg
                    if (ok && selected.images && folderUri != null) {
                        val restored = BackupRepository.restorePhotosFromFolder(
                            context, folderUri, preview, selected
                        )
                        if (restored > 0) msg += "，图片 +$restored"
                    }
                    importing = false
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = {
                pendingImportPreview = null
                pendingImportFolderUri = null
            }
        )
    }

    pendingWebDavBackupModules?.let { modules ->
        val counts = exportCounts
        if (counts != null) {
            BackupModuleDialog(
                title = "选择备份内容",
                confirmText = "上传",
                icon = Icons.Outlined.CloudUpload,
                modules = modules,
                counts = counts,
                onConfirm = { selected ->
                    pendingWebDavBackupModules = null
                    exportCounts = null
                    if (selected.noneSelected) {
                        Toast.makeText(context, "请至少选择一项", Toast.LENGTH_SHORT).show()
                    } else {
                        WebDavBackupWorker.enqueue(context, selected, expectedEndpoint = webDavEndpoint)
                        Toast.makeText(context, "已加入后台备份队列", Toast.LENGTH_SHORT).show()
                    }
                },
                onDismiss = {
                    pendingWebDavBackupModules = null
                    exportCounts = null
                }
            )
        }
    }

    pendingWebDavRestorePreview?.let { preview ->
        BackupModuleDialog(
            title = "选择恢复内容",
            confirmText = "恢复",
            icon = Icons.Outlined.CloudDownload,
            modules = BackupModules.ALL.copy(videos = preview.videoCount > 0),
            videoAvailable = preview.sourceFile != null && preview.sourceDigest != null,
            counts = ModuleCounts(
                sessions = preview.sessionCount,
                recycleBin = preview.recycleCount,
                taxonomy = preview.taxonomyCount,
                aiConfig = preview.aiConfigCount,
                images = preview.imageCount,
                videos = preview.videoCount
            ),
            legacySessionsOnly = preview.legacySessionsOnly,
            onConfirm = { selected ->
                pendingWebDavRestorePreview = null
                if (selected.videos || (selected.images && preview.imageCount > 0 &&
                    preview.sourceFile != null && preview.sourceDigest != null)
                ) {
                    WebDavBackupWorker.enqueue(context, selected, preview)
                    Toast.makeText(context, "已加入后台恢复队列", Toast.LENGTH_SHORT).show()
                    return@BackupModuleDialog
                }
                webDavRestoring = true
                scope.launch {
                    val (_, msg) = BackupRepository.applyPreview(
                        context, preview, selected, fromWebDav = true,
                        expectedEndpoint = preview.sourceEndpoint ?: webDavEndpoint
                    )
                    webDavRestoring = false
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = { pendingWebDavRestorePreview = null }
        )
    }

    webDavBackupFiles?.let { files ->
        BackupHistoryPickerSheet(
            files = files,
            onConfirm = { selected ->
                webDavBackupFiles = null
                webDavRestoring = true
                scope.launch {
                    val (preview, msg) =
                        BackupRepository.previewFromWebDav(context, selected.fileName, expectedEndpoint = webDavEndpoint)
                    webDavRestoring = false
                    if (preview == null) {
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    } else {
                        pendingWebDavRestorePreview = preview
                    }
                }
            },
            onDismiss = { webDavBackupFiles = null }
        )
    }

    if (showAutoKeepDialog) {
        RetentionCountDialog(
            title = "自动备份保留份数",
            initialValue = autoKeepCount,
            onConfirm = { count ->
                BackupSettings.setAutoKeepCount(context, count)
                autoKeepCount = count
                showAutoKeepDialog = false
            },
            onDismiss = { showAutoKeepDialog = false }
        )
    }

    if (showManualKeepDialog) {
        RetentionCountDialog(
            title = "手动备份保留份数",
            initialValue = manualKeepCount,
            onConfirm = { count ->
                BackupSettings.setManualKeepCount(context, count)
                manualKeepCount = count
                showManualKeepDialog = false
            },
            onDismiss = { showManualKeepDialog = false }
        )
    }

    if (showWebDavDialog) {
        WebDavSettingsDialog(onDismiss = {
            showWebDavDialog = false
        })
    }

    if (showBackupPasswordDialog) {
        BackupPasswordDialog(
            initialPassword = BackupCipher.getCustomPassword(context) ?: "",
            onConfirm = { pw ->
                BackupCipher.setPassword(context, pw)
                hasCustomBackupPassword = pw.isNotEmpty()
                Toast.makeText(
                    context,
                    if (pw.isNotEmpty()) "备份密码已设置，请务必牢记，丢失后数据无法恢复！" else "已改用自动密码，换手机后将无法恢复备份",
                    Toast.LENGTH_LONG
                ).show()
                showBackupPasswordDialog = false
            },
            onDismiss = { showBackupPasswordDialog = false }
        )
    }
}

internal fun workStatus(work: WorkInfo?): String? = when (work?.state) {
    WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> when {
        work.runAttemptCount > 0 -> "上传失败，等待自动重试（第 ${work.runAttemptCount} 次）"
        work.constraints.requiredNetworkType == NetworkType.UNMETERED -> "等待非计费网络后自动备份"
        else -> "备份已排队"
    }
    WorkInfo.State.RUNNING -> "正在后台备份"
    WorkInfo.State.FAILED -> work.outputData.getString(WebDavBackupWorker.MESSAGE) ?: "备份失败，请检查 WebDAV 配置"
    else -> null
}

@Composable
private fun VideoBackupSetting(option: VideoOption, title: String, subtitle: String? = null) {
    val context = LocalContext.current
    var checked by remember(option) { mutableStateOf(BackupSettings.videoOption(context, option)) }
    SettingsItem(
        icon = Icons.Outlined.Videocam,
        title = title,
        subtitle = subtitle,
        onClick = {
            checked = !checked
            BackupSettings.setVideoOption(context, option, checked)
            if ((option == VideoOption.AUTO || option == VideoOption.UNMETERED) &&
                WebDavSettings.isAutoBackupEnabled(context) && WebDavSettings.isConfigured(context)
            ) {
                WebDavBackupWorker.enqueue(context)
            }
        },
        trailingContent = { Switch(checked = checked, onCheckedChange = null) }
    )
}

private data class ModuleCounts(
    val sessions: Int,
    val recycleBin: Int,
    val taxonomy: Int,
    val aiConfig: Int = 0,
    val images: Int = 0,
    val videos: Int = 0
)

@Composable
private fun BackupModuleDialog(
    title: String,
    confirmText: String,
    icon: ImageVector,
    modules: BackupModules,
    counts: ModuleCounts,
    legacySessionsOnly: Boolean = false,
    videoAvailable: Boolean = true,
    onConfirm: (BackupModules) -> Unit,
    onDismiss: () -> Unit
) {
    var sessions by remember { mutableStateOf(modules.sessions) }
    var recycleBin by remember { mutableStateOf(modules.recycleBin && !legacySessionsOnly) }
    var taxonomy by remember { mutableStateOf(modules.taxonomy && !legacySessionsOnly) }
    var aiConfig by remember { mutableStateOf(modules.aiConfig && !legacySessionsOnly) }
    var images by remember { mutableStateOf(modules.images && !legacySessionsOnly) }
    var videos by remember { mutableStateOf(modules.videos && counts.videos > 0) }
    val hasRecords = sessions || recycleBin
    val canSelectVideos = videoAvailable && hasRecords && !legacySessionsOnly && counts.videos > 0

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        icon = {
            Icon(icon, contentDescription = null)
        },
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (legacySessionsOnly) {
                    Text(
                        "此备份为旧格式，仅包含记录，只能恢复记录。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                ModuleRow(
                    icon = Icons.Outlined.FileOpen,
                    label = "记录",
                    count = counts.sessions,
                    checked = sessions,
                    onCheckedChange = { sessions = it }
                )
                ModuleRow(
                    icon = Icons.Outlined.Recycling,
                    label = "回收站",
                    count = counts.recycleBin,
                    checked = recycleBin,
                    enabled = !legacySessionsOnly,
                    onCheckedChange = { recycleBin = it }
                )
                ModuleRow(
                    icon = Icons.Outlined.Sell,
                    label = "标签体系",
                    count = counts.taxonomy,
                    checked = taxonomy,
                    enabled = !legacySessionsOnly,
                    onCheckedChange = { taxonomy = it }
                )
                ModuleRow(
                    icon = Icons.Outlined.AutoAwesome,
                    label = "AI 配置",
                    count = counts.aiConfig,
                    checked = aiConfig,
                    enabled = !legacySessionsOnly,
                    onCheckedChange = { aiConfig = it }
                )
                ModuleRow(
                    icon = Icons.Outlined.PhotoLibrary,
                    label = "照片",
                    count = counts.images,
                    checked = images && hasRecords,
                    enabled = !legacySessionsOnly && hasRecords,
                    onCheckedChange = { images = it }
                )
                ModuleRow(
                    icon = Icons.Outlined.Videocam,
                    label = "视频",
                    count = counts.videos,
                    checked = videos && canSelectVideos,
                    enabled = canSelectVideos,
                    onCheckedChange = { videos = it }
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm(BackupModules(
                        sessions, recycleBin, taxonomy, aiConfig, images && hasRecords, videos && canSelectVideos
                    ))
                },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary
                )
            ) { Text(confirmText) }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large
            ) { Text("取消") }
        }
    )
}

@Composable
private fun ModuleRow(
    icon: ImageVector,
    label: String,
    count: Int,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled
        )
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
            modifier = Modifier.size(22.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
            modifier = Modifier.weight(1f)
        )
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun BackupPasswordDialog(
    initialPassword: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var password by remember { mutableStateOf(initialPassword) }
    var passwordVisible by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        icon = {
            Icon(Icons.Outlined.Key, contentDescription = null)
        },
        title = { Text("备份密码") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "备份文件是加密的，必须输对密码才能恢复。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    "· 自己设密码：换手机、重装 App 后，输入相同密码就能恢复。\n" +
                            "· 不设置：用自动生成的密码，只能在本机恢复，换手机后备份作废。\n" +
                            "\n输入框留空 = 使用自动密码。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("设置备份密码（留空用自动密码）") },
                    singleLine = true,
                    visualTransformation = if (passwordVisible) VisualTransformation.None
                    else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                            Icon(
                                imageVector = if (passwordVisible) Icons.Outlined.Visibility
                                else Icons.Outlined.VisibilityOff,
                                contentDescription = if (passwordVisible) "隐藏密码" else "显示密码"
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(password) },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary
                )
            ) { Text("保存") }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large
            ) { Text("取消") }
        }
    )
}

@Composable
private fun RetentionCountDialog(
    title: String,
    initialValue: Int,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    var value by remember { mutableIntStateOf(initialValue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = {
            Text(title, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
        },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    "$value",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.height(8.dp))
                val sliderState = rememberSliderState(
                    value = initialValue.toFloat(),
                    steps = BackupSettings.MAX_KEEP - BackupSettings.MIN_KEEP - 1,
                    trackRange = BackupSettings.MIN_KEEP.toFloat()..BackupSettings.MAX_KEEP.toFloat()
                )
                Slider(
                    state = sliderState,
                    onValueChange = { newValue ->
                        sliderState.value = newValue
                        value = newValue.toInt()
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "${BackupSettings.MIN_KEEP} 份",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "${BackupSettings.MAX_KEEP} 份",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(value) },
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large
            ) { Text("确定") }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large
            ) { Text("取消") }
        }
    )
}
