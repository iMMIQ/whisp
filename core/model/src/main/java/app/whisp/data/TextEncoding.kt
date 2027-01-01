// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Decodes subtitle and script bytes with automatic detection for UTF-8, UTF-16 BOM, Shift_JIS
 * (Windows-31J / MS932), and GB18030 while allowing explicit overrides.
 */
object TextEncoding {
    const val AUTO = "auto"
    const val UTF8 = "UTF-8"
    const val SHIFT_JIS = "Shift_JIS"
    const val GB18030 = "GB18030"

    val supported = listOf(AUTO, UTF8, SHIFT_JIS, GB18030)

    private val sjisCharset: Charset by lazy {
        runCatching { Charset.forName("Windows-31J") }.getOrElse { Charset.forName("Shift_JIS") }
    }
    private val gbCharset: Charset by lazy {
        runCatching { Charset.forName("GB18030") }.getOrElse { Charset.forName("GBK") }
    }

    fun decode(bytes: ByteArray, preferred: String = AUTO): String {
        if (bytes.isEmpty()) return ""
        if (preferred != AUTO) {
            return runCatching {
                val charset =
                    if (preferred == SHIFT_JIS) sjisCharset else Charset.forName(preferred)
                bytes.toString(charset).removePrefix("\uFEFF")
            }
                .getOrElse { bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF") }
        }
        if (
            bytes.size >= 3 &&
                bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        strictDecode(bytes, Charsets.UTF_8)?.let {
            return it.removePrefix("\uFEFF")
        }
        val sjis = strictDecode(bytes, sjisCharset)
        val gb = strictDecode(bytes, gbCharset)
        return when {
            sjis != null && gb == null -> sjis
            gb != null && sjis == null -> gb
            sjis != null && gb != null ->
                if (scriptScore(sjis, japanese = true) >= scriptScore(gb, japanese = false)) sjis
                else gb
            else -> bytes.toString(Charsets.UTF_8)
        }.removePrefix("\uFEFF")
    }

    private fun strictDecode(bytes: ByteArray, charset: Charset): String? = runCatching {
        charset
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }
        .getOrNull()

    private fun scriptScore(text: String, japanese: Boolean): Int {
        var score = 0
        for (ch in text) {
            val code = ch.code
            score +=
                when {
                    // Full-width Hiragana/Katakana strongly indicate genuine Shift_JIS Japanese;
                    // half-width katakana (0xFF65..0xFF9F) is the primary Shift_JIS mojibake
                    // artifact produced by GB2312/GBK Chinese lead/trail bytes (0xA1..0xDF).
                    japanese && code in 0x3040..0x30FF -> 6
                    japanese && code in 0xFF65..0xFF9F -> -2
                    code in 0x3000..0x303F || (!japanese && code in 0xFF01..0xFF5E) -> 2
                    code in 0x4E00..0x9FFF -> if (japanese) 1 else 3
                    code in 0xE000..0xF8FF -> -4
                    code < 0x20 && ch != '\n' && ch != '\r' && ch != '\t' -> -8
                    else -> 0
                }
        }
        return score
    }
}
