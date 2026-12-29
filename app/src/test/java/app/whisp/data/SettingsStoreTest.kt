// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import app.whisp.testing.TestWhispEnv
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SettingsStoreTest {
    @Test
    fun persistsGlobalSettingsDeviceProfilesAndSearchHistory() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = SettingsStore(RuntimeEnvironment.getApplication(), scope)
            store.update { it.copy(volumeGain = 0.65f, nightDynamics = true) }
            store.saveDeviceAudioProfile(
                "bluetooth|sleepbuds",
                DeviceAudioProfile(swapChannels = true, volumeGain = 0.55f),
            )
            store.rememberAsmrSearch("RJ01234567")

            val updated = store.settingsUpdates.first { it.nightDynamics }
            assertEquals(0.65f, updated.volumeGain, 0.001f)

            val profile = store.deviceAudioProfileFor("bluetooth|sleepbuds")
            assertNotNull(profile)
            assertTrue(profile!!.swapChannels)
            assertEquals(0.55f, profile.volumeGain, 0.001f)

            val history = store.asmrSearchHistory.first { "RJ01234567" in it }
            assertEquals("RJ01234567", history.first())

            val normalized = Settings(volumeGain = 0.01f, sleepFadeSeconds = 999).normalized()
            assertEquals(0.15f, normalized.volumeGain, 0.001f)
            assertEquals(15, normalized.sleepFadeSeconds)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun restoreBackupPreservesEnabledAppLockAndSanitizesDeviceProfileKeys() =
        runTest(StandardTestDispatcher()) {
            val tempFile = File.createTempFile("whisp-settings-restore", ".json")
            try {
                val store = SettingsStore.createIsolatedForTest(tempFile, backgroundScope)
                store.update { it.copy(appLockEnabled = true) }
                assertTrue(store.settingsUpdates.first().appLockEnabled)

                store.restoreBackup(
                    settings = Settings(appLockEnabled = false, subtitleSize = 22),
                    deviceProfiles =
                        mapOf(
                            "   " to DeviceAudioProfile(monoAudio = true),
                            "  bluetooth|sony  " to DeviceAudioProfile(nightDynamics = true),
                        ),
                )
                val restored = store.settingsUpdates.first()
                assertTrue(
                    "Restoring backup must not silently disable App Lock",
                    restored.appLockEnabled,
                )
                assertEquals(22, restored.subtitleSize)
                val profiles = store.currentDeviceAudioProfiles()
                assertEquals(setOf("bluetooth|sony"), profiles.keys)
                assertTrue(profiles["bluetooth|sony"]?.nightDynamics == true)
            } finally {
                tempFile.delete()
            }
        }

    @Test
    fun privateExternalMetadataAndStaleOrphanCacheClearedOnStartup() =
        runTest(StandardTestDispatcher()) {
            assertFalse(
                Settings(hideArtwork = false, appLockEnabled = false).isPrivateExternalMetadata,
            )
            assertTrue(
                Settings(hideArtwork = true, appLockEnabled = false).isPrivateExternalMetadata,
            )
            assertTrue(
                Settings(hideArtwork = false, appLockEnabled = true).isPrivateExternalMetadata,
            )

            val env = TestWhispEnv.create(backgroundScope)
            try {
                env.library.dao.putWorks(
                    listOf(
                        WorkEntity(
                            id = "w-stale-orphan",
                            rj = null,
                            title = "Stale Orphan",
                            originalTitle = "Stale Orphan",
                            artist = "",
                            sourceId = null,
                            offlineAttachments = false,
                        ),
                    ),
                )
                env.library.dao.putOrphanOfflineCache(
                    listOf(OrphanOfflineCacheEntity("w-stale-orphan")),
                )
                val count = env.library.visibleWorkCount.first()
                assertEquals(
                    "First query after startup must clear stale orphan_offline_cache rows",
                    0,
                    count,
                )
            } finally {
                env.close()
            }
        }
}
