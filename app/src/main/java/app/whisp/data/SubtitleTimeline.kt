// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.text.subrip.SubripParser
import androidx.media3.extractor.text.webvtt.WebvttParser
import kotlin.math.roundToLong

data class Cue(val startMs: Long, val endMs: Long, val text: String)

data class DisplayCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val secondaryText: String? = null,
) {
    fun toCue(): Cue = Cue(startMs, endMs, text)
}

@androidx.annotation.OptIn(UnstableApi::class)
object SubtitleTimeline {
    private val lrcTimestamp = Regex("\\[((?:\\d+:)?\\d+:\\d+(?:[.,]\\d+)?)\\]")
    private val lrcOffset = Regex("\\[offset:([+-]?\\d+)\\]", RegexOption.IGNORE_CASE)
    private val enhancedLrcTag = Regex("<(?:\\d+:)?\\d+:\\d+(?:[.,]\\d+)?>")
    private val assOverrideTag = Regex("\\{\\\\[^}]*\\}")
    private val assDrawingTag = Regex("\\{[^}]*\\\\p[1-9][^}]*\\}")
    private val assLineBreak = Regex("\\\\[Nn]")

    private fun cleanTimedText(raw: String): String =
        if ('{' in raw) raw.replace(assOverrideTag, "") else raw

    private fun time(value: String): Long {
        val parts = value.trim().replace(',', '.').split(':')
        require(parts.size in 2..3)
        val seconds = parts.last().toDouble()
        require(seconds.isFinite() && seconds >= 0.0)
        val minutes = parts[parts.lastIndex - 1].toLong()
        require(minutes >= 0L)
        val hours = if (parts.size == 3) parts[0].toLong() else 0L
        require(hours >= 0L)
        return hours * 3_600_000L + minutes * 60_000L + (seconds * 1000.0).roundToLong()
    }

    fun parse(content: String, extension: String): List<Cue> =
        when (extension.lowercase()) {
            "lrc" -> lrc(content)
            "srt" -> timed(content, SubripParser())
            "ass",
            "ssa" -> ass(content)
            else -> vtt(content)
        }

    fun vtt(content: String): List<Cue> {
        return timed(content, WebvttParser())
    }

    fun ass(content: String): List<Cue> {
        if (content.isBlank()) return emptyList()
        val clean = content.trimStart('\uFEFF')
        var inEvents = false
        var startIdx = 1
        var endIdx = 2
        var textIdx = 9
        var fieldCount = 10
        val result = mutableListOf<Cue>()

        for (rawLine in clean.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith(';')) continue
            if (line.startsWith('[') && line.endsWith(']')) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents) continue
            if (line.startsWith("Format:", ignoreCase = true)) {
                val fields = line.substringAfter(':').split(',').map { it.trim().lowercase() }
                val s = fields.indexOf("start")
                val e = fields.indexOf("end")
                val t = fields.indexOf("text")
                if (s >= 0 && e >= 0 && t >= 0) {
                    startIdx = s
                    endIdx = e
                    textIdx = t
                    fieldCount = fields.size
                }
                continue
            }
            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
            val payload = line.substringAfter(':').trimStart()
            val parts = payload.split(',', limit = fieldCount)
            if (parts.size <= maxOf(startIdx, endIdx, textIdx)) continue
            val start = runCatching { time(parts[startIdx]) }.getOrNull() ?: continue
            val end = runCatching { time(parts[endIdx]) }.getOrNull() ?: continue
            if (start < 0L || end <= start) continue
            val rawText = parts[textIdx]
            if (assDrawingTag.containsMatchIn(rawText)) continue
            val text =
                rawText
                    .replace(assOverrideTag, "")
                    .replace(assLineBreak, "\n")
                    .replace("\\h", " ")
                    .trim()
            if (text.isNotBlank()) result += Cue(start, end, text)
        }
        return coalesceSameStart(result)
    }

    private fun coalesceSameStart(cues: List<Cue>): List<Cue> {
        if (cues.size <= 1) return cues
        val sorted = cues.sortedWith(compareBy<Cue> { it.startMs }.thenBy { it.endMs })
        val merged = ArrayList<Cue>(sorted.size)
        for (cue in sorted) {
            val last = merged.lastOrNull()
            if (last != null && last.startMs == cue.startMs) {
                val combined =
                    (last.text.split('\n') + cue.text.split('\n'))
                        .filter(String::isNotBlank)
                        .distinct()
                        .joinToString("\n")
                merged[merged.lastIndex] = Cue(last.startMs, maxOf(last.endMs, cue.endMs), combined)
            } else {
                merged.add(cue)
            }
        }
        return merged
    }

    private fun timed(content: String, parser: SubtitleParser): List<Cue> {
        if (content.isBlank()) return emptyList()
        val bytes = content.trimStart('\uFEFF').toByteArray(Charsets.UTF_8)
        val result = mutableListOf<Cue>()
        parser.parse(bytes, 0, bytes.size, SubtitleParser.OutputOptions.allCues()) { group ->
            val text =
                group.cues
                    .mapNotNull { it.text?.toString()?.let(::cleanTimedText) }
                    .joinToString("\n")
            val start = group.startTimeUs / 1000
            val end = group.endTimeUs / 1000
            if (text.isNotBlank() && start >= 0 && end > start) result += Cue(start, end, text)
        }
        return coalesceSameStart(result)
    }

    fun lrc(content: String): List<Cue> {
        val cleanContent = content.trimStart('\uFEFF')
        val offset = lrcOffset.find(cleanContent)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        // Keep empty-text timestamp markers so silence breaks terminate the previous cue cleanly.
        val rawEvents =
            cleanContent
                .lineSequence()
                .flatMap { line ->
                    val matches = lrcTimestamp.findAll(line).toList()
                    if (matches.isEmpty()) emptySequence()
                    else {
                        val cleaned =
                            line
                                .replace(lrcTimestamp, "")
                                .replace(enhancedLrcTag, "")
                                .let(::cleanTimedText)
                                .trim { it.isWhitespace() || it == '\uFEFF' }
                        matches.asSequence().mapNotNull { match ->
                            runCatching {
                                (time(match.groupValues[1]) + offset).coerceAtLeast(0L) to cleaned
                            }
                                .getOrNull()
                        }
                    }
                }
                .toList()
                .sortedBy { it.first }
                .groupBy({ it.first }, { it.second })
                .map { (start, texts) ->
                    val nonBlank = texts.filter(String::isNotBlank).distinct()
                    start to nonBlank.joinToString("\n")
                }
        val result = mutableListOf<Cue>()
        for (index in rawEvents.indices) {
            val (start, text) = rawEvents[index]
            if (text.isBlank()) continue
            val end = rawEvents.getOrNull(index + 1)?.first ?: Long.MAX_VALUE
            if (end > start) result += Cue(start, end, text)
        }
        return result
    }

    fun current(cues: List<Cue>, positionMs: Long): Int {
        val found = anchor(cues, positionMs)
        if (found < 0) return -1
        if (positionMs >= cues[found].startMs && positionMs < cues[found].endMs) return found
        // Check a bounded window of earlier cues in case a shorter nested cue ended inside a longer
        // one.
        val floor = (found - 8).coerceAtLeast(0)
        for (i in found - 1 downTo floor) {
            val cue = cues[i]
            if (positionMs >= cue.startMs && positionMs < cue.endMs) return i
        }
        return -1
    }

    // Keep a readable context during quiet intervals, while current() retains exact timing.
    fun anchor(cues: List<Cue>, positionMs: Long): Int {
        if (cues.isEmpty()) return -1
        // An upper-bound insertion point also selects the last duplicate timestamp.
        val insertion = cues.binarySearch { if (it.startMs <= positionMs) -1 else 1 }
        return (-insertion - 2).coerceAtLeast(0)
    }

    /**
     * Aligns an optional secondary subtitle track onto [primary] cues for bilingual display by
     * matching overlapping or nearby timestamps without altering the primary timeline order.
     */
    fun mergeBilingual(primary: List<Cue>, secondary: List<Cue>): List<DisplayCue> {
        if (primary.isEmpty()) return emptyList()
        if (secondary.isEmpty()) return primary.map { DisplayCue(it.startMs, it.endMs, it.text) }
        return primary.map { cue ->
            val probeMs =
                if (cue.endMs < Long.MAX_VALUE) (cue.startMs + cue.endMs) / 2L
                else cue.startMs + 250L
            val matched =
                current(secondary, probeMs).takeIf { it >= 0 }?.let { secondary[it] }
                    ?: run {
                        val nearIdx = anchor(secondary, cue.startMs)
                        listOfNotNull(
                                secondary.getOrNull(nearIdx),
                                secondary.getOrNull(nearIdx + 1),
                            )
                            .firstOrNull { candidate ->
                                val overlapStart = maxOf(cue.startMs, candidate.startMs)
                                val overlapEnd = minOf(cue.endMs, candidate.endMs)
                                overlapEnd > overlapStart ||
                                    kotlin.math.abs(candidate.startMs - cue.startMs) <= 600L
                            }
                    }
            DisplayCue(
                startMs = cue.startMs,
                endMs = cue.endMs,
                text = cue.text,
                secondaryText = matched?.text?.takeIf { it != cue.text },
            )
        }
    }
}
