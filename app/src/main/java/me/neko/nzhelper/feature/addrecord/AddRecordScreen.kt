package me.neko.nzhelper.feature.addrecord

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Celebration
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Spa
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.neko.nzhelper.NzApplication
import me.neko.nzhelper.core.auto.AutoTagRules
import me.neko.nzhelper.core.database.BackupRepository
import me.neko.nzhelper.core.datastore.RecordModeSettings
import me.neko.nzhelper.core.datastore.TagSettings
import me.neko.nzhelper.core.model.Session
import me.neko.nzhelper.core.model.SessionFormState
import me.neko.nzhelper.core.model.SessionMode
import me.neko.nzhelper.core.model.SessionPhoto
import me.neko.nzhelper.core.model.SessionVideo
import me.neko.nzhelper.core.model.allTagIds
import me.neko.nzhelper.core.model.toSession
import me.neko.nzhelper.core.util.SessionPhotoManager
import me.neko.nzhelper.core.util.SessionVideoManager
import me.neko.nzhelper.feature.addrecord.components.BasicInfoPage
import me.neko.nzhelper.feature.addrecord.components.PartnerLocationPage
import me.neko.nzhelper.feature.addrecord.components.PartnerPage
import me.neko.nzhelper.feature.addrecord.components.RatingPage
import me.neko.nzhelper.feature.addrecord.components.RemarkPage
import me.neko.nzhelper.feature.addrecord.components.SoloContextPage
import me.neko.nzhelper.feature.addrecord.components.SoloDetailPage
import me.neko.nzhelper.feature.addrecord.components.SummaryPage
import me.neko.nzhelper.ui.component.photo.rememberVideoImport
import me.neko.nzhelper.ui.component.wizard.PageHeader
import java.time.LocalDateTime

enum class AddRecordFlow(val key: String) {
    TIMER("timer"),
    MANUAL("manual"),
    EDIT("edit");

    companion object {
        fun fromKey(key: String?): AddRecordFlow =
            entries.firstOrNull { it.key == key } ?: MANUAL
    }
}

private enum class AddStep(
    val icon: ImageVector,
    val title: String,
    val subtitle: String
) {
    BASIC(
        Icons.Outlined.Info,
        "基本信息",
        "选择记录模式，确认日期与时长"
    ),
    PARTNER_LOCATION(
        Icons.Outlined.LocationOn,
        "伴侣与地点",
        "选择伴侣、发起者和地点"
    ),
    SOLO_CONTEXT(
        Icons.Outlined.LocationOn,
        "地点与时间",
        "选择发生的地点和时间段"
    ),
    RATING(
        Icons.Outlined.Star,
        "体验与高潮",
        "为本次体验打分，记录高潮次数"
    ),
    PARTNER(
        Icons.Outlined.FavoriteBorder,
        "亲密细节",
        "记录对方性别、体位、玩具与避孕细节"
    ),
    SOLO_DETAIL(
        Icons.Outlined.Spa,
        "状态与道具",
        "记录身体状态、行为与使用的道具"
    ),
    REMARK(
        Icons.Outlined.Edit,
        "备注",
        "写点什么，留个纪念"
    ),
    SUMMARY(
        Icons.Outlined.Celebration,
        "确认信息",
        "核对无误后保存记录"
    )
}

private fun buildSteps(formState: SessionFormState): List<AddStep> =
    buildList {
        add(AddStep.BASIC)
        if (SessionMode.fromKey(formState.mode).isPair) {
            add(AddStep.PARTNER_LOCATION)
        } else {
            add(AddStep.SOLO_CONTEXT)
        }
        add(AddStep.RATING)
        if (SessionMode.fromKey(formState.mode).isPair) {
            add(AddStep.PARTNER)
        } else {
            add(AddStep.SOLO_DETAIL)
        }
        add(AddStep.REMARK)
        add(AddStep.SUMMARY)
    }

private fun initialFormState(
    context: Context,
    flow: AddRecordFlow,
    editSession: Session?,
    timerPhotos: List<SessionPhoto>,
    timerVideos: List<SessionVideo>
): SessionFormState {
    if (flow == AddRecordFlow.EDIT && editSession != null) {
        val ts = editSession.timestamp
        return SessionFormState(
            remark = editSession.remark,
            categoryId = editSession.categoryId,
            tagIds = editSession.tagIds.toSet(),
            mode = editSession.mode,
            climaxCount = editSession.climaxCount,
            partnerClimaxCount = editSession.partnerClimaxCount,
            partnerGender = editSession.partnerGender,
            partnerName = editSession.partnerName,
            contraception = editSession.contraception,
            partners = editSession.partners.toSet(),
            initiator = editSession.initiator,
            locations = editSession.locations.toSet(),
            moods = editSession.moods.toSet(),
            positions = editSession.positions.toSet(),
            toys = editSession.toys.toSet(),
            ejaculation = editSession.ejaculation,
            rating = editSession.rating,
            photos = editSession.photos,
            videos = editSession.videos,
            durationHour = (editSession.duration / 3600).toString(),
            durationMinute = ((editSession.duration % 3600) / 60).toString(),
            durationSecond = (editSession.duration % 60).takeIf { it != 0 }?.toString() ?: "",
            manualYear = ts.year,
            manualMonth = ts.monthValue,
            manualDay = ts.dayOfMonth,
            manualHour = ts.hour,
            manualMinute = ts.minute
        )
    }
    val now = LocalDateTime.now()
    val defaultMode = RecordModeSettings.getDefaultMode(context)
    val suggested = AutoTagRules.suggest(context, now)
    return SessionFormState(
        mode = defaultMode.key,
        photos = if (flow == AddRecordFlow.TIMER) timerPhotos else emptyList(),
        videos = if (flow == AddRecordFlow.TIMER) timerVideos else emptyList(),
        categoryId = TagSettings.defaultCategoryFor(context, defaultMode).id,
        tagIds = suggested,
        autoTagIds = suggested,
        durationMinute = if (flow == AddRecordFlow.MANUAL) "15" else "",
        manualYear = now.year,
        manualMonth = now.monthValue,
        manualDay = now.dayOfMonth,
        manualHour = now.hour,
        manualMinute = now.minute
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddRecordScreen(
    flow: AddRecordFlow,
    elapsedSeconds: Int,
    editSession: Session?,
    timerPhotos: List<SessionPhoto>,
    timerVideos: List<SessionVideo>,
    onResumeTimer: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val originalVideos = if (flow == AddRecordFlow.TIMER) timerVideos else editSession?.videos.orEmpty()
    // 从系统相机返回时 Activity 可能重建，保存表单和媒体元数据。
    var formState by rememberSaveable(
        stateSaver = Saver<SessionFormState, String>(
            save = { NzApplication.gson.toJson(it) },
            restore = {
                val saved = NzApplication.gson.fromJson(it, SessionFormState::class.java)
                saved.copy(videos = saved.videos.orEmpty().filter { video ->
                    originalVideos.any { it.id == video.id } || SessionVideoManager.videoFile(context, video.id).isFile
                })
            }
        )
    ) {
        mutableStateOf(initialFormState(context, flow, editSession, timerPhotos, timerVideos))
    }
    var finished by remember { mutableStateOf(false) }
    val saveModel = viewModel<RecordSaveViewModel>()
    val saveState = saveModel.state
    val saving = saveState != RecordSaveState.Idle

    LaunchedEffect(saveState) {
        when (saveState) {
            RecordSaveState.LocalFailure -> {
                Toast.makeText(context, "记录保存失败，请重试", Toast.LENGTH_LONG).show()
                saveModel.dismissLocalFailure()
            }
            is RecordSaveState.Saved -> {
                finished = true
                saveState.message?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
                onClose()
            }
            else -> Unit
        }
    }
    if (saveState is RecordSaveState.UploadFailure) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("记录已保存到本地，云端备份失败") },
            text = { Text(saveState.message) },
            confirmButton = {
                TextButton(onClick = saveModel::retryUpload) { Text("重试上传") }
            },
            dismissButton = {
                TextButton(onClick = saveModel::finishLocally) {
                    Text(if (saveState.backgroundRetry) "后台重试" else "完成")
                }
            }
        )
    }

    val videoImport = rememberVideoImport { video ->
        if (finished || !SessionVideoManager.canAdd(formState.videos, video)) {
            false
        } else {
            formState = formState.copy(videos = formState.videos + video)
            true
        }
    }
    val originalPhotos = if (flow == AddRecordFlow.TIMER) timerPhotos else editSession?.photos.orEmpty()

    // 原始媒体保留到保存时再处理。表单里新增后又移除的文件可立即清理。
    fun cleanupDraft(photos: List<SessionPhoto>, videos: List<SessionVideo>) {
        val draftPhotos = photos.map { it.id } - originalPhotos.map { it.id }.toSet()
        val draftVideos = videos.map { it.id } - originalVideos.map { it.id }.toSet()
        if (draftPhotos.isEmpty() && draftVideos.isEmpty()) return
        val appContext = context.applicationContext
        NzApplication.appScope.launch {
            SessionPhotoManager.deleteUnreferencedPhotos(appContext, draftPhotos)
            SessionVideoManager.deleteUnreferencedVideos(appContext, draftVideos)
        }
    }
    val steps = buildSteps(formState)
    val pagerState = rememberPagerState(pageCount = { steps.size })

    val canGoBack = pagerState.currentPage > 0
    val isLastPage = pagerState.currentPage == steps.size - 1

    val progressTarget = (pagerState.currentPage + 1) / steps.size.toFloat()
    val animatedProgress by animateFloatAsState(
        targetValue = progressTarget,
        animationSpec = tween(durationMillis = 500, easing = FastOutSlowInEasing),
        label = "addRecordProgress"
    )

    fun cancel() {
        if (finished || saveModel.state != RecordSaveState.Idle) return
        finished = true
        videoImport.cancel()
        cleanupDraft(formState.photos, formState.videos)
        if (flow == AddRecordFlow.TIMER) onResumeTimer()
        onClose()
    }

    fun skip() {
        scope.launch {
            pagerState.animateScrollToPage(steps.size - 1)
        }
    }

    BackHandler { cancel() }

    fun save() {
        if (finished || saving || videoImport.busy) return
        val effectiveCategoryId =
            formState.categoryId.ifBlank { TagSettings.defaultCategory(context).id }

        fun withTagSnapshots(session: Session): Session {
            val active = TagSettings.getTags(context)
            val snapshots = session.allTagIds().mapNotNull { id ->
                active.firstOrNull { it.id == id }
            }
            return session.copy(tagSnapshots = snapshots)
        }

        val fromTimer = flow == AddRecordFlow.TIMER
        val original = if (flow == AddRecordFlow.EDIT) editSession ?: return else null
        val duration = if (fromTimer) elapsedSeconds else formState.manualDurationSeconds
        if (!fromTimer && duration <= 0) {
            Toast.makeText(context, "请输入时长", Toast.LENGTH_SHORT).show()
            return
        }
        val timestamp = try {
            if (fromTimer) LocalDateTime.now() else formState.toLocalDateTime()
        } catch (_: java.time.DateTimeException) {
            Toast.makeText(context, "日期时间无效，请重新选择", Toast.LENGTH_SHORT).show()
            return
        }
        val tags = if (fromTimer) {
            AutoTagRules.merge(formState.tagIds, AutoTagRules.suggest(context, timestamp)).first
        } else formState.tagIds
        val record = formState.toSession(timestamp, duration, effectiveCategoryId, tags.toList())
        // Preserve legacy fields that are no longer editable in the wizard.
        val updated = if (original == null) record else record.copy(
            location = original.location,
            watchedMovie = original.watchedMovie,
            mood = original.mood,
            props = original.props
        )
        saveModel.save(withTagSnapshots(updated), original, fromTimer)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 24.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { cancel() },
                    enabled = !saving,
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    )
                ) {
                    Icon(
                        Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = "返回"
                    )
                }
                LinearProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier
                        .weight(1f)
                        .height(6.dp)
                        .padding(horizontal = 12.dp)
                )
                Spacer(Modifier.width(8.dp))
                if (!isLastPage) {
                    TextButton(
                        onClick = { skip() },
                        enabled = !saving && !videoImport.busy,
                        colors = ButtonDefaults.textButtonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                        ),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text("跳过")
                    }
                }
            }

            HorizontalPager(
                state = pagerState,
                modifier = Modifier.weight(1f),
                userScrollEnabled = false
            ) { page ->
                val step = steps[page]
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    PageHeader(
                        icon = step.icon,
                        title = step.title,
                        subtitle = step.subtitle
                    )
                    Spacer(Modifier.height(24.dp))
                    when (step) {
                        AddStep.BASIC -> BasicInfoPage(
                            flow = flow,
                            formState = formState,
                            elapsedSeconds = elapsedSeconds,
                            editSession = editSession
                        ) { formState = it }

                        AddStep.PARTNER_LOCATION ->
                            PartnerLocationPage(formState) { formState = it }

                        AddStep.SOLO_CONTEXT ->
                            SoloContextPage(formState) { formState = it }

                        AddStep.RATING -> RatingPage(formState) { formState = it }
                        AddStep.PARTNER -> PartnerPage(formState) { formState = it }

                        AddStep.SOLO_DETAIL ->
                            SoloDetailPage(formState) { formState = it }

                        AddStep.REMARK -> RemarkPage(formState, videoImport) { updated ->
                            cleanupDraft(
                                formState.photos - updated.photos.toSet(),
                                formState.videos - updated.videos.toSet()
                            )
                            formState = updated
                        }
                        AddStep.SUMMARY -> SummaryPage(
                            flow = flow,
                            formState = formState,
                            elapsedSeconds = elapsedSeconds,
                            editSession = editSession
                        )
                    }
                }
            }

            if (saveState == RecordSaveState.Uploading) {
                val progress by BackupRepository.mediaProgress.collectAsStateWithLifecycle()
                progress?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .padding(vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (canGoBack) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                pagerState.animateScrollToPage(pagerState.currentPage - 1)
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = MaterialTheme.shapes.large,
                        enabled = !saving && !videoImport.busy
                    ) {
                        Text("上一步")
                    }
                }
                Button(
                    onClick = {
                        if (saving) return@Button
                        if (isLastPage) {
                            save()
                        } else {
                            scope.launch {
                                pagerState.animateScrollToPage(pagerState.currentPage + 1)
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                    shape = MaterialTheme.shapes.large,
                    enabled = !saving && !videoImport.busy
                ) {
                    if (saving) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = LocalContentColor.current
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(if (saveState == RecordSaveState.Uploading) "上传备份中…" else "保存中…")
                    } else {
                        Text(
                            if (isLastPage) {
                                if (flow == AddRecordFlow.EDIT) "保存修改" else "保存记录"
                            } else {
                                "下一步"
                            }
                        )
                    }
                }
            }
        }
    }
}

