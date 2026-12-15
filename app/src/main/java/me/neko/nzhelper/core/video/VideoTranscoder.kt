package me.neko.nzhelper.core.video

import android.content.Context
import android.media.MediaCodecInfo
import android.media.metrics.LogSessionId
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.ColorInfo
import androidx.media3.common.Effect
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.AudioEncoderSettings
import androidx.media3.transformer.Codec
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.ExoPlayerAssetLoader
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(UnstableApi::class)
internal object VideoTranscoder {
    suspend fun convert(
        context: Context,
        input: File,
        output: File,
        source: VideoFormat,
        bitrate: Int,
        onProgress: (Int?) -> Unit
    ) = withContext(Dispatchers.Main.immediate) {
        val effects = buildList<Effect> {
            val target = source.size.fit()
            if (source.size != target) {
                add(Presentation.createForWidthAndHeight(
                    target.width, target.height, Presentation.LAYOUT_SCALE_TO_FIT
                ))
            }
            if (source.fps > 30 || source.fps <= 0) {
                add(FrameDropEffect.createDefaultFrameDropEffect(30f))
            }
        }
        val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input)))
            .setEffects(Effects(emptyList(), effects))
            .build()
        val sequence = if (source.hasAudio) EditedMediaItemSequence.withAudioAndVideoFrom(listOf(item))
            else EditedMediaItemSequence.withVideoFrom(listOf(item))
        val composition = Composition.Builder(sequence)
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
        val completed = CompletableDeferred<Unit>()
        val decoder = DefaultDecoderFactory.Builder(context)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(VideoPlayback.decoderSelector)
            .build()
        val transformer = Transformer.Builder(context)
            .setAssetLoaderFactory(ExoPlayerAssetLoader.Factory(context, decoder, Clock.DEFAULT))
            .setVideoMimeType(MimeTypes.VIDEO_H265)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoderFactory(context, bitrate))
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    completed.complete(Unit)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    val message = if (source.hdr) "设备无法将这个 HDR 视频转换为 SDR"
                        else "视频转码失败，请检查设备是否支持源视频解码及 H.265 编码"
                    completed.completeExceptionally(IllegalStateException(message, exportException))
                }
            }).build()
        val progress = ProgressHolder()
        try {
            transformer.start(composition, output.path)
            while (!completed.isCompleted) {
                val state = transformer.getProgress(progress)
                onProgress(if (state == Transformer.PROGRESS_STATE_AVAILABLE) progress.progress.coerceIn(0, 99) else null)
                delay(200)
            }
            completed.await()
        } finally {
            if (!completed.isCompleted) transformer.cancel()
        }
    }

    private fun encoderFactory(context: Context, bitrate: Int): Codec.EncoderFactory {
        val factory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
            .setRequestedAudioEncoderSettings(
                AudioEncoderSettings.Builder().setProfile(MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    .setBitrate(96_000).build()
            )
            .setEnableFormatFallback(false)
            .build()
        return object : Codec.EncoderFactory by factory {
            // Media3 may pass the original 60/120 fps even when a frame drop effect is active.
            override fun createForVideoEncoding(format: Format, logSessionId: LogSessionId?): Codec {
                check(format.sampleMimeType == MimeTypes.VIDEO_H265) { "设备不支持 H.265 编码" }
                val limited = format.buildUpon()
                    .setFrameRate(if (format.frameRate > 0) minOf(30f, format.frameRate) else 30f)
                    .setColorInfo(ColorInfo.SDR_BT709_LIMITED)
                    .build()
                return factory.createForVideoEncoding(limited, logSessionId)
            }
        }
    }
}
