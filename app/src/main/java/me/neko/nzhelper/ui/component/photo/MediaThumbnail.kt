package me.neko.nzhelper.ui.component.photo

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.neko.nzhelper.core.model.SessionPhoto
import me.neko.nzhelper.core.model.SessionVideo
import me.neko.nzhelper.core.util.SessionVideoManager
import java.util.Locale

internal sealed interface SessionMedia {
    val key: String

    data class Photo(val photo: SessionPhoto) : SessionMedia {
        override val key = "photo-${photo.id}"
    }

    data class Video(val video: SessionVideo) : SessionMedia {
        override val key = "video-${video.id}"
    }
}

internal fun sessionMedia(photos: List<SessionPhoto>, videos: List<SessionVideo>): List<SessionMedia> =
    photos.map { SessionMedia.Photo(it) } + videos.map { SessionMedia.Video(it) }

internal fun mediaCountText(photos: Int, videos: Int) = listOfNotNull(
    "$photos 张照片".takeIf { photos > 0 },
    "$videos 个视频".takeIf { videos > 0 }
).joinToString("和")

internal fun videoTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
}

@Composable
internal fun MediaThumbnail(
    media: SessionMedia,
    modifier: Modifier,
    cornerRadius: Dp = 8.dp,
    compact: Boolean = false,
    onClick: () -> Unit
) {
    if (media is SessionMedia.Photo) {
        PhotoThumbnail(
            photoId = media.photo.id,
            modifier = modifier,
            maxDecodeSide = if (compact) 96 else 384,
            cornerRadius = cornerRadius,
            onClick = onClick
        )
        return
    }
    val video = (media as SessionMedia.Video).video
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(null, video.id) {
        value = withContext(Dispatchers.IO) {
            try {
                SessionVideoManager.thumbnail(context, video.id)?.let {
                    BitmapFactory.decodeFile(it.absolutePath)?.asImageBitmap()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadius))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        bitmap?.let {
            Image(it, null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } ?: Icon(Icons.Outlined.VideocamOff, "视频封面不可用")
        Row(
            modifier = Modifier
                .align(if (compact) Alignment.Center else Alignment.BottomEnd)
                .padding(3.dp)
                .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
                .padding(horizontal = 3.dp, vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Outlined.PlayArrow, "视频", Modifier.size(16.dp), tint = Color.White)
            if (!compact) {
                Text(
                    videoTime(video.durationMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White
                )
            }
        }
    }
}
