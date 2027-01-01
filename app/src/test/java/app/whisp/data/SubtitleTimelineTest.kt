// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SubtitleTimelineTest {
    @Test
    fun subripKeepsMillisecondsMultilineAndSeekBoundaries() {
        val cues =
            SubtitleTimeline.parse(
                "\uFEFF1\r\n00:00:01,250 --> 00:00:03,500\r\n<b>示例</b>\r\n第二行\r\n\r\n2\r\n00:00:05,000 --> 00:00:06,000\r\n下一句\r\n",
                "SRT",
            )
        assertEquals(2, cues.size)
        assertEquals(Cue(1250, 3500, "示例\n第二行"), cues.first())
        assertEquals(0, SubtitleTimeline.current(cues, 1250))
        assertEquals(-1, SubtitleTimeline.current(cues, 3500))
        assertEquals(1, SubtitleTimeline.current(cues, 5500))
    }

    @Test
    fun quietIntervalsKeepContextAndBackwardSeekChangesIt() {
        val cues = listOf(Cue(1000, 3000, "One"), Cue(5000, 7000, "Two"))
        assertEquals(0, SubtitleTimeline.anchor(cues, 0))
        assertEquals(-1, SubtitleTimeline.current(cues, 0))
        assertEquals(0, SubtitleTimeline.anchor(cues, 4000))
        assertEquals(-1, SubtitleTimeline.current(cues, 4000))
        assertEquals(1, SubtitleTimeline.anchor(cues, 9000))
        assertEquals(0, SubtitleTimeline.anchor(cues, 2000))
        assertEquals(-1, SubtitleTimeline.anchor(emptyList(), 2000))
    }

    @Test
    fun vttKeepsMultilineAndHandlesSeekIntoSilence() {
        val source =
            "\uFEFFWEBVTT\r\n\r\ncue-1\r\n00:00:01.000 --> 00:00:03.500 align:start\r\n<v voice>轻声</v>\r\n第二行 &amp; 风声\r\n\r\n00:00:05.000 --> 00:00:06.000\r\n下一句\r\n"
        val cues = SubtitleTimeline.vtt(source)
        assertEquals(2, cues.size)
        assertEquals("轻声\n第二行 & 风声", cues[0].text)
        assertEquals(0, SubtitleTimeline.current(cues, 1200))
        assertEquals(-1, SubtitleTimeline.current(cues, 4000))
        assertEquals(1, SubtitleTimeline.current(cues, 5500))
        assertEquals(-1, SubtitleTimeline.current(cues, 6000))
    }

    @Test
    fun lrcExpandsRepeatedTimestampsAndOffset() {
        val cues =
            SubtitleTimeline.lrc("[ar:voice]\n[offset:250]\n[00:01.20][00:05.00]轻声\n[00:09.000]晚安")
        assertEquals(listOf(1450L, 5250L, 9250L), cues.map { it.startMs })
        assertEquals(5250L, cues[0].endMs)
        assertEquals(1, SubtitleTimeline.current(cues, 5500))
    }

    @Test
    fun lrcKeepsParallelLinesAtTheSameTimestamp() {
        val cues = SubtitleTimeline.lrc("[00:01.00]Original\n[00:01.00]Translation\n[00:03.00]Next")
        assertEquals(2, cues.size)
        assertEquals(Cue(1000, 3000, "Original\nTranslation"), cues.first())
        assertEquals(0, SubtitleTimeline.current(cues, 1500))
    }

    @Test
    fun lrcOffsetsClampedToZeroRetainEveryLineAndProduceValidIntervals() {
        val cues =
            SubtitleTimeline.lrc("[offset:-2000]\n[00:00.50]One\n[00:01.00]Two\n[00:03.00]Three")
        assertEquals(Cue(0, 1000, "One\nTwo"), cues.first())
        assertTrue(cues.all { it.endMs > it.startMs })
    }

    @Test
    fun malformedCueDoesNotBreakRestOfFile() {
        val cues =
            SubtitleTimeline.vtt(
                "WEBVTT\n\nwrong --> 00:02.000\n坏字幕\n\n00:03.000 --> 00:04.000\n正确字幕\n",
            )
        assertEquals(1, cues.size)
        assertEquals("正确字幕", cues.single().text)
    }

    @Test
    fun webvttCommentsStylesAndEntitiesUseStandardParsing() {
        val cues =
            SubtitleTimeline.vtt(
                """
                WEBVTT

                NOTE
                00:00:01.000 --> 00:00:02.000
                Comment text

                STYLE
                ::cue { color: white; }

                cue-1
                00:00:03.000 --> 00:00:04.000
                <b>Text</b> &lt; &gt; &amp; &nbsp;
                """
                    .trimIndent(),
            )
        assertEquals(1, cues.size)
        assertEquals(3000L, cues.single().startMs)
        assertEquals("Text < > &  ", cues.single().text)
    }

    @Test
    fun overlappingCuesKeepBothLinesAndTheirBoundaries() {
        val cues =
            SubtitleTimeline.vtt(
                """
                WEBVTT

                00:00:01.000 --> 00:00:03.000
                One

                00:00:02.000 --> 00:00:04.000
                Two
                """
                    .trimIndent(),
            )
        assertEquals(listOf(1000L, 2000L, 3000L), cues.map { it.startMs })
        assertEquals(listOf(2000L, 3000L, 4000L), cues.map { it.endMs })
        assertEquals(listOf("One", "One\nTwo", "Two"), cues.map { it.text })
        assertEquals(1, SubtitleTimeline.current(cues, 2500))
        assertEquals(-1, SubtitleTimeline.current(cues, 4000))
    }

    @Test
    fun anchorSupportsDuplicateTimestampsAndMaximumPosition() {
        val cues = listOf(Cue(1000, 2000, "One"), Cue(1000, 3000, "Two"))
        assertEquals(0, SubtitleTimeline.anchor(cues, 0))
        assertEquals(1, SubtitleTimeline.anchor(cues, 1000))
        assertEquals(1, SubtitleTimeline.anchor(cues, Long.MAX_VALUE))
    }

    @Test
    fun lrcHandlesHourTimestampsAbove60Minutes() {
        val lrc =
            """
            [00:59:58.50]Almost one hour
            [01:02:03.25]Past one hour
            [01:02:10.00]
            """
                .trimIndent()
        val cues = SubtitleTimeline.lrc(lrc)
        assertEquals(2, cues.size)
        assertEquals(3_598_500L, cues[0].startMs)
        assertEquals(3_723_250L, cues[1].startMs)
        assertEquals(3_730_000L, cues[1].endMs)
        assertEquals("Past one hour", cues[1].text)
    }

    @Test
    fun lrcRejectsNonFiniteTimestamps() {
        assertTrue(SubtitleTimeline.lrc("[00:NaN]bad\n[00:Infinity]bad").isEmpty())
    }

    @Test
    fun parsesAssAndStripsOverrideAndDrawingTags() {
        val raw =
            """
            [Script Info]
            Title: Sample ASS

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Comment: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,Ignored comment
            Dialogue: 0,0:00:01.50,0:00:04.25,Default,,0,0,0,,{\pos(320,240)\i1}轻声细语\N第二行\h空格
            Dialogue: 0,0:00:05.00,0:00:06.00,Default,,0,0,0,,{\p1}m 0 0 l 100 100
            Dialogue: 0,0:00:06.00,0:00:08.00,Default,,0,0,0,,你好, 世界
            """
                .trimIndent()
        val cues = SubtitleTimeline.parse(raw, "ass")
        assertEquals(2, cues.size)
        assertEquals(Cue(1_500L, 4_250L, "轻声细语\n第二行 空格"), cues[0])
        assertEquals(Cue(6_000L, 8_000L, "你好, 世界"), cues[1])
    }

    @Test
    fun handlesLrcClearMarkersEnhancedTagsNestedOverlapsAndBilingualMerge() {
        val lrc =
            SubtitleTimeline.lrc(
                "[00:01.00]<00:01.20>轻声<00:01.80>细语\n[00:03.00]\n[00:10.00]下一段",
            )
        assertEquals(2, lrc.size)
        assertEquals(Cue(1000L, 3000L, "轻声细语"), lrc[0])
        assertEquals(-1, SubtitleTimeline.current(lrc, 5000L))
        assertEquals(1, SubtitleTimeline.current(lrc, 11000L))

        val nested =
            listOf(
                Cue(1_000L, 10_000L, "Long line"),
                Cue(3_000L, 5_000L, "Short gasp"),
            )
        assertEquals(1, SubtitleTimeline.current(nested, 4_000L))
        assertEquals(0, SubtitleTimeline.current(nested, 6_000L))

        val ja = listOf(Cue(1_000L, 4_000L, "おやすみ"), Cue(6_000L, 9_000L, "また明日"))
        val zh = listOf(Cue(1_100L, 3_900L, "晚安"), Cue(6_200L, 8_800L, "明天见"))
        val bilingual = SubtitleTimeline.mergeBilingual(ja, zh)
        assertEquals(2, bilingual.size)
        assertEquals("おやすみ", bilingual[0].text)
        assertEquals("晚安", bilingual[0].secondaryText)
        assertEquals("また明日", bilingual[1].text)
        assertEquals("明天见", bilingual[1].secondaryText)
    }

    @Test
    fun assCoalescesSimultaneousDialogueLinesSoBackwardCueJumpNeverLoops() {
        val raw =
            """
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,第一句
            Dialogue: 0,0:00:05.00,0:00:08.00,JP,,0,0,0,,おやすみ
            Dialogue: 0,0:00:05.00,0:00:09.00,ZH,,0,0,0,,晚安
            Dialogue: 0,0:00:10.00,0:00:12.00,Default,,0,0,0,,下一句
            """
                .trimIndent()
        val cues = SubtitleTimeline.parse(raw, "ass")
        assertEquals(3, cues.size)
        assertEquals(Cue(5_000L, 9_000L, "おやすみ\n晚安"), cues[1])
        assertEquals(1, SubtitleTimeline.current(cues, 6_000L))
        // Jumping backward from index 2 -> 1 -> 0 must make monotonic progress.
        val idxAtLast = SubtitleTimeline.anchor(cues, 10_000L)
        assertEquals(2, idxAtLast)
        val idxAfterStep1 = SubtitleTimeline.anchor(cues, cues[idxAtLast - 1].startMs)
        assertEquals(1, idxAfterStep1)
        val idxAfterStep2 = SubtitleTimeline.anchor(cues, cues[idxAfterStep1 - 1].startMs)
        assertEquals(0, idxAfterStep2)
    }

    @Test
    fun lrcAndAssRoundFractionalSecondsWithoutTruncationAndStripBom() {
        val lrc = "\uFEFF[00:00.29]\n\uFEFF[00:01.14]第一句\n[00:02.07]第二句\n[00:03.00]"
        val lrcCues = SubtitleTimeline.lrc(lrc)
        assertEquals(2, lrcCues.size)
        assertEquals(Cue(1_140L, 2_070L, "第一句"), lrcCues[0])
        assertEquals(Cue(2_070L, 3_000L, "第二句"), lrcCues[1])

        val ass =
            """
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:00.29,0:00:01.14,Default,,0,0,0,,测试
            """
                .trimIndent()
        val assCues = SubtitleTimeline.ass(ass)
        assertEquals(listOf(Cue(290L, 1_140L, "测试")), assCues)
    }
}
