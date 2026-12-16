package me.neko.nzhelper.core.model

import androidx.compose.runtime.Immutable
import com.google.gson.annotations.SerializedName
import java.time.LocalDateTime

@Immutable
data class SessionPhoto(
    @SerializedName("id") val id: String,
    @SerializedName("width") val width: Int = 0,
    @SerializedName("height") val height: Int = 0,
    @SerializedName("size") val sizeBytes: Long = 0
)

@Immutable
data class SessionVideo(
    @SerializedName("id") val id: String,
    @SerializedName("width") val width: Int,
    @SerializedName("height") val height: Int,
    @SerializedName("durationMs") val durationMs: Long,
    @SerializedName("sizeBytes") val sizeBytes: Long,
    @SerializedName("hasAudio") val hasAudio: Boolean,
    @SerializedName("codec") val codec: String = "hevc",
    @SerializedName("container") val container: String = "mov"
)

@Immutable
data class Session(
    @SerializedName("timestamp") val timestamp: LocalDateTime,
    @SerializedName("duration") val duration: Int,
    @SerializedName("remark") val remark: String,
    @SerializedName("rating") val rating: Float,
    @SerializedName("climax") val climax: Boolean,
    @SerializedName("categoryId") val categoryId: String = DEFAULT_CATEGORY_ID,
    @SerializedName("tagIds") val tagIds: List<String> = emptyList(),

    @SerializedName("tagSnapshots") val tagSnapshots: List<TagDef> = emptyList(),

    // ── 记录模式（男性单人 / 女性单人 / 双人）──
    @SerializedName("mode") val mode: String = SessionMode.SOLO_MALE.key,
    @SerializedName("climaxCount") val climaxCount: Int = 0,
    @SerializedName("partnerClimaxCount") val partnerClimaxCount: Int = 0,
    @SerializedName("partnerGender") val partnerGender: String = "",
    @SerializedName("partnerName") val partnerName: String = "",
    @SerializedName("contraception") val contraception: String = "",

    // ── 双人记录扩展 ──
    @SerializedName("partners") val partners: List<String> = emptyList(),
    @SerializedName("initiator") val initiator: String = "",
    @SerializedName("moods") val moods: List<String> = emptyList(),
    @SerializedName("positions") val positions: List<String> = emptyList(),
    @SerializedName("toys") val toys: List<String> = emptyList(),
    @SerializedName("ejaculation") val ejaculation: String = "",
    @SerializedName("locations") val locations: List<String> = emptyList(),

    @SerializedName("photos") val photos: List<SessionPhoto> = emptyList(),
    @SerializedName("videos") val videos: List<SessionVideo> = emptyList(),

    // ── legacy（仅兼容旧数据 / 迁移用）──
    @SerializedName("location") val location: String = "",
    @SerializedName("watchedMovie") val watchedMovie: Boolean = false,
    @SerializedName("mood") val mood: String = "",
    @SerializedName("props") val props: String = ""
) {
    // Gson uses this constructor for pre-media backups and recycle bin entries.
    private constructor() : this(LocalDateTime.MIN, 0, "", 0f, false)

    companion object {
        const val DEFAULT_CATEGORY_ID: String = "cat_self"
    }

    fun normalized(): Session =
        if (climaxCount > 0 || !climax) this else copy(climaxCount = 1)
}

fun Session.sessionMode(): SessionMode = SessionMode.fromKey(mode)

fun Session.allTagIds(): List<String> =
    (tagIds + locations + moods + positions + toys +
            listOfNotNull(ejaculation.takeIf { it.isNotBlank() })).distinct()

fun SessionFormState.toSession(
    timestamp: LocalDateTime,
    duration: Int,
    categoryId: String,
    tagIds: List<String>
): Session {
    val isPair = SessionMode.fromKey(mode).isPair
    return Session(
        timestamp = timestamp,
        duration = duration,
        remark = remark,
        rating = rating,
        photos = photos,
        videos = videos,
        climax = false,
        categoryId = categoryId,
        tagIds = tagIds,
        mode = mode,
        climaxCount = climaxCount,
        partnerClimaxCount = if (isPair) partnerClimaxCount else 0,
        partnerGender = if (isPair) partnerGender else "",
        partnerName = if (isPair) partnerName else "",
        contraception = if (isPair) contraception else "",
        partners = if (isPair) partners.toList() else emptyList(),
        initiator = if (isPair) initiator else "",
        locations = locations.toList(),
        moods = moods.toList(),
        positions = if (isPair) positions.toList() else emptyList(),
        toys = if (isPair) toys.toList() else emptyList(),
        ejaculation = if (isPair) ejaculation else ""
    )
}

@Immutable
data class RecycleBinItem(
    @SerializedName("session") val session: Session,
    @SerializedName("deletedTimestamp") val deletedTimestamp: Long = System.currentTimeMillis()
)

@Immutable
data class WebDavBackupPayload(
    @SerializedName("version") val version: Int = 5,
    @SerializedName("exportedAt") val exportedAt: Long,
    @SerializedName("sessions") val sessions: List<Session>? = emptyList(),
    @SerializedName("recycleBin") val recycleBin: List<RecycleBinItem>? = emptyList(),
    @SerializedName("categories") val categories: List<CategoryDef>? = emptyList(),
    @SerializedName("tagGroups") val tagGroups: List<TagGroupDef>? = emptyList(),
    @SerializedName("tags") val tags: List<TagDef>? = emptyList(),
    @SerializedName("archivedTags") val archivedTags: List<TagDef>? = emptyList(),
    @SerializedName("aiConfig") val aiConfig: Map<String, String>? = null,
    @SerializedName("imageKey") val imageKey: String? = null,
    @SerializedName("videoKey") val videoKey: String? = null
) {
    fun normalized(): WebDavBackupPayload = copy(
        sessions = sessions.orEmpty(),
        recycleBin = recycleBin.orEmpty(),
        categories = categories.orEmpty(),
        tagGroups = tagGroups.orEmpty(),
        tags = tags.orEmpty(),
        archivedTags = archivedTags.orEmpty()
    )
}

@Immutable
data class BackupModules(
    val sessions: Boolean = true,
    val recycleBin: Boolean = true,
    val taxonomy: Boolean = true,
    val aiConfig: Boolean = true,
    val images: Boolean = true,
    val videos: Boolean = false
) {
    val noneSelected: Boolean
        get() = !sessions && !recycleBin && !taxonomy && !aiConfig && !images && !videos

    companion object {
        val ALL = BackupModules()
    }
}