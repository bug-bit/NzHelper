package me.neko.nzhelper.core.webdav

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.neko.nzhelper.core.database.AppDatabase
import me.neko.nzhelper.core.database.entity.WebDavConfigEntity
import java.security.MessageDigest
import java.util.Base64

object WebDavSettings {

    private const val DEFAULT_REMOTE_PATH = "/NzHelper"

    private val writes = Mutex()
    private val cache = MutableStateFlow(WebDavConfigEntity())
    internal val configuration = cache.asStateFlow()

    private fun dao(context: Context) = AppDatabase.get(context).webDavConfigDao()

    fun preload(context: Context) {
        runBlocking(Dispatchers.IO) {
            writes.withLock { cache.value = dao(context).get() ?: WebDavConfigEntity() }
        }
    }

    // Save credentials and the switch together. A concurrent upload updates only the time.
    private suspend fun update(context: Context, change: (WebDavConfigEntity) -> WebDavConfigEntity) {
        withContext(Dispatchers.IO + NonCancellable) {
            writes.withLock {
                val config = change(cache.value)
                dao(context).upsert(config)
                cache.value = config
            }
        }
    }

    fun getUrl(context: Context): String = cache.value.url

    fun getUsername(context: Context): String = cache.value.username

    fun getPassword(context: Context): String = cache.value.password

    fun getRemotePath(context: Context): String = remotePath(cache.value)

    internal fun remotePath(target: WebDavConfigEntity): String =
        target.remotePath.ifBlank { DEFAULT_REMOTE_PATH }

    // Keep the identity used by previously enqueued WorkManager jobs. Password changes
    // do not move remote files, so the password is intentionally not part of this hash.
    internal fun endpoint(context: Context): String = endpoint(cache.value)

    internal fun endpoint(target: WebDavConfigEntity): String {
        val destination = listOf(target.url, remotePath(target), target.username).joinToString("\n")
        return Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(destination.toByteArray())
        )
    }

    fun isAutoBackupEnabled(context: Context): Boolean = cache.value.autoBackup

    fun isConfigured(context: Context): Boolean =
        getUrl(context).isNotBlank() && getUsername(context).isNotBlank()

    fun getLastBackupTime(context: Context): Long = cache.value.lastBackupTime

    private fun WebDavConfigEntity.sameDestination(other: WebDavConfigEntity) =
        url == other.url && username == other.username &&
                WebDavSettings.remotePath(this) == WebDavSettings.remotePath(other)

    suspend fun setLastBackupTime(context: Context, target: WebDavConfigEntity, time: Long) {
        update(context) { if (it.sameDestination(target)) it.copy(lastBackupTime = time) else it }
    }

    suspend fun save(
        context: Context,
        url: String,
        username: String,
        password: String,
        remotePath: String,
        autoBackup: Boolean
    ) {
        val normalized = remotePath.trim().trimEnd('/').ifBlank { DEFAULT_REMOTE_PATH }
        update(context) { previous ->
            val next = previous.copy(
                url = url.trimEnd('/'),
                username = username,
                password = password,
                remotePath = normalized,
                autoBackup = autoBackup
            )
            if (previous.sameDestination(next)) next else next.copy(lastBackupTime = 0)
        }
    }

    suspend fun clear(context: Context) {
        update(context) { WebDavConfigEntity() }
    }
}
