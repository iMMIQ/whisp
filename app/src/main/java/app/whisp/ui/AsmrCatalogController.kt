// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import app.whisp.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class AsmrCatalogState(
    val items: List<AsmrWork> = emptyList(),
    val page: Int = 0,
    val hasMore: Boolean = true,
    val totalCount: Int? = null,
    val refreshing: Boolean = false,
    val refreshError: String? = null,
    val authRequired: Boolean = false,
    val appending: Boolean = false,
    val appendError: String? = null,
)

/** Stateful page controller for ASMR.ONE catalog, review, and playlist feeds. */
class AsmrCatalogController(
    private val scope: CoroutineScope,
    private val fetchPage: suspend (AsmrQuery, Int) -> AsmrPage,
    private val rememberSearch: suspend (String) -> Unit = {},
) {
    val query = MutableStateFlow<AsmrQuery?>(null)
    val state = MutableStateFlow(AsmrCatalogState())
    val facets = MutableStateFlow<List<AsmrFacet>>(emptyList())

    private var refreshJob: Job? = null
    private var appendJob: Job? = null
    private val knownFacets = LinkedHashSet<AsmrFacet>()

    fun cancelPending(clearState: Boolean = false) {
        refreshJob?.cancel()
        refreshJob = null
        appendJob?.cancel()
        appendJob = null
        if (clearState) {
            state.value = AsmrCatalogState()
        } else {
            state.update { it.copy(refreshing = false, appending = false) }
        }
    }

    fun reset() {
        refreshJob?.cancel()
        refreshJob = null
        appendJob?.cancel()
        appendJob = null
        query.value = null
        state.value = AsmrCatalogState()
        knownFacets.clear()
        facets.value = emptyList()
    }

    fun submit(next: AsmrQuery) {
        val previous = query.value
        if (previous != null && previous.sourceId != next.sourceId) {
            knownFacets.clear()
            facets.value = emptyList()
        }
        query.value = next
        if (next.mode == AsmrQueryMode.CATALOG && next.text.isNotBlank()) {
            scope.launch { rememberSearch(next.text) }
        }
        refresh(clearItems = previous != next)
    }

    /** Switches the active query without starting a request and cancels any in-flight work. */
    fun selectWithoutLoad(next: AsmrQuery) {
        val previous = query.value
        if (previous != null && previous.sourceId != next.sourceId) {
            knownFacets.clear()
            facets.value = emptyList()
        }
        refreshJob?.cancel()
        refreshJob = null
        appendJob?.cancel()
        appendJob = null
        query.value = next
        state.value = AsmrCatalogState(hasMore = false)
    }

    fun refresh(clearItems: Boolean = false) {
        val active = query.value ?: return
        refreshJob?.cancel()
        refreshJob = null
        appendJob?.cancel()
        appendJob = null
        state.update {
            if (clearItems) AsmrCatalogState(refreshing = true)
            else
                it.copy(
                    refreshing = true,
                    refreshError = null,
                    authRequired = false,
                    appending = false,
                    appendError = null,
                )
        }
        refreshJob = scope.launch {
            val currentJob = coroutineContext[Job]
            try {
                val page = withContext(Dispatchers.IO) { fetchPage(active, 1) }
                if (refreshJob !== currentJob) return@launch
                recordFacets(page.works)
                state.value =
                    AsmrCatalogState(
                        items = page.works,
                        page = 1,
                        hasMore = page.hasMore,
                        totalCount = page.totalCount,
                        refreshing = false,
                    )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (refreshJob !== currentJob) return@launch
                state.update {
                    it.copy(
                        refreshing = false,
                        refreshError = e.message ?: "连接失败",
                        authRequired = e is AsmrAuthRequiredException,
                    )
                }
            }
        }
    }

    fun resetUserScopedModeAndRefresh(
        clearItems: Boolean = true,
        resetPlaylist: Boolean = true,
        resetReviews: Boolean = true,
    ) {
        val active = query.value ?: return
        val shouldReset = (resetPlaylist && active.isPlaylist) || (resetReviews && active.isReviews)
        if (shouldReset) {
            query.value =
                active.copy(
                    mode = AsmrQueryMode.CATALOG,
                    reviewFilter = "",
                    playlistId = "",
                    playlistName = "",
                )
        }
        refresh(clearItems = clearItems)
    }

    fun loadNextPage() {
        val active = query.value ?: return
        val current = state.value
        if (
            current.refreshing ||
                current.appending ||
                !current.hasMore ||
                current.appendError != null
        ) {
            return
        }
        val nextPage = current.page + 1
        state.update { it.copy(appending = true, appendError = null) }
        appendJob = scope.launch {
            val currentJob = coroutineContext[Job]
            try {
                val page = withContext(Dispatchers.IO) { fetchPage(active, nextPage) }
                if (appendJob !== currentJob) return@launch
                recordFacets(page.works)
                state.update { prev ->
                    val seen = prev.items.mapTo(HashSet()) { it.id }
                    prev.copy(
                        items = prev.items + page.works.filter { it.id !in seen },
                        page = nextPage,
                        hasMore = page.hasMore,
                        totalCount = page.totalCount ?: prev.totalCount,
                        appending = false,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (appendJob !== currentJob) return@launch
                state.update {
                    it.copy(appending = false, appendError = e.message ?: "加载失败")
                }
            }
        }
    }

    fun retryAppend() {
        state.update { it.copy(appendError = null) }
        loadNextPage()
    }

    fun updateWorkReview(workId: Long, review: AsmrReviewState?) {
        val active = query.value
        state.update { current ->
            val removeFromFilteredReviews =
                active?.isReviews == true &&
                    (review == null ||
                        !review.hasAny ||
                        (active.reviewFilter.isNotEmpty() &&
                            review.progress != active.reviewFilter))
            if (removeFromFilteredReviews) {
                current.copy(items = current.items.filterNot { it.id == workId })
            } else {
                current.copy(
                    items =
                        current.items.map { item ->
                            if (item.id == workId) item.copy(review = review) else item
                        },
                )
            }
        }
    }

    fun removeWork(workId: Long) {
        state.update { current ->
            current.copy(items = current.items.filterNot { it.id == workId })
        }
    }

    private fun recordFacets(works: List<AsmrWork>) {
        var changed = false
        for (work in works) {
            for (facet in work.facets) {
                if (knownFacets.size < 200 && knownFacets.add(facet)) changed = true
            }
        }
        if (changed) facets.value = knownFacets.toList()
    }
}

internal fun AsmrQuery.forCatalog(
    text: String = this.text,
    order: String = this.order,
    facets: List<AsmrFacet> = this.facets,
) =
    copy(
        text = text,
        order = order,
        facets = facets,
        mode = AsmrQueryMode.CATALOG,
        playlistId = "",
        playlistName = "",
    )

internal fun AsmrQuery.forReviews(filter: String = reviewFilter) =
    copy(mode = AsmrQueryMode.REVIEWS, reviewFilter = filter, playlistId = "", playlistName = "")

internal data class AsmrGridItem(
    val work: AsmrWork,
    val entity: WorkEntity,
    val image: WhispImage?,
)
