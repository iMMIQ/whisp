// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import androidx.paging.PagingSource
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface LibraryDao {
    @Query(
        "SELECT * FROM dlsite_purchases WHERE sourceId = :sourceId ORDER BY purchasedAt DESC, workno DESC",
    )
    fun observeDlsitePurchases(sourceId: String): Flow<List<DlsitePurchaseEntity>>

    @Query("SELECT * FROM dlsite_purchases WHERE sourceId = :sourceId AND workno = :workno")
    suspend fun dlsitePurchase(sourceId: String, workno: String): DlsitePurchaseEntity?

    @Query("SELECT * FROM dlsite_purchases WHERE sourceId = :sourceId")
    suspend fun dlsitePurchasesForSource(sourceId: String): List<DlsitePurchaseEntity>

    @Query("SELECT * FROM dlsite_purchases WHERE sourceId = :sourceId AND workno IN (:worknos)")
    suspend fun dlsitePurchasesByWorknos(
        sourceId: String,
        worknos: List<String>,
    ): List<DlsitePurchaseEntity>

    @Upsert suspend fun putDlsitePurchases(values: List<DlsitePurchaseEntity>)

    @Query("SELECT * FROM dlsite_metadata WHERE workId = :id")
    fun observeDlsiteMetadata(id: String): Flow<DlsiteMetadataEntity?>

    @Query("SELECT * FROM dlsite_metadata WHERE workId = :id")
    suspend fun dlsiteMetadata(id: String): DlsiteMetadataEntity?

    @Upsert suspend fun putDlsiteMetadata(value: DlsiteMetadataEntity)

    @Query("SELECT * FROM sources ORDER BY name") fun observeSources(): Flow<List<SourceEntity>>

    @Query("SELECT * FROM sources") suspend fun sources(): List<SourceEntity>

    @Query("SELECT * FROM sources WHERE id = :id") suspend fun source(id: String): SourceEntity?

    @Upsert suspend fun putSource(source: SourceEntity)

    @Query("UPDATE sources SET secret = :secret WHERE id = :id")
    suspend fun updateSourceSecret(id: String, secret: String)

    @Query("UPDATE sources SET error = :error WHERE id = :id")
    suspend fun updateSourceError(id: String, error: String?)

    @Query("DELETE FROM sources WHERE id = :id") suspend fun deleteSource(id: String)

    @Query("SELECT * FROM works ORDER BY addedAt DESC") fun observeWorks(): Flow<List<WorkEntity>>

    @Query("SELECT * FROM works WHERE id IN (:ids) ORDER BY addedAt DESC")
    fun observeWorksByIds(ids: List<String>): Flow<List<WorkEntity>>

    @Query("SELECT EXISTS(SELECT 1 FROM orphan_offline_cache LIMIT 1)")
    suspend fun hasOrphanOfflineCache(): Boolean

    @Query("DELETE FROM orphan_offline_cache") suspend fun clearOrphanOfflineCache()

    @Upsert suspend fun putOrphanOfflineCache(items: List<OrphanOfflineCacheEntity>)

    @Query(
        """
        SELECT COUNT(*) FROM works w
        WHERE w.sourceId IS NOT NULL
           OR w.offlineAttachments = 1
           OR (:hasOrphanOffline = 1 AND w.id IN (:orphanOfflineIds))
           OR w.id IN (SELECT workId FROM orphan_offline_cache)
        """,
    )
    fun observeVisibleWorkCount(
        hasOrphanOffline: Boolean,
        orphanOfflineIds: List<String>,
    ): Flow<Int>

    @Query(
        """
        SELECT w.series AS series, COUNT(*) AS workCount, MIN(w.coverId) AS coverId
        FROM works w
        WHERE w.series IS NOT NULL AND w.series != ''
          AND (
              w.sourceId IS NOT NULL
              OR w.offlineAttachments = 1
              OR (:hasOrphanOffline = 1 AND w.id IN (:orphanOfflineIds))
              OR w.id IN (SELECT workId FROM orphan_offline_cache)
          )
        GROUP BY w.series
        ORDER BY w.series ASC
        """,
    )
    fun observeSeriesSummaries(
        hasOrphanOffline: Boolean,
        orphanOfflineIds: List<String>,
    ): Flow<List<SeriesSummary>>

    @Query(
        """
        SELECT w.* FROM works w
        WHERE w.rj = UPPER(:rj)
          AND (
              w.sourceId IS NOT NULL
              OR w.offlineAttachments = 1
              OR (:hasOrphanOffline = 1 AND w.id IN (:orphanOfflineIds))
              OR w.id IN (SELECT workId FROM orphan_offline_cache)
          )
        ORDER BY w.addedAt DESC
        """,
    )
    fun observeWorksByRj(
        rj: String,
        hasOrphanOffline: Boolean = false,
        orphanOfflineIds: List<String> = listOf(""),
    ): Flow<List<WorkEntity>>

    @Query(
        """
        WITH orphan_ids(id) AS (
            SELECT id FROM works WHERE :hasOrphanOffline = 1 AND id IN (:orphanOfflineIds)
            UNION
            SELECT workId FROM orphan_offline_cache
        )
        SELECT w.* FROM works w
        LEFT JOIN progress p ON p.workId = w.id
        WHERE (w.sourceId IS NOT NULL OR w.offlineAttachments = 1 OR w.id IN (SELECT id FROM orphan_ids))
          AND (:favoriteOnly = 0 OR w.favorite = 1)
          AND (:offlineOnly = 0 OR w.offlineAttachments = 1 OR w.id IN (SELECT id FROM orphan_ids))
          AND (:series IS NULL OR w.series = :series)
          AND (:sourceId IS NULL OR w.sourceId = :sourceId)
          AND (:artistFilter IS NULL OR w.artist LIKE :artistFilter ESCAPE '\' OR w.searchMetadata LIKE :artistFilter ESCAPE '\')
          AND (:tagFilter IS NULL OR w.userTags LIKE :tagFilter ESCAPE '\' OR w.searchMetadata LIKE :tagFilter ESCAPE '\')
          AND (:hasSubtitlesOnly = 0 OR EXISTS (SELECT 1 FROM attachments a WHERE a.workId = w.id AND a.kind = 'subtitle'))
          AND (
              :listenFilter = 'all'
              OR (:listenFilter = 'unplayed' AND p.workId IS NULL)
              OR (
                  :listenFilter IN ('in_progress', 'finished')
                  AND p.workId IS NOT NULL
                  AND (:listenFilter = 'finished') = EXISTS (
                      SELECT 1 FROM tracks lt
                      WHERE lt.workId = w.id
                        AND lt.id = p.trackId
                        AND lt.durationMs > 0
                        AND p.positionMs > 0
                        AND p.positionMs >= lt.durationMs - 500
                        AND NOT EXISTS (
                            SELECT 1 FROM tracks nt
                            WHERE nt.workId = w.id
                              AND nt.bonus = lt.bonus
                              AND nt.parentDir = lt.parentDir
                              AND (
                                  nt.`order` > lt.`order`
                                  OR (
                                      nt.`order` = lt.`order`
                                      AND (
                                          nt.relativePath > lt.relativePath
                                          OR (nt.relativePath = lt.relativePath AND nt.id > lt.id)
                                      )
                                  )
                              )
                        )
                  )
              )
          )
          AND (
              (:ftsQuery IS NULL AND :likePattern IS NULL)
              OR (
                  :ftsQuery IS NOT NULL
                  AND (
                      w.rowid IN (SELECT docid FROM works_fts WHERE works_fts MATCH :ftsQuery)
                      OR w.id IN (
                          SELECT t.workId FROM tracks t
                          JOIN tracks_fts ON t.rowid = tracks_fts.docid
                          WHERE tracks_fts MATCH :ftsQuery
                      )
                      OR w.id IN (
                          SELECT a.workId FROM attachments a
                          JOIN attachments_fts ON a.rowid = attachments_fts.docid
                          WHERE attachments_fts MATCH :ftsQuery
                      )
                  )
              )
              OR (
                  :likePattern IS NOT NULL
                  AND (
                      w.title LIKE :likePattern ESCAPE '\'
                      OR w.rj LIKE :likePattern ESCAPE '\'
                      OR w.artist LIKE :likePattern ESCAPE '\'
                      OR w.originalTitle LIKE :likePattern ESCAPE '\'
                      OR w.searchMetadata LIKE :likePattern ESCAPE '\'
                      OR w.userTags LIKE :likePattern ESCAPE '\'
                      OR EXISTS (
                          SELECT 1 FROM tracks t
                          WHERE t.workId = w.id AND (t.title LIKE :likePattern ESCAPE '\' OR t.fileName LIKE :likePattern ESCAPE '\')
                      )
                      OR EXISTS (
                          SELECT 1 FROM attachments a
                          WHERE a.workId = w.id AND a.fileName LIKE :likePattern ESCAPE '\'
                      )
                  )
              )
          )
        ORDER BY
          CASE WHEN :sort = 'added_asc' THEN w.addedAt END ASC,
          CASE WHEN :sort = 'recent' THEN COALESCE(p.updatedAt, 0) END DESC,
          CASE WHEN :sort = 'title_asc' THEN LOWER(w.title) END ASC,
          CASE WHEN :sort = 'title_desc' THEN LOWER(w.title) END DESC,
          CASE WHEN :sort = 'offline_first' THEN (CASE WHEN w.offlineAttachments = 1 OR w.id IN (SELECT id FROM orphan_ids) THEN 1 ELSE 0 END) END DESC,
          w.addedAt DESC
        """,
    )
    fun pagingWorks(
        hasOrphanOffline: Boolean,
        orphanOfflineIds: List<String>,
        favoriteOnly: Boolean,
        offlineOnly: Boolean,
        series: String?,
        sourceId: String? = null,
        artistFilter: String? = null,
        tagFilter: String? = null,
        hasSubtitlesOnly: Boolean = false,
        listenFilter: String = ListenFilter.ALL,
        ftsQuery: String? = null,
        likePattern: String? = null,
        sort: String,
    ): PagingSource<Int, WorkEntity>

    @Query(
        """
        WITH orphan_ids(id) AS (
            SELECT id FROM works WHERE :hasOrphanOffline = 1 AND id IN (:orphanOfflineIds)
            UNION
            SELECT workId FROM orphan_offline_cache
        )
        SELECT w.* FROM works w
        WHERE (w.sourceId IS NOT NULL OR w.offlineAttachments = 1 OR w.id IN (SELECT id FROM orphan_ids))
          AND (:favoriteOnly = 0 OR w.favorite = 1)
          AND (:offlineOnly = 0 OR w.offlineAttachments = 1 OR w.id IN (SELECT id FROM orphan_ids))
          AND (:series IS NULL OR w.series = :series)
          AND (:sourceId IS NULL OR w.sourceId = :sourceId)
          AND (:artistFilter IS NULL OR w.artist LIKE :artistFilter ESCAPE '\' OR w.searchMetadata LIKE :artistFilter ESCAPE '\')
          AND (:tagFilter IS NULL OR w.userTags LIKE :tagFilter ESCAPE '\' OR w.searchMetadata LIKE :tagFilter ESCAPE '\')
          AND (:hasSubtitlesOnly = 0 OR EXISTS (SELECT 1 FROM attachments a WHERE a.workId = w.id AND a.kind = 'subtitle'))
          AND (
              (:ftsQuery IS NULL AND :likePattern IS NULL)
              OR (
                  :ftsQuery IS NOT NULL
                  AND (
                      w.rowid IN (SELECT docid FROM works_fts WHERE works_fts MATCH :ftsQuery)
                      OR w.id IN (
                          SELECT t.workId FROM tracks t
                          JOIN tracks_fts ON t.rowid = tracks_fts.docid
                          WHERE tracks_fts MATCH :ftsQuery
                      )
                      OR w.id IN (
                          SELECT a.workId FROM attachments a
                          JOIN attachments_fts ON a.rowid = attachments_fts.docid
                          WHERE attachments_fts MATCH :ftsQuery
                      )
                  )
              )
              OR (
                  :likePattern IS NOT NULL
                  AND (
                      w.title LIKE :likePattern ESCAPE '\'
                      OR w.rj LIKE :likePattern ESCAPE '\'
                      OR w.artist LIKE :likePattern ESCAPE '\'
                      OR w.originalTitle LIKE :likePattern ESCAPE '\'
                      OR w.searchMetadata LIKE :likePattern ESCAPE '\'
                      OR w.userTags LIKE :likePattern ESCAPE '\'
                      OR EXISTS (
                          SELECT 1 FROM tracks t
                          WHERE t.workId = w.id AND (t.title LIKE :likePattern ESCAPE '\' OR t.fileName LIKE :likePattern ESCAPE '\')
                      )
                      OR EXISTS (
                          SELECT 1 FROM attachments a
                          WHERE a.workId = w.id AND a.fileName LIKE :likePattern ESCAPE '\'
                      )
                  )
              )
          )
        ORDER BY
          CASE WHEN :sort = 'added_asc' THEN w.addedAt END ASC,
          CASE WHEN :sort = 'title_asc' THEN LOWER(w.title) END ASC,
          CASE WHEN :sort = 'title_desc' THEN LOWER(w.title) END DESC,
          CASE WHEN :sort = 'offline_first' THEN (CASE WHEN w.offlineAttachments = 1 OR w.id IN (SELECT id FROM orphan_ids) THEN 1 ELSE 0 END) END DESC,
          w.addedAt DESC
        """,
    )
    fun pagingWorksWithoutProgress(
        hasOrphanOffline: Boolean,
        orphanOfflineIds: List<String>,
        favoriteOnly: Boolean,
        offlineOnly: Boolean,
        series: String?,
        sourceId: String? = null,
        artistFilter: String? = null,
        tagFilter: String? = null,
        hasSubtitlesOnly: Boolean = false,
        ftsQuery: String? = null,
        likePattern: String? = null,
        sort: String,
    ): PagingSource<Int, WorkEntity>

    @Query(
        """
        WITH orphan_ids(id) AS (
            SELECT id FROM works WHERE :hasOrphanOffline = 1 AND id IN (:orphanOfflineIds)
            UNION
            SELECT workId FROM orphan_offline_cache
        )
        SELECT w.* FROM works w
        WHERE (w.sourceId IS NOT NULL OR w.offlineAttachments = 1 OR w.id IN (SELECT id FROM orphan_ids))
          AND (:favoriteOnly = 0 OR w.favorite = 1)
          AND (:offlineOnly = 0 OR w.offlineAttachments = 1 OR w.id IN (SELECT id FROM orphan_ids))
          AND (:series IS NULL OR w.series = :series)
          AND (:sourceId IS NULL OR w.sourceId = :sourceId)
          AND (:artistFilter IS NULL OR w.artist LIKE :artistFilter ESCAPE '\' OR w.searchMetadata LIKE :artistFilter ESCAPE '\')
          AND (:tagFilter IS NULL OR w.userTags LIKE :tagFilter ESCAPE '\' OR w.searchMetadata LIKE :tagFilter ESCAPE '\')
          AND (:hasSubtitlesOnly = 0 OR EXISTS (SELECT 1 FROM attachments a WHERE a.workId = w.id AND a.kind = 'subtitle'))
          AND (
              (:ftsQuery IS NULL AND :likePattern IS NULL)
              OR (
                  :ftsQuery IS NOT NULL
                  AND (
                      w.rowid IN (SELECT docid FROM works_fts WHERE works_fts MATCH :ftsQuery)
                      OR w.id IN (
                          SELECT t.workId FROM tracks t
                          JOIN tracks_fts ON t.rowid = tracks_fts.docid
                          WHERE tracks_fts MATCH :ftsQuery
                      )
                      OR w.id IN (
                          SELECT a.workId FROM attachments a
                          JOIN attachments_fts ON a.rowid = attachments_fts.docid
                          WHERE attachments_fts MATCH :ftsQuery
                      )
                  )
              )
              OR (
                  :likePattern IS NOT NULL
                  AND (
                      w.title LIKE :likePattern ESCAPE '\'
                      OR w.rj LIKE :likePattern ESCAPE '\'
                      OR w.artist LIKE :likePattern ESCAPE '\'
                      OR w.originalTitle LIKE :likePattern ESCAPE '\'
                      OR w.searchMetadata LIKE :likePattern ESCAPE '\'
                      OR w.userTags LIKE :likePattern ESCAPE '\'
                      OR EXISTS (
                          SELECT 1 FROM tracks t
                          WHERE t.workId = w.id AND (t.title LIKE :likePattern ESCAPE '\' OR t.fileName LIKE :likePattern ESCAPE '\')
                      )
                      OR EXISTS (
                          SELECT 1 FROM attachments a
                          WHERE a.workId = w.id AND a.fileName LIKE :likePattern ESCAPE '\'
                      )
                  )
              )
          )
        ORDER BY w.addedAt DESC
        """,
    )
    fun pagingWorksAddedDesc(
        hasOrphanOffline: Boolean,
        orphanOfflineIds: List<String>,
        favoriteOnly: Boolean,
        offlineOnly: Boolean,
        series: String?,
        sourceId: String? = null,
        artistFilter: String? = null,
        tagFilter: String? = null,
        hasSubtitlesOnly: Boolean = false,
        ftsQuery: String? = null,
        likePattern: String? = null,
    ): PagingSource<Int, WorkEntity>

    @Query(
        """
        WITH orphan_ids(id) AS (
            SELECT id FROM works WHERE :hasOrphanOffline = 1 AND id IN (:orphanOfflineIds)
            UNION
            SELECT workId FROM orphan_offline_cache
        )
        SELECT w.* FROM works w
        WHERE (w.sourceId IS NOT NULL OR w.offlineAttachments = 1 OR w.id IN (SELECT id FROM orphan_ids))
          AND (:favoriteOnly = 0 OR w.favorite = 1)
          AND (:offlineOnly = 0 OR w.offlineAttachments = 1 OR w.id IN (SELECT id FROM orphan_ids))
          AND (:series IS NULL OR w.series = :series)
          AND (:sourceId IS NULL OR w.sourceId = :sourceId)
          AND (:artistFilter IS NULL OR w.artist LIKE :artistFilter ESCAPE '\' OR w.searchMetadata LIKE :artistFilter ESCAPE '\')
          AND (:tagFilter IS NULL OR w.userTags LIKE :tagFilter ESCAPE '\' OR w.searchMetadata LIKE :tagFilter ESCAPE '\')
          AND (:hasSubtitlesOnly = 0 OR EXISTS (SELECT 1 FROM attachments a WHERE a.workId = w.id AND a.kind = 'subtitle'))
          AND (
              (:ftsQuery IS NULL AND :likePattern IS NULL)
              OR (
                  :ftsQuery IS NOT NULL
                  AND (
                      w.rowid IN (SELECT docid FROM works_fts WHERE works_fts MATCH :ftsQuery)
                      OR w.id IN (
                          SELECT t.workId FROM tracks t
                          JOIN tracks_fts ON t.rowid = tracks_fts.docid
                          WHERE tracks_fts MATCH :ftsQuery
                      )
                      OR w.id IN (
                          SELECT a.workId FROM attachments a
                          JOIN attachments_fts ON a.rowid = attachments_fts.docid
                          WHERE attachments_fts MATCH :ftsQuery
                      )
                  )
              )
              OR (
                  :likePattern IS NOT NULL
                  AND (
                      w.title LIKE :likePattern ESCAPE '\'
                      OR w.rj LIKE :likePattern ESCAPE '\'
                      OR w.artist LIKE :likePattern ESCAPE '\'
                      OR w.originalTitle LIKE :likePattern ESCAPE '\'
                      OR w.searchMetadata LIKE :likePattern ESCAPE '\'
                      OR w.userTags LIKE :likePattern ESCAPE '\'
                      OR EXISTS (
                          SELECT 1 FROM tracks t
                          WHERE t.workId = w.id AND (t.title LIKE :likePattern ESCAPE '\' OR t.fileName LIKE :likePattern ESCAPE '\')
                      )
                      OR EXISTS (
                          SELECT 1 FROM attachments a
                          WHERE a.workId = w.id AND a.fileName LIKE :likePattern ESCAPE '\'
                      )
                  )
              )
          )
        ORDER BY w.addedAt ASC
        """,
    )
    fun pagingWorksAddedAsc(
        hasOrphanOffline: Boolean,
        orphanOfflineIds: List<String>,
        favoriteOnly: Boolean,
        offlineOnly: Boolean,
        series: String?,
        sourceId: String? = null,
        artistFilter: String? = null,
        tagFilter: String? = null,
        hasSubtitlesOnly: Boolean = false,
        ftsQuery: String? = null,
        likePattern: String? = null,
    ): PagingSource<Int, WorkEntity>

    @Query("SELECT workId, COUNT(*) AS count FROM tracks GROUP BY workId")
    fun observeWorkTrackCounts(): Flow<List<WorkTrackCount>>

    @Query(
        """
        SELECT tracks.id, tracks.workId FROM tracks
        INNER JOIN works ON works.id = tracks.workId
        WHERE works.sourceId IS NULL AND works.offlineAttachments = 0
        """,
    )
    fun observeOrphanTrackWorkPairs(): Flow<List<TrackWorkPair>>

    @Query(
        """
        SELECT
            p.workId AS workId,
            p.trackId AS trackId,
            p.positionMs AS positionMs,
            p.updatedAt AS updatedAt,
            COUNT(t.id) AS trackCount,
            SUM(CASE WHEN t.durationMs > 0 THEN 1 ELSE 0 END) AS knownDurationCount,
            SUM(CASE WHEN t.durationMs > 0 THEN t.durationMs ELSE 0 END) AS totalDurationMs,
            cur.durationMs AS currentTrackDurationMs,
            SUM(CASE WHEN (t.`order` < cur.`order` OR (t.`order` = cur.`order` AND (t.relativePath < cur.relativePath OR (t.relativePath = cur.relativePath AND t.id < cur.id)))) THEN 1 ELSE 0 END) AS trackIndex,
            SUM(CASE WHEN (t.`order` < cur.`order` OR (t.`order` = cur.`order` AND (t.relativePath < cur.relativePath OR (t.relativePath = cur.relativePath AND t.id < cur.id)))) AND t.durationMs > 0 THEN t.durationMs ELSE 0 END) AS beforeDurationMs
        FROM progress p
        INNER JOIN tracks cur ON cur.id = p.trackId AND cur.workId = p.workId
        INNER JOIN tracks t ON t.workId = p.workId
            AND t.bonus = cur.bonus
            AND t.parentDir = cur.parentDir
        GROUP BY p.workId
        ORDER BY p.updatedAt DESC
        """,
    )
    fun observeWorkProgressSummaries(): Flow<List<WorkProgressSummary>>

    @Query("SELECT DISTINCT workId FROM attachments WHERE kind = 'subtitle'")
    fun observeSubtitleWorkIds(): Flow<List<String>>

    @Transaction
    @Query("SELECT * FROM works WHERE id = :id")
    fun observeDetails(id: String): Flow<WorkDetails?>

    @Transaction
    @Query("SELECT * FROM works WHERE id = :id")
    suspend fun details(id: String): WorkDetails?

    @Query(
        """
        SELECT works.id FROM works
        JOIN works_fts ON works.rowid = works_fts.docid
        WHERE works_fts MATCH :ftsQuery
        UNION
        SELECT tracks.workId FROM tracks
        JOIN tracks_fts ON tracks.rowid = tracks_fts.docid
        WHERE tracks_fts MATCH :ftsQuery
        UNION
        SELECT attachments.workId FROM attachments
        JOIN attachments_fts ON attachments.rowid = attachments_fts.docid
        WHERE attachments_fts MATCH :ftsQuery
        """,
    )
    suspend fun searchWorkIdsFts(ftsQuery: String): List<String>

    @Query(
        """
        SELECT id FROM works
        WHERE title LIKE :pattern ESCAPE '\'
           OR rj LIKE :pattern ESCAPE '\'
           OR artist LIKE :pattern ESCAPE '\'
           OR originalTitle LIKE :pattern ESCAPE '\'
           OR searchMetadata LIKE :pattern ESCAPE '\'
           OR userTags LIKE :pattern ESCAPE '\'
        UNION
        SELECT workId FROM tracks
        WHERE title LIKE :pattern ESCAPE '\'
           OR fileName LIKE :pattern ESCAPE '\'
        UNION
        SELECT workId FROM attachments
        WHERE fileName LIKE :pattern ESCAPE '\'
        """,
    )
    suspend fun searchWorkIds(pattern: String): List<String>

    @Query("SELECT * FROM works WHERE id = :id") suspend fun work(id: String): WorkEntity?

    @Query("SELECT * FROM works WHERE coverId = :id LIMIT 1")
    suspend fun workByCover(id: String): WorkEntity?

    @Query("SELECT * FROM works WHERE sourceId = :sourceId")
    suspend fun sourceWorks(sourceId: String): List<WorkEntity>

    @Query("SELECT id FROM works WHERE sourceId = :sourceId")
    suspend fun sourceWorkIds(sourceId: String): List<String>

    @Query("SELECT * FROM works") suspend fun allWorks(): List<WorkEntity>

    @Query(
        "SELECT * FROM works WHERE rj = UPPER(:rj) AND (sourceId IS NOT NULL OR offlineAttachments = 1 OR EXISTS(SELECT 1 FROM tracks WHERE workId = works.id)) LIMIT 1",
    )
    suspend fun workByRj(rj: String): WorkEntity?

    @Query(
        "SELECT * FROM works WHERE favorite = 1 AND (sourceId IS NOT NULL OR offlineAttachments = 1 OR EXISTS(SELECT 1 FROM tracks WHERE workId = works.id)) ORDER BY addedAt DESC LIMIT :limit",
    )
    suspend fun favoriteWorks(limit: Int): List<WorkEntity>

    @Query(
        "SELECT sourceId, COUNT(*) AS count FROM works WHERE sourceId IS NOT NULL GROUP BY sourceId",
    )
    fun observeWorkCountsBySource(): Flow<List<SourceWorkCount>>

    @Query("UPDATE works SET favorite = :favorite WHERE id = :id")
    suspend fun setFavorite(id: String, favorite: Boolean)

    @Query(
        "SELECT * FROM works WHERE offlineAttachments = 1 OR (sourceId IS NULL AND EXISTS(SELECT 1 FROM tracks WHERE workId = works.id)) ORDER BY addedAt DESC LIMIT :limit",
    )
    suspend fun offlineWorks(limit: Int): List<WorkEntity>

    @Query(
        "SELECT DISTINCT coverId FROM works WHERE coverId IN (:assetIds) AND offlineAttachments = 1 AND id != :excludingWork",
    )
    suspend fun referencedOfflineCovers(assetIds: List<String>, excludingWork: String): List<String>

    @Query(
        "SELECT DISTINCT coverId FROM works WHERE coverId IN (:assetIds) AND id != :excludingWork",
    )
    suspend fun referencedCovers(assetIds: List<String>, excludingWork: String): List<String>

    @Query("DELETE FROM progress WHERE trackId IN (:trackIds)")
    suspend fun deleteProgressForTracks(trackIds: List<String>)

    @Query("DELETE FROM bookmarks WHERE trackId IN (:trackIds)")
    suspend fun deleteBookmarksForTracks(trackIds: List<String>)

    @Query("DELETE FROM playlist_items WHERE playlistId = :playlistId")
    suspend fun deletePlaylistItemsForPlaylist(playlistId: String)

    @Query(
        "SELECT EXISTS(SELECT 1 FROM works WHERE coverId = :assetId AND offlineAttachments = 1 AND id != :excludingWork)",
    )
    suspend fun otherOfflineCover(assetId: String, excludingWork: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM works WHERE coverId = :assetId AND id != :excludingWork)")
    suspend fun otherCover(assetId: String, excludingWork: String): Boolean

    @Query(
        """
        SELECT id AS workId, coverId, offlineAttachments
        FROM works
        WHERE coverId IN (:assetIds)
        """,
    )
    suspend fun referencedCoverWorks(assetIds: List<String>): List<WorkCoverRef>

    @Upsert suspend fun putWorks(works: List<WorkEntity>)

    @Upsert suspend fun putTracks(tracks: List<TrackEntity>)

    @Upsert suspend fun putAttachments(attachments: List<AttachmentEntity>)

    @Query("DELETE FROM works WHERE id = :workId") suspend fun deleteWork(workId: String)

    @Query("DELETE FROM tracks WHERE id IN (:ids)") suspend fun deleteTracks(ids: List<String>)

    @Query("DELETE FROM attachments WHERE id IN (:ids)")
    suspend fun deleteAttachments(ids: List<String>)

    @Query(
        "UPDATE track_state SET primarySubtitleId = NULL WHERE primarySubtitleId IN (:attachmentIds)",
    )
    suspend fun clearPrimarySubtitleRefs(attachmentIds: List<String>)

    @Query(
        "UPDATE track_state SET secondarySubtitleId = NULL WHERE secondarySubtitleId IN (:attachmentIds)",
    )
    suspend fun clearSecondarySubtitleRefs(attachmentIds: List<String>)

    @Query("UPDATE tracks SET subtitleId = NULL WHERE subtitleId IN (:attachmentIds)")
    suspend fun clearTrackSubtitleRefs(attachmentIds: List<String>)

    @Query("UPDATE tracks SET scriptId = NULL WHERE scriptId IN (:attachmentIds)")
    suspend fun clearTrackScriptRefs(attachmentIds: List<String>)

    @Query("DELETE FROM tracks WHERE workId = :workId") suspend fun deleteWorkTracks(workId: String)

    @Query("SELECT * FROM tracks WHERE id = :id") suspend fun track(id: String): TrackEntity?

    @Query("SELECT * FROM attachments WHERE id = :id")
    suspend fun attachment(id: String): AttachmentEntity?

    @Query("SELECT * FROM tracks WHERE id IN (:ids)")
    suspend fun tracksByIds(ids: List<String>): List<TrackEntity>

    @Query("SELECT * FROM attachments WHERE id IN (:ids)")
    suspend fun attachmentsByIds(ids: List<String>): List<AttachmentEntity>

    @Query("SELECT * FROM works WHERE id IN (:ids)")
    suspend fun worksByIds(ids: List<String>): List<WorkEntity>

    @Query("SELECT * FROM tracks WHERE workId = :workId")
    suspend fun tracksForWork(workId: String): List<TrackEntity>

    @Query("SELECT * FROM tracks WHERE workId IN (:workIds)")
    suspend fun tracksForWorks(workIds: List<String>): List<TrackEntity>

    @Query("SELECT * FROM attachments WHERE workId IN (:workIds)")
    suspend fun attachmentsForWorks(workIds: List<String>): List<AttachmentEntity>

    @Query("UPDATE tracks SET durationMs = :duration WHERE id = :id AND durationMs != :duration")
    suspend fun updateDuration(id: String, duration: Long)

    @Query("UPDATE tracks SET subtitleId = :subtitleId WHERE id = :trackId")
    suspend fun updateTrackSubtitleId(trackId: String, subtitleId: String?)

    @Query("SELECT subtitleId FROM tracks WHERE id = :id")
    fun observeTrackSubtitleId(id: String): Flow<String?>

    @Query("SELECT volumeOffsetDb FROM works WHERE id = :id")
    fun observeWorkVolumeOffset(id: String): Flow<Float?>

    @Query("UPDATE works SET favorite = NOT favorite WHERE id = :id")
    suspend fun toggleFavorite(id: String)

    @Query("UPDATE works SET favorite = NOT favorite WHERE id IN (:ids)")
    suspend fun toggleFavorites(ids: List<String>): Int

    @Query("UPDATE works SET title = :title, artist = :artist WHERE id = :id")
    suspend fun updateWorkIdentity(id: String, title: String, artist: String)

    @Query("UPDATE works SET userTags = :userTags WHERE id = :id")
    suspend fun updateWorkTags(id: String, userTags: String)

    @Query("UPDATE works SET volumeOffsetDb = :volumeOffsetDb WHERE id = :id")
    suspend fun updateWorkVolumeOffset(id: String, volumeOffsetDb: Float)

    @Query("UPDATE works SET searchMetadata = :searchMetadata WHERE id = :id")
    suspend fun updateWorkSearchMetadata(id: String, searchMetadata: String)

    @Query("UPDATE works SET coverId = :coverId WHERE id = :id")
    suspend fun updateWorkCover(id: String, coverId: String): Int

    @Query("UPDATE works SET offlineAttachments = :ready WHERE id = :id")
    suspend fun attachmentsReady(id: String, ready: Boolean)

    @Query("SELECT * FROM track_state") fun observeTrackStates(): Flow<List<TrackStateEntity>>

    @Query("SELECT * FROM track_state WHERE trackId = :trackId")
    fun observeTrackState(trackId: String): Flow<TrackStateEntity?>

    @Query("SELECT * FROM track_state") suspend fun allTrackStates(): List<TrackStateEntity>

    @Query("SELECT * FROM track_state WHERE trackId = :trackId")
    suspend fun trackState(trackId: String): TrackStateEntity?

    @Query("SELECT * FROM track_state WHERE trackId IN (:trackIds)")
    suspend fun trackStatesByIds(trackIds: List<String>): List<TrackStateEntity>

    @Upsert suspend fun putTrackState(state: TrackStateEntity)

    @Upsert suspend fun putTrackStates(states: List<TrackStateEntity>)

    @Query(
        """
        INSERT OR REPLACE INTO track_state (
            trackId,
            positionMs,
            subtitleOffsetMs,
            primarySubtitleId,
            secondarySubtitleId,
            updatedAt
        )
        SELECT
            t.id,
            CASE WHEN :updatePos = 1 THEN :positionMs ELSE COALESCE(ts.positionMs, 0) END,
            CASE WHEN :updateOffset = 1 THEN :offsetMs ELSE COALESCE(ts.subtitleOffsetMs, 0) END,
            CASE WHEN :updateSubs = 1 THEN :primaryId ELSE ts.primarySubtitleId END,
            CASE WHEN :updateSubs = 1 THEN :secondaryId ELSE ts.secondarySubtitleId END,
            :updatedAt
        FROM tracks t
        LEFT JOIN track_state ts ON ts.trackId = t.id
        WHERE t.id = :trackId
        """,
    )
    suspend fun upsertTrackStatePartial(
        trackId: String,
        positionMs: Long,
        offsetMs: Long,
        primaryId: String?,
        secondaryId: String?,
        updatedAt: Long,
        updatePos: Boolean,
        updateOffset: Boolean,
        updateSubs: Boolean,
    )

    suspend fun upsertTrackPosition(trackId: String, positionMs: Long, updatedAt: Long) =
        upsertTrackStatePartial(trackId, positionMs, 0, null, null, updatedAt, true, false, false)

    suspend fun upsertTrackSubtitleOffset(trackId: String, offsetMs: Long, updatedAt: Long) =
        upsertTrackStatePartial(trackId, 0, offsetMs, null, null, updatedAt, false, true, false)

    suspend fun upsertTrackSubtitleSelection(
        trackId: String,
        primaryId: String?,
        secondaryId: String?,
        updatedAt: Long,
    ) =
        upsertTrackStatePartial(
            trackId,
            0,
            0,
            primaryId,
            secondaryId,
            updatedAt,
            false,
            false,
            true,
        )

    suspend fun upsertTrackStateIfValid(
        trackId: String,
        positionMs: Long,
        offsetMs: Long,
        primaryId: String?,
        secondaryId: String?,
        updatedAt: Long,
    ) =
        upsertTrackStatePartial(
            trackId,
            positionMs,
            offsetMs,
            primaryId,
            secondaryId,
            updatedAt,
            true,
            true,
            true,
        )

    @Query("SELECT * FROM progress ORDER BY updatedAt DESC")
    fun observeProgress(): Flow<List<ProgressEntity>>

    @Query("SELECT * FROM progress ORDER BY updatedAt DESC")
    suspend fun allProgress(): List<ProgressEntity>

    @Query(
        """
        SELECT * FROM progress
        WHERE EXISTS (SELECT 1 FROM tracks WHERE tracks.id = progress.trackId AND tracks.workId = progress.workId)
        ORDER BY updatedAt DESC LIMIT :limit
        """,
    )
    suspend fun recentProgress(limit: Int): List<ProgressEntity>

    @Query(
        """
        SELECT * FROM progress
        WHERE EXISTS (SELECT 1 FROM tracks WHERE tracks.id = progress.trackId AND tracks.workId = progress.workId)
        ORDER BY updatedAt DESC LIMIT :limit
        """,
    )
    fun observeRecentProgress(limit: Int): Flow<List<ProgressEntity>>

    @Query(
        """
        SELECT * FROM progress
        WHERE EXISTS (SELECT 1 FROM tracks WHERE tracks.id = progress.trackId AND tracks.workId = progress.workId)
        ORDER BY updatedAt DESC LIMIT 1
        """,
    )
    fun observeLatestProgress(): Flow<ProgressEntity?>

    @Query("SELECT * FROM progress WHERE workId = :id")
    fun observeProgressForWork(id: String): Flow<ProgressEntity?>

    @Query("SELECT * FROM progress WHERE workId = :id")
    suspend fun progress(id: String): ProgressEntity?

    suspend fun latestProgress(): ProgressEntity? = recentProgress(1).firstOrNull()

    @Upsert suspend fun saveProgress(progress: ProgressEntity)

    @Upsert suspend fun saveProgressBatch(entries: List<ProgressEntity>)

    @Query(
        """
        INSERT OR REPLACE INTO progress (workId, trackId, positionMs, updatedAt)
        SELECT :workId, :trackId, :positionMs, :updatedAt
        WHERE EXISTS (SELECT 1 FROM tracks WHERE id = :trackId AND workId = :workId)
        """,
    )
    suspend fun saveProgressIfValid(
        workId: String,
        trackId: String,
        positionMs: Long,
        updatedAt: Long,
    )

    @Transaction
    suspend fun saveProgressAndTrackPosition(
        workId: String,
        trackId: String,
        positionMs: Long,
        updatedAt: Long,
    ) {
        saveProgressIfValid(workId, trackId, positionMs, updatedAt)
        if (positionMs > 0L) {
            upsertTrackPosition(trackId, positionMs, updatedAt)
        }
    }

    @Query("SELECT * FROM bookmarks ORDER BY positionMs")
    fun observeBookmarks(): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks ORDER BY positionMs")
    suspend fun allBookmarks(): List<BookmarkEntity>

    @Query("SELECT * FROM bookmarks WHERE workId = :workId ORDER BY positionMs")
    fun observeBookmarksForWork(workId: String): Flow<List<BookmarkEntity>>

    @Upsert suspend fun saveBookmark(bookmark: BookmarkEntity)

    @Upsert suspend fun saveBookmarks(bookmarks: List<BookmarkEntity>)

    @Query("DELETE FROM bookmarks WHERE id = :id") suspend fun deleteBookmark(id: String)

    // Playlists
    @Query(
        """
        SELECT
            pl.id AS id,
            pl.name AS name,
            pl.updatedAt AS updatedAt,
            COUNT(pi.id) AS itemCount,
            (SELECT w.coverId FROM playlist_items pi2
             INNER JOIN works w ON w.id = pi2.workId
             WHERE pi2.playlistId = pl.id AND w.coverId IS NOT NULL
             ORDER BY pi2.position ASC LIMIT 1) AS coverId
        FROM playlists pl
        LEFT JOIN playlist_items pi ON pi.playlistId = pl.id
        GROUP BY pl.id
        ORDER BY pl.updatedAt DESC
        """,
    )
    fun observePlaylistSummaries(): Flow<List<PlaylistSummary>>

    @Query("SELECT * FROM playlists ORDER BY updatedAt DESC")
    suspend fun allPlaylists(): List<PlaylistEntity>

    @Upsert suspend fun putPlaylist(playlist: PlaylistEntity)

    @Query("UPDATE playlists SET name = :name, updatedAt = :updatedAt WHERE id = :id")
    suspend fun renamePlaylist(id: String, name: String, updatedAt: Long)

    @Query("UPDATE playlists SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touchPlaylist(id: String, updatedAt: Long)

    @Query("DELETE FROM playlists WHERE id = :id") suspend fun deletePlaylist(id: String)

    @Query("SELECT * FROM playlist_items WHERE playlistId = :playlistId ORDER BY position ASC")
    fun observePlaylistItems(playlistId: String): Flow<List<PlaylistItemEntity>>

    @Query("SELECT * FROM playlist_items WHERE playlistId = :playlistId ORDER BY position ASC")
    suspend fun playlistItems(playlistId: String): List<PlaylistItemEntity>

    @Query("SELECT * FROM playlist_items ORDER BY playlistId, position ASC")
    suspend fun allPlaylistItems(): List<PlaylistItemEntity>

    @Query("SELECT COALESCE(MAX(position), -1) FROM playlist_items WHERE playlistId = :playlistId")
    suspend fun maxPlaylistPosition(playlistId: String): Int

    @Upsert suspend fun putPlaylistItems(items: List<PlaylistItemEntity>)

    @Query("DELETE FROM playlist_items WHERE id = :id") suspend fun deletePlaylistItem(id: String)
}

@Database(
    entities =
        [
            SourceEntity::class,
            WorkEntity::class,
            WorkFtsEntity::class,
            TrackEntity::class,
            TrackFtsEntity::class,
            TrackStateEntity::class,
            AttachmentEntity::class,
            AttachmentFtsEntity::class,
            ProgressEntity::class,
            BookmarkEntity::class,
            DlsiteMetadataEntity::class,
            DlsitePurchaseEntity::class,
            PlaylistEntity::class,
            PlaylistItemEntity::class,
            OrphanOfflineCacheEntity::class,
        ],
    version = 6,
    exportSchema = true,
)
abstract class LibraryDatabase : RoomDatabase() {
    abstract fun library(): LibraryDao

    companion object {
        /**
         * Idempotent migration from v1 (both v0.5.0-rc.6 and fresh v0.5.0-rc.7 installs) to v2:
         * adds work search/tag/volume columns, rebuilds works_fts with updated columns/separators,
         * and creates playlists / playlist_items tables without losing existing user data.
         */
        val MIGRATION_1_2: Migration =
            object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    val existingColumns = buildSet {
                        db.query("PRAGMA table_info(`works`)").use { cursor ->
                            val nameIdx = cursor.getColumnIndex("name")
                            while (cursor.moveToNext()) {
                                if (nameIdx >= 0) add(cursor.getString(nameIdx))
                            }
                        }
                    }
                    if ("searchMetadata" !in existingColumns) {
                        db.execSQL(
                            "ALTER TABLE `works` ADD COLUMN `searchMetadata` TEXT NOT NULL DEFAULT ''",
                        )
                    }
                    if ("userTags" !in existingColumns) {
                        db.execSQL(
                            "ALTER TABLE `works` ADD COLUMN `userTags` TEXT NOT NULL DEFAULT ''",
                        )
                    }
                    if ("volumeOffsetDb" !in existingColumns) {
                        db.execSQL(
                            "ALTER TABLE `works` ADD COLUMN `volumeOffsetDb` REAL NOT NULL DEFAULT 0.0",
                        )
                    }
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_works_rj` ON `works` (`rj`)")
                    db.execSQL(
                        "DROP TRIGGER IF EXISTS `room_fts_content_sync_works_fts_BEFORE_UPDATE`",
                    )
                    db.execSQL(
                        "DROP TRIGGER IF EXISTS `room_fts_content_sync_works_fts_BEFORE_DELETE`",
                    )
                    db.execSQL(
                        "DROP TRIGGER IF EXISTS `room_fts_content_sync_works_fts_AFTER_UPDATE`",
                    )
                    db.execSQL(
                        "DROP TRIGGER IF EXISTS `room_fts_content_sync_works_fts_AFTER_INSERT`",
                    )
                    db.execSQL("DROP TABLE IF EXISTS `works_fts`")
                    db.execSQL(
                        "CREATE VIRTUAL TABLE IF NOT EXISTS `works_fts` USING FTS4(`title` TEXT NOT NULL, `rj` TEXT, `artist` TEXT NOT NULL, `originalTitle` TEXT NOT NULL, `searchMetadata` TEXT NOT NULL, `userTags` TEXT NOT NULL, tokenize=unicode61 `separators=_-./()[]【】「」『』,，、`, content=`works`)",
                    )
                    db.execSQL(
                        "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_works_fts_BEFORE_UPDATE BEFORE UPDATE ON `works` BEGIN DELETE FROM `works_fts` WHERE `docid`=OLD.`rowid`; END",
                    )
                    db.execSQL(
                        "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_works_fts_BEFORE_DELETE BEFORE DELETE ON `works` BEGIN DELETE FROM `works_fts` WHERE `docid`=OLD.`rowid`; END",
                    )
                    db.execSQL(
                        "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_works_fts_AFTER_UPDATE AFTER UPDATE ON `works` BEGIN INSERT INTO `works_fts`(`docid`, `title`, `rj`, `artist`, `originalTitle`, `searchMetadata`, `userTags`) VALUES (NEW.`rowid`, NEW.`title`, NEW.`rj`, NEW.`artist`, NEW.`originalTitle`, NEW.`searchMetadata`, NEW.`userTags`); END",
                    )
                    db.execSQL(
                        "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_works_fts_AFTER_INSERT AFTER INSERT ON `works` BEGIN INSERT INTO `works_fts`(`docid`, `title`, `rj`, `artist`, `originalTitle`, `searchMetadata`, `userTags`) VALUES (NEW.`rowid`, NEW.`title`, NEW.`rj`, NEW.`artist`, NEW.`originalTitle`, NEW.`searchMetadata`, NEW.`userTags`); END",
                    )
                    db.execSQL("INSERT INTO `works_fts`(`works_fts`) VALUES('rebuild')")
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `playlists` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                    )
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `playlist_items` (`id` TEXT NOT NULL, `playlistId` TEXT NOT NULL, `workId` TEXT NOT NULL, `trackId` TEXT NOT NULL, `position` INTEGER NOT NULL, `startMs` INTEGER, `endMs` INTEGER, `label` TEXT, `addedAt` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`playlistId`) REFERENCES `playlists`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`workId`) REFERENCES `works`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , FOREIGN KEY(`trackId`) REFERENCES `tracks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_playlist_items_playlistId_position` ON `playlist_items` (`playlistId`, `position`)",
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_playlist_items_workId` ON `playlist_items` (`workId`)",
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_playlist_items_trackId` ON `playlist_items` (`trackId`)",
                    )
                }
            }

        /**
         * Additive v2 -> v3 migration: adds series & attachment kind indices, normalizes RJ codes
         * to uppercase so index_works_rj is usable, purges dangling track references, and adds the
         * overflow cache table for unlimited orphan offline works.
         */
        val MIGRATION_2_3: Migration =
            object : Migration(2, 3) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_works_series` ON `works` (`series`)",
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_attachments_workId_kind` ON `attachments` (`workId`, `kind`)",
                    )
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `orphan_offline_cache` (`workId` TEXT NOT NULL, PRIMARY KEY(`workId`))",
                    )
                    db.execSQL(
                        "UPDATE `works` SET `rj` = UPPER(`rj`) WHERE `rj` IS NOT NULL AND `rj` != UPPER(`rj`)",
                    )
                    db.execSQL(
                        "DELETE FROM `progress` WHERE NOT EXISTS (SELECT 1 FROM `tracks` WHERE `tracks`.`id` = `progress`.`trackId`)",
                    )
                    db.execSQL(
                        "DELETE FROM `bookmarks` WHERE NOT EXISTS (SELECT 1 FROM `tracks` WHERE `tracks`.`id` = `bookmarks`.`trackId`)",
                    )
                }
            }

        /** Additive v3 -> v4 migration: adds trackId indices on progress and bookmarks tables. */
        val MIGRATION_3_4: Migration =
            object : Migration(3, 4) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_progress_trackId` ON `progress` (`trackId`)",
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_bookmarks_trackId` ON `bookmarks` (`trackId`)",
                    )
                }
            }

        /**
         * v4 -> v5 migration: adds composite sort index on dlsite_purchases and drops the redundant
         * single-column attachments(workId) index covered by (workId, kind).
         */
        val MIGRATION_4_5: Migration =
            object : Migration(4, 5) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("DROP INDEX IF EXISTS `index_dlsite_purchases_sourceId`")
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_dlsite_purchases_sourceId_purchasedAt_workno` ON `dlsite_purchases` (`sourceId`, `purchasedAt`, `workno`)",
                    )
                    db.execSQL("DROP INDEX IF EXISTS `index_attachments_workId`")
                }
            }
        /**
         * v5 -> v6 migration (idempotent): adds indexed `tracks.parentDir` column to replace
         * unindexable `substr()` joins in progress/listen queries, plus covering indices for
         * favorites, offline, per-source recency, and subtitle attachment lookup.
         */
        val MIGRATION_5_6: Migration =
            object : Migration(5, 6) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    val trackColumns = buildSet {
                        db.query("PRAGMA table_info(`tracks`)").use { cursor ->
                            val nameIdx = cursor.getColumnIndex("name")
                            while (cursor.moveToNext()) {
                                if (nameIdx >= 0) add(cursor.getString(nameIdx))
                            }
                        }
                    }
                    if ("parentDir" !in trackColumns) {
                        db.execSQL(
                            "ALTER TABLE `tracks` ADD COLUMN `parentDir` TEXT NOT NULL DEFAULT ''",
                        )
                    }
                    db.execSQL(
                        """
                        UPDATE `tracks`
                        SET `parentDir` = CASE
                            WHEN length(`relativePath`) > length(`fileName`)
                            THEN substr(`relativePath`, 1, length(`relativePath`) - length(`fileName`))
                            ELSE ''
                        END
                        """,
                    )
                    db.execSQL("DROP INDEX IF EXISTS `index_works_sourceId`")
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_works_sourceId_addedAt` ON `works` (`sourceId`, `addedAt`)",
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_works_favorite_addedAt` ON `works` (`favorite`, `addedAt`)",
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_works_offlineAttachments_addedAt` ON `works` (`offlineAttachments`, `addedAt`)",
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_attachments_kind_workId` ON `attachments` (`kind`, `workId`)",
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_tracks_workId_bonus_parentDir_order` ON `tracks` (`workId`, `bonus`, `parentDir`, `order`)",
                    )
                }
            }
    }
}
