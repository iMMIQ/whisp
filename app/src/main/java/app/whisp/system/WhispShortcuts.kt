// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.system

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import app.whisp.AppGraph
import app.whisp.MainActivity
import app.whisp.R
import app.whisp.ui.shortTitle
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Publishes privacy-aware dynamic Android App Shortcuts (Resume, 30m Sleep Timer, Storage).
 * Automatically anonymizes titles whenever [Settings.hideArtwork] or [Settings.appLockEnabled] is
 * enabled.
 */
object WhispShortcuts {
    const val ID_RESUME = "whisp_resume"
    const val ID_SLEEP_30 = "whisp_sleep_30"
    const val ID_STORAGE = "whisp_storage"

    private val publishMutex = Mutex()
    private val refreshGeneration = AtomicLong(0L)
    @Volatile private var lastPublishedKey: Pair<Boolean, String?>? = null

    internal fun resetCacheForTest() {
        lastPublishedKey = null
    }

    fun reportUsed(context: Context, shortcutId: String) {
        try {
            context.getSystemService(ShortcutManager::class.java)?.reportShortcutUsed(shortcutId)
        } catch (_: Exception) {}
    }

    suspend fun refresh(context: Context, graph: AppGraph) {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        val generation = refreshGeneration.incrementAndGet()
        val settings = graph.settings.settingsUpdates.first()
        val latestTitle =
            if (settings.isPrivateExternalMetadata) null
            else
                withContext(Dispatchers.IO) {
                    val dao = graph.database.library()
                    val progress = dao.latestProgress() ?: return@withContext null
                    val work = dao.work(progress.workId) ?: return@withContext null
                    shortTitle(work.title).ifBlank { work.title }.take(24)
                }

        val publishKey = settings.isPrivateExternalMetadata to latestTitle
        publishMutex.withLock {
            if (refreshGeneration.get() != generation) return
            if (
                !settings.isPrivateExternalMetadata &&
                    graph.settings.hasLoadedSettings &&
                    graph.settings.settings.value.isPrivateExternalMetadata
            ) {
                return
            }
            if (lastPublishedKey == publishKey) return

            val icon = Icon.createWithResource(context, R.drawable.ic_whisp)
            fun shortcut(
                id: String,
                shortLabel: String,
                longLabel: String,
                action: String,
                configure: Intent.() -> Unit = {},
            ) =
                ShortcutInfo.Builder(context, id)
                    .setShortLabel(shortLabel)
                    .setLongLabel(longLabel)
                    .setIcon(icon)
                    .setIntent(
                        Intent(context, MainActivity::class.java)
                            .setAction(action)
                            .addFlags(
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
                            )
                            .apply(configure),
                    )
                    .build()

            val updated = runCatching {
                manager.setDynamicShortcuts(
                    listOf(
                        shortcut(
                            ID_RESUME,
                            "继续收听",
                            latestTitle?.let { "继续收听 · $it" } ?: "继续收听上次作品",
                            ExternalIntentParser.ACTION_OPEN_PLAYER,
                        ),
                        shortcut(
                            ID_SLEEP_30,
                            "助眠定时",
                            "开启 30 分钟助眠定时",
                            ExternalIntentParser.ACTION_START_SLEEP_TIMER,
                        ) {
                            putExtra(ExternalIntentParser.EXTRA_MINUTES, 30)
                        },
                        shortcut(
                            ID_STORAGE,
                            "存储与缓存",
                            "查看离线下载与在线缓存",
                            ExternalIntentParser.ACTION_OPEN_STORAGE,
                        ),
                    ),
                )
            }
                .getOrDefault(false)
            if (updated) {
                lastPublishedKey = publishKey
            }
        }
    }
}
