// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import androidx.room.withTransaction
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Playlist CRUD mutations separated from read-heavy [LibraryStore]. */
internal class LibraryPlaylistStore(
    private val database: LibraryDatabase,
    private val dao: LibraryDao,
) {
    suspend fun createPlaylist(name: String): String =
        withContext(Dispatchers.IO) {
            val clean = name.trim().take(80)
            require(clean.isNotBlank()) { "请输入歌单名称" }
            val now = System.currentTimeMillis()
            val id = UUID.randomUUID().toString()
            dao.putPlaylist(PlaylistEntity(id = id, name = clean, createdAt = now, updatedAt = now))
            id
        }

    suspend fun renamePlaylist(id: String, name: String) =
        withContext(Dispatchers.IO) {
            val clean = name.trim().take(80)
            require(clean.isNotBlank()) { "请输入歌单名称" }
            dao.renamePlaylist(id, clean, System.currentTimeMillis())
        }

    suspend fun deletePlaylist(id: String) = withContext(Dispatchers.IO) { dao.deletePlaylist(id) }

    private suspend fun appendPlaylistItems(
        playlistId: String,
        build: (now: Long, startPos: Int) -> List<PlaylistItemEntity>,
    ) =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val now = System.currentTimeMillis()
                dao.putPlaylistItems(build(now, dao.maxPlaylistPosition(playlistId) + 1))
                dao.touchPlaylist(playlistId, now)
            }
        }

    suspend fun addToPlaylist(
        playlistId: String,
        workId: String,
        trackId: String,
        startMs: Long? = null,
        endMs: Long? = null,
        label: String? = null,
    ) =
        appendPlaylistItems(playlistId) { now, pos ->
            listOf(
                PlaylistItemEntity(
                    id = UUID.randomUUID().toString(),
                    playlistId = playlistId,
                    workId = workId,
                    trackId = trackId,
                    position = pos,
                    startMs = startMs,
                    endMs = endMs,
                    label = label,
                    addedAt = now,
                ),
            )
        }

    suspend fun addTracksToPlaylist(playlistId: String, workId: String, trackIds: List<String>) {
        if (trackIds.isEmpty()) return
        appendPlaylistItems(playlistId) { now, startPos ->
            trackIds.mapIndexed { idx, trackId ->
                PlaylistItemEntity(
                    id = UUID.randomUUID().toString(),
                    playlistId = playlistId,
                    workId = workId,
                    trackId = trackId,
                    position = startPos + idx,
                    addedAt = now,
                )
            }
        }
    }

    suspend fun removePlaylistItem(playlistId: String, itemId: String) =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                dao.deletePlaylistItem(itemId)
                dao.touchPlaylist(playlistId, System.currentTimeMillis())
            }
        }

    suspend fun movePlaylistItem(playlistId: String, itemId: String, delta: Int) =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val items = dao.playlistItems(playlistId).toMutableList()
                val from = items.indexOfFirst { it.id == itemId }
                if (from < 0) return@withTransaction
                val to = (from + delta).coerceIn(0, items.lastIndex)
                if (from == to) return@withTransaction
                val moved = items.removeAt(from)
                items.add(to, moved)
                val now = System.currentTimeMillis()
                dao.putPlaylistItems(items.mapIndexed { idx, item -> item.copy(position = idx) })
                dao.touchPlaylist(playlistId, now)
            }
        }
}
