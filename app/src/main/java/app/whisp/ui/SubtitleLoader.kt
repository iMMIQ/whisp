// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.content.Context
import android.os.PowerManager
import android.util.LruCache
import app.whisp.data.AttachmentEntity
import app.whisp.data.Cue
import app.whisp.data.DisplayCue
import app.whisp.data.LibraryIndexer
import app.whisp.data.LibraryStore
import app.whisp.data.SettingsStore
import app.whisp.data.SubtitleLang
import app.whisp.data.SubtitleTimeline
import app.whisp.data.TextEncoding
import app.whisp.data.TrackEntity
import app.whisp.data.TrackSubtitleSelection
import app.whisp.data.WorkDetails
import app.whisp.data.chunkedQuery
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class WorkSubtitleMatch(
    val track: TrackEntity,
    val cue: Cue,
    val offsetMs: Long = 0L,
)

/**
 * Subtitle loading, encoding-aware decoding, language-priority auto-bilingual pairing, next-track
 * prefetching, whole-work subtitle search, and bounded LRU caching owned by PlaybackCoordinator.
 */
class SubtitleLoader(
    private val context: Context,
    private val scope: CoroutineScope,
    private val library: LibraryStore,
    private val settings: SettingsStore,
) {
    val cues = MutableStateFlow<List<Cue>>(emptyList())
    val displayCues = MutableStateFlow<List<DisplayCue>>(emptyList())
    val loading = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    val activePrimaryId = MutableStateFlow<String?>(null)
    val activeSecondaryId = MutableStateFlow<String?>(null)
    val activeSubtitleOffsetMs = MutableStateFlow(0L)
    val loadedTrackId = MutableStateFlow<String?>(null)

    var currentTrackId: String? = null
        private set

    private val powerManager by lazy { context.getSystemService(PowerManager::class.java) }
    private val attachmentCache = LruCache<String, List<Cue>>(24)
    private val trackAttachmentIndex =
        java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()
    private val activeTrackIdFlow = MutableStateFlow<String?>(null)
    private var job: Job? = null
    private var prefetchJob: Job? = null
    private var deferredTrackId: String? = null
    private var completedTrackId: String? = null
    @Volatile private var encoding: String = settings.settings.value.textEncoding
    @Volatile
    private var preferredPrimaryLang: String = settings.settings.value.preferredPrimarySubtitleLang
    @Volatile
    private var preferredSecondaryLang: String =
        settings.settings.value.preferredSecondarySubtitleLang

    private data class TrackSubtitleWatch(
        val trackId: String?,
        val selection: TrackSubtitleSelection?,
        val offsetMs: Long,
        val defaultSubtitleId: String?,
    )

    private var lastSelection: TrackSubtitleSelection? = null
    private var lastDefaultSubtitleId: String? = null
    private var selectionInitializedForTrack: String? = null
    private var roomObservedForTrack: String? = null

    init {
        scope.launch {
            settings.settingsUpdates
                .map { it.textEncoding }
                .distinctUntilChanged()
                .collect(::onEncodingChanged)
        }
        scope.launch {
            settings.settingsUpdates
                .map { it.preferredPrimarySubtitleLang to it.preferredSecondarySubtitleLang }
                .distinctUntilChanged()
                .collect { (primary, secondary) ->
                    if (primary != preferredPrimaryLang || secondary != preferredSecondaryLang) {
                        preferredPrimaryLang = primary
                        preferredSecondaryLang = secondary
                        val active = currentTrackId
                        if (active != null && lastSelection == null) {
                            load(active, force = true, allowDeferred = false)
                        }
                    }
                }
        }
        @OptIn(ExperimentalCoroutinesApi::class)
        scope.launch {
            activeTrackIdFlow
                .flatMapLatest { trackId ->
                    if (trackId == null) flowOf(TrackSubtitleWatch(null, null, 0L, null))
                    else
                        combine(
                                library.observeTrackState(trackId),
                                library.observeTrackSubtitleId(trackId),
                            ) { state, defaultSubId ->
                                TrackSubtitleWatch(
                                    trackId = trackId,
                                    selection = state?.subtitleSelectionOrNull(),
                                    offsetMs = state?.subtitleOffsetMs ?: 0L,
                                    defaultSubtitleId = defaultSubId,
                                )
                            }
                            .distinctUntilChanged()
                }
                .collect { (trackId, next, offsetMs, nextDefaultSubId) ->
                    if (trackId == null) {
                        activeSubtitleOffsetMs.value = 0L
                        return@collect
                    }
                    val active = currentTrackId ?: return@collect
                    if (trackId != active) return@collect
                    activeSubtitleOffsetMs.value = offsetMs
                    roomObservedForTrack = active
                    if (selectionInitializedForTrack != active) {
                        selectionInitializedForTrack = active
                        lastSelection = next
                        lastDefaultSubtitleId = nextDefaultSubId
                        if (
                            job?.isActive != true &&
                                deferredTrackId != active &&
                                (next != null ||
                                    (nextDefaultSubId != null &&
                                        nextDefaultSubId != activePrimaryId.value))
                        ) {
                            load(active, force = true, allowDeferred = false)
                        }
                    } else if (
                        next != lastSelection ||
                            (nextDefaultSubId != lastDefaultSubtitleId && next?.primaryId == null)
                    ) {
                        lastSelection = next
                        lastDefaultSubtitleId = nextDefaultSubId
                        if (deferredTrackId != active) {
                            load(active, force = true, allowDeferred = false)
                        }
                    }
                }
        }
        scope.launch {
            cues.subscriptionCount.collect { count ->
                if (count > 0) ensureLoaded()
            }
        }
    }

    private fun cacheKey(attachmentId: String, requestedEncoding: String = encoding): String =
        "$requestedEncoding|$attachmentId"

    fun onEncodingChanged(newEncoding: String) {
        if (encoding == newEncoding) return
        encoding = newEncoding
        prefetchJob?.cancel()
        prefetchJob = null
        completedTrackId = null
        attachmentCache.evictAll()
        trackAttachmentIndex.clear()
        val active = currentTrackId
        if (active != null) load(active, force = true, bypassCache = true)
    }

    fun removeCached(ids: Set<String>) {
        // Track removals may invalidate associated attachments; evict both direct attachment IDs
        // and every cached attachment previously bound to the detached track IDs.
        val targetAttachments = HashSet<String>(ids)
        ids.forEach { id ->
            trackAttachmentIndex.remove(id)?.let { targetAttachments.addAll(it) }
        }
        if (targetAttachments.isEmpty()) return
        if (
            currentTrackId in ids ||
                activePrimaryId.value in targetAttachments ||
                activeSecondaryId.value in targetAttachments
        ) {
            completedTrackId = null
        }
        attachmentCache.snapshot().keys.forEach { key ->
            val attId = key.substringAfter('|', key)
            if (attId in targetAttachments) attachmentCache.remove(key)
        }
    }

    internal fun isAttachmentCached(attachmentId: String): Boolean =
        attachmentCache[cacheKey(attachmentId)] != null

    private fun recordTrackAttachment(trackId: String, attachmentId: String) {
        trackAttachmentIndex
            .computeIfAbsent(trackId) { java.util.concurrent.ConcurrentHashMap.newKeySet() }
            .add(attachmentId)
    }

    fun ensureLoaded() {
        val pending = deferredTrackId ?: return
        if (pending == currentTrackId && job?.isActive != true) {
            deferredTrackId = null
            load(pending, force = false, allowDeferred = false)
        }
    }

    private suspend fun resolveSubtitleIds(
        track: TrackEntity,
        selection: TrackSubtitleSelection?,
        preloadedAttachments: List<AttachmentEntity>? = null,
    ): Pair<String?, String?> {
        if (selection != null) {
            val validIds =
                preloadedAttachments?.mapTo(HashSet()) { it.id }
                    ?: withContext(Dispatchers.IO) {
                        val ids = listOfNotNull(selection.primaryId, selection.secondaryId)
                        if (ids.isEmpty()) emptySet()
                        else library.dao.attachmentsByIds(ids).mapTo(HashSet()) { it.id }
                    }
            val validPrimary = selection.primaryId?.takeIf { it in validIds }
            val validSecondary = selection.secondaryId?.takeIf { it in validIds }
            if (validPrimary != null || validSecondary != null) {
                val primary = validPrimary ?: track.subtitleId ?: validSecondary
                val secondary = validSecondary?.takeIf { it != primary }
                return primary to secondary
            }
        }
        if (
            preferredPrimaryLang == SubtitleLang.AUTO && preferredSecondaryLang == SubtitleLang.NONE
        ) {
            return track.subtitleId to null
        }
        val attachments =
            preloadedAttachments
                ?: withContext(Dispatchers.IO) {
                    library.dao.attachmentsForWorks(listOf(track.workId))
                }
        return LibraryIndexer.pickAutoSubtitles(
            track = track,
            attachments = attachments,
            primaryLang = preferredPrimaryLang,
            secondaryLang = preferredSecondaryLang,
        )
    }

    private fun isInteractive(): Boolean = runCatching {
        powerManager?.isInteractive != false
    }
        .getOrDefault(true)

    private suspend fun loadAttachmentCues(
        attachmentId: String,
        requestedEncoding: String,
        bypassCache: Boolean = false,
    ): List<Cue>? {
        val key = cacheKey(attachmentId, requestedEncoding)
        if (!bypassCache)
            attachmentCache[key]?.let {
                return it
            }
        val parsed = fetchAndParseAttachment(attachmentId, requestedEncoding) ?: return null
        if (requestedEncoding == encoding) attachmentCache.put(key, parsed)
        return parsed
    }

    /**
     * Silently prefetches the next queued track's primary subtitle so track transitions are
     * instant.
     */
    fun prefetch(trackId: String?) {
        if (trackId == null || trackId == currentTrackId || !isInteractive()) return
        prefetchJob?.cancel()
        val requestedEncoding = encoding
        prefetchJob = scope.launch {
            try {
                val track = library.track(trackId) ?: return@launch
                val selection = library.loadSubtitleSelection(trackId)
                val (primaryId, _) = resolveSubtitleIds(track, selection)
                if (primaryId != null) {
                    recordTrackAttachment(trackId, primaryId)
                    loadAttachmentCues(primaryId, requestedEncoding)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {}
        }
    }

    fun load(
        id: String?,
        force: Boolean = false,
        allowDeferred: Boolean = true,
        bypassCache: Boolean = false,
    ) {
        if (
            !force &&
                id != null &&
                id == currentTrackId &&
                (job?.isActive == true ||
                    (allowDeferred && deferredTrackId == id) ||
                    (completedTrackId == id && error.value == null))
        ) {
            return
        }
        val trackChanged = id != currentTrackId
        job?.cancel()
        deferredTrackId = null
        completedTrackId = null
        currentTrackId = id
        loadedTrackId.value = id
        activeTrackIdFlow.value = id
        if (trackChanged) {
            lastSelection = null
            lastDefaultSubtitleId = null
            selectionInitializedForTrack = null
            roomObservedForTrack = null
        }
        cues.value = emptyList()
        displayCues.value = emptyList()
        activePrimaryId.value = null
        activeSecondaryId.value = null
        loading.value = false
        error.value = null
        if (id == null) return
        if (allowDeferred && !force && !isInteractive() && cues.subscriptionCount.value == 0) {
            deferredTrackId = id
            return
        }
        val requestedEncoding = encoding
        val nextJob =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val track = library.track(id) ?: return@launch
                    val effectiveSelection = library.loadSubtitleSelection(id)
                    val resolvedSelection: TrackSubtitleSelection?
                    val resolvedDefaultSubId: String?
                    if (currentTrackId == id) {
                        if (roomObservedForTrack == id) {
                            resolvedSelection = lastSelection
                            resolvedDefaultSubId = lastDefaultSubtitleId
                        } else {
                            selectionInitializedForTrack = id
                            lastSelection = effectiveSelection
                            lastDefaultSubtitleId = track.subtitleId
                            resolvedSelection = effectiveSelection
                            resolvedDefaultSubId = track.subtitleId
                        }
                    } else {
                        return@launch
                    }
                    val effectiveTrack =
                        if (track.subtitleId == resolvedDefaultSubId) track
                        else track.copy(subtitleId = resolvedDefaultSubId)
                    val (primaryId, secondaryId) =
                        resolveSubtitleIds(effectiveTrack, resolvedSelection)
                    if (currentTrackId == id) {
                        activePrimaryId.value = primaryId
                        activeSecondaryId.value = secondaryId
                    }
                    if (primaryId == null) return@launch
                    recordTrackAttachment(id, primaryId)
                    if (secondaryId != null) recordTrackAttachment(id, secondaryId)
                    val allCached =
                        !bypassCache &&
                            attachmentCache[cacheKey(primaryId, requestedEncoding)] != null &&
                            (secondaryId == null ||
                                attachmentCache[cacheKey(secondaryId, requestedEncoding)] != null)
                    if (!allCached) loading.value = true
                    val primaryParsed =
                        loadAttachmentCues(primaryId, requestedEncoding, bypassCache)
                            ?: return@launch
                    val secondaryParsed = secondaryId?.let {
                        try {
                            loadAttachmentCues(it, requestedEncoding, bypassCache)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    }
                    val merged =
                        withContext(Dispatchers.Default) {
                            SubtitleTimeline.mergeBilingual(
                                primaryParsed,
                                secondaryParsed.orEmpty(),
                            )
                        }
                    ensureActive()
                    if (requestedEncoding == encoding && currentTrackId == id) {
                        cues.value = primaryParsed
                        displayCues.value = merged
                        completedTrackId = id
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (currentTrackId == id && job === currentCoroutineContext()[Job]) {
                        error.value = "字幕暂时不可用"
                    }
                } finally {
                    if (currentTrackId == id && job === currentCoroutineContext()[Job]) {
                        loading.value = false
                    }
                }
            }
        job = nextJob
        nextJob.start()
    }

    /**
     * Searches across all subtitled tracks of [detail] for cues matching [query] using batched
     * TrackState lookup, in-memory attachments, and bounded concurrent subtitle loading.
     */
    suspend fun searchWorkSubtitles(
        detail: WorkDetails,
        query: String,
        maxResults: Int = 120,
    ): List<WorkSubtitleMatch> =
        withContext(Dispatchers.IO) {
            val q = query.trim()
            if (q.isEmpty() || detail.tracks.isEmpty()) return@withContext emptyList()
            val requestedEncoding = encoding
            val statesByTrack =
                chunkedQuery(detail.tracks.map { it.id }) { library.dao.trackStatesByIds(it) }
                    .associateBy { it.trackId }
            val trackTargets =
                detail.tracks.mapNotNull { track ->
                    val (primaryId, secondaryId) =
                        resolveSubtitleIds(
                            track = track,
                            selection = statesByTrack[track.id]?.subtitleSelectionOrNull(),
                            preloadedAttachments = detail.attachments,
                        )
                    val ids = listOfNotNull(primaryId, secondaryId).distinct()
                    ids.forEach { recordTrackAttachment(track.id, it) }
                    if (ids.isEmpty()) null else track to ids
                }
            if (trackTargets.isEmpty()) return@withContext emptyList()
            val allSubIds = trackTargets.flatMap { it.second }.distinct()
            val semaphore = Semaphore(4)
            var firstFailure: Exception? = null
            val parsedById: Map<String, List<Cue>> = coroutineScope {
                allSubIds
                    .map { subId ->
                        async {
                            val cached = attachmentCache[cacheKey(subId, requestedEncoding)]
                            if (cached != null) return@async (subId to cached) to null
                            semaphore.withPermit {
                                try {
                                    val loaded = loadAttachmentCues(subId, requestedEncoding)
                                    loaded?.let { subId to it } to null
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    null to e
                                }
                            }
                        }
                    }
                    .awaitAll()
                    .mapNotNull { (pair, err) ->
                        if (err != null && firstFailure == null) firstFailure = err
                        pair
                    }
                    .toMap()
            }
            if (parsedById.isEmpty() && firstFailure != null) {
                throw firstFailure
            }
            val results = mutableListOf<WorkSubtitleMatch>()
            for ((track, ids) in trackTargets) {
                currentCoroutineContext().ensureActive()
                val offsetMs = statesByTrack[track.id]?.subtitleOffsetMs ?: 0L
                val seenStart = HashSet<Long>()
                for (subId in ids) {
                    val parsed = parsedById[subId] ?: continue
                    for (cue in parsed) {
                        if (cue.text.contains(q, ignoreCase = true) && seenStart.add(cue.startMs)) {
                            results += WorkSubtitleMatch(track, cue, offsetMs)
                            if (results.size >= maxResults) return@withContext results
                        }
                    }
                }
            }
            results
        }

    private suspend fun fetchAndParseAttachment(
        attachmentId: String,
        requestedEncoding: String,
    ): List<Cue>? {
        val attachment = library.dao.attachment(attachmentId) ?: return null
        val bytes = library.readAsset(attachment.id, 16 * 1024 * 1024)
        return withContext(Dispatchers.Default) {
            SubtitleTimeline.parse(
                TextEncoding.decode(bytes, requestedEncoding),
                attachment.fileName.substringAfterLast('.'),
            )
        }
    }

    fun retry(id: String? = currentTrackId) {
        if (id != null && id == currentTrackId && error.value != null && job?.isActive != true) {
            load(id, force = true, allowDeferred = false, bypassCache = true)
        }
    }
}
