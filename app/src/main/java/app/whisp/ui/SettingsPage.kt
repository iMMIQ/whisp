// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.whisp.AppGraph
import app.whisp.R
import app.whisp.data.*
import app.whisp.system.AppLockAuthenticator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val SettingsLayoutOptions =
    listOf(
        LibraryLayout.GRID to "标准网格",
        LibraryLayout.COMPACT_GRID to "紧凑网格",
        LibraryLayout.LIST to "紧凑列表",
    )

private val SettingsEditionOptions =
    listOf(
        EditionPreference.COMPACT_MP3 to "MP3 轻享",
        EditionPreference.LOSSLESS_FIRST to "无损优先",
        EditionPreference.DEFAULT to "目录顺序",
    )

@Composable
internal fun SettingsPage(
    graph: AppGraph,
    openStorage: () -> Unit,
    reselectTick: Int = 0,
) {
    val settings by graph.settings.settings.collectAsStateWithLifecycle()
    val audioOutput by graph.audioDevices.output.collectAsStateWithLifecycle()
    val savedDeviceProfiles by graph.settings.deviceAudioProfiles.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = rememberWhispHaptics()
    val listState = rememberLazyListState()
    val usage by rememberStorageUsage(graph)
    var backupBusy by remember { mutableStateOf(false) }
    var pendingRestoreUri by remember { mutableStateOf<android.net.Uri?>(null) }
    var canScheduleExactAlarm by remember {
        mutableStateOf(app.whisp.playback.SleepTimerController.canScheduleExactAlarms(context))
    }
    androidx.lifecycle.compose.LifecycleResumeEffect(context) {
        canScheduleExactAlarm =
            app.whisp.playback.SleepTimerController.canScheduleExactAlarms(context)
        onPauseOrDispose {}
    }

    fun updateSettings(transform: (Settings) -> Settings) {
        scope.launch { graph.settings.update(transform) }
    }

    fun runBackupOp(fallbackError: String, block: suspend () -> String) {
        scope.launchGuarded(
            onBusy = { backupBusy = it },
            onError = { graph.messages.tryEmit(it.message ?: fallbackError) },
        ) {
            val message = block()
            haptics.confirm()
            graph.messages.tryEmit(message)
        }
    }

    val exportBackup =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json"),
        ) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            runBackupOp("导出备份失败") {
                val snapshot = LibraryBackup.exportSnapshot(graph.library, graph.settings)
                val bytes =
                    withContext(Dispatchers.Default) {
                        LibraryBackup.encode(snapshot).toByteArray(Charsets.UTF_8)
                    }
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.use {
                        it.write(bytes)
                        it.flush()
                    } ?: error("无法写入目标文件")
                }
                "本地备份已导出（不含账号凭据）"
            }
        }

    val pickAutoBackupTarget =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json"),
        ) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            runBackupOp("配置自动备份失败") {
                try {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                } catch (_: SecurityException) {
                    error("所选位置不支持持久化读写权限，请改选系统本地存储或兼容文档提供方")
                }
                val targetStr = uri.toString()
                LibraryBackup.writeToUri(context, targetStr, graph.library, graph.settings)
                graph.settings.update { it.copy(autoBackupUri = targetStr) }
                LibraryBackup.scheduleAutoBackup(context, enabled = true)
                "已开启每日自动备份并完成首次同步"
            }
        }

    val importBackup =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            pendingRestoreUri = uri
        }

    pendingRestoreUri?.let { uri ->
        WhispConfirmDialog(
            title = "确认恢复备份",
            message = "恢复将合并并覆盖当前设置、播放进度、书签与歌单（不会关闭已开启的应用锁）。是否继续？",
            confirmLabel = "恢复备份",
            destructive = true,
            onConfirm = {
                pendingRestoreUri = null
                runBackupOp("恢复备份失败") {
                    val raw =
                        withContext(Dispatchers.IO) {
                            context.contentResolver.openInputStream(uri)?.use {
                                boundedRead(it, LibraryBackup.MAX_BACKUP_BYTES)
                                    .toString(Charsets.UTF_8)
                            } ?: error("无法读取备份文件")
                        }
                    val snapshot = withContext(Dispatchers.Default) { LibraryBackup.decode(raw) }
                    val summary =
                        LibraryBackup.importSnapshot(
                            snapshot,
                            graph.library,
                            graph.settings,
                        )
                    "已恢复设置、${summary.restoredProgress} 条进度与 ${summary.restoredBookmarks} 条书签"
                }
            },
            onDismiss = { pendingRestoreUri = null },
        )
    }

    LaunchedEffect(reselectTick) {
        if (reselectTick > 0) listState.animateScrollToItem(0)
    }

    val totalBytes = usage?.let {
        it.offline + it.streaming + it.images + it.customArtwork + it.library
    }

    Column(
        Modifier.fillMaxSize().statusBarsPadding().testTag("settings-page"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.widthIn(max = 760.dp)
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.title_settings),
                style = MaterialTheme.typography.headlineLarge,
                color = Cream,
                modifier =
                    Modifier.weight(1f).semantics {
                        heading()
                    },
            )
        }
        LazyColumn(
            modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "section-comfort") {
                SettingsGroupCard("外观与交互") {
                    Text("作品库布局", style = MaterialTheme.typography.labelLarge, color = Muted)
                    WhispSegmentedRow(
                        options = SettingsLayoutOptions,
                        selected =
                            SettingsLayoutOptions.firstOrNull { it.first == settings.libraryLayout }
                                ?: SettingsLayoutOptions.first(),
                        onSelect = { (mode, _) ->
                            updateSettings { it.copy(libraryLayout = mode) }
                        },
                        label = { it.second },
                    )
                    WhispToggleRow(
                        label = "深夜纯黑背景",
                        subtitle = "OLED 纯黑底色并柔化夜间播放按钮亮度",
                        checked = settings.amoledBlack,
                        tag = "settings-amoled-black",
                        onCheckedChange = { v -> updateSettings { it.copy(amoledBlack = v) } },
                    )
                    WhispToggleRow(
                        label = "触觉反馈",
                        subtitle = "播放控制、精细拖动与手势越阈时的轻微震动",
                        checked = settings.touchFeedback,
                        tag = "settings-touch-feedback",
                        onCheckedChange = { v -> updateSettings { it.copy(touchFeedback = v) } },
                    )
                    WhispToggleRow(
                        label = "减少动态效果",
                        subtitle = "关闭过渡动画与弹性缩放",
                        checked = settings.reduceMotion,
                        tag = "settings-reduce-motion",
                        onCheckedChange = { v -> updateSettings { it.copy(reduceMotion = v) } },
                    )
                }
            }
            item(key = "section-audio") {
                SettingsGroupCard("音声与听感") {
                    AudioComfortControls(
                        settings = settings,
                        tagPrefix = "settings-",
                        monoTag = "settings-mono-audio",
                        speakerOutputLabel = audioOutput.label,
                        onUpdateSettings = ::updateSettings,
                    )
                    if (
                        settings.hasDspEffects ||
                            settings.volumeGain < 0.99f ||
                            savedDeviceProfiles.isNotEmpty()
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (settings.hasDspEffects || settings.volumeGain < 0.99f) {
                                OutlinedButton(
                                    onClick = {
                                        haptics.tick()
                                        updateSettings {
                                            it.copy(
                                                swapChannels = false,
                                                monoAudio = false,
                                                nightDynamics = false,
                                                nightDynamicsStrength = 2,
                                                stereoBalance = 0f,
                                                highPassFilter = false,
                                                volumeGain = 1f,
                                            )
                                        }
                                        graph.messages.tryEmit("已恢复默认音效设置")
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Text("恢复默认音效")
                                }
                            }
                            if (savedDeviceProfiles.isNotEmpty()) {
                                TextButton(
                                    onClick = {
                                        haptics.tick()
                                        scope.launch {
                                            graph.settings.clearDeviceAudioProfiles()
                                            graph.messages.tryEmit(
                                                "已清空 ${savedDeviceProfiles.size} 组耳机听感记忆",
                                            )
                                        }
                                    },
                                ) {
                                    Text("清空耳机记忆（${savedDeviceProfiles.size}）")
                                }
                            }
                        }
                    }
                    WhispToggleRow(
                        label = "摇一摇延长助眠定时",
                        subtitle = "仅在助眠定时期间启用传感器，轻晃手机延长 15 分钟",
                        checked = settings.shakeExtendTimer,
                        tag = "settings-shake-timer",
                        onCheckedChange = { v -> updateSettings { it.copy(shakeExtendTimer = v) } },
                    )
                    if (android.os.Build.VERSION.SDK_INT >= 31 && !canScheduleExactAlarm) {
                        Row(
                            Modifier.fillMaxWidth().padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "精确助眠定时权限",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = Cream,
                                )
                                Text(
                                    "授予闹钟与提醒权限后，夜间定时停止可保持硬件省电卸载",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Muted,
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            android.content.Intent(
                                                android.provider.Settings
                                                    .ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                                "package:${context.packageName}".toUri(),
                                            ),
                                        )
                                    }
                                },
                            ) {
                                Text("前往授权")
                            }
                        }
                    }
                }
            }
            item(key = "section-playback") {
                SettingsGroupCard("播放与字幕") {
                    Text("快进与后退步长", style = MaterialTheme.typography.labelLarge, color = Muted)
                    SkipSecondsSelector(settings.skipSeconds) { sec ->
                        updateSettings { it.copy(skipSeconds = sec) }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.label_playback_speed),
                        style = MaterialTheme.typography.labelLarge,
                        color = Muted,
                    )
                    PlaybackSpeedChips(settings.playbackSpeed, graph.playback::setPlaybackSpeed)
                    SubtitleSizeSlider(settings.subtitleSize) { size ->
                        updateSettings { it.copy(subtitleSize = size) }
                    }
                    Text(
                        stringResource(R.string.label_text_encoding),
                        style = MaterialTheme.typography.labelLarge,
                        color = Muted,
                    )
                    EncodingChips(
                        selected = settings.textEncoding,
                        onSelect = { encoding ->
                            haptics.tick()
                            updateSettings { it.copy(textEncoding = encoding) }
                        },
                    )
                    Text("多版本默认优先", style = MaterialTheme.typography.labelLarge, color = Muted)
                    WhispSegmentedRow(
                        options = SettingsEditionOptions,
                        selected =
                            SettingsEditionOptions.firstOrNull {
                                it.first == settings.editionPreference
                            } ?: SettingsEditionOptions.last(),
                        onSelect = { (pref, _) ->
                            updateSettings { it.copy(editionPreference = pref) }
                        },
                        label = { it.second },
                    )
                    SubtitleLangSelector(
                        title = "主字幕语言偏好",
                        options = SubtitleLang.primaryOptions,
                        selected = settings.preferredPrimarySubtitleLang,
                        onSelect = { code ->
                            updateSettings { it.copy(preferredPrimarySubtitleLang = code) }
                        },
                    )
                    SubtitleLangSelector(
                        title = "自动双语副字幕语言",
                        options = SubtitleLang.secondaryOptions,
                        selected = settings.preferredSecondarySubtitleLang,
                        onSelect = { code ->
                            updateSettings { it.copy(preferredSecondarySubtitleLang = code) }
                        },
                    )
                }
            }
            item(key = "section-privacy") {
                SettingsGroupCard("隐私保护") {
                    WhispToggleRow(
                        label = "隐藏通知封面与标题",
                        subtitle = "系统媒体通知仅显示「正在收听」",
                        checked = settings.hideArtwork,
                        tag = "settings-notification-privacy",
                        onCheckedChange = { v -> updateSettings { it.copy(hideArtwork = v) } },
                    )
                    if (Build.VERSION.SDK_INT >= 33) {
                        WhispToggleRow(
                            label = "隐藏最近任务预览",
                            subtitle = "切换多任务卡片时隐藏应用画面",
                            checked = settings.hideRecents,
                            tag = "settings-recents-privacy",
                            onCheckedChange = { v -> updateSettings { it.copy(hideRecents = v) } },
                        )
                    }
                    WhispToggleRow(
                        label = "应用锁（生物识别 / 锁屏密码）",
                        subtitle = "启动或切后台超过 30 秒后验证解锁，不影响后台播放",
                        checked = settings.appLockEnabled,
                        tag = "settings-app-lock",
                        onCheckedChange = { checked ->
                            if (checked && !AppLockAuthenticator.isDeviceSecure(context)) {
                                graph.messages.tryEmit("请先在系统设置中开启锁屏密码或生物识别")
                            } else {
                                updateSettings { it.copy(appLockEnabled = checked) }
                            }
                        },
                    )
                }
            }
            item(key = "section-network-backup") {
                SettingsGroupCard("网络与数据迁移") {
                    WhispToggleRow(
                        label = "仅在 Wi-Fi 下离线下载",
                        subtitle = "避免无损音声与视频意外消耗移动数据流量",
                        checked = settings.wifiOnlyDownloads,
                        tag = "settings-wifi-only-downloads",
                        onCheckedChange = { v ->
                            updateSettings { it.copy(wifiOnlyDownloads = v) }
                        },
                    )
                    if (backupBusy) {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = Rose,
                            )
                            Text(
                                "正在处理备份数据…",
                                style = MaterialTheme.typography.bodySmall,
                                color = Rose,
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            enabled = !backupBusy,
                            onClick = {
                                val stamp =
                                    SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                                exportBackup.launch("whisp-backup-$stamp.json")
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(WhispIcons.Outlined.FileUpload, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("导出备份")
                        }
                        OutlinedButton(
                            enabled = !backupBusy,
                            onClick = { importBackup.launch(arrayOf("application/json", "*/*")) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(WhispIcons.Outlined.FileDownload, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("恢复备份")
                        }
                    }
                    Text(
                        "备份包含设置、歌单、个人标签、书签、播放进度与单曲字幕偏移，不含任何 NAS 密码或账号 Cookie",
                        style = MaterialTheme.typography.bodySmall,
                        color = Muted,
                    )
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                    val autoEnabled = settings.autoBackupUri.isNotBlank()
                    val currentLocale =
                        androidx.compose.ui.platform.LocalLocale.current.platformLocale
                    val lastSyncLabel =
                        remember(settings.lastAutoBackupAt, currentLocale) {
                            if (settings.lastAutoBackupAt > 0L) {
                                val pattern =
                                    android.text.format.DateFormat.getBestDateTimePattern(
                                        currentLocale,
                                        "MMddHHmm",
                                    )
                                SimpleDateFormat(pattern, currentLocale)
                                    .format(Date(settings.lastAutoBackupAt))
                            } else null
                        }
                    Text(
                        if (autoEnabled) {
                            "每日自动备份：已开启" + (lastSyncLabel?.let { " · 上次 $it" } ?: "")
                        } else "每日自动备份：未开启",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (autoEnabled) Rose else Muted,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            enabled = !backupBusy,
                            onClick = { pickAutoBackupTarget.launch("whisp-auto-backup.json") },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text(if (autoEnabled) "更换备份文件" else "选择自动备份文件")
                        }
                        if (autoEnabled) {
                            FilledTonalButton(
                                enabled = !backupBusy,
                                onClick = {
                                    runBackupOp("同步失败") {
                                        LibraryBackup.writeToUri(
                                            context,
                                            settings.autoBackupUri,
                                            graph.library,
                                            graph.settings,
                                        )
                                        "自动备份已同步"
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text("立即同步")
                            }
                        }
                    }
                    if (autoEnabled) {
                        TextButton(
                            enabled = !backupBusy,
                            onClick = {
                                scope.launch {
                                    graph.settings.update { it.copy(autoBackupUri = "") }
                                    LibraryBackup.scheduleAutoBackup(context, enabled = false)
                                    graph.messages.tryEmit("已关闭定时自动备份")
                                }
                            },
                            contentPadding = PaddingValues(0.dp),
                        ) {
                            Text("关闭自动备份", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
            item(key = "section-storage") {
                WhispCardRow(
                    radius = 20.dp,
                    padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
                    onClick = openStorage,
                ) {
                    Box(
                        Modifier.size(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Rose.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            WhispIcons.Outlined.Storage,
                            null,
                            tint = Rose,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                        Text("存储与缓存", style = MaterialTheme.typography.titleMedium, color = Cream)
                        Text(
                            totalBytes?.let {
                                "已占用 ${formatBytesCompact(it)} · 缓存上限 ${settings.streamingCacheMiB} MiB"
                            } ?: "查看离线下载与在线播放缓存",
                            style = MaterialTheme.typography.bodySmall.tnum,
                            color = Muted,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Icon(
                        WhispIcons.Outlined.ChevronRight,
                        null,
                        tint = Muted,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            item(key = "section-about") {
                val versionLabel =
                    remember(context) {
                        runCatching {
                                @Suppress("DEPRECATION")
                                val info =
                                    context.packageManager.getPackageInfo(context.packageName, 0)
                                info.versionName.orEmpty().ifBlank { "—" }
                            }
                            .getOrDefault("—")
                    }
                SettingsGroupCard("关于 Whisp") {
                    Text(
                        "版本 $versionLabel · LGPL-3.0-or-later",
                        style = MaterialTheme.typography.bodyMedium.tnum,
                        color = Cream,
                    )
                    Text(
                        "本地数据仅保存在当前设备，凭据经 Android Keystore 加密，已禁用系统云备份。",
                        style = MaterialTheme.typography.bodySmall,
                        color = Muted,
                    )
                    Text(
                        "原生网络组件使用 libnfs 8.0.0（LGPL-2.1-or-later / BSD）与 libsmb2 7.0.0（LGPL-2.1-or-later），完整许可声明见安装包 assets/licenses/。",
                        style = MaterialTheme.typography.bodySmall,
                        color = Muted,
                    )
                }
            }
            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun SubtitleLangSelector(
    title: String,
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    val haptics = rememberWhispHaptics()
    Text(title, style = MaterialTheme.typography.labelLarge, color = Muted)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(options, key = { it }) { code ->
            FilterChip(
                selected = selected == code,
                onClick = {
                    haptics.tick()
                    onSelect(code)
                },
                label = { Text(SubtitleLang.label(code)) },
            )
        }
    }
}

@Composable
private fun SettingsGroupCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    WhispCard(padding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            color = Rose,
            modifier = Modifier.semantics { heading() },
        )
        content()
    }
}
