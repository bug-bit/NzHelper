package me.neko.nzhelper.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey val timestampIso: String,
    val duration: Int,
    val remark: String,
    val rating: Float,
    val climax: Boolean,
    val categoryId: String,
    val tagIdsJson: String,
    val tagSnapshotsJson: String,
    val mode: String,
    val climaxCount: Int,
    val partnerClimaxCount: Int,
    val partnerGender: String,
    val partnerName: String,
    val contraception: String,
    val partnersJson: String,
    val initiator: String,
    val moodsJson: String,
    val positionsJson: String,
    val toysJson: String,
    val ejaculation: String,
    val locationsJson: String,
    val location: String,
    val watchedMovie: Boolean,
    val mood: String,
    val props: String,
    val photosJson: String = "[]",
    @ColumnInfo(defaultValue = "'[]'") val videosJson: String = "[]"
)
