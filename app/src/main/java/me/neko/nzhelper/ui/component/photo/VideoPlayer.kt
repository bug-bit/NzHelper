package me.neko.nzhelper.ui.component.photo

import android.net.Uri
import android.view.TextureView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.rememberSliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.delay
import me.neko.nzhelper.core.model.SessionVideo
import me.neko.nzhelper.core.util.SessionVideoManager
import me.neko.nzhelper.core.video.VideoPlayback

/** 仅为当前页创建播放器，初始暂停、静音。 */
@Composable
internal fun VideoPlayer(video: SessionVideo) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var player by remember(video.id) { mutableStateOf<ExoPlayer?>(null) }
    var failed by remember(video.id) { mutableStateOf(false) }
    var playing by remember(video.id) { mutableStateOf(false) }
    var muted by remember(video.id) { mutableStateOf(true) }
    var position by remember(video.id) { mutableLongStateOf(0L) }
    var seeking by remember(video.id) { mutableStateOf(false) }
    val slider = rememberSliderState(trackRange = 0f..video.durationMs.coerceAtLeast(1L).toFloat())
    LaunchedEffect(position, seeking) {
        if (!seeking) slider.value = position.toFloat()
    }
    var aspect by remember(video.id) {
        mutableStateOf(video.width.coerceAtLeast(1).toFloat() / video.height.coerceAtLeast(1))
    }

    DisposableEffect(video.id, lifecycle) {
        val file = runCatching { SessionVideoManager.videoFile(context, video.id) }.getOrNull()
        val instance = if (file?.isFile == true) {
            runCatching { VideoPlayback.createPlayer(context) }.getOrNull()
        } else null
        player = instance
        failed = instance == null
        instance?.apply {
            volume = 0f
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    failed = true
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    playing = isPlaying
                    position = currentPosition
                }
            })
            setMediaItem(MediaItem.fromUri(Uri.fromFile(requireNotNull(file))))
            prepare()
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                instance?.pause()
                instance?.volume = 0f
                muted = true
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            instance?.release()
        }
    }

    val active = player
    if (failed || active == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (failed) Text("视频缺失或当前设备无法播放", color = Color.White)
        }
        return
    }
    LaunchedEffect(active, playing) {
        while (playing) {
            position = active.currentPosition
            delay(200)
        }
    }
    Box(Modifier.fillMaxSize().padding(top = 78.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxSize().padding(bottom = 80.dp), contentAlignment = Alignment.Center) {
            AndroidView(
                factory = { TextureView(it).also(active::setVideoTextureView) },
                modifier = Modifier.aspectRatio(aspect)
            )
        }
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
            modifier = Modifier.align(Alignment.BottomCenter)
                .padding(12.dp).widthIn(max = 540.dp).fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = {
                    if (playing) active.pause() else {
                        if (active.playbackState == Player.STATE_ENDED) active.seekTo(0)
                        active.play()
                    }
                }) {
                    Icon(
                        if (playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                        contentDescription = if (playing) "暂停播放" else "播放视频"
                    )
                }
                Text(videoTime(slider.value.toLong()), style = MaterialTheme.typography.labelSmall)
                Slider(
                    state = slider,
                    onValueChange = {
                        seeking = true
                        slider.value = it
                    },
                    onValueChangeFinished = {
                        position = slider.value.toLong()
                        active.seekTo(position)
                        seeking = false
                    },
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                )
                Text(videoTime(video.durationMs), style = MaterialTheme.typography.labelSmall)
                IconButton(
                    enabled = video.hasAudio,
                    onClick = {
                        muted = !muted
                        active.volume = if (muted) 0f else 1f
                    }
                ) {
                    Icon(
                        if (muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                        contentDescription = when {
                            !video.hasAudio -> "无音轨"
                            muted -> "开启声音"
                            else -> "静音"
                        }
                    )
                }
            }
        }
    }
}
