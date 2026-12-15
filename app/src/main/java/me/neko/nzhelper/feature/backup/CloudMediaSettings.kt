package me.neko.nzhelper.feature.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import me.neko.nzhelper.core.worker.WebDavBackupWorker
import me.neko.nzhelper.core.worker.WebDavMediaWorker
import me.neko.nzhelper.ui.component.setting.SettingsCard
import me.neko.nzhelper.ui.component.setting.SettingsItem
import me.neko.nzhelper.ui.component.setting.SettingsItemSurface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun CloudMediaSettings(endpoint: String) = key(endpoint) {
    val context = LocalContext.current
    val manager = remember(context) { WorkManager.getInstance(context) }
    var confirming by remember { mutableStateOf(false) }

    @Composable
    fun observe(check: Boolean): List<WorkInfo> {
        val work by remember(manager, check) {
            manager.getWorkInfosByTagFlow(WebDavMediaWorker.tag(endpoint, check))
        }.collectAsStateWithLifecycle(emptyList())
        return work
    }

    val check = WebDavBackupWorker.latest(observe(check = true))
    val maintenance = observe(check = false)
    val cleanup = maintenance.firstOrNull { !it.state.isFinished } ?: WebDavBackupWorker.latest(maintenance)
    val checking = check != null && !check.state.isFinished
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()

    @Composable
    fun report(checkingMedia: Boolean, work: WorkInfo?): String? {
        val report = remember(work?.id, work?.state, locale) {
            WebDavMediaWorker.lastReport(context, endpoint, checkingMedia)?.let {
                val date = SimpleDateFormat("yyyy-MM-dd HH:mm", locale).format(Date(it.timestamp))
                val title = if (checkingMedia) "上次媒体检查" else "上次后台清理"
                "$title  $date\n${it.message}"
            }
        }
        return mediaTaskStatus(
            checkingMedia, work?.state, report,
            work?.progress?.getString(WebDavMediaWorker.MESSAGE),
            work?.outputData?.getString(WebDavMediaWorker.MESSAGE)
        )
    }

    val checkReport = report(true, check)
    val cleanupReport = report(false, cleanup)
    SettingsCard(title = "云端媒体") {
        item {
            if (check != null && checking) {
                SettingsItemSurface {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("检查并修复云端媒体", style = MaterialTheme.typography.titleMedium)
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(checkReport.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                        TextButton(
                            modifier = Modifier.align(Alignment.End),
                            onClick = { manager.cancelWorkById(check.id) }
                        ) { Text("取消检查") }
                    }
                }
            } else {
                SettingsItem(
                    icon = Icons.Outlined.PhotoLibrary,
                    title = "检查并修复云端媒体",
                    subtitle = checkReport ?: "检查保留备份中的图片和视频，尝试从本机补传缺失或损坏的文件",
                    onClick = { confirming = true }
                )
            }
        }
        if (cleanupReport != null) {
            item {
                SettingsItemSurface {
                    Text(
                        cleanupReport,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
    if (confirming && !checking) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("检查并修复云端媒体") },
            text = {
                Text(
                    "日常增量备份会跳过本机已确认的媒体，无法发现云端文件被修改或删除。\n\n" +
                        "本次会下载并验证云端保留备份中的图片和视频，可能消耗大量流量，建议连接 Wi-Fi。\n\n" +
                        "若文件缺失或损坏，将尝试用本机原件补传并重新验证。内容冲突时会保留两端文件。取消后会保留已完成的修复。",
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirming = false
                    WebDavMediaWorker.check(context, endpoint)
                }) { Text("开始检查") }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text("取消") }
            }
        )
    }
}

internal fun mediaTaskStatus(
    checkingMedia: Boolean,
    state: WorkInfo.State?,
    lastReport: String?,
    progress: String? = null,
    failure: String? = null
): String? {
    val action = if (checkingMedia) "检查" else "清理"
    val status = when (state) {
        WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> "${action}已排队"
        WorkInfo.State.RUNNING -> progress ?: "正在${action}云端备份"
        WorkInfo.State.CANCELLED -> "本次${action}已取消"
        WorkInfo.State.FAILED -> failure ?: "本次${action}未完成"
        else -> null
    }
    return listOfNotNull(status, lastReport).joinToString("\n").ifEmpty { null }
}
