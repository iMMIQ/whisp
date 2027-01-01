// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.system

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.core.net.toUri
import app.whisp.data.asmrWorkNumber
import app.whisp.data.normalizedAsmrInput

sealed interface ExternalLaunchAction {
    data object OpenPlayer : ExternalLaunchAction

    data object ResumePlayback : ExternalLaunchAction

    data object OpenStorage : ExternalLaunchAction

    data class StartSleepTimer(val minutes: Int) : ExternalLaunchAction

    data class OpenWorkCode(val code: String, val asmrId: Long?) : ExternalLaunchAction

    data class SearchQuery(val query: String) : ExternalLaunchAction

    data class PlayExternalMedia(val uri: Uri, val mimeType: String?) : ExternalLaunchAction
}

/**
 * Parses incoming Android intents (Share sheet, Process Text menu, View URL/media, App Shortcuts,
 * Quick Settings Tiles, and Manage Space) into typed app actions.
 */
object ExternalIntentParser {
    const val ACTION_OPEN_PLAYER = "app.whisp.OPEN_PLAYER"
    const val ACTION_RESUME_PLAYBACK = "app.whisp.RESUME_PLAYBACK"
    const val ACTION_OPEN_STORAGE = "app.whisp.OPEN_STORAGE"
    const val ACTION_START_SLEEP_TIMER = "app.whisp.START_SLEEP_TIMER"
    const val EXTRA_MINUTES = "minutes"

    private val workCodeRegex = Regex("(?i)(?<![A-Za-z0-9])((?:RJ|VJ|BJ)[0-9]{6,8})(?![A-Za-z0-9])")

    fun parse(intent: Intent?): ExternalLaunchAction? {
        if (intent == null) return null
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
        return try {
            when (intent.action) {
                ACTION_OPEN_PLAYER -> ExternalLaunchAction.OpenPlayer
                ACTION_RESUME_PLAYBACK -> ExternalLaunchAction.ResumePlayback
                ACTION_OPEN_STORAGE -> ExternalLaunchAction.OpenStorage
                ACTION_START_SLEEP_TIMER ->
                    ExternalLaunchAction.StartSleepTimer(
                        intent.getIntExtra(EXTRA_MINUTES, 30).coerceIn(1, 180),
                    )
                Intent.ACTION_SEND -> {
                    val text =
                        intent.getStringExtra(Intent.EXTRA_TEXT)
                            ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                    text?.let(::parseTextPayload)
                }
                Intent.ACTION_PROCESS_TEXT -> {
                    val text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                    text?.let(::parseTextPayload)
                }
                Intent.ACTION_VIEW -> parseViewIntent(intent)
                else -> null
            }
        } catch (_: RuntimeException) {
            null
        }
    }

    internal fun parseTextPayload(raw: String): ExternalLaunchAction? {
        val text = normalizedAsmrInput(raw)
        if (text.isBlank()) return null
        asmrWorkNumber(text)?.let { directId ->
            val code =
                extractWorkCode(text)?.takeIf {
                    !it.startsWith("RJ") || it.removePrefix("RJ").toLongOrNull() == directId
                } ?: formatRjCode(directId)
            return ExternalLaunchAction.OpenWorkCode(code, directId)
        }
        val matchedUrlId =
            Regex("https?://\\S+", RegexOption.IGNORE_CASE)
                .findAll(text)
                .map { it.value.trimEnd(')', ']', '.', ',', '>', '"', '\'') }
                .firstNotNullOfOrNull { token -> asmrWorkNumber(token)?.let { token to it } }
        if (matchedUrlId != null) {
            val (matchedUrl, directId) = matchedUrlId
            val code =
                extractWorkCode(matchedUrl)?.takeIf {
                    !it.startsWith("RJ") || it.removePrefix("RJ").toLongOrNull() == directId
                } ?: formatRjCode(directId)
            return ExternalLaunchAction.OpenWorkCode(code, directId)
        }
        extractWorkCode(text)?.let { code ->
            val numeric = code.drop(2).toLongOrNull()
            if (numeric != null && numeric > 0L) {
                val asmrId = if (code.startsWith("RJ")) numeric else null
                return ExternalLaunchAction.OpenWorkCode(code, asmrId)
            }
        }
        val compact = text.lineSequence().firstOrNull()?.trim()?.take(120).orEmpty()
        return if (compact.isNotBlank()) ExternalLaunchAction.SearchQuery(compact) else null
    }

    private fun parseViewIntent(intent: Intent): ExternalLaunchAction? {
        val uri = intent.data ?: return null
        val scheme = uri.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") {
            return parseTextPayload(uri.toString())
        }
        if (scheme == "content" || scheme == "file") {
            return ExternalLaunchAction.PlayExternalMedia(uri, intent.type)
        }
        return null
    }

    internal fun extractWorkCode(text: String): String? {
        val match = workCodeRegex.find(text) ?: return null
        return match.groupValues[1].uppercase()
    }

    private fun formatRjCode(id: Long): String =
        if (id >= 1_000_000L) String.format(java.util.Locale.ROOT, "RJ%08d", id)
        else String.format(java.util.Locale.ROOT, "RJ%06d", id)

    fun saveToBundle(action: ExternalLaunchAction?, outState: Bundle, prefix: String) {
        if (action == null) {
            outState.remove("$prefix:kind")
            return
        }
        when (action) {
            ExternalLaunchAction.OpenPlayer -> outState.putString("$prefix:kind", "open-player")
            ExternalLaunchAction.ResumePlayback ->
                outState.putString("$prefix:kind", "resume-playback")
            ExternalLaunchAction.OpenStorage -> outState.putString("$prefix:kind", "open-storage")
            is ExternalLaunchAction.StartSleepTimer -> {
                outState.putString("$prefix:kind", "sleep-timer")
                outState.putInt("$prefix:minutes", action.minutes)
            }
            is ExternalLaunchAction.OpenWorkCode -> {
                outState.putString("$prefix:kind", "work-code")
                outState.putString("$prefix:code", action.code)
                action.asmrId?.let { outState.putLong("$prefix:asmr-id", it) }
            }
            is ExternalLaunchAction.SearchQuery -> {
                outState.putString("$prefix:kind", "search")
                outState.putString("$prefix:query", action.query)
            }
            is ExternalLaunchAction.PlayExternalMedia -> {
                outState.putString("$prefix:kind", "external-media")
                outState.putString("$prefix:uri", action.uri.toString())
                action.mimeType?.let { outState.putString("$prefix:mime", it) }
            }
        }
    }

    fun restoreFromBundle(savedState: Bundle?, prefix: String): ExternalLaunchAction? {
        if (savedState == null) return null
        return when (savedState.getString("$prefix:kind")) {
            "open-player" -> ExternalLaunchAction.OpenPlayer
            "resume-playback" -> ExternalLaunchAction.ResumePlayback
            "open-storage" -> ExternalLaunchAction.OpenStorage
            "sleep-timer" ->
                ExternalLaunchAction.StartSleepTimer(
                    savedState.getInt("$prefix:minutes", 30).coerceIn(1, 180),
                )
            "work-code" -> {
                val code = savedState.getString("$prefix:code") ?: return null
                val asmrId =
                    if (savedState.containsKey("$prefix:asmr-id"))
                        savedState.getLong("$prefix:asmr-id")
                    else null
                ExternalLaunchAction.OpenWorkCode(code, asmrId)
            }
            "search" -> {
                val query = savedState.getString("$prefix:query") ?: return null
                ExternalLaunchAction.SearchQuery(query)
            }
            "external-media" -> {
                val uri = savedState.getString("$prefix:uri")?.toUri() ?: return null
                ExternalLaunchAction.PlayExternalMedia(uri, savedState.getString("$prefix:mime"))
            }
            else -> null
        }
    }
}
