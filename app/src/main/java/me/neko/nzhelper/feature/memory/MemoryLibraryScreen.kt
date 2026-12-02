package me.neko.nzhelper.feature.memory

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.neko.nzhelper.core.database.SessionRepository
import me.neko.nzhelper.core.model.Session
import me.neko.nzhelper.core.model.SessionPhoto
import me.neko.nzhelper.core.util.SessionPhotoManager
import me.neko.nzhelper.ui.component.photo.PhotoThumbnail
import me.neko.nzhelper.ui.component.photo.PhotoViewerDialog
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private data class MemoryCell(
    val session: Session,
    val photo: SessionPhoto,
    val indexInSession: Int
)

private data class MemoryDay(
    val date: LocalDate,
    val isToday: Boolean,
    val label: String,
    val photoCount: Int,
    val cells: List<MemoryCell>
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MemoryLibraryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scrollBehavior =
        TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())

    var isLoading by remember { mutableStateOf(true) }
    var days by remember { mutableStateOf<List<MemoryDay>>(emptyList()) }

    LaunchedEffect(Unit) {
        val today = LocalDate.now()
        val grouped = LinkedHashMap<LocalDate, MutableList<Session>>()
        SessionRepository.loadSessions(context)
            .filter { it.photos.isNotEmpty() }
            .sortedByDescending { it.timestamp }
            .forEach { session ->
                grouped.getOrPut(session.timestamp.toLocalDate()) { mutableListOf() } += session
            }
        days = grouped.map { (date, sessions) ->
            val cells = sessions.flatMap { session ->
                session.photos.mapIndexed { index, photo ->
                    MemoryCell(session, photo, index)
                }
            }
            MemoryDay(
                date = date,
                isToday = date == today,
                label = dayLabel(date, today),
                photoCount = cells.size,
                cells = cells
            )
        }
        isLoading = false
    }

    var previewSession by remember { mutableStateOf<Session?>(null) }
    var previewIndex by remember { mutableStateOf(0) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("记忆库") },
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
        when {
            isLoading -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }

            days.isEmpty() -> MemoryLibraryEmptyState(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            )

            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 4.dp,
                    bottom = 24.dp
                ),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                days.forEach { day ->
                    item(
                        key = "day-${day.date}",
                        span = { GridItemSpan(maxLineSpan) }
                    ) {
                        MemoryDayHeader(day)
                    }
                    items(day.cells, key = { it.photo.id }) { cell ->
                        PhotoThumbnail(
                            photoId = cell.photo.id,
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(1f),
                            cornerRadius = 4.dp,
                            onClick = {
                                if (SessionPhotoManager.photoFile(context, cell.photo.id).exists()) {
                                    previewSession = cell.session
                                    previewIndex = cell.indexInSession
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    previewSession?.let { session ->
        PhotoViewerDialog(
            photos = session.photos,
            initialIndex = previewIndex,
            onDismiss = { previewSession = null }
        )
    }
}

@Composable
private fun MemoryDayHeader(day: MemoryDay) {
    Text(
        text = "${day.label} · ${day.photoCount} 张",
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Normal,
        color = if (day.isToday) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        modifier = Modifier.padding(top = 14.dp, bottom = 6.dp)
    )
}

@Composable
private fun MemoryLibraryEmptyState(modifier: Modifier = Modifier) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                Icons.Outlined.PhotoLibrary,
                contentDescription = null,
                modifier = Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                "还没有记忆",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "记录结束时添加图片，就会出现在这里",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            )
        }
    }
}

private fun dayLabel(date: LocalDate, today: LocalDate): String {
    return when (ChronoUnit.DAYS.between(date, today).toInt()) {
        0 -> "今天"
        1 -> "昨天"
        2 -> "前天"
        else -> date.format(
            DateTimeFormatter.ofPattern("yyyy年M月d日 EEE", Locale.CHINA)
        )
    }
}
