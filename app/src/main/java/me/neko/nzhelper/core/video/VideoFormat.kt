package me.neko.nzhelper.core.video

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.File
import kotlin.math.roundToInt

internal data class VideoSize(val width: Int, val height: Int) {
    fun fit(): VideoSize {
        val scale = minOf(1.0, 1920.0 / maxOf(width, height), 1080.0 / minOf(width, height))
        fun even(side: Int) = ((side * scale / 2).roundToInt() * 2).coerceAtLeast(2)
        return VideoSize(even(width), even(height))
    }
}

internal data class VideoFormat(
    val size: VideoSize,
    val durationMs: Long,
    val videoDurationMs: Long,
    val fps: Float,
    val hasAudio: Boolean,
    val hdr: Boolean,
    val compatible: Boolean,
    val withinTargetBitrate: Boolean
) {
    fun fitsDuration(limitMs: Long, camera: Boolean): Boolean =
        durationMs <= limitMs ||
            // Some system cameras append one audio packet after auto-stop.
            (camera && hasAudio && videoDurationMs in 1..limitMs && durationMs <= limitMs + 100)

    fun requireCodecs(transcode: Boolean, bitrate: Int) {
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val (width, height) = size.fit()
        fun supports(encoder: Boolean, mime: String) = codecs.any { codec ->
            if (codec.isEncoder != encoder || mime !in codec.supportedTypes) return@any false
            runCatching {
                val caps = codec.getCapabilitiesForType(mime)
                if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                    caps.audioCapabilities?.bitrateRange?.contains(96_000) == true
                } else {
                    val video = caps.videoCapabilities ?: return@any false
                    val rate = if (fps > 0) minOf(fps.toDouble(), 30.0) else 30.0
                    val long = maxOf(width, height)
                    val short = minOf(width, height)
                    (!encoder || video.bitrateRange.contains(bitrate)) &&
                        (video.areSizeAndRateSupported(long, short, rate) ||
                            video.areSizeAndRateSupported(short, long, rate))
                }
            }.getOrDefault(false)
        }
        check(supports(false, MediaFormat.MIMETYPE_VIDEO_HEVC)) { "设备不支持播放此分辨率的 H.265 视频" }
        if (!transcode) return
        check(supports(true, MediaFormat.MIMETYPE_VIDEO_HEVC)) { "设备不支持所需的 H.265 编码，请导入符合规格的 H.265 视频" }
        check(!hasAudio || supports(true, MediaFormat.MIMETYPE_AUDIO_AAC)) { "设备不支持 AAC 音频编码" }
    }

    companion object {
        fun read(file: File): VideoFormat {
            val extractor = MediaExtractor()
            val metadata = MediaMetadataRetriever()
            try {
                extractor.setDataSource(file.path)
                metadata.setDataSource(file.path)
                val tracks = (0 until extractor.trackCount).map(extractor::getTrackFormat)
                val video = tracks.first { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                val audio = tracks.firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                fun meta(key: Int) = metadata.extractMetadata(key)
                val width = video.getInteger(MediaFormat.KEY_WIDTH)
                val height = video.getInteger(MediaFormat.KEY_HEIGHT)
                val rotation = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                val size = if (rotation % 180 == 0) VideoSize(width, height) else VideoSize(height, width)
                fun MediaFormat.durationMs() = if (containsKey(MediaFormat.KEY_DURATION)) {
                    (getLong(MediaFormat.KEY_DURATION) + 999) / 1000
                } else 0L
                val duration = maxOf(
                    meta(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0,
                    tracks.maxOf { it.durationMs() }
                )
                require(width > 0 && height > 0 && duration > 0)
                val frames = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()
                val videoDuration = video.durationMs()
                val declaredFps = video.number(MediaFormat.KEY_FRAME_RATE) ?: 0
                val measuredFps = if (frames != null && videoDuration > 0) {
                    frames * 1000f / videoDuration
                } else 0f
                val fps = maxOf(declaredFps.toFloat(), measuredFps)
                val transfer = video.number(MediaFormat.KEY_COLOR_TRANSFER)
                val hdr = transfer == MediaFormat.COLOR_TRANSFER_HLG || transfer == MediaFormat.COLOR_TRANSFER_ST2084
                val color = video.number(MediaFormat.KEY_COLOR_STANDARD)
                val hevc = video.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_HEVC
                val aac = audio == null || (audio.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC &&
                    audio.aacProfile() == MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                val quickTimeInput = file.inputStream().use { input ->
                    val bytes = ByteArray(8)
                    input.read(bytes) == bytes.size && String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp"
                }
                val compatible = quickTimeInput && hevc && video.isMainProfile() && aac && !hdr &&
                    (color == null || color == MediaFormat.COLOR_STANDARD_BT709) &&
                    size.fit() == size && fps > 0 && fps <= 30.01f
                val totalBitrate = meta(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
                    ?: file.length() * 8000 / duration
                val audioRate = audio?.number(MediaFormat.KEY_BIT_RATE) ?: 0
                val videoRate = video.number(MediaFormat.KEY_BIT_RATE)?.toLong() ?: (totalBitrate - audioRate)
                return VideoFormat(
                    size, duration, videoDuration, fps, audio != null, hdr, compatible,
                    videoRate <= 4_000_000 && audioRate <= 96_000
                )
            } finally {
                extractor.release()
                metadata.release()
            }
        }

        private fun MediaFormat.number(key: String): Int? {
            if (!containsKey(key)) return null
            return try { getInteger(key) } catch (_: ClassCastException) { getFloat(key).roundToInt() }
        }

        private fun MediaFormat.aacProfile(): Int? {
            val config = getByteBuffer("csd-0")
            return number(MediaFormat.KEY_AAC_PROFILE) ?: number(MediaFormat.KEY_PROFILE)
                ?: config?.takeIf { it.remaining() > 0 }?.let { (it.get(it.position()).toInt() and 255) shr 3 }
        }

        // Older extractors expose Annex B parameter sets but omit KEY_PROFILE.
        private fun MediaFormat.isMainProfile(): Boolean {
            number(MediaFormat.KEY_PROFILE)?.let { return it == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain }
            val bytes = getByteBuffer("csd-0") ?: return false
            for (i in bytes.position() + 3 until bytes.limit() - 3) {
                if (bytes.get(i - 3).toInt() == 0 && bytes.get(i - 2).toInt() == 0 &&
                    bytes.get(i - 1).toInt() == 1 && (bytes.get(i).toInt() and 0x7e) == 66) {
                    return (bytes.get(i + 3).toInt() and 31) == 1
                }
            }
            return false
        }
    }
}
