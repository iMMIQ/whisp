// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp

import android.media.AudioDeviceInfo
import app.whisp.data.*
import app.whisp.system.*
import org.junit.Assert.*
import org.junit.Test

/** Pure-JVM combinatorial tests for `:core:model` domain primitives and state machines. */
class CoreModelMatrixTest {
    @Test
    fun audioDevicePriorityOrderingHoldsAcrossAllPairs() {
        val devices =
            listOf(
                AudioDeviceDescriptor(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Speaker") to
                    AudioOutputKind.SPEAKER,
                AudioDeviceDescriptor(AudioDeviceInfo.TYPE_HDMI, "TV") to
                    AudioOutputKind.OTHER_EXTERNAL,
                AudioDeviceDescriptor(AudioDeviceInfo.TYPE_WIRED_HEADSET, "3.5mm") to
                    AudioOutputKind.WIRED_HEADSET,
                AudioDeviceDescriptor(AudioDeviceInfo.TYPE_USB_HEADSET, "USB DAC") to
                    AudioOutputKind.USB_AUDIO,
                AudioDeviceDescriptor(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "Buds") to
                    AudioOutputKind.BLUETOOTH,
            )
        for (i in devices.indices) {
            for (j in i + 1 until devices.size) {
                val (lowDesc, _) = devices[i]
                val (highDesc, highKind) = devices[j]
                val forward = AudioDeviceMonitor.resolveSnapshot(listOf(lowDesc, highDesc))
                val reverse = AudioDeviceMonitor.resolveSnapshot(listOf(highDesc, lowDesc))
                assertEquals(highKind, forward.kind)
                assertEquals(highKind, reverse.kind)
                assertEquals(forward.deviceKey, reverse.deviceKey)
            }
        }
    }

    @Test
    fun shakeStateMachineEnforcesDoublePeakWindowDebounceAndCooldownAcrossBoundaries() {
        val sm = ShakeStateMachine()
        // Just below threshold never arms.
        assertFalse(sm.onAcceleration(0f, 9.81f * 2.2f, 0f, 1_000L))
        // Peak 1 at t=1000.
        assertFalse(sm.onAcceleration(28f, 0f, 0f, 1_000L))
        // Peak at t=1119 (<120ms debounce) ignored.
        assertFalse(sm.onAcceleration(-28f, 0f, 0f, 1_119L))
        // Peak at t=1700 (>650ms window after t=1000) re-arms as peak 1 instead of triggering.
        assertFalse(sm.onAcceleration(28f, 0f, 0f, 1_700L))
        // Peak at t=2350 (exact 650ms window after t=1700) triggers!
        assertTrue(sm.onAcceleration(-28f, 0f, 0f, 2_350L))
        // During 5000ms cooldown (up to 7349) cannot trigger.
        assertFalse(sm.onAcceleration(30f, 0f, 0f, 7_000L))
        assertFalse(sm.onAcceleration(-30f, 0f, 0f, 7_349L))
        // After cooldown (t >= 7350) two peaks trigger again.
        assertFalse(sm.onAcceleration(30f, 0f, 0f, 7_350L))
        assertTrue(sm.onAcceleration(-30f, 0f, 0f, 7_500L))
        // Reset clears cooldown and armed state.
        sm.reset()
        assertFalse(sm.onAcceleration(30f, 0f, 0f, 7_510L))
        assertTrue(sm.onAcceleration(-30f, 0f, 0f, 7_650L))
    }

    @Test
    fun mediaFormatsPartitionPlayableSubtitlesAndVideoCleanly() {
        for (ext in MediaFormats.audio) {
            assertTrue(ext in MediaFormats.playable)
            assertFalse(MediaFormats.isVideo("sample.$ext"))
            assertNull(MediaFormats.videoMimeType("sample.$ext"))
        }
        for (ext in MediaFormats.video) {
            assertTrue(ext in MediaFormats.playable)
            assertTrue(MediaFormats.isVideo("sample.$ext"))
            assertNotNull(MediaFormats.videoMimeType("sample.$ext"))
        }
        for (ext in MediaFormats.subtitles) {
            assertFalse(ext in MediaFormats.playable)
            assertFalse(MediaFormats.isVideo("caption.$ext"))
        }
    }

    @Test
    fun smbAndNfsAssetUrisRoundTripSpecialUnicodeAndReservedCharacters() {
        val paths =
            listOf(
                "RJ00000001 示例作品/01_耳かき [无损].flac",
                "folder with spaces/a#b%20c?d=1&e=2/track (1).mp3",
                "日本語/한국어/emoji🎧/02.vtt",
            )
        for (path in paths) {
            val smbUri = SmbAddress.assetUri("src-smb", path)
            val smbDecoded = SmbAddress.assetPath(smbUri, "src-smb")
            assertEquals("Failed SMB roundtrip for $path", path, smbDecoded)

            val nfsUri = NfsAddress.assetUri("src-nfs", path)
            val nfsDecoded = NfsAddress.assetPath(nfsUri, "src-nfs")
            assertEquals("Failed NFS roundtrip for $path", path, nfsDecoded)
        }
        for (sourceId in listOf("src_1", "-src", "src-", "a_b-c_0")) {
            val smbUri = SmbAddress.assetUri(sourceId, "folder/01.flac")
            assertEquals("folder/01.flac", SmbAddress.assetPath(smbUri, sourceId))
            val nfsUri = NfsAddress.assetUri(sourceId, "folder/01.flac")
            assertEquals("folder/01.flac", NfsAddress.assetPath(nfsUri, sourceId))
        }
    }

    @Test
    fun textEncodingDetectsUtf8Utf16ShiftJisAndGb18030Accurately() {
        val japanese = "おやすみなさい、今日も一日お疲れさまでした。耳元で囁きます。"
        val chinese = "晚安，今天也辛苦了，请放松身心安心入睡。"
        assertEquals(
            japanese,
            TextEncoding.decode(japanese.toByteArray(Charsets.UTF_8), TextEncoding.AUTO),
        )
        assertEquals(
            japanese,
            TextEncoding.decode(
                byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + japanese.toByteArray(Charsets.UTF_16LE),
                TextEncoding.AUTO,
            ),
        )
        assertEquals(
            japanese,
            TextEncoding.decode(japanese.toByteArray(charset("Windows-31J")), TextEncoding.AUTO),
        )
        assertEquals(
            chinese,
            TextEncoding.decode(chinese.toByteArray(charset("GB18030")), TextEncoding.AUTO),
        )
        for (phrase in listOf("欢迎回家", "闭上眼睛", "晚安", "耳边轻语")) {
            assertEquals(
                "GB18030 phrase '$phrase' must not be misdecoded as Shift_JIS",
                phrase,
                TextEncoding.decode(phrase.toByteArray(charset("GB18030")), TextEncoding.AUTO),
            )
        }
    }

    @Test
    fun dlsiteDetailsPreservingFallsBackNewerPartialStatsToOlderFullStats() {
        val currentFull =
            DlsiteDetails(
                rj = "RJ01234567",
                statistics =
                    DlsiteStatistics(
                        rating = 4.9,
                        ratings = 320L,
                        reviews = 45L,
                        downloads = 12_000L,
                        priceYen = 1_320L,
                        fetchedAt = 1_000L,
                    ),
            )
        val newerPartialPrevious =
            DlsiteDetails(
                rj = "RJ01234567",
                statistics =
                    DlsiteStatistics(
                        rating = null,
                        ratings = null,
                        reviews = null,
                        downloads = 12_500L,
                        priceYen = null,
                        fetchedAt = 2_000L,
                    ),
            )
        val merged = currentFull.preserving(newerPartialPrevious)
        val stats = merged.statistics!!
        assertEquals(2_000L, stats.fetchedAt)
        assertEquals(12_500L, stats.downloads)
        assertEquals(4.9, stats.rating!!, 0.001)
        assertEquals(320L, stats.ratings)
        assertEquals(45L, stats.reviews)
        assertEquals(1_320L, stats.priceYen)
    }

    @Test
    fun dlsiteDetailsPreservingStaleSnapshotKeepsNewerCircleAndSeries() {
        val olderStored =
            DlsiteDetails(
                rj = "RJ01234567",
                circle = "Old Circle",
                circleId = "RG00001",
                series = "Old Series",
                seriesId = "SRI00001",
                productFetchedAt = 1_000L,
                completeProduct = true,
            )
        val newerCurrent =
            DlsiteDetails(
                rj = "RJ01234567",
                circle = "New Circle",
                circleId = "RG00002",
                series = "New Series",
                seriesId = "SRI00002",
                productFetchedAt = 2_000L,
                completeProduct = true,
            )
        val merged = olderStored.preserving(newerCurrent)
        assertEquals("New Circle", merged.circle)
        assertEquals("RG00002", merged.circleId)
        assertEquals("New Series", merged.series)
        assertEquals("SRI00002", merged.seriesId)
    }

    @Test
    fun shakeStateMachineRejectsNonFiniteAccelerationValues() {
        val sm = app.whisp.system.ShakeStateMachine()
        assertFalse(sm.onAcceleration(Float.NaN, 0f, 0f, 1_000L))
        assertFalse(sm.onAcceleration(Float.NaN, 0f, 0f, 1_200L))
        assertFalse(sm.onAcceleration(Float.POSITIVE_INFINITY, 0f, 0f, 1_400L))
        assertFalse(sm.onAcceleration(Float.MAX_VALUE, Float.MAX_VALUE, 0f, 1_600L))
    }

    @Test
    fun remoteAssetUriIsSafeEntryNameRejectsLeadingTrailingAndEmbeddedSlashes() {
        assertTrue(RemoteAssetUri.isSafeEntryName("01.mp3", forbidBackslash = false))
        assertTrue(RemoteAssetUri.isSafeEntryName("01.mp3", forbidBackslash = true))
        assertTrue(RemoteAssetUri.isSafeEntryName("a\\b.mp3", forbidBackslash = false))
        assertFalse(RemoteAssetUri.isSafeEntryName("a\\b.mp3", forbidBackslash = true))
        for (bad in
            listOf("", ".", "..", "/01.mp3", "01.mp3/", "RJ000001/", "a/b.mp3", "a\u0000b")) {
            assertFalse(
                "Expected $bad to be rejected (NFS)",
                RemoteAssetUri.isSafeEntryName(bad, false),
            )
            assertFalse(
                "Expected $bad to be rejected (SMB)",
                RemoteAssetUri.isSafeEntryName(bad, true),
            )
        }
    }
}
