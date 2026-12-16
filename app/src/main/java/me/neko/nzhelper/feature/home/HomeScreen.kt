package me.neko.nzhelper.feature.home

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.PictureInPictureAlt
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Celebration
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.launch
import me.neko.nzhelper.core.ai.AiAnalyzer
import me.neko.nzhelper.core.ai.AiSettings
import me.neko.nzhelper.core.ai.AiUsage
import me.neko.nzhelper.core.database.SessionRepository
import me.neko.nzhelper.core.database.StatisticsRepository
import me.neko.nzhelper.core.datastore.AgeGroupSettings
import me.neko.nzhelper.core.datastore.RecordModeSettings
import me.neko.nzhelper.core.datastore.TagSettings
import me.neko.nzhelper.core.datastore.TimerSettings
import me.neko.nzhelper.core.datastore.resolveTags
import me.neko.nzhelper.core.model.Session
import me.neko.nzhelper.core.model.SessionMode
import me.neko.nzhelper.core.model.SessionPhoto
import me.neko.nzhelper.core.model.SessionVideo
import me.neko.nzhelper.core.service.TimerPhotoDraft
import me.neko.nzhelper.core.service.TimerService
import me.neko.nzhelper.core.util.SessionPhotoManager
import me.neko.nzhelper.feature.addrecord.AddRecordFlow
import me.neko.nzhelper.feature.home.components.analyzeHealthTip
import me.neko.nzhelper.feature.home.components.ConfirmResetDialog
import me.neko.nzhelper.feature.home.components.ConfirmStopDialog
import me.neko.nzhelper.feature.home.components.HealthTipCard
import me.neko.nzhelper.feature.home.components.LastTimeStartDialog
import me.neko.nzhelper.feature.home.components.TimerCard
import me.neko.nzhelper.navigation.floatingBarContentBottomInset
import me.neko.nzhelper.NzApplication
import me.neko.nzhelper.ui.component.dialog.CustomAppAlertDialog
import me.neko.nzhelper.ui.component.photo.MediaViewerDialog
import me.neko.nzhelper.ui.component.photo.SessionMedia
import me.neko.nzhelper.ui.component.photo.VideoImportProgress
import me.neko.nzhelper.ui.component.photo.rememberVideoImport

@OptIn(
    ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class,
    ExperimentalMaterial3ExpressiveApi::class
)
@Composable
fun HomeScreen(
    isActive: Boolean = false,
    stopRequestId: Int = 0,
    onOpenAddRecord: (AddRecordFlow, Int, List<SessionPhoto>, List<SessionVideo>) -> Unit = { _, _, _, _ -> },
    onOpenHistory: () -> Unit = {}
) {
    val context = LocalContext.current
    val scrollBehavior =
        TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())

    // 绑定 Service
    val serviceIntent = remember { Intent(context, TimerService::class.java) }
    var timerService by remember { mutableStateOf<TimerService?>(null) }
    val connection = remember {
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val service = (binder as TimerService.LocalBinder).getService()
                timerService = service
                // 录像期间页面可能重建，重新绑定时不要自动恢复已暂停的计时。
                if (service.captureSession.id == null &&
                    context.getSharedPreferences("settings_prefs", Context.MODE_PRIVATE)
                        .getBoolean("auto_start_timer", false)
                ) {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, TimerService::class.java).apply { action = TimerService.ACTION_START }
                    )
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                timerService = null
            }
        }
    }

    // 绑定后根据当前计时状态决定是否自动启动。
    LaunchedEffect(Unit) {
        context.bindService(serviceIntent, connection, Context.BIND_AUTO_CREATE)
    }
    DisposableEffect(Unit) {
        onDispose { context.unbindService(connection) }
    }

    val elapsedSeconds by timerService?.elapsedSec?.collectAsState(initial = 0)
        ?: remember { mutableIntStateOf(0) }
    val isServiceRunning by timerService?.isRunning?.collectAsState(initial = false)
        ?: remember { mutableStateOf(false) }

    val photoState by timerService?.photoState?.collectAsState()
        ?: remember { mutableStateOf(TimerPhotoDraft.State()) }
    var showMedia by remember(timerService, isActive) { mutableStateOf(false) }
    val hasCamera = remember(context) { SessionPhotoManager.hasCameraApp(context) }
    val takePhoto: (() -> Unit)? = timerService?.takeIf { hasCamera }?.let { service ->
        val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) {
            service.finishPhotoCapture(it)
        }
        fun launchCamera() {
            try {
                val uri = service.preparePhotoCapture() ?: return
                camera.launch(uri)
            } catch (_: Exception) {
                service.finishPhotoCapture(false)
                Toast.makeText(context, "无法打开相机", Toast.LENGTH_SHORT).show()
            }
        }
        ::launchCamera
    }

    val videoImport = rememberVideoImport(timerService?.videoImportTask, timerService?.captureSession)
    val mediaBusy = photoState.busy || videoImport.busy

    var showConfirmDialog by remember { mutableStateOf(false) }
    var showResetConfirmDialog by remember { mutableStateOf(false) }
    var showLastTimeDialog by remember { mutableStateOf(false) }

    var floatingTimerEnabled by remember { mutableStateOf(TimerSettings.isFloatingEnabled(context)) }
    var showOverlayPermissionDialog by remember { mutableStateOf(false) }
    var pendingFloatingGrant by remember { mutableStateOf(false) }
    val toggleFloatingTimer: (Boolean) -> Unit = { enabled ->
        if (enabled && !Settings.canDrawOverlays(context)) {
            showOverlayPermissionDialog = true
        } else {
            floatingTimerEnabled = enabled
            TimerSettings.setFloatingEnabled(context, enabled)
            timerService?.applyFloatingPreference()
        }
    }
    val sessions = remember { mutableStateListOf<Session>() }
    var isLoading by remember { mutableStateOf(true) }
    var handledStopRequestId by remember { mutableIntStateOf(0) }
    var resumeKey by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeKey++
                floatingTimerEnabled = TimerSettings.isFloatingEnabled(context)
                if (pendingFloatingGrant && Settings.canDrawOverlays(context)) {
                    pendingFloatingGrant = false
                    floatingTimerEnabled = true
                    TimerSettings.setFloatingEnabled(context, true)
                    timerService?.applyFloatingPreference()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(stopRequestId, timerService) {
        if (stopRequestId > handledStopRequestId && timerService != null) {
            handledStopRequestId = stopRequestId
            showConfirmDialog = true
        }
    }

    LaunchedEffect(Unit) {
        val loaded = SessionRepository.loadSessions(context)
            .sortedByDescending { it.timestamp }
        sessions.clear()
        sessions.addAll(loaded)
        isLoading = false
    }
    LaunchedEffect(isActive) {
        if (isActive) {
            val loaded = SessionRepository.loadSessions(context)
                .sortedByDescending { it.timestamp }
            sessions.clear()
            sessions.addAll(loaded)
            isLoading = false
        }
    }

    val latestSession = sessions.firstOrNull()
    val latestInfo by remember(sessions) {
        derivedStateOf { StatisticsRepository.calculateLatestInfo(sessions) }
    }

    val healthTip by remember(sessions) {
        derivedStateOf { analyzeHealthTip(sessions) }
    }

    var aiHealthTip by remember { mutableStateOf<String?>(null) }
    var aiLoading by remember { mutableStateOf(false) }
    var aiError by remember { mutableStateOf<String?>(null) }
    var aiUsage by remember { mutableStateOf<AiUsage?>(null) }
    var lastSessionCount by remember { mutableIntStateOf(0) }
    var showAiCard by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        aiHealthTip = AiSettings.getLastAiText(context)
        aiUsage = AiSettings.getLastAiUsage(context)
        showAiCard = AiSettings.isEnabled(context)
    }

    val birthdayGreeting = remember {
        try {
            if (!AgeGroupSettings.isBirthDateSet(context)) return@remember null
            val birth = AgeGroupSettings.getBirthDate(context)
            val today = LocalDate.now()
            if (birth.month == today.month && birth.dayOfMonth == today.dayOfMonth)
                "今天对自己好一点，放松心情享受生活吧～"
            else null
        } catch (_: Exception) {
            null
        }
    }

    fun refreshAi() {
        aiLoading = true
        NzApplication.appScope.launch {
            if (!AiSettings.isEnabled(context) || !AiSettings.isConfigured(context)) {
                aiLoading = false
                return@launch
            }
            val result = AiAnalyzer.analyze(context, sessions)
            result.fold(
                onSuccess = {
                    aiHealthTip = it.text; aiError = null; aiUsage = it.usage
                    AiSettings.setLastRefreshTime(context, System.currentTimeMillis())
                    AiSettings.saveLastAiResponse(context, it.text, it.usage)
                },
                onFailure = {
                    aiHealthTip = "❌ ${it.message ?: "未知错误"}"; aiError = it.message; aiUsage =
                    null
                }
            )
            aiLoading = false
        }
    }

    LaunchedEffect(sessions.size) {
        if (sessions.isEmpty()) return@LaunchedEffect
        if (!AiSettings.isEnabled(context) || !AiSettings.isConfigured(context)) {
            showAiCard = false
            return@LaunchedEffect
        }
        showAiCard = true

        val newRecordAdded = sessions.size > lastSessionCount && lastSessionCount > 0
        lastSessionCount = sessions.size

        val intervalMin = AiSettings.getRefreshIntervalMin(context)
        val lastRefresh = AiSettings.getLastRefreshTime(context)
        val now = System.currentTimeMillis()
        val shouldRefresh = newRecordAdded ||
                (intervalMin > 0 && (lastRefresh == 0L || now - lastRefresh > intervalMin * 60_000L))

        if (shouldRefresh) {
            refreshAi()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(text = "首页") },
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer
                )
            )
        },
        contentWindowInsets = WindowInsets.safeDrawing.only(
            WindowInsetsSides.Top + WindowInsetsSides.Horizontal
        )
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .nestedScroll(scrollBehavior.nestedScrollConnection)
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 4.dp,
                    bottom = 16.dp + floatingBarContentBottomInset()
                )
            ) {
                item {
                    TimerCard(
                        elapsedSeconds = elapsedSeconds,
                        isRunning = isServiceRunning,
                        photoCount = photoState.photos.size,
                        videoCount = photoState.videos.size,
                        mediaBusy = mediaBusy,
                        onRecordVideo = videoImport.record.takeIf { timerService != null },
                        videoProgress = { VideoImportProgress(videoImport) },
                        onTakePhoto = takePhoto,
                        onViewMedia = { showMedia = true },
                        latestInfo = latestInfo,
                        isLoading = isLoading,
                        floatingEnabled = floatingTimerEnabled,
                        onToggleFloating = { toggleFloatingTimer(!floatingTimerEnabled) },
                        onToggleRun = {
                            if (isServiceRunning) {
                                context.startService(serviceIntent.apply {
                                    action = TimerService.ACTION_PAUSE
                                })
                            } else if (
                                RecordModeSettings.getDefaultMode(context) == SessionMode.SOLO_MALE &&
                                elapsedSeconds == 0 && latestSession?.let { session ->
                                    session.mood == TagSettings.LAST_TIME_TAG_NAME ||
                                            session.resolveTags(context, session.moods).any {
                                                it.name == TagSettings.LAST_TIME_TAG_NAME
                                            }
                                } == true
                            ) {
                                showLastTimeDialog = true
                            } else {
                                ContextCompat.startForegroundService(
                                    context,
                                    serviceIntent.apply { action = TimerService.ACTION_START }
                                )
                            }
                        },
                        onStop = {
                            if (elapsedSeconds > 0) showConfirmDialog = true
                            else Toast.makeText(context, "计时尚未开始", Toast.LENGTH_SHORT).show()
                        },
                        onReset = {
                            if (elapsedSeconds > 0) showResetConfirmDialog = true
                            else Toast.makeText(context, "计时尚未开始", Toast.LENGTH_SHORT).show()
                        },
                        onOpenHistory = onOpenHistory
                    )
                }
                item {
                    FilledTonalButton(
                        onClick = { onOpenAddRecord(AddRecordFlow.MANUAL, 0, emptyList(), emptyList()) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp),
                        shape = MaterialTheme.shapes.large,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    ) {
                        Icon(
                            Icons.Outlined.Add,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "手动添加记录",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
                if (birthdayGreeting != null) {
                    item {
                        BirthdayCard(message = birthdayGreeting)
                    }
                }
                if (showAiCard || healthTip != null) {
                    item {
                        HealthTipCard(
                            tip = healthTip,
                            aiEnabled = showAiCard,
                            aiTip = aiHealthTip,
                            aiLoading = aiLoading,
                            errorText = aiError,
                            usage = aiUsage,
                            onRefreshAi = { refreshAi() }
                        )
                    }
                }
            }
        }
    }

    if (showOverlayPermissionDialog) {
        CustomAppAlertDialog(
            onDismissRequest = { showOverlayPermissionDialog = false },
            iconVector = Icons.Outlined.PictureInPictureAlt,
            title = "需要悬浮窗权限",
            message = "计时悬浮窗需要「显示在其他应用上层」权限，请在系统设置中开启后再打开此开关。",
            confirmText = "去授权",
            confirmIcon = Icons.Outlined.Settings,
            dismissText = "取消",
            onConfirm = {
                showOverlayPermissionDialog = false
                pendingFloatingGrant = true
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    "package:${context.packageName}".toUri()
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                try {
                    context.startActivity(intent)
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        )
    }

    if (showLastTimeDialog && latestSession != null) {
        val days = ChronoUnit.DAYS.between(
            latestSession.timestamp.toLocalDate(),
            LocalDate.now()
        ).coerceAtLeast(0)
        LastTimeStartDialog(
            days = days,
            onGiveUp = { showLastTimeDialog = false },
            onContinue = {
                showLastTimeDialog = false
                ContextCompat.startForegroundService(
                    context,
                    serviceIntent.apply { action = TimerService.ACTION_START }
                )
            }
        )
    }

    if (showMedia && isActive) {
        MediaViewerDialog(
            photos = photoState.photos,
            videos = photoState.videos,
            initialIndex = photoState.photos.size + photoState.videos.size - 1,
            onDismiss = { showMedia = false },
            onDelete = { item ->
                when (item) {
                    is SessionMedia.Photo -> timerService?.removePhoto(item.photo.id)
                    is SessionMedia.Video -> timerService?.removeVideo(item.video.id)
                }
            }
        )
    }

    if (showConfirmDialog && !mediaBusy && isActive) {
        ConfirmStopDialog(
            onDismiss = { showConfirmDialog = false },
            onConfirm = {
                showConfirmDialog = false
                context.startService(serviceIntent.apply {
                    action = TimerService.ACTION_PAUSE
                })
                onOpenAddRecord(AddRecordFlow.TIMER, elapsedSeconds, photoState.photos, photoState.videos)
            }
        )
    }

    if (showResetConfirmDialog && !mediaBusy && isActive) {
        ConfirmResetDialog(
            photoCount = photoState.photos.size,
            videoCount = photoState.videos.size,
            onDismiss = { showResetConfirmDialog = false },
            onConfirm = {
                showResetConfirmDialog = false
                context.startService(serviceIntent.apply {
                    action = TimerService.ACTION_RESET
                })
            }
        )
    }
}

@Composable
private fun BirthdayCard(message: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f)
        )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.tertiary.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Celebration,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(20.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "生日快乐 🎂",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Preview(showBackground = true)
@Composable
fun HomeScreenPreview() {
    HomeScreen()
}
