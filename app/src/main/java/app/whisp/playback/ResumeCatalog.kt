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

    suspend fun snapshot(): Snapshot? {
        library.flushPlaybackProgress()
        val progress = library.dao.latestProgress() ?: return null
        return snapshotFor(progress.workId, progress)
    }

    private suspend fun snapshotFor(workId: String, progress: ProgressEntity? = null): Snapshot? {
        val detail = library.dao.details(workId) ?: return null
        val editionPref = settings.settingsUpdates.first().editionPreference
        val tracks =
            library.availableTracks(
                detail.work,
                TrackSections.queue(detail.tracks, progress?.trackId, editionPref),
            )
        if (tracks.isEmpty()) return null
        val position =
            if (progress != null) PlaybackQueue.resume(tracks, progress) else QueuePosition(0, 0L)
        return Snapshot(detail.work, tracks, position)
    }

    private fun browseMediaItem(track: TrackEntity, work: WorkEntity, hide: Boolean): MediaItem =
        MediaItem.Builder()
            .setMediaId(track.id)
            .setMediaMetadata(
                playback.mediaMetadata(track, work, hide).buildUpon().setArtworkUri(null).build(),
            )
            .build()

    suspend fun recentItem(snapshot: Snapshot): MediaItem =
        browseMediaItem(
            snapshot.tracks[snapshot.position.index],
            snapshot.work,
            settings.settingsUpdates.first().hideArtwork,
        )

    suspend fun childrenFor(parentId: String): List<MediaItem> {
        val hide = settings.settingsUpdates.first().hideArtwork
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
                library.dao.recentProgress(BROWSE_LIMIT).mapNotNull { prog ->
                    snapshotFor(prog.workId, prog)?.let {
                        browseMediaItem(it.tracks[it.position.index], it.work, hide = false)
                    }
                }
            }
            FAVORITES_ROOT,
            OFFLINE_ROOT -> {
                val works =
                    if (parentId == FAVORITES_ROOT) library.dao.favoriteWorks(BROWSE_LIMIT)
                    else library.dao.offlineWorks(BROWSE_LIMIT)
                works.mapNotNull { work ->
                    snapshotFor(work.id, library.dao.progress(work.id))?.let {
                        browseMediaItem(it.tracks[it.position.index], it.work, hide = false)
                    }
                }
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
        return browseMediaItem(track, work, settings.settingsUpdates.first().hideArtwork)
    }
}
