package me.neko.nzhelper.core.database

import android.content.Context
import androidx.room.withTransaction
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.neko.nzhelper.NzApplication
import me.neko.nzhelper.core.datastore.RecycleBinSettings
import me.neko.nzhelper.core.datastore.TagSettings
import me.neko.nzhelper.core.model.RecycleBinItem
import me.neko.nzhelper.core.model.Session
import me.neko.nzhelper.core.util.SessionPhotoManager
import me.neko.nzhelper.core.util.SessionVideoManager

object RecycleRepository {

    private val gson = NzApplication.gson
    private val recycleBinTypeToken = object : TypeToken<List<RecycleBinItem>>() {}.type
    private val sessionsTypeToken = object : TypeToken<List<Session>>() {}.type

    private fun dao(context: Context) = AppDatabase.get(context).recycleBinDao()

    internal fun parseRecycleBinJson(json: String): List<RecycleBinItem> {
        return try {
            gson.fromJson<List<RecycleBinItem>>(json, recycleBinTypeToken) ?: emptyList()
        } catch (_: Exception) {
            try {
                val oldSessions =
                    gson.fromJson<List<Session>>(json, sessionsTypeToken) ?: emptyList()
                oldSessions.map {
                    RecycleBinItem(
                        session = it,
                        deletedTimestamp = System.currentTimeMillis()
                    )
                }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    internal suspend fun saveRecycleBin(context: Context, items: List<RecycleBinItem>) =
        withContext(Dispatchers.IO) {
            val db = AppDatabase.get(context)
            db.withTransaction {
                db.recycleBinDao().deleteAll()
                db.recycleBinDao().upsertAll(items.map { Mappers.itemToEntity(it, gson) })
            }
        }

    suspend fun loadRecycleBin(context: Context): List<RecycleBinItem> =
        withContext(Dispatchers.IO) {
            dao(context).getAll().map { e ->
                val item = Mappers.entityToItem(e, gson)
                item.copy(session = TagSettings.migrateLegacySession(context, item.session))
            }
        }

    suspend fun moveAllToRecycleBin(context: Context) = moveToRecycleBin(context, null)

    suspend fun moveSessionsToRecycleBin(context: Context, sessionsToMove: List<Session>) =
        moveToRecycleBin(context, sessionsToMove.mapTo(mutableSetOf(), Mappers::sessionKey))

    private suspend fun moveToRecycleBin(context: Context, keys: Set<String>?) = withContext(Dispatchers.IO) {
        val db = AppDatabase.get(context)
        val changed = db.withTransaction {
            val sessions = db.sessionDao().getAll().filter { keys == null || it.timestampIso in keys }
            if (sessions.isEmpty()) return@withTransaction false
            val now = System.currentTimeMillis()
            val items = sessions.map {
                RecycleBinItem(Mappers.entityToSession(it, gson), now)
            }
            db.recycleBinDao().upsertAll(items.map { Mappers.itemToEntity(it, gson) })
            sessions.map { it.timestampIso }.chunked(900).forEach { db.sessionDao().deleteByKeys(it) }
            true
        }
        if (changed) notifyChanged(context)
    }

    suspend fun restoreFromRecycleBin(context: Context, itemsToRestore: List<RecycleBinItem>) =
        withContext(Dispatchers.IO) {
            if (itemsToRestore.isEmpty()) return@withContext 0
            val keys = itemsToRestore.mapTo(mutableSetOf()) {
                Mappers.sessionKey(it.session) to it.deletedTimestamp
            }
            val db = AppDatabase.get(context)
            val changed = db.withTransaction {
                val active = db.sessionDao().getAll().mapTo(mutableSetOf()) { it.timestampIso }
                // Preserve both records if a new entry already uses the same timestamp.
                val selected = db.recycleBinDao().getAll().filter {
                    (it.sessionTimestampIso to it.deletedTimestamp) in keys && active.add(it.sessionTimestampIso)
                }
                if (selected.isEmpty()) return@withTransaction 0
                val restored = selected.map {
                    val session = TagSettings.migrateLegacySession(context, Mappers.entityToItem(it, gson).session)
                    Mappers.sessionToEntity(session, gson)
                }
                db.sessionDao().upsertAll(restored)
                selected.map { it.id }.chunked(900).forEach { db.recycleBinDao().deleteByIds(it) }
                selected.size
            }
            if (changed > 0) notifyChanged(context)
            changed
        }

    private suspend fun notifyChanged(context: Context) {
        SessionRepository.notifyDataChanged()
        BackupRepository.autoBackupIfNeeded(context)
    }

    suspend fun deleteFromRecycleBin(context: Context, itemsToDelete: List<RecycleBinItem>) =
        withContext(Dispatchers.IO) {
            if (itemsToDelete.isEmpty()) return@withContext
            val db = AppDatabase.get(context)
            val selection = itemsToDelete.mapTo(mutableSetOf()) {
                Mappers.sessionKey(it.session) to it.deletedTimestamp
            }
            val removed = db.withTransaction {
                val rows = db.recycleBinDao().getAll().filter {
                    (it.sessionTimestampIso to it.deletedTimestamp) in selection
                }
                rows.map { it.id }.chunked(900).forEach { db.recycleBinDao().deleteByIds(it) }
                rows.map { Mappers.entityToItem(it, gson) }
            }
            discardUnusedMedia(context, removed)
        }

    suspend fun clearRecycleBin(context: Context) = withContext(Dispatchers.IO) {
        val items = AppDatabase.get(context).withTransaction {
            dao(context).getAll().map { Mappers.entityToItem(it, gson) }.also { dao(context).deleteAll() }
        }
        discardUnusedMedia(context, items)
    }

    suspend fun cleanExpiredRecycleBinItems(context: Context) = withContext(Dispatchers.IO) {
        if (!RecycleBinSettings.isAutoCleanEnabled(context)) return@withContext
        val retentionMillis = RecycleBinSettings.RETENTION_DAYS * 24 * 60 * 60 * 1000L
        val cutoff = System.currentTimeMillis() - retentionMillis
        val expired = dao(context).getAll()
            .map { Mappers.entityToItem(it, gson) }
            .filter { it.deletedTimestamp < cutoff }
        if (expired.isEmpty()) return@withContext
        deleteFromRecycleBin(context, expired)
    }

    private suspend fun discardUnusedMedia(context: Context, items: List<RecycleBinItem>) {
        SessionPhotoManager.deleteUnreferencedPhotos(
            context, items.flatMap { item -> item.session.photos.map { it.id } }
        )
        SessionVideoManager.deleteUnreferencedVideos(
            context, items.flatMap { item -> item.session.videos.map { it.id } }
        )
    }
}
