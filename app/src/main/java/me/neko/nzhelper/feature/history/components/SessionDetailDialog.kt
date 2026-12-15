package me.neko.nzhelper.feature.history.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import me.neko.nzhelper.core.datastore.TagSettings
import me.neko.nzhelper.core.datastore.resolveTag
import me.neko.nzhelper.core.datastore.resolveTags
import me.neko.nzhelper.core.model.Contraception
import me.neko.nzhelper.core.model.PartnerGender
import me.neko.nzhelper.core.model.Session
import me.neko.nzhelper.core.model.SessionMode
import me.neko.nzhelper.core.model.allTagIds
import me.neko.nzhelper.core.model.sessionMode
import me.neko.nzhelper.core.util.formatTime
import me.neko.nzhelper.ui.component.photo.MediaStrip
import me.neko.nzhelper.ui.component.photo.MediaViewerDialog
import me.neko.nzhelper.ui.component.tag.TagChip
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SessionDetailDialog(
    session: Session,
    onDismiss: () -> Unit,
    onEditClick: () -> Unit
) {
    val context = LocalContext.current
    var viewerIndex by remember { mutableStateOf<Int?>(null) }
    val categoryName = remember(session.categoryId) {
        TagSettings.getCategory(context, session.categoryId)?.name ?: ""
    }
    val resolvedTags = remember(
        session.tagIds, session.locations, session.moods, session.positions, session.toys,
        session.ejaculation, session.tagSnapshots
    ) {
        session.resolveTags(context, session.allTagIds())
    }
    val partnerNames = remember(session.partners, session.tagSnapshots) {
        session.resolveTags(context, session.partners).joinToString("、") { it.name }
    }
    val ejaculationName = remember(session.ejaculation, session.tagSnapshots) {
        session.ejaculation.takeIf { it.isNotBlank() }
            ?.let { session.resolveTag(context, it)?.name }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth(1f)
                .wrapContentHeight()
        ) {
            Column(
                modifier = Modifier
                    .padding(24.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    text = "记录详情",
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.large)
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.3f))
                        .padding(vertical = 8.dp)
                ) {
                    DetailRow(
                        "时间",
                        session.timestamp.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                    )
                    DetailRow("时长", formatTime(session.duration))
                    DetailRow("模式", session.sessionMode().label)
                    DetailRow("分类", categoryName.ifEmpty { "未分类" })
                    DetailRow("评分", "%.1f".format(session.rating))
                    if (session.sessionMode() == SessionMode.PAIR) {
                        DetailRow("我的高潮", "${session.climaxCount} 次")
                        DetailRow("对方高潮", "${session.partnerClimaxCount} 次")
                        if (partnerNames.isNotEmpty()) {
                            DetailRow("伴侣", partnerNames)
                        }
                        if (session.initiator.isNotBlank()) {
                            DetailRow("发起者", session.initiator)
                        }
                        PartnerGender.fromKey(session.partnerGender)?.let {
                            DetailRow("对方性别", it.label)
                        }
                        if (session.partnerName.isNotBlank()) {
                            DetailRow("对方昵称", session.partnerName)
                        }
                        DetailRow("避孕措施", Contraception.fromKey(session.contraception).label)
                        ejaculationName?.let {
                            DetailRow("射精方式", it)
                        }
                    } else {
                        DetailRow("高潮", "${session.climaxCount} 次")
                    }
                }

                if (resolvedTags.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.large)
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.3f))
                            .padding(16.dp)
                    ) {
                        Text(
                            "标签",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            resolvedTags.forEach { tag ->
                                TagChip(
                                    name = tag.name,
                                    color = tag.color,
                                    icon = tag.icon
                                )
                            }
                        }
                    }
                }

                if (session.photos.isNotEmpty() || session.videos.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.large)
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.3f))
                            .padding(16.dp)
                    ) {
                        Text(
                            "记忆",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        MediaStrip(
                            photos = session.photos,
                            videos = session.videos,
                            onMediaClick = { viewerIndex = it },
                            thumbnailSize = 72.dp
                        )
                    }
                }

                if (session.remark.isNotBlank()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.large)
                            .background(MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.3f))
                            .padding(16.dp)
                    ) {
                        Text(
                            "备注",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            session.remark,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                        shape = MaterialTheme.shapes.large
                    ) { Text("关闭") }

                    Button(
                        onClick = onEditClick,
                        modifier = Modifier.weight(1f),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Icon(
                            Icons.Default.Edit,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("编辑")
                    }
                }
            }
        }
    }

    viewerIndex?.let { index ->
        MediaViewerDialog(
            photos = session.photos,
            videos = session.videos,
            initialIndex = index,
            onDismiss = { viewerIndex = null }
        )
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
