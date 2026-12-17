// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp

import android.content.Intent
import app.whisp.data.*
import app.whisp.system.ExternalIntentParser
import app.whisp.system.ExternalLaunchAction
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ImprovementHardeningTest {
    @Test
    fun dlsiteSessionKeepsLoginCookiesWhenManyContentCookiesArrive() {
        val loginOrigin = "https://play.dlsite.com/".toHttpUrl()
        val initial =
            DlsiteSession.fromBrowser(
                mapOf(
                    "https://login.dlsite.com/" to "login_auth=secret_login_token",
                    "https://play.dlsite.com/" to "play_session=secret_play_token",
                ),
            )
        val session = DlsiteSession(initial)
        val contentBase = "https://play.dl.dlsite.com/".toHttpUrl()
        // Simulate signing 80 distinct works (240 path-scoped content cookies > global 200 cap).
        for (i in 1..80) {
            val workPath = "/content/work/doujin/RJ01000000/RJ0100%04d/".format(i)
            val batch =
                listOf("CloudFront-Policy", "CloudFront-Signature", "CloudFront-Key-Pair-Id")
                    .mapNotNull { name ->
                        Cookie.parse(
                            contentBase,
                            "$name=v$i; Path=$workPath; Domain=play.dl.dlsite.com; Secure; Max-Age=3600",
                        )
                    }
            session.saveFromResponse(contentBase, batch)
        }
        val playCookies = session.loadForRequest(loginOrigin).associate { it.name to it.value }
        val loginCookies =
            session.loadForRequest("https://login.dlsite.com/".toHttpUrl()).associate {
                it.name to it.value
            }
        assertEquals("secret_play_token", playCookies["play_session"])
        assertEquals("secret_login_token", loginCookies["login_auth"])
    }

    @Test
    fun buildFtsQueryFallsBackToLikeWhenAnyTokenIsSingleCharacter() {
        assertEquals("whisper*", buildFtsQueryOrNull("whisper"))
        assertEquals("track* intro*", buildFtsQueryOrNull("Track Intro"))
        // Single-char tokens like "1" in "Track 1" must not be silently dropped.
        assertNull(buildFtsQueryOrNull("Track 1"))
        assertNull(buildFtsQueryOrNull("RJ01234567 2"))
        assertNull(buildFtsQueryOrNull("耳かき"))
    }

    @Test
    fun externalIntentParserExtractsUnderscoreDelimitedWorkCode() {
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "2025_RJ01234567_MP3")
            }
        val parsed = ExternalIntentParser.parse(intent)
        assertEquals(ExternalLaunchAction.OpenWorkCode("RJ01234567", 1234567L), parsed)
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
}
