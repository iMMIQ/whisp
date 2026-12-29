// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.Build
import android.util.LruCache
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.memory.MemoryCache
import coil3.request.Options
import coil3.request.allowRgb565
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.BufferedSink
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.buffer

/** Typed Coil 3 image model replacing the custom ArtworkStore / ImageFileCache / Singleflight. */
sealed interface WhispImage {
    val id: String
    val epoch: Int
    val diskKey: String
        get() = "img:$id"

    data class Asset(override val id: String, override val epoch: Int = 0) : WhispImage

    data class Catalog(
        override val id: String,
        val url: String,
        val sourceId: String,
        override val epoch: Int = 0,
    ) : WhispImage

    data class Official(
        override val id: String,
        val url: String,
        override val epoch: Int = 0,
    ) : WhispImage
}

data class StorageUsage(
    val images: Long = 0,
    val streaming: Long = 0,
    val offline: Long = 0,
    val customArtwork: Long = 0,
    val library: Long = 0,
) {
    val cache
        get() = images + streaming
}

/**
 * Owns Coil 3 ImageLoader + DiskCache (88 MiB), durable custom/offline artwork lookup, cache
 * clearing, storage accounting, and notification thumbnail generation.
 */
class WhispImages(
    private val context: Context,
    scope: CoroutineScope,
    private val dao: LibraryDao,
    private val sources: SourceRegistry,
    private val offlineDir: File,
    private val customArtworkDir: File,
    private val streamAsset: suspend (String, BufferedSink, Int) -> Long,
    private val streamingCacheBytes: () -> Long,
    private val downloadCacheBytes: () -> Long,
    private val storageChanged: () -> Unit,
) {
    val cacheEpoch = MutableStateFlow(0)

    private val thumbnailCache = LruCache<String, ByteArray>(32)
    private val fetchLocks = KeyedMutex<String>()

    val diskCache: DiskCache by lazy {
        DiskCache.Builder()
            .directory(File(context.cacheDir, "images").toOkioPath())
            .maxSizeBytes(88L * MIB)
            .build()
    }

    val imageLoader: ImageLoader by lazy {
        ImageLoader.Builder(context)
            .memoryCache {
                MemoryCache.Builder()
                    // Cap decoded image RAM at 16% of app heap so Coil coexists cleanly with
                    // ExoPlayer's 32 MiB streaming buffer and PdfRenderer's 32 MiB page cache.
                    .maxSizePercent(context, 0.16)
                    .build()
            }
            .diskCache { diskCache }
            // Halves decoded RAM for opaque JPEG/WebP covers while keeping ARGB_8888 for alpha.
            .allowRgb565(true)
            .components {
                add(Keyer<WhispImage> { data, _ -> "${data.diskKey}#${data.epoch}" })
                add(WhispImageFetcherFactory())
            }
            .build()
    }

    init {
        scope.launch(Dispatchers.IO) {
            offlineDir.mkdirs()
            customArtworkDir.mkdirs()
        }
    }

    fun durableFile(id: String?): File? = id?.let { asset ->
        File(offlineDir, asset).takeIf { it.isFile }
            ?: File(customArtworkDir, asset).takeIf { it.isFile }
    }

    fun putCachedBytes(id: String, bytes: ByteArray) {
        val editor = diskCache.openEditor("img:$id") ?: return
        try {
            diskCache.fileSystem.write(editor.data) { write(bytes) }
            editor.commit()
            thumbnailCache.remove(id)
            storageChanged()
        } catch (_: Exception) {
            editor.abort()
        }
    }

    private fun evictMemoryKeys(ids: Set<String>) {
        if (ids.isEmpty()) return
        ids.forEach(thumbnailCache::remove)
        val mem = imageLoader.memoryCache ?: return
        val epoch = cacheEpoch.value
        val prefixes = HashSet<String>(ids.size)
        for (id in ids) {
            val prefix = "img:$id#"
            prefixes += prefix
            mem.remove(MemoryCache.Key("$prefix$epoch"))
        }
        val toRemove =
            mem.keys.filter { key ->
                val raw = key.key
                if (!raw.startsWith("img:")) return@filter false
                val hashIdx = raw.indexOf('#', startIndex = 4)
                hashIdx > 4 && raw.substring(0, hashIdx + 1) in prefixes
            }
        toRemove.forEach(mem::remove)
    }

    private fun evictMemoryKey(id: String) = evictMemoryKeys(setOf(id))

    fun removeFromMemoryAndDisk(id: String) {
        diskCache.remove("img:$id")
        evictMemoryKey(id)
    }

    suspend fun purgeWorkAssets(workId: String, assets: Set<String>) =
        purgeBatch(listOf(workId to assets))

    suspend fun purgeBatch(workAssets: List<Pair<String, Set<String>>>) =
        withContext(Dispatchers.IO) {
            if (workAssets.isEmpty()) return@withContext
            val excludedWorks = workAssets.mapTo(HashSet(workAssets.size)) { it.first }
            val allAssets = LinkedHashSet<String>()
            workAssets.forEach { (_, assets) -> allAssets.addAll(assets) }
            if (allAssets.isEmpty()) return@withContext
            val coverRefs =
                chunkedQuery(allAssets.toList()) { dao.referencedCoverWorks(it) }
                    .filter { it.workId !in excludedWorks }
            val keptOffline = HashSet<String>()
            val keptAny = HashSet<String>()
            for (ref in coverRefs) {
                keptAny += ref.coverId
                if (ref.offlineAttachments) keptOffline += ref.coverId
            }
            val removedIds = HashSet<String>()
            for (asset in allAssets) {
                if (asset !in keptOffline) File(offlineDir, asset).delete()
                if (asset !in keptAny) {
                    File(customArtworkDir, asset).delete()
                    diskCache.remove("img:$asset")
                    removedIds += asset
                }
            }
            evictMemoryKeys(removedIds)
            storageChanged()
        }

    suspend fun clearCaches(clearStreaming: () -> Unit) =
        withContext(Dispatchers.IO) {
            thumbnailCache.evictAll()
            imageLoader.memoryCache?.clear()
            diskCache.clear()
            File(context.cacheDir, "diagnostics").listFiles()?.forEach { it.delete() }
            clearStreaming()
            cacheEpoch.update { it + 1 }
            storageChanged()
        }

    suspend fun storageUsage(): StorageUsage =
        withContext(Dispatchers.IO) {
            fun size(file: File): Long =
                if (file.isFile) file.length() else file.listFiles()?.sumOf { size(it) } ?: 0L
            StorageUsage(
                images = diskCache.size,
                streaming = streamingCacheBytes(),
                offline = downloadCacheBytes() + size(offlineDir),
                customArtwork = size(customArtworkDir),
                library =
                    size(File(context.dataDir, "databases")) +
                        size(File(context.filesDir, "datastore")) +
                        size(File(context.dataDir, "shared_prefs")) +
                        size(context.noBackupFilesDir),
            )
        }

    /**
     * Generates a cached <=64 KiB 320px WebP thumbnail for SystemUI notifications & MediaBrowser.
     */
    fun thumbnailBytes(id: String?): ByteArray? {
        if (id == null) return null
        thumbnailCache[id]?.let {
            return it
        }
        val encoded =
            durableFile(id)?.let { decodeThumbnail(it.path) }
                ?: diskCache.openSnapshot("img:$id")?.use { snapshot ->
                    decodeThumbnail(snapshot.data.toFile().path)
                }
        if (encoded != null) thumbnailCache.put(id, encoded)
        return encoded
    }

    private fun decodeThumbnail(path: String): ByteArray? {
        val file = File(path)
        if (!file.isFile) return null
        val bitmap =
            runCatching {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
                    val w = info.size.width
                    val h = info.size.height
                    val longest = maxOf(w, h)
                    if (longest > 320 && w > 0 && h > 0) {
                        val scale = 320f / longest.toFloat()
                        decoder.setTargetSize(
                            (w * scale).toInt().coerceAtLeast(1),
                            (h * scale).toInt().coerceAtLeast(1),
                        )
                    }
                }
            }
                .getOrNull() ?: return null
        return try {
            val output = ByteArrayOutputStream()
            @Suppress("DEPRECATION")
            val format =
                if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY
                else Bitmap.CompressFormat.WEBP
            if (!bitmap.compress(format, 80, output)) null
            else output.toByteArray().takeIf { it.size <= 64 * 1024 }
        } finally {
            bitmap.recycle()
        }
    }

    private inner class WhispImageFetcherFactory : Fetcher.Factory<WhispImage> {
        override fun create(data: WhispImage, options: Options, imageLoader: ImageLoader): Fetcher =
            Fetcher {
                fetch(data)
            }

        private fun existingFetch(data: WhispImage): SourceFetchResult? =
            durableFile(data.id)?.let { file ->
                SourceFetchResult(
                    source = ImageSource(file = file.toOkioPath(), fileSystem = FileSystem.SYSTEM),
                    mimeType = null,
                    dataSource = DataSource.DISK,
                )
            } ?: openCached(data.diskKey)

        private suspend fun fetch(data: WhispImage): FetchResult {
            existingFetch(data)?.let {
                return it
            }
            return fetchLocks.withLock(data.diskKey) {
                existingFetch(data)?.let {
                    return@withLock it
                }
                val editor = diskCache.openEditor(data.diskKey)
                if (editor != null) {
                    val snapshot =
                        try {
                            val written =
                                withContext(Dispatchers.IO) {
                                    diskCache.fileSystem.sink(editor.data).buffer().use { sink ->
                                        streamDataToSink(data, sink)
                                    }
                                }
                            if (written <= 0L) throw IOException("图片不可读")
                            editor.commitAndOpenSnapshot()
                        } catch (t: Throwable) {
                            try {
                                editor.abort()
                            } catch (_: Exception) {}
                            throw t
                        }
                    if (snapshot != null) {
                        storageChanged()
                        return@withLock snapshotResult(data.diskKey, snapshot, DataSource.NETWORK)
                    }
                }
                val buffer = Buffer()
                val written = streamDataToSink(data, buffer)
                if (written <= 0L) throw IOException("图片不可读")
                SourceFetchResult(
                    source = ImageSource(source = buffer, fileSystem = FileSystem.SYSTEM),
                    mimeType = null,
                    dataSource = DataSource.NETWORK,
                )
            }
        }

        private fun snapshotResult(
            diskKey: String,
            snapshot: DiskCache.Snapshot,
            source: DataSource,
        ): SourceFetchResult =
            SourceFetchResult(
                source =
                    ImageSource(
                        file = snapshot.data,
                        fileSystem = diskCache.fileSystem,
                        diskCacheKey = diskKey,
                        closeable = snapshot,
                    ),
                mimeType = null,
                dataSource = source,
            )

        private fun openCached(diskKey: String): SourceFetchResult? =
            diskCache.openSnapshot(diskKey)?.let { snapshotResult(diskKey, it, DataSource.DISK) }

        private suspend fun streamDataToSink(data: WhispImage, sink: BufferedSink): Long =
            when (data) {
                is WhispImage.Official ->
                    sources.streamDlsiteToSink(data.url, sink, 16 * 1024 * 1024)
                is WhispImage.Catalog ->
                    sources.streamCatalogToSink(data.url, data.sourceId, sink, 16 * 1024 * 1024)
                is WhispImage.Asset -> streamAsset(data.id, sink, 64 * 1024 * 1024)
            }
    }
}
