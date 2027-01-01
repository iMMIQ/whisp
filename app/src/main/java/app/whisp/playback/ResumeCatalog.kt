// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import app.whisp.data.*
import kotlinx.coroutines.flow.first

/**
 * System browsing reads indexed metadata and cached art only; it never opens a NAS connection.
 * Respects [Settings.hideArtwork] privacy by collapsing browsable catalogs to an anonymized item.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class ResumeCatalog(
    private val library: LibraryStore,
    private val settings: SettingsStore,
    private val playback: PlaybackCoordinator,
) {
    companion object {
        const val ROOT = "whisp.root"
        const val RECENT_ROOT = "whisp.recent"
        const val FAVORITES_ROOT = "whisp.favorites"
        const val OFFLINE_ROOT = "whisp.offline"
        private const val BROWSE_LIMIT = 12
        val VALID_PARENTS = setOf(ROOT, RECENT_ROOT, FAVORITES_ROOT, OFFLINE_ROOT)
        private val folderTitles =
            mapOf(
                ROOT to "Whisp",
                RECENT_ROOT to "最近收听",
                FAVORITES_ROOT to "收藏作品",
                OFFLINE_ROOT to "离线作品",
            )

        fun folderItem(id: String, title: String = folderTitles[id] ?: "Whisp"): MediaItem =
            MediaItem.Builder()
                .setMediaId(id)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(title)
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                        .build(),
                )
                .build()
    }

    data class Snapshot(
        val work: WorkEntity,
        val tracks: List<TrackEntity>,
        val position: QueuePosition,
    )

    data class BrowseCounts(
        val root: Int,
        val recent: Int,
        val favorites: Int,
        val offline: Int,
    )

    suspend fun browseCounts(hide: Boolean): BrowseCounts {
        if (hide) {
            val n = if (snapshot() != null) 1 else 0
            return BrowseCounts(root = n, recent = n, favorites = 0, offline = 0)
        }
        val editionPref = settings.settingsUpdates.first().editionPreference
        library.flushPlaybackProgress()
        val recent = library.dao.recentProgress(BROWSE_LIMIT)
        val recentCount =
            if (recent.isEmpty()) 0
            else {
                val worksById =
                    chunkedQuery(recent.map { it.workId }.distinct()) {
                            library.dao.worksByIds(it)
                        }
                        .associateBy { it.id }
                countAvailableBrowseItems(
                    recent.mapNotNull { worksById[it.workId] },
                    recent.associateBy { it.workId },
                    editionPref,
                )
            }
        val progressByWork = library.dao.allProgress().associateBy { it.workId }
        val favoritesCount =
            countAvailableBrowseItems(
                library.dao.favoriteWorks(BROWSE_LIMIT),
                progressByWork,
                editionPref,
            )
        val offlineCount =
            countAvailableBrowseItems(
                library.dao.offlineWorks(BROWSE_LIMIT),
                progressByWork,
                editionPref,
            )
        return BrowseCounts(
            root = 3,
            recent = recentCount,
            favorites = favoritesCount,
            offline = offlineCount,
        )
    }

    private suspend fun countAvailableBrowseItems(
        works: List<WorkEntity>,
        progressByWork: Map<String, ProgressEntity>,
        editionPref: String,
    ): Int {
        if (works.isEmpty()) return 0
        val tracksByWork =
            chunkedQuery(works.map { it.id }) { library.dao.tracksForWorks(it) }
                .groupBy {
                    it.workId
                }
        return works.count { work ->
            val rawTracks = tracksByWork[work.id].orEmpty()
            if (rawTracks.isEmpty()) return@count false
            val progress = progressByWork[work.id]
            library
                .availableTracks(
                    work,
                    TrackSections.queue(rawTracks, progress?.trackId, editionPref),
                )
                .isNotEmpty()
        }
    }

    suspend fun snapshot(): Snapshot? {
        library.flushPlaybackProgress()
        val progress = library.dao.latestProgress() ?: return null
        return snapshotFor(progress.workId, progress)
    }

    private suspend fun snapshotFor(
        workId: String,
        progress: ProgressEntity? = null,
        editionPref: String? = null,
    ): Snapshot? {
        val detail = library.dao.details(workId) ?: return null
        val pref = editionPref ?: settings.settingsUpdates.first().editionPreference
        val tracks =
            library.availableTracks(
                detail.work,
                TrackSections.queue(detail.tracks, progress?.trackId, pref),
            )
        if (tracks.isEmpty()) return null
        val position =
            if (progress != null) PlaybackQueue.resume(tracks, progress) else QueuePosition(0, 0L)
        return Snapshot(detail.work, tracks, position)
    }

    private suspend fun batchBrowseItems(
        works: List<WorkEntity>,
        progressByWork: Map<String, ProgressEntity>,
        editionPref: String,
    ): List<MediaItem> {
        if (works.isEmpty()) return emptyList()
        val workIds = works.map { it.id }
        val tracksByWork =
            chunkedQuery(workIds) { library.dao.tracksForWorks(it) }.groupBy { it.workId }
        return works.mapNotNull { work ->
            val rawTracks = tracksByWork[work.id].orEmpty()
            if (rawTracks.isEmpty()) return@mapNotNull null
            val progress = progressByWork[work.id]
            val tracks =
                library.availableTracks(
                    work,
                    TrackSections.queue(rawTracks, progress?.trackId, editionPref),
                )
            if (tracks.isEmpty()) return@mapNotNull null
            val pos =
                if (progress != null) PlaybackQueue.resume(tracks, progress)
                else QueuePosition(0, 0L)
            browseMediaItem(tracks[pos.index], work, hide = false)
        }
    }

    private fun browseMediaItem(track: TrackEntity, work: WorkEntity, hide: Boolean): MediaItem =
        MediaItem.Builder()
            .setMediaId(track.id)
            .setMediaMetadata(
                playback.mediaMetadata(track, work, hide).buildUpon().setArtworkUri(null).build(),
            )
            .build()

    suspend fun recentItem(snapshot: Snapshot): MediaItem {
        val currentSettings = settings.settingsUpdates.first()
        return browseMediaItem(
            snapshot.tracks[snapshot.position.index],
            snapshot.work,
            currentSettings.isPrivateExternalMetadata,
        )
    }

    suspend fun childrenFor(parentId: String): List<MediaItem> {
        val currentSettings = settings.settingsUpdates.first()
        val hide = currentSettings.isPrivateExternalMetadata
        val editionPref = currentSettings.editionPreference
        if (hide) {
            if (parentId != RECENT_ROOT && parentId != ROOT) return emptyList()
            val latest = snapshot() ?: return emptyList()
            return listOf(
                browseMediaItem(latest.tracks[latest.position.index], latest.work, hide = true),
            )
        }
        return when (parentId) {
            ROOT -> listOf(RECENT_ROOT, FAVORITES_ROOT, OFFLINE_ROOT).map { folderItem(it) }
            RECENT_ROOT -> {
                library.flushPlaybackProgress()
                val recent = library.dao.recentProgress(BROWSE_LIMIT)
                if (recent.isEmpty()) return emptyList()
                val worksById =
                    chunkedQuery(recent.map { it.workId }.distinct()) {
                            library.dao.worksByIds(it)
                        }
                        .associateBy { it.id }
                val orderedWorks = recent.mapNotNull { worksById[it.workId] }
                batchBrowseItems(orderedWorks, recent.associateBy { it.workId }, editionPref)
            }
            FAVORITES_ROOT,
            OFFLINE_ROOT -> {
                val works =
                    if (parentId == FAVORITES_ROOT) library.dao.favoriteWorks(BROWSE_LIMIT)
                    else library.dao.offlineWorks(BROWSE_LIMIT)
                if (works.isEmpty()) return emptyList()
                val progressByWork = library.dao.allProgress().associateBy { it.workId }
                batchBrowseItems(works, progressByWork, editionPref)
            }
            else -> emptyList()
        }
    }

    suspend fun itemFor(mediaId: String): MediaItem? {
        folderTitles[mediaId]?.let {
            return folderItem(mediaId, it)
        }
        val track = library.dao.track(mediaId) ?: return null
        val work = library.dao.work(track.workId) ?: return null
        val currentSettings = settings.settingsUpdates.first()
        return browseMediaItem(
            track,
            work,
            currentSettings.isPrivateExternalMetadata,
        )
    }
}
