// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import androidx.room.*

/** Source kinds persisted as [SourceEntity.kind] and [WorkEntity.origin] strings. */
enum class SourceKind(val raw: String) {
    LOCAL("local"),
    SMB("smb"),
    NFS("nfs"),
    WEBDAV("webdav"),
    ASMRONE("asmrone"),
    DLSITE("dlsite");

    companion object {
        fun of(raw: String): SourceKind? = entries.firstOrNull { it.raw == raw }
    }
}

val SourceEntity.kindType: SourceKind?
    get() = SourceKind.of(kind)

val WorkEntity.originKind: SourceKind
    get() = SourceKind.of(origin) ?: SourceKind.LOCAL

val WorkEntity.isRemovableOnline: Boolean
    get() = originKind == SourceKind.ASMRONE || originKind == SourceKind.DLSITE

val TrackEntity.isVideo: Boolean
    get() = MediaFormats.isVideo(fileName)

/**
 * Directory prefix matching SQLite `substr(relativePath, 1, length(relativePath) -
 * length(fileName))`.
 */
fun trackParentDir(relativePath: String, fileName: String): String {
    val len = relativePath.length - fileName.length
    return if (len > 0) relativePath.substring(0, len) else ""
}

@Entity(tableName = "sources")
data class SourceEntity(
    @PrimaryKey val id: String,
    val name: String,
    val kind: String,
    val root: String,
    val username: String = "",
    val secret: String = "",
    val lastScan: Long = 0,
    val error: String? = null,
)

@Entity(
    tableName = "works",
    foreignKeys =
        [
            ForeignKey(
                entity = SourceEntity::class,
                parentColumns = ["id"],
                childColumns = ["sourceId"],
                onDelete = ForeignKey.SET_NULL,
            ),
        ],
    indices =
        [
            Index(value = ["sourceId", "addedAt"]),
            Index("coverId"),
            Index("addedAt"),
            Index("rj"),
            Index("series"),
            Index(value = ["favorite", "addedAt"]),
            Index(value = ["offlineAttachments", "addedAt"]),
        ],
)
data class WorkEntity(
    @PrimaryKey val id: String,
    val rj: String?,
    val title: String,
    val originalTitle: String,
    val artist: String = "",
    val series: String? = null,
    val coverId: String? = null,
    val favorite: Boolean = false,
    val addedAt: Long = System.currentTimeMillis(),
    val offlineAttachments: Boolean = false,
    val originalArtist: String = "",
    val coverUrl: String? = null,
    val origin: String = SourceKind.LOCAL.raw,
    val sourceId: String? = null,
    val searchMetadata: String = "",
    val userTags: String = "",
    val volumeOffsetDb: Float = 0f,
)

@Fts4(
    contentEntity = WorkEntity::class,
    tokenizer = FtsOptions.TOKENIZER_UNICODE61,
    tokenizerArgs = ["separators=_-./()[]【】「」『』,，、"],
)
@Entity(tableName = "works_fts")
data class WorkFtsEntity(
    val title: String,
    val rj: String?,
    val artist: String,
    val originalTitle: String,
    val searchMetadata: String,
    val userTags: String,
)

@Entity(
    tableName = "dlsite_metadata",
    foreignKeys =
        [
            ForeignKey(
                entity = WorkEntity::class,
                parentColumns = ["id"],
                childColumns = ["workId"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
)
data class DlsiteMetadataEntity(@PrimaryKey val workId: String, val snapshot: String)

@Entity(
    tableName = "dlsite_purchases",
    primaryKeys = ["sourceId", "workno"],
    foreignKeys =
        [
            ForeignKey(
                entity = SourceEntity::class,
                parentColumns = ["id"],
                childColumns = ["sourceId"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
    indices = [Index(value = ["sourceId", "purchasedAt", "workno"])],
)
data class DlsitePurchaseEntity(
    val sourceId: String,
    val workno: String,
    val purchasedAt: Long,
    val snapshot: String,
)

@Entity(
    tableName = "tracks",
    foreignKeys =
        [
            ForeignKey(
                entity = WorkEntity::class,
                parentColumns = ["id"],
                childColumns = ["workId"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
    indices =
        [
            Index(value = ["workId", "order", "id"]),
            Index(value = ["workId", "bonus", "parentDir", "order"]),
        ],
)
data class TrackEntity(
    @PrimaryKey val id: String,
    val workId: String,
    val title: String,
    val fileName: String,
    val relativePath: String,
    val order: Int,
    val durationMs: Long = 0,
    val subtitleId: String? = null,
    val scriptId: String? = null,
    val bonus: Boolean = false,
    val uri: String = "",
    val size: Long = 0,
    @ColumnInfo(defaultValue = "") val parentDir: String = trackParentDir(relativePath, fileName),
)

@Fts4(
    contentEntity = TrackEntity::class,
    tokenizer = FtsOptions.TOKENIZER_UNICODE61,
    tokenizerArgs = ["separators=_-./()[]【】「」『』"],
)
@Entity(tableName = "tracks_fts")
data class TrackFtsEntity(val title: String, val fileName: String)

@Entity(
    tableName = "track_state",
    foreignKeys =
        [
            ForeignKey(
                entity = TrackEntity::class,
                parentColumns = ["id"],
                childColumns = ["trackId"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
)
data class TrackStateEntity(
    @PrimaryKey val trackId: String,
    val positionMs: Long = 0L,
    val subtitleOffsetMs: Long = 0L,
    val primarySubtitleId: String? = null,
    val secondarySubtitleId: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun subtitleSelectionOrNull(): TrackSubtitleSelection? =
        if (primarySubtitleId != null || secondarySubtitleId != null) {
            TrackSubtitleSelection(primarySubtitleId, secondarySubtitleId)
        } else null
}

@Entity(
    tableName = "attachments",
    foreignKeys =
        [
            ForeignKey(
                entity = WorkEntity::class,
                parentColumns = ["id"],
                childColumns = ["workId"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
    indices = [Index(value = ["workId", "kind"]), Index(value = ["kind", "workId"])],
)
data class AttachmentEntity(
    @PrimaryKey val id: String,
    val workId: String,
    val title: String,
    val fileName: String,
    val relativePath: String,
    val kind: String,
    val uri: String = "",
    val size: Long = 0,
)

@Fts4(
    contentEntity = AttachmentEntity::class,
    tokenizer = FtsOptions.TOKENIZER_UNICODE61,
    tokenizerArgs = ["separators=_-./()[]【】「」『』"],
)
@Entity(tableName = "attachments_fts")
data class AttachmentFtsEntity(val fileName: String)

@Entity(
    tableName = "progress",
    foreignKeys =
        [
            ForeignKey(
                entity = WorkEntity::class,
                parentColumns = ["id"],
                childColumns = ["workId"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
    indices = [Index("updatedAt"), Index("trackId")],
)
data class ProgressEntity(
    @PrimaryKey val workId: String,
    val trackId: String,
    val positionMs: Long,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "bookmarks",
    foreignKeys =
        [
            ForeignKey(
                entity = WorkEntity::class,
                parentColumns = ["id"],
                childColumns = ["workId"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
    indices = [Index("workId"), Index("positionMs"), Index("trackId")],
)
data class BookmarkEntity(
    @PrimaryKey val id: String,
    val workId: String,
    val trackId: String,
    val positionMs: Long,
    val title: String,
    val endMs: Long? = null,
)

@Entity(tableName = "playlists")
data class PlaylistEntity(
    @PrimaryKey val id: String,
    val name: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "playlist_items",
    foreignKeys =
        [
            ForeignKey(
                entity = PlaylistEntity::class,
                parentColumns = ["id"],
                childColumns = ["playlistId"],
                onDelete = ForeignKey.CASCADE,
            ),
            ForeignKey(
                entity = WorkEntity::class,
                parentColumns = ["id"],
                childColumns = ["workId"],
                onDelete = ForeignKey.CASCADE,
            ),
            ForeignKey(
                entity = TrackEntity::class,
                parentColumns = ["id"],
                childColumns = ["trackId"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
    indices = [Index(value = ["playlistId", "position"]), Index("workId"), Index("trackId")],
)
data class PlaylistItemEntity(
    @PrimaryKey val id: String,
    val playlistId: String,
    val workId: String,
    val trackId: String,
    val position: Int,
    val startMs: Long? = null,
    val endMs: Long? = null,
    val label: String? = null,
    val addedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "orphan_offline_cache")
data class OrphanOfflineCacheEntity(@PrimaryKey val workId: String)

data class SourceWorkCount(val sourceId: String, val count: Int)

data class WorkTrackCount(val workId: String, val count: Int)

data class PlaylistSummary(
    val id: String,
    val name: String,
    val updatedAt: Long,
    val itemCount: Int,
    val coverId: String?,
)

data class SeriesSummary(
    val series: String,
    val workCount: Int,
    val coverId: String?,
)

data class WorkDetails(
    @Embedded val work: WorkEntity,
    @Relation(parentColumn = "id", entityColumn = "workId") val tracks: List<TrackEntity>,
    @Relation(parentColumn = "id", entityColumn = "workId") val attachments: List<AttachmentEntity>,
)

data class TrackWorkPair(val id: String, val workId: String)

data class WorkCoverRef(val workId: String, val coverId: String, val offlineAttachments: Boolean)

data class TrackSummary(
    val id: String,
    val workId: String,
    val order: Int,
    val durationMs: Long,
)

data class WorkProgressSummary(
    val workId: String,
    val trackId: String,
    val positionMs: Long,
    val updatedAt: Long,
    val trackCount: Int,
    val knownDurationCount: Int,
    val totalDurationMs: Long,
    val currentTrackDurationMs: Long,
    val trackIndex: Int,
    val beforeDurationMs: Long,
) {
    fun fraction(): Float? {
        if (trackCount <= 0) return null
        if (trackIndex == 0 && positionMs <= 0L) return null
        return if (knownDurationCount == trackCount && totalDurationMs > 0L) {
            val current = positionMs.coerceIn(0L, currentTrackDurationMs)
            ((beforeDurationMs + current).toFloat() / totalDurationMs.toFloat()).coerceIn(0.04f, 1f)
        } else if (trackCount > 1) {
            val inTrack =
                if (currentTrackDurationMs > 0L)
                    (positionMs.toFloat() / currentTrackDurationMs).coerceIn(0f, 1f)
                else if (positionMs > 0L) 0.35f else 0f
            ((trackIndex + inTrack) / trackCount.toFloat()).coerceIn(0.04f, 0.98f)
        } else {
            if (currentTrackDurationMs > 0L)
                (positionMs.toFloat() / currentTrackDurationMs).coerceIn(0.04f, 1f)
            else 0.12f
        }
    }
}
