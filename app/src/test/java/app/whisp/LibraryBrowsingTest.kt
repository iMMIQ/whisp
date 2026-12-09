// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp

import androidx.media3.common.util.UnstableApi
import androidx.room.Room
import app.whisp.data.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapNotNull
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class LibraryBrowsingTest {
    private fun createTestStore(scope: CoroutineScope): Pair<LibraryDatabase, LibraryStore> {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, LibraryDatabase::class.java).build()
        val tempDir =
            File(context.cacheDir, "library-browsing-test-${UUID.randomUUID()}").apply {
                mkdirs()
            }
        val http = OkHttpClient()
        val secrets = SecretStore()
        val diagnostics = DlsiteDiagnostics(context)
        val sources =
            SourceRegistry(
                context = context,
                scope = scope,
                dao = db.library(),
                secrets = secrets,
                httpProvider = { http },
                onlineHttpProvider = { http },
                dlsiteDiagnosticsProvider = { diagnostics },
            )
        val media =
            MediaSourceRouting(
                context = context,
                scope = scope,
                sources = sources,
                headersFor = { emptyMap() },
                storageChanged = {},
                streamingCacheMiBUpdates = flowOf(128),
                wifiOnlyDownloadsUpdates = flowOf(true),
                messages = kotlinx.coroutines.flow.MutableSharedFlow(extraBufferCapacity = 4),
            )
        val store =
            LibraryStore(
                context = context,
                scope = scope,
                database = db,
                sources = sources,
                media = media,
                offlineDir = File(tempDir, "offline"),
                customArtworkDir = File(tempDir, "custom-artwork"),
                storageChanged = {},
            )
        return db to store
    }

    @Test
    fun pagedWorksCachesSharedFlowWithReplayAcrossResubscriptionAndEvictsLru() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val (db, store) = createTestStore(scope)
        try {
            val works =
                (1..80).map { i ->
                    WorkEntity(
                        id = "w-$i",
                        rj = "RJ%06d".format(i),
                        title = "Work %02d".format(i),
                        originalTitle = "Work %02d".format(i),
                        addedAt = i.toLong(),
                        offlineAttachments = true,
                    )
                }
            db.library().putWorks(works)

            val filter = LibraryQueryFilter()
            val flow1 = store.pagedWorks(filter, LibrarySort.ADDED_DESC)
            val flow2 = store.pagedWorks(filter, LibrarySort.ADDED_DESC)
            assertSame("Same filter+sort must reuse cached paging flow", flow1, flow2)
            assertTrue("Paged flow must be cachedIn SharedFlow", flow1 is SharedFlow<*>)

            // Simulate LibraryPage collecting, then leaving composition (Detail navigation).
            val firstEmission = withTimeout(5_000L) { flow1.first() }
            assertNotNull(firstEmission)
            val shared = flow1 as SharedFlow<*>
            assertTrue(
                "Cached paging flow must keep replayCache populated after collector leaves",
                shared.replayCache.isNotEmpty(),
            )

            // Distinct filter/sort keys produce distinct flows and evict cleanly beyond 6 entries.
            val otherSort = store.pagedWorks(filter, LibrarySort.TITLE_ASC)
            assertNotSame(flow1, otherSort)
            repeat(8) { idx ->
                val f =
                    store.pagedWorks(LibraryQueryFilter(query = "q$idx"), LibrarySort.ADDED_DESC)
                assertTrue(f is SharedFlow<*>)
            }
            val recreated = store.pagedWorks(filter, LibrarySort.ADDED_DESC)
            assertNotSame("Evicted LRU entry should be recreated cleanly", flow1, recreated)
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun dlsitePurchasesStateStartsNullAndRetainsLastListAcrossResubscription() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val (db, store) = createTestStore(scope)
        try {
            val sourceId = "dlsite-src-1"
            db.library()
                .putSource(
                    SourceEntity(
                        sourceId,
                        "DLsite",
                        SourceKind.DLSITE.raw,
                        "https://play.dlsite.com/",
                    ),
                )
            val owned =
                DlsiteOwnedWork(
                    workno = "RJ123456",
                    title = "Owned Audio",
                    artist = "VA",
                    circle = "Circle",
                    coverUrl = null,
                    purchasedAt = 1000L,
                )
            db.library()
                .putDlsitePurchases(
                    listOf(
                        DlsitePurchaseEntity(
                            sourceId = sourceId,
                            workno = owned.workno,
                            purchasedAt = owned.purchasedAt,
                            snapshot = owned.encode(),
                        ),
                    ),
                )

            val state1 = store.dlsitePurchasesState(sourceId)
            val state2 = store.dlsitePurchasesState(sourceId)
            assertSame(state1, state2)
            assertNull(
                "Initial value before Room emission must be null, not emptyList",
                state1.value,
            )

            val loaded = withTimeout(5_000L) { state1.mapNotNull { it }.first() }
            assertEquals(listOf("RJ123456"), loaded.map { it.workno })
            // Even after collector stops, StateFlow retains the list synchronously for frame 1
            // back.
            assertEquals(listOf("RJ123456"), state1.value?.map { it.workno })
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun resumeWorkCacheTracksLoadsAndDeletes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val (db, store) = createTestStore(scope)
        try {
            val work =
                WorkEntity(
                    id = "resume-w1",
                    rj = "RJ999999",
                    title = "Resume Work",
                    originalTitle = "Resume Work",
                    offlineAttachments = true,
                )
            db.library().putWorks(listOf(work))
            assertNull(store.cachedResumeWork(work.id))
            val loaded = store.loadResumeWork(work.id)
            assertEquals(work, loaded)
            assertEquals(work, store.cachedResumeWork(work.id))

            db.library().deleteWork(work.id)
            assertNull(store.loadResumeWork(work.id))
            assertNull(store.cachedResumeWork(work.id))
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun libraryLayoutPersistsInBackupAndLegacySnapshotDefaultsToGrid() {
        val snapshot = WhispBackupSnapshot(settings = Settings(libraryLayout = LibraryLayout.LIST))
        val encoded = LibraryBackup.encode(snapshot)
        val decoded = LibraryBackup.decode(encoded)
        assertEquals(LibraryLayout.LIST, decoded.settings.libraryLayout)

        // Legacy snapshot JSON without libraryLayout field must safely fall back to GRID.
        val legacyJson = """{"version":2,"settings":{"librarySort":"recent"}}"""
        val legacyDecoded = LibraryBackup.decode(legacyJson)
        assertEquals(LibraryLayout.GRID, legacyDecoded.settings.libraryLayout)
        assertEquals(LibrarySort.RECENT, legacyDecoded.settings.librarySort)
    }
}
