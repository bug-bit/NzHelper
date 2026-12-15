package me.neko.nzhelper.core.video

import android.os.Process
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.LogRedirectionStrategy
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/** Wraps an already normalized SDR HEVC track and optional AAC track in QuickTime. */
object QuickTimeMuxer {
    // Do not initialize JNI at app startup. The min AAR ships arm64-v8a and x86_64 only.
    private val available by lazy {
        try {
            Process.is64Bit() && FFmpegKitConfig.getFFmpegVersion().isNotBlank()
        } catch (failure: Error) {
            // FFmpegKit wraps an UnsatisfiedLinkError in a plain Error on some devices.
            if (failure !is LinkageError && failure.cause !is LinkageError) throw failure
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    fun isSupported(): Boolean = available

    /** The caller owns the input and supplies a separate, disposable output file. */
    suspend fun remux(input: File, output: File) = withContext(Dispatchers.IO) {
        if (!isSupported()) throw IOException("此设备不支持 MOV 封装")
        require(input.canonicalFile != output.canonicalFile)
        ensureActive()

        val finished = CompletableDeferred<Boolean>()
        val session = FFmpegSession.create(
            arguments(input, output),
            { finished.complete(ReturnCode.isSuccess(it.returnCode)) },
            null, null, LogRedirectionStrategy.NEVER_PRINT_LOGS
        )
        FFmpegKitConfig.asyncFFmpegExecute(session)
        var success = false
        try {
            if (!finished.await()) throw IOException("MOV 视频封装失败")
            finishMovie(output)
            ensureActive()
            success = true
        } finally {
            if (!finished.isCompleted) {
                session.cancel()
                // Wait for libavformat to close the file before the caller cleans up or retries.
                withContext(NonCancellable) { finished.await() }
            }
            FFmpegKitConfig.clearSessions()
            if (!success) output.delete()
        }
    }

    private fun arguments(input: File, output: File) = arrayOf(
        "-hide_banner", "-nostdin", "-loglevel", "quiet", "-xerror",
        "-protocol_whitelist", "file", "-f", "mov", "-i", input.absolutePath,
        // Exclude cover art, location tracks, chapters, and source/device metadata.
        "-map", "0:V:0", "-map", "0:a:0?",
        "-map_metadata", "-1", "-map_metadata:s", "-1", "-map_chapters", "-1",
        "-c", "copy", "-tag:v", "hvc1",
        // Keep parameter sets in hvcC only. Drop prefix/suffix SEI carrying user data.
        "-bsf:v", "hevc_metadata=colour_primaries=1:transfer_characteristics=1:matrix_coefficients=1," +
            "filter_units=remove_types=32|33|34|39|40",
        "-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709",
        // An AAC packet may straddle the limit even after checking the source duration.
        "-t", "30", "-bsf:a", "setts=duration='min(DURATION,max(0,30/TB-PTS))'",
        "-movflags", "+faststart+write_colr", "-write_tmcd", "0",
        "-f", "mov", "-y", output.absolutePath
    )

    private fun finishMovie(file: File) {
        RandomAccessFile(file, "rw").use { movie ->
            fun atom(start: Long, end: Long, type: String): LongRange? {
                var pos = start
                while (pos <= end - 8) {
                    movie.seek(pos)
                    val size = movie.readInt()
                    val name = ByteArray(4).also(movie::readFully)
                    if (size < 8 || pos + size > end) throw IOException("无效的 MOV 结构")
                    if (String(name, Charsets.US_ASCII) == type) return pos + 8 until pos + size
                    pos += size
                }
                return null
            }
            val header = ByteArray(12).also(movie::readFully)
            if (String(header, 4, 8, Charsets.US_ASCII) != "ftypqt  ") {
                throw IOException("MOV 文件头无效")
            }
            // FFmpeg writes the mapped video track first. Skip the stsd full-box header
            // and the fixed fields of the hvc1 visual sample entry, respectively.
            var box = 0L until movie.length()
            for (type in listOf("moov", "trak", "mdia", "minf", "stbl", "stsd", "hvc1", "hvcC")) {
                val skip = when (type) {
                    "hvc1" -> 8
                    "hvcC" -> 78
                    else -> 0
                }
                box = atom(box.first + skip, box.last + 1, type) ?: throw IOException("MOV 缺少 H.265 视频轨道")
            }

            // filter_units scrubs the samples, but HEVC also allows user SEI arrays
            // inside the decoder configuration. Keep only VPS/SPS/PPS. A free box
            // occupies the removed bytes, so track/chunk offsets never change.
            val size = box.last - box.first + 1
            if (size !in 23..1_048_576) throw IOException("无效的 H.265 配置")
            movie.seek(box.first)
            val bytes = ByteArray(size.toInt()).also(movie::readFully)
            val data = ByteBuffer.wrap(bytes)
            data.position(22)
            var kept = 0
            var end = 23
            repeat(data.get().toInt() and 255) {
                val start = data.position()
                val type = data.get().toInt() and 63
                repeat(data.short.toInt() and 65535) {
                    val length = data.short.toInt() and 65535
                    data.position(data.position() + length)
                }
                if (type in 32..34) {
                    bytes.copyInto(bytes, end, start, data.position())
                    end += data.position() - start
                    kept++
                }
            }
            if (kept < 3) throw IOException("无效的 H.265 参数集")
            if (end == bytes.size) return
            if (bytes.size - end < 8) throw IOException("无效的 H.265 配置")
            bytes[22] = kept.toByte()
            movie.seek(box.first - 8)
            movie.writeInt(end + 8)
            movie.writeBytes("hvcC")
            movie.write(bytes, 0, end)
            movie.writeInt(bytes.size - end)
            movie.writeBytes("free")
            movie.write(ByteArray(bytes.size - end - 8))
        }
    }
}
