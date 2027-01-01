// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LibraryIndexerTest {
    private fun file(path: String, size: Long = 1024) =
        FileEntry(path, "content://test/$path", false, size)

    @Test
    fun videoOnlyWorksAndMixedQueuesKeepCaptionsAndResourceRoles() {
        val indexed =
            LibraryIndexer.index(
                listOf(
                    file("RJ00000001 示例/01_画面.MP4"),
                    file("RJ00000001 示例/01_画面.MP4.SRT"),
                    file("RJ00000001 示例/02_声音.wav"),
                    file("RJ00000001 示例/03_附赠.mkv"),
                    file("RJ00000001 示例/封面.jpg"),
                    file("独立视频/01_示例.webm"),
                ),
                "source",
            )
        assertEquals(2, indexed.works.size)
        assertEquals(4, indexed.tracks.size)
        val mixed = indexed.tracks.filter { it.workId == indexed.works.first { it.rj != null }.id }
        assertEquals(listOf("画面", "声音", "附赠"), mixed.map { it.title })
        assertEquals(listOf(true, false, true), mixed.map { it.isVideo })
        assertEquals(
            indexed.attachments.first { it.kind == "subtitle" }.id,
            mixed.first().subtitleId,
        )
        assertTrue(mixed.last().bonus)
        assertEquals(setOf("subtitle", "image"), indexed.attachments.map { it.kind }.toSet())
    }

    @Test
    fun indexesSyntheticDirectoryFixture() {
        val json = javaClass.getResource("/library-layout.json")!!.readText()
        val entries =
            Json.parseToJsonElement(json).jsonArray.map {
                val row = it.jsonObject
                file(
                    row.getValue("path").jsonPrimitive.content,
                    row.getValue("size").jsonPrimitive.long,
                )
            }
        val result = LibraryIndexer.index(entries, "phone")
        assertEquals(1, result.works.size)
        assertEquals(8, result.tracks.size)
        assertEquals((0..7).toList(), result.tracks.map { it.order })
        assertTrue(result.tracks.all { it.subtitleId != null })
        assertTrue(result.tracks.all { it.scriptId != null })
        assertNotNull(result.works.single().coverId)
    }

    @Test
    fun groupsNestedPackageAndMatchesDoubleExtension() {
        val root = "「Example Series」系列/RJ00000002 【简体中文版】示例作品"
        val wrapped = "$root/RJ00000002 示例作品"
        val result =
            LibraryIndexer.index(
                listOf(
                    file("$wrapped/mp3/z32_02_示例音轨.mp3"),
                    file("$wrapped/mp3/z32_00_标题朗读.mp3"),
                    file("$wrapped/mp3/z32_02_示例音轨.mp3.vtt"),
                    file("$wrapped/script/z32_02_示例音轨.txt"),
                    file("$wrapped/omake/z32_封面.jpg"),
                ),
                "nas",
            )
        assertEquals(1, result.works.size)
        assertEquals("RJ00000002", result.works.single().rj)
        assertEquals("Example Series", result.works.single().series)
        assertEquals(listOf(0, 2), result.tracks.map { it.order })
        assertEquals("示例音轨", result.tracks.last().title)
        assertNotNull(result.tracks.last().subtitleId)
        assertNotNull(result.tracks.last().scriptId)
        assertEquals(
            result.works.single().coverId,
            result.attachments.single { it.kind == "image" }.id,
        )
    }

    @Test
    fun sameWorkAcrossSourcesKeepsDistinctSourceOwnershipAndEmbeddedUris() {
        val paths = listOf("RJ00000001 测试作品/mp3/03_测试音轨.mp3", "RJ00000001 测试作品/mp3/03_测试音轨.mp3.vtt")
        val local = LibraryIndexer.index(paths.map { file(it) }, "phone")
        val remote =
            LibraryIndexer.index(
                paths.map { file(it).copy(uri = "https://nas.example/$it") },
                "nas",
            )
        assertNotEquals(local.works.single().id, remote.works.single().id)
        assertEquals("phone", local.works.single().sourceId)
        assertEquals("nas", remote.works.single().sourceId)
        assertEquals("content://test/${paths.first()}", local.tracks.single().uri)
        assertEquals("https://nas.example/${paths.first()}", remote.tracks.single().uri)
    }

    @Test
    fun differentEditionIsNotMergedJustBecauseRjMatches() {
        val first = LibraryIndexer.index(listOf(file("RJ00000001 中文/mp3/01_示例音轨.mp3", 100)), "a")
        val second = LibraryIndexer.index(listOf(file("RJ00000001 日本語/mp3/01_示例音轨.mp3", 200)), "a")
        assertNotEquals(first.works.single().id, second.works.single().id)
    }

    @Test
    fun distinctNestedWorkRemainsSeparate() {
        val indexed =
            LibraryIndexer.index(
                listOf(
                    file("RJ00000001 包/01_正篇.mp3"),
                    file("RJ00000001 包/RJ00000002 别的作品/01_正篇.mp3"),
                ),
                "a",
            )
        assertEquals(2, indexed.works.size)
        assertEquals(setOf("RJ00000001", "RJ00000002"), indexed.works.map { it.rj }.toSet())
    }

    @Test
    fun attachedFilesDoNotBecomeExtraTracks() {
        val indexed =
            LibraryIndexer.index(
                listOf(
                    file("RJ00000001 测试作品/mp3/07_附赠语音.mp3"),
                    file("RJ00000001 测试作品/mp3/07_附赠语音.mp3.vtt"),
                    file("RJ00000001 测试作品/附赠1/角色设定.jpg"),
                    file("RJ00000001 测试作品/附赠1/封面.jpg"),
                    file("RJ00000001 测试作品/附赠1/封面_介绍.jpg"),
                ),
                "a",
            )
        assertEquals(1, indexed.tracks.size)
        assertTrue(indexed.tracks.single().bonus)
        assertEquals(
            "封面.jpg",
            indexed.attachments.single { it.id == indexed.works.single().coverId }.fileName,
        )
    }

    @Test
    fun captionsUseTheMatchingRecordingDirectoryBeforeFormatPreference() {
        val indexed =
            LibraryIndexer.index(
                listOf(
                    file("RJ00000001 Example/wav/01_Intro.wav"),
                    file("RJ00000001 Example/wav/01_Intro.vtt"),
                    file("RJ00000001 Example/mp3/01_Intro.mp3"),
                    file("RJ00000001 Example/mp3/01_Intro.lrc"),
                ),
                "source",
            )
        val captions = indexed.attachments.associateBy { it.id }
        for (track in indexed.tracks) {
            assertEquals(
                track.relativePath.substringBeforeLast('/'),
                captions.getValue(track.subtitleId!!).relativePath.substringBeforeLast('/'),
            )
        }
    }

    @Test
    fun uppercaseDoubleExtensionCaptionsMatchAudio() {
        val indexed =
            LibraryIndexer.index(
                listOf(
                    file("RJ00000001 Example/01_Intro.MP3"),
                    file("RJ00000001 Example/01_INTRO.MP3.VTT"),
                ),
                "source",
            )
        assertEquals(indexed.attachments.single().id, indexed.tracks.single().subtitleId)
        assertEquals("INTRO", indexed.attachments.single().title)
    }

    @Test
    fun extraFolderIsMarkedBonus() {
        val entries =
            listOf(
                FileEntry("RJ012345 Work/Main/01.mp3", "content://1", false, 100L),
                FileEntry("RJ012345 Work/Extra/02.mp3", "content://2", false, 100L),
            )
        val indexed = LibraryIndexer.index(entries, "s1")
        val mainTrack = indexed.tracks.first { it.fileName == "01.mp3" }
        val extraTrack = indexed.tracks.first { it.fileName == "02.mp3" }
        assertFalse(mainTrack.bonus)
        assertTrue(extraTrack.bonus)
    }

    @Test
    fun recognizesVjCodesPicksAutoBilingualSubtitlesAndHonorsEditionPreference() {
        val indexed =
            LibraryIndexer.index(
                listOf(
                    FileEntry("VJ012345 商业音声/WAV/01_开场.wav", "content://1", false, 500_000),
                    FileEntry("VJ012345 商业音声/MP3/01_开场.mp3", "content://2", false, 50_000),
                    FileEntry("VJ012345 商业音声/字幕/01_开场.zh.ass", "content://3", false, 1_000),
                    FileEntry("VJ012345 商业音声/字幕/01_开场.ja.vtt", "content://4", false, 1_000),
                ),
                "nas",
            )
        assertEquals(1, indexed.works.size)
        assertEquals("VJ012345", indexed.works.single().rj)
        assertEquals(2, indexed.attachments.count { it.kind == "subtitle" })

        val mp3Track = indexed.tracks.first { it.fileName.endsWith(".mp3") }
        val (primary, secondary) =
            LibraryIndexer.pickAutoSubtitles(
                track = mp3Track,
                attachments = indexed.attachments,
                primaryLang = SubtitleLang.ZH,
                secondaryLang = SubtitleLang.JA,
            )
        assertNotNull(primary)
        assertNotNull(secondary)
        assertNotEquals(primary, secondary)
        assertTrue(indexed.attachments.first { it.id == primary }.fileName.endsWith(".zh.ass"))
        assertTrue(indexed.attachments.first { it.id == secondary }.fileName.endsWith(".ja.vtt"))

        val mp3First = TrackSections.groups(indexed.tracks, EditionPreference.COMPACT_MP3)
        assertEquals("MP3", mp3First.first().title)
        val losslessFirst = TrackSections.groups(indexed.tracks, EditionPreference.LOSSLESS_FIRST)
        assertEquals("WAV", losslessFirst.first().title)
    }

    @Test
    fun matchesLanguageSuffixedSubtitlesAndListsCandidates() {
        val indexed =
            LibraryIndexer.index(
                listOf(
                    FileEntry("RJ00000010 Demo/01_耳かき.wav", "content://1", false, 100),
                    FileEntry("RJ00000010 Demo/01_耳かき.zh.vtt", "content://2", false, 50),
                    FileEntry("RJ00000010 Demo/01_耳かき.ja.srt", "content://3", false, 50),
                    FileEntry("RJ00000010 Demo/02_结束.wav", "content://4", false, 100),
                ),
                "local",
            )
        val track1 = indexed.tracks.first { it.order == 1 }
        assertNotNull("Language-suffixed subtitle should match track", track1.subtitleId)
        val candidates = LibraryIndexer.subtitleCandidates(track1, indexed.attachments)
        assertEquals(2, candidates.size)
        assertEquals(track1.subtitleId, candidates.first().id)
    }

    @Test
    fun prioritizesSameDirectoryScriptAtRootLevel() {
        val indexed =
            LibraryIndexer.index(
                listOf(
                    FileEntry("01_intro.mp3", "content://root/01_intro.mp3", false),
                    FileEntry("01_intro.txt", "content://root/01_intro.txt", false),
                    FileEntry("sub/01_intro.txt", "content://root/sub/01_intro.txt", false),
                ),
                sourceId = "s1",
            )
        val track = indexed.tracks.single()
        val matchedScript = indexed.attachments.first { it.id == track.scriptId }
        assertEquals("01_intro.txt", matchedScript.relativePath)
    }

    @Test
    fun detectsFolderLanguagesPrefersFilenameLanguageAndMatchesDoubleExtLangSubtitles() {
        assertEquals("zh", LibraryIndexer.subtitleLanguage("zh/01.vtt"))
        assertEquals("ja", LibraryIndexer.subtitleLanguage("subtitles/ja/01.vtt"))
        assertEquals("zh", LibraryIndexer.subtitleLanguage("ZH Sub/01.vtt"))
        assertEquals("ja", LibraryIndexer.subtitleLanguage("汉化字幕/01.ja.vtt"))

        val indexed =
            LibraryIndexer.index(
                listOf(
                    FileEntry("RJ00000020 Demo/intro.mp3", "content://1", false, 100),
                    FileEntry("RJ00000020 Demo/intro.mp3.zh.vtt", "content://2", false, 50),
                    FileEntry("RJ00000020 Demo/intro.mp3.ja.srt", "content://3", false, 50),
                ),
                "local",
            )
        val track = indexed.tracks.single()
        assertNotNull(track.subtitleId)
        val (primary, secondary) =
            LibraryIndexer.pickAutoSubtitles(
                track = track,
                attachments = indexed.attachments,
                primaryLang = SubtitleLang.ZH,
                secondaryLang = SubtitleLang.JA,
            )
        assertEquals("intro.mp3.zh.vtt", indexed.attachments.first { it.id == primary }.fileName)
        assertEquals("intro.mp3.ja.srt", indexed.attachments.first { it.id == secondary }.fileName)
    }

    @Test
    fun rootBonusNamedTxtRemainsScriptAndBindsTrack() {
        val indexed =
            LibraryIndexer.index(
                listOf(
                    FileEntry("07_bonus.mp3", "content://root/07_bonus.mp3", false),
                    FileEntry("07_bonus.txt", "content://root/07_bonus.txt", false),
                ),
                sourceId = "s1",
            )
        val script = indexed.attachments.single()
        assertEquals("script", script.kind)
        assertEquals(script.id, indexed.tracks.single().scriptId)
    }

    @Test
    fun pickAutoSubtitlesDeduplicatesAgainstActualPrimaryLanguageAndSupportsKorSuffix() {
        val jaOnly =
            LibraryIndexer.index(
                listOf(
                    FileEntry("RJ00000030 Demo/01_scene.mp3", "content://1", false, 100),
                    FileEntry("RJ00000030 Demo/01_scene.ja.vtt", "content://2", false, 50),
                    FileEntry("RJ00000030 Demo/01_scene.ja.lrc", "content://3", false, 50),
                ),
                "local",
            )
        val trackJa = jaOnly.tracks.single()
        val (p1, s1) =
            LibraryIndexer.pickAutoSubtitles(
                track = trackJa,
                attachments = jaOnly.attachments,
                primaryLang = SubtitleLang.ZH,
                secondaryLang = SubtitleLang.JA,
            )
        assertNotNull(p1)
        assertNull("Fallback JA primary must not stack a duplicate JA secondary", s1)

        val korIndexed =
            LibraryIndexer.index(
                listOf(
                    FileEntry("RJ00000031 Demo/prologue.mp3", "content://1", false, 100),
                    FileEntry("RJ00000031 Demo/prologue.kor.vtt", "content://2", false, 50),
                ),
                "local",
            )
        val trackKor = korIndexed.tracks.single()
        assertNotNull("Track must auto-bind .kor.vtt subtitle", trackKor.subtitleId)
        val (p2, _) =
            LibraryIndexer.pickAutoSubtitles(
                track = trackKor,
                attachments = korIndexed.attachments,
                primaryLang = SubtitleLang.KO,
                secondaryLang = SubtitleLang.NONE,
            )
        assertEquals(korIndexed.attachments.single().id, p2)
    }

    @Test
    fun indexPreservesRemoteSourceOriginKind() {
        val smb =
            LibraryIndexer.index(
                listOf(
                    FileEntry(
                        "RJ00000040 NAS/01.mp3",
                        "whisp-smb://s1/RJ00000040%20NAS/01.mp3",
                        false,
                    ),
                ),
                sourceId = "s1",
                origin = SourceKind.SMB.raw,
            )
        assertEquals(SourceKind.SMB, smb.works.single().originKind)
        val local =
            LibraryIndexer.index(
                listOf(FileEntry("RJ00000041 Local/01.mp3", "content://1", false)),
                sourceId = "s2",
            )
        assertEquals(SourceKind.LOCAL, local.works.single().originKind)
    }
}
