package me.neko.nzhelper.core.video

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

@OptIn(UnstableApi::class)
object VideoPlayback {
    // Goldfish AVC/HEVC can fail after initialization, beyond the decoder fallback point.
    internal val decoderSelector = MediaCodecSelector { mime, secure, tunneling ->
        MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
            .sortedBy { it.name == "c2.goldfish.hevc.decoder" || it.name == "c2.goldfish.h264.decoder" }
    }

    fun createPlayer(context: Context): ExoPlayer {
        val renderers = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(decoderSelector)
        return ExoPlayer.Builder(context, renderers).build()
    }
}
