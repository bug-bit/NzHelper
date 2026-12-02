package me.neko.nzhelper.core.util

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.MediaStore
import android.util.LruCache
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import me.neko.nzhelper.core.database.RecycleRepository
import me.neko.nzhelper.core.database.SessionRepository
import me.neko.nzhelper.core.model.SessionPhoto
import java.io.File
import java.util.UUID

object SessionPhotoManager {

    const val MAX_PHOTOS_PER_SESSION = 9
    private const val MAX_LONG_SIDE = 2560
    private const val JPEG_QUALITY = 85
    private const val DIR_NAME = "session_photos"
    private const val CAMERA_DIR_NAME = "camera_shots"

    private val _photoVersion = MutableStateFlow(0)
    val photoVersion: StateFlow<Int> = _photoVersion.asStateFlow()

    private val bitmapCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun notifyPhotosChanged() {
        _photoVersion.update { it + 1 }
    }

    fun photosDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { mkdirs() }

    fun photoFile(context: Context, photoId: String): File =
        File(photosDir(context), "$photoId.jpg")

    fun hasCameraApp(context: Context): Boolean {
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        return context.packageManager.resolveActivity(intent, 0) != null
    }

    fun createCameraCapture(context: Context): Pair<Uri, File> {
        val dir = File(context.cacheDir, CAMERA_DIR_NAME).apply { mkdirs() }
        val file = File(dir, "${UUID.randomUUID()}.jpg")
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        return uri to file
    }

    suspend fun importFromUri(context: Context, uri: Uri): SessionPhoto? =
        withContext(Dispatchers.IO) {
            try {
                val resolver = context.contentResolver
                val id = UUID.randomUUID().toString()
                val target = photoFile(context, id)
                val result = compressInto(context, resolver, uri, target) ?: return@withContext null
                notifyPhotosChanged()
                SessionPhoto(
                    id = id,
                    width = result.first,
                    height = result.second,
                    sizeBytes = target.length()
                )
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        }

    suspend fun importFromFile(context: Context, file: File): SessionPhoto? =
        withContext(Dispatchers.IO) {
            val photo = importFromUri(context, Uri.fromFile(file))
            file.delete()
            photo
        }

    private fun compressInto(
        context: Context,
        resolver: ContentResolver,
        uri: Uri,
        target: File
    ): Pair<Int, Int>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        val sample = calculateSampleSize(srcW, srcH, MAX_LONG_SIDE)
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: return null

        val orientation = resolver.openInputStream(uri)?.use {
            runCatching { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
                .getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL

        val rotated = applyOrientation(decoded, orientation)
        if (rotated !== decoded) decoded.recycle()

        val longSide = maxOf(rotated.width, rotated.height)
        val scaled = if (longSide > MAX_LONG_SIDE) {
            val ratio = MAX_LONG_SIDE.toFloat() / longSide
            Bitmap.createScaledBitmap(
                rotated,
                (rotated.width * ratio).toInt().coerceAtLeast(1),
                (rotated.height * ratio).toInt().coerceAtLeast(1),
                true
            ).also { if (it !== rotated) rotated.recycle() }
        } else rotated

        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.outputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        }
        val result = scaled.width to scaled.height
        scaled.recycle()
        if (tmp.length() <= 0L) {
            tmp.delete()
            return null
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return result
    }

    private fun calculateSampleSize(width: Int, height: Int, maxSide: Int): Int {
        var sample = 1
        var longSide = maxOf(width, height)
        while (longSide / 2 >= maxSide) {
            sample *= 2
            longSide /= 2
        }
        return sample
    }

    private fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }

            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }

    /**
     * 仅当照片不再被任何记录（含回收站）引用时才删除文件。
     */
    suspend fun deleteUnreferencedPhotos(context: Context, candidateIds: Collection<String>) {
        if (candidateIds.isEmpty()) return
        withContext(Dispatchers.IO) {
            val referenced = mutableSetOf<String>()
            runCatching {
                SessionRepository.loadSessions(context).forEach { session ->
                    session.photos.forEach { referenced += it.id }
                }
                RecycleRepository.loadRecycleBin(context).forEach { item ->
                    item.session.photos.forEach { referenced += it.id }
                }
            }
            var deleted = false
            candidateIds.forEach { id ->
                if (id !in referenced) {
                    if (photoFile(context, id).delete()) {
                        deleted = true
                        bitmapCache.snapshot().keys
                            .filter { it.startsWith("$id@") }
                            .forEach { bitmapCache.remove(it) }
                    }
                }
            }
            if (deleted) notifyPhotosChanged()
        }
    }

    fun loadBitmap(context: Context, photoId: String, maxSide: Int): Bitmap? {
        val cacheKey = "$photoId@$maxSide"
        bitmapCache.get(cacheKey)?.let { return it }
        val file = photoFile(context, photoId)
        if (!file.exists()) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, maxSide)
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)?.also {
                bitmapCache.put(cacheKey, it)
            }
        }.getOrNull()
    }
}
