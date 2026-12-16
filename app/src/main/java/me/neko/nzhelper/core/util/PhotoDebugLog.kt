package me.neko.nzhelper.core.util

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object PhotoDebugLog {

    private const val FILE_NAME = "photo_debug.log"
    private const val MAX_SIZE = 512 * 1024L

    fun log(context: Context, message: String) {
        runCatching {
            val file = File(context.filesDir, FILE_NAME)
            if (file.length() > MAX_SIZE) file.delete()
            val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            file.appendText("$time $message\n")
        }
    }

    fun logThrowable(context: Context, message: String, throwable: Throwable) {
        log(context, "$message: ${throwable.javaClass.simpleName}: ${throwable.message}")
    }
}
