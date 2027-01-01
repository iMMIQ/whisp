// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStore
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val settingsJson = Json { ignoreUnknownKeys = true }

@Serializable
data class PersistedSleepAnchor(
    val workId: String,
    val trackId: String,
    val positionMs: Long,
    val savedAt: Long = System.currentTimeMillis(),
)

@Serializable
internal data class AppPreferences(
    val settings: Settings = Settings(),
    val asmrSearchHistory: List<String> = emptyList(),
    val deviceAudioProfiles: Map<String, DeviceAudioProfile> = emptyMap(),
    val sleepStartAnchor: PersistedSleepAnchor? = null,
)

private object AppPreferencesSerializer : Serializer<AppPreferences> {
    override val defaultValue: AppPreferences = AppPreferences()

    override suspend fun readFrom(input: InputStream): AppPreferences {
        val raw = input.readBytes().toString(Charsets.UTF_8)
        if (raw.isBlank()) return defaultValue
        return try {
            settingsJson.decodeFromString<AppPreferences>(raw)
        } catch (e: SerializationException) {
            throw CorruptionException("Corrupted settings file", e)
        }
    }

    override suspend fun writeTo(t: AppPreferences, output: OutputStream) {
        output.write(settingsJson.encodeToString(t).toByteArray(Charsets.UTF_8))
    }
}

private val Context.appPreferencesStore by
    dataStore(
        fileName = "whisp_settings.json",
        serializer = AppPreferencesSerializer,
        corruptionHandler = ReplaceFileCorruptionHandler { AppPreferences() },
    )

object LibrarySort {
    const val ADDED_DESC = "added_desc"
    const val ADDED_ASC = "added_asc"
    const val RECENT = "recent"
    const val TITLE_ASC = "title_asc"
    const val TITLE_DESC = "title_desc"
    const val OFFLINE_FIRST = "offline_first"

    val supported = listOf(ADDED_DESC, ADDED_ASC, RECENT, TITLE_ASC, TITLE_DESC, OFFLINE_FIRST)
}

object LibraryLayout {
    const val GRID = "grid"
    const val COMPACT_GRID = "compact_grid"
    const val LIST = "list"

    val supported = listOf(GRID, COMPACT_GRID, LIST)
}

object ListenFilter {
    const val ALL = "all"
    const val UNPLAYED = "unplayed"
    const val IN_PROGRESS = "in_progress"
    const val FINISHED = "finished"

    val supported = listOf(ALL, UNPLAYED, IN_PROGRESS, FINISHED)
}

object ThemeMode {
    const val DARK = "dark"
    const val LIGHT = "light"
    const val SYSTEM = "system"

    val supported = listOf(DARK, LIGHT, SYSTEM)
}

val SupportedSkipSeconds = listOf(5, 10, 15, 30)

val SupportedSleepFadeSeconds = listOf(12, 15, 30)

@Serializable
data class TrackSubtitleSelection(
    val primaryId: String? = null,
    val secondaryId: String? = null,
)

@Serializable
data class DeviceAudioProfile(
    val swapChannels: Boolean = false,
    val monoAudio: Boolean = false,
    val nightDynamics: Boolean = false,
    val nightDynamicsStrength: Int = 2,
    val stereoBalance: Float = 0f,
    val highPassFilter: Boolean = false,
    val volumeGain: Float = 1f,
) {
    fun normalized(): DeviceAudioProfile =
        copy(
            nightDynamicsStrength = nightDynamicsStrength.coerceIn(1, 3),
            stereoBalance = if (stereoBalance.isFinite()) stereoBalance.coerceIn(-1f, 1f) else 0f,
            volumeGain = if (volumeGain.isFinite()) volumeGain.coerceIn(0.15f, 1f) else 1f,
        )
}

@Serializable
data class Settings(
    val subtitleSize: Int = 21,
    val hideArtwork: Boolean = false,
    val reduceMotion: Boolean = false,
    val streamingCacheMiB: Int = 128,
    val hideRecents: Boolean = false,
    val touchFeedback: Boolean = true,
    val textEncoding: String = TextEncoding.AUTO,
    val playbackSpeed: Float = 1f,
    val amoledBlack: Boolean = false,
    val skipSeconds: Int = 10,
    val librarySort: String = LibrarySort.ADDED_DESC,
    val libraryLayout: String = LibraryLayout.GRID,
    val swapChannels: Boolean = false,
    val monoAudio: Boolean = false,
    val nightDynamics: Boolean = false,
    val nightDynamicsStrength: Int = 2,
    val stereoBalance: Float = 0f,
    val highPassFilter: Boolean = false,
    val volumeGain: Float = 1f,
    val gaplessPriority: Boolean = false,
    val softFadePause: Boolean = true,
    val duckOnInterrupt: Boolean = true,
    val smartResumeRewind: Boolean = true,
    val sleepFadeSeconds: Int = 15,
    val preserveBinaural: Boolean = true,
    val speakerGuard: Boolean = false,
    val autoDeviceAudioProfile: Boolean = false,
    val shakeExtendTimer: Boolean = false,
    val wifiOnlyDownloads: Boolean = true,
    val appLockEnabled: Boolean = false,
    val bedsideDimMode: Boolean = false,
    val editionPreference: String = EditionPreference.COMPACT_MP3,
    val preferredPrimarySubtitleLang: String = SubtitleLang.AUTO,
    val preferredSecondarySubtitleLang: String = SubtitleLang.NONE,
    val autoBackupUri: String = "",
    val lastAutoBackupAt: Long = 0L,
    val themeMode: String = ThemeMode.DARK,
    val dynamicColor: Boolean = false,
    val artworkDynamicAccent: Boolean = true,
    val subtitleAlignLeft: Boolean = true,
) {
    val isPrivateExternalMetadata: Boolean
        get() = hideArtwork || appLockEnabled

    val hasDspEffects: Boolean
        get() =
            swapChannels ||
                monoAudio ||
                nightDynamics ||
                highPassFilter ||
                abs(stereoBalance) > 0.005f

    fun toDeviceAudioProfile(): DeviceAudioProfile =
        DeviceAudioProfile(
            swapChannels = swapChannels,
            monoAudio = monoAudio,
            nightDynamics = nightDynamics,
            nightDynamicsStrength = nightDynamicsStrength,
            stereoBalance = stereoBalance,
            highPassFilter = highPassFilter,
            volumeGain = volumeGain,
        )

    fun applyingDeviceAudioProfile(profile: DeviceAudioProfile): Settings {
        val clean = profile.normalized()
        return copy(
            swapChannels = clean.swapChannels,
            monoAudio = clean.monoAudio,
            nightDynamics = clean.nightDynamics,
            nightDynamicsStrength = clean.nightDynamicsStrength,
            stereoBalance = clean.stereoBalance,
            highPassFilter = clean.highPassFilter,
            volumeGain = clean.volumeGain,
        )
    }

    fun normalized(): Settings =
        copy(
            subtitleSize = subtitleSize.coerceIn(16, 30),
            streamingCacheMiB = streamingCacheMiB.takeIf { it in listOf(64, 128, 256, 512) } ?: 128,
            textEncoding =
                textEncoding.takeIf { it in TextEncoding.supported } ?: TextEncoding.AUTO,
            playbackSpeed =
                if (playbackSpeed.isFinite()) playbackSpeed.coerceIn(0.5f, 2.0f) else 1f,
            skipSeconds = skipSeconds.takeIf { it in SupportedSkipSeconds } ?: 10,
            librarySort =
                librarySort.takeIf { it in LibrarySort.supported } ?: LibrarySort.ADDED_DESC,
            libraryLayout =
                libraryLayout.takeIf { it in LibraryLayout.supported } ?: LibraryLayout.GRID,
            nightDynamicsStrength = nightDynamicsStrength.coerceIn(1, 3),
            stereoBalance = if (stereoBalance.isFinite()) stereoBalance.coerceIn(-1f, 1f) else 0f,
            volumeGain = if (volumeGain.isFinite()) volumeGain.coerceIn(0.15f, 1f) else 1f,
            sleepFadeSeconds = sleepFadeSeconds.takeIf { it in SupportedSleepFadeSeconds } ?: 15,
            editionPreference =
                editionPreference.takeIf { it in EditionPreference.supported }
                    ?: EditionPreference.COMPACT_MP3,
            preferredPrimarySubtitleLang =
                preferredPrimarySubtitleLang.takeIf { it in SubtitleLang.primaryOptions }
                    ?: SubtitleLang.AUTO,
            preferredSecondarySubtitleLang =
                preferredSecondarySubtitleLang.takeIf { it in SubtitleLang.secondaryOptions }
                    ?: SubtitleLang.NONE,
            themeMode = themeMode.takeIf { it in ThemeMode.supported } ?: ThemeMode.DARK,
        )
}

class SettingsStore
internal constructor(
    private val store: DataStore<AppPreferences>,
    scope: CoroutineScope,
) {
    constructor(context: Context, scope: CoroutineScope) : this(context.appPreferencesStore, scope)

    companion object {
        internal fun createIsolatedForTest(file: File, scope: CoroutineScope): SettingsStore =
            SettingsStore(
                DataStoreFactory.create(
                    serializer = AppPreferencesSerializer,
                    corruptionHandler = ReplaceFileCorruptionHandler { AppPreferences() },
                    scope = scope,
                    produceFile = { file },
                ),
                scope,
            )
    }

    private val loadedFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    val hasLoadedSettings: Boolean
        get() = loadedFlag.get()

    private val preferencesFlow: Flow<AppPreferences> = store.data

    // No placeholder value: background resumption and privacy hooks read persisted preferences.
    val settingsUpdates: Flow<Settings> =
        preferencesFlow.map { it.settings.normalized() }.distinctUntilChanged()

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            settingsUpdates.collect { value ->
                _settings.value = value
                loadedFlag.set(true)
            }
        }
    }

    val streamingCacheMiBUpdates: Flow<Int> =
        settingsUpdates.map { it.streamingCacheMiB }.distinctUntilChanged()

    val wifiOnlyDownloadsUpdates: Flow<Boolean> =
        settingsUpdates.map { it.wifiOnlyDownloads }.distinctUntilChanged()

    val sleepStartAnchor: StateFlow<PersistedSleepAnchor?> =
        preferencesFlow
            .map { it.sleepStartAnchor }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, null)

    val asmrSearchHistory: StateFlow<List<String>> =
        preferencesFlow
            .map { it.asmrSearchHistory.take(20) }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    val deviceAudioProfiles: StateFlow<Map<String, DeviceAudioProfile>> =
        preferencesFlow
            .map { it.deviceAudioProfiles }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptyMap())

    suspend fun clearDeviceAudioProfiles() {
        store.updateData { prefs -> prefs.copy(deviceAudioProfiles = emptyMap()) }
    }

    suspend fun update(transform: (Settings) -> Settings) {
        store.updateData { prefs ->
            prefs.copy(settings = transform(prefs.settings.normalized()).normalized())
        }
    }

    suspend fun currentSleepStartAnchor(): PersistedSleepAnchor? =
        preferencesFlow.first().sleepStartAnchor

    suspend fun saveSleepStartAnchor(anchor: PersistedSleepAnchor?) {
        store.updateData { prefs ->
            if (prefs.sleepStartAnchor == anchor) prefs else prefs.copy(sleepStartAnchor = anchor)
        }
    }

    suspend fun rememberAsmrSearch(text: String) {
        val clean = normalizedAsmrInput(text).take(300)
        if (clean.isBlank()) return
        store.updateData { prefs ->
            val next = (listOf(clean) + prefs.asmrSearchHistory).distinct().take(20)
            prefs.copy(asmrSearchHistory = next)
        }
    }

    suspend fun clearAsmrSearchHistory() {
        store.updateData { prefs ->
            if (prefs.asmrSearchHistory.isEmpty()) prefs
            else prefs.copy(asmrSearchHistory = emptyList())
        }
    }

    suspend fun deviceAudioProfileFor(deviceKey: String?): DeviceAudioProfile? = deviceKey?.let {
        currentDeviceAudioProfiles()[it]
    }

    suspend fun currentDeviceAudioProfiles(): Map<String, DeviceAudioProfile> =
        preferencesFlow.first().deviceAudioProfiles

    private fun mergeDeviceProfiles(
        existing: Map<String, DeviceAudioProfile>,
        updates: Map<String, DeviceAudioProfile>,
    ): Map<String, DeviceAudioProfile> {
        val next = LinkedHashMap(existing)
        updates.forEach { (k, v) ->
            val cleanKey = k.trim().take(120)
            if (cleanKey.isEmpty()) return@forEach
            next.remove(cleanKey)
            next[cleanKey] = v.normalized()
        }
        while (next.size > 24) next.remove(next.entries.iterator().next().key)
        return next
    }

    suspend fun saveDeviceAudioProfile(deviceKey: String, profile: DeviceAudioProfile) {
        val cleanKey = deviceKey.trim().take(120)
        if (cleanKey.isEmpty()) return
        store.updateData { prefs ->
            prefs.copy(
                deviceAudioProfiles =
                    mergeDeviceProfiles(prefs.deviceAudioProfiles, mapOf(cleanKey to profile)),
            )
        }
    }

    suspend fun restoreBackup(
        settings: Settings,
        deviceProfiles: Map<String, DeviceAudioProfile>,
        sleepAnchor: PersistedSleepAnchor? = null,
    ) {
        store.updateData { prefs ->
            val mergedProfiles =
                if (deviceProfiles.isEmpty()) prefs.deviceAudioProfiles
                else mergeDeviceProfiles(prefs.deviceAudioProfiles, deviceProfiles)
            prefs.copy(
                settings =
                    settings
                        .copy(
                            appLockEnabled =
                                prefs.settings.appLockEnabled || settings.appLockEnabled,
                            autoBackupUri = prefs.settings.autoBackupUri,
                            lastAutoBackupAt = prefs.settings.lastAutoBackupAt,
                        )
                        .normalized(),
                deviceAudioProfiles = mergedProfiles,
                sleepStartAnchor = sleepAnchor ?: prefs.sleepStartAnchor,
            )
        }
    }
}
