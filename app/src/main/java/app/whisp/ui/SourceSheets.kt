// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.whisp.AppGraph
import app.whisp.R
import app.whisp.data.*
import app.whisp.system.LanDiscovery

internal fun sourceIcon(kind: SourceKind?): ImageVector =
    when (kind) {
        SourceKind.LOCAL -> WhispIcons.Outlined.FolderOpen
        SourceKind.SMB -> WhispIcons.Outlined.Dns
        SourceKind.NFS -> WhispIcons.Outlined.Lan
        SourceKind.WEBDAV -> WhispIcons.Outlined.CloudQueue
        SourceKind.ASMRONE -> WhispIcons.Outlined.Headphones
        SourceKind.DLSITE -> WhispIcons.Outlined.AccountCircle
        null -> WhispIcons.Outlined.CloudQueue
    }

internal fun sourceLabel(kind: SourceKind?): String =
    when (kind) {
        SourceKind.LOCAL -> "本地目录"
        SourceKind.SMB -> "SMB 共享"
        SourceKind.NFS -> "NFS 网络文件"
        SourceKind.WEBDAV -> "WebDAV"
        SourceKind.ASMRONE -> "在线目录"
        SourceKind.DLSITE -> "官方已购"
        null -> "来源"
    }

@Composable
internal fun AddSourceSheet(
    onDismiss: () -> Unit,
    onAddDlsite: () -> Unit,
    onAddAsmrOne: () -> Unit,
    onAddCustomAsmr: () -> Unit,
    onAddLocal: () -> Unit,
    onAddRemote: (SourceKind) -> Unit,
) {
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Text(
            "添加来源",
            style = MaterialTheme.typography.headlineSmall,
            color = whispColors.textPrimary,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
        )
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()) {
            WhispSheetRow(
                icon = WhispIcons.Outlined.AccountCircle,
                title = "DLsite",
                subtitle = "登录 viviON ID 同步已购音声",
                onClick = {
                    onDismiss()
                    onAddDlsite()
                },
            )
            WhispSheetRow(
                icon = WhispIcons.Outlined.Headphones,
                title = "ASMR.ONE",
                subtitle = "浏览公开作品目录与在线字幕",
                onClick = {
                    onDismiss()
                    onAddAsmrOne()
                },
            )
            WhispSheetRow(
                icon = WhispIcons.Outlined.Explore,
                title = "自定义 Kikoeru / 镜像站",
                subtitle = "连接 ASMR.ONE 镜像或自建 Kikoeru 服务器",
                onClick = {
                    onDismiss()
                    onAddCustomAsmr()
                },
            )
            WhispSheetRow(
                icon = WhispIcons.Outlined.FolderOpen,
                title = "本地目录",
                subtitle = "授权扫描设备中的音频与视频文件夹",
                onClick = {
                    onDismiss()
                    onAddLocal()
                },
            )
            WhispSheetRow(
                icon = WhispIcons.Outlined.Dns,
                title = "SMB",
                subtitle = "连接局域网 SMB 2/3 文件共享",
                onClick = {
                    onDismiss()
                    onAddRemote(SourceKind.SMB)
                },
            )
            WhispSheetRow(
                icon = WhispIcons.Outlined.CloudQueue,
                title = "WebDAV",
                subtitle = "通过 HTTPS 挂载远程媒体库",
                onClick = {
                    onDismiss()
                    onAddRemote(SourceKind.WEBDAV)
                },
            )
            WhispSheetRow(
                icon = WhispIcons.Outlined.Lan,
                title = "NFS",
                subtitle = "直连 NAS 导出目录（NFS 3 / 4.0 / 4.2）",
                onClick = {
                    onDismiss()
                    onAddRemote(SourceKind.NFS)
                },
            )
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
internal fun SourceActionsSheet(
    source: SourceEntity,
    onDismiss: () -> Unit,
    onBrowseOnline: (String) -> Unit,
    onBrowseDlsite: (String) -> Unit,
    onScan: (String) -> Unit,
    onEditAsmr: (String) -> Unit,
    onReloginDlsite: (String) -> Unit,
    onRequestRemove: (SourceEntity) -> Unit,
) {
    WhispSheet(onDismissRequest = onDismiss) { dismiss ->
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding(),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val ext = whispColors
                Text(
                    source.name,
                    style = MaterialTheme.typography.headlineSmall,
                    color = ext.textPrimary,
                )
                if (source.kindType != SourceKind.DLSITE) {
                    Text(source.root, color = ext.textSecondary, fontSize = 13.sp)
                }
                source.error?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            val kind = source.kindType
            if (kind == SourceKind.ASMRONE || kind == SourceKind.DLSITE) {
                WhispSheetRow(icon = WhispIcons.Outlined.Explore, title = "浏览") {
                    onDismiss()
                    if (kind == SourceKind.ASMRONE) onBrowseOnline(source.id)
                    else onBrowseDlsite(source.id)
                }
            }
            WhispSheetRow(
                icon = WhispIcons.Outlined.Refresh,
                title =
                    when (kind) {
                        SourceKind.ASMRONE -> "更新已加入作品"
                        SourceKind.DLSITE -> "同步已购作品"
                        else -> "刷新"
                    },
                subtitle =
                    if (kind != SourceKind.ASMRONE && kind != SourceKind.DLSITE) "重新扫描此来源的音频与字幕"
                    else null,
            ) {
                onScan(source.id)
                dismiss()
            }
            if (kind == SourceKind.ASMRONE) {
                WhispSheetRow(
                    icon = WhispIcons.Outlined.Tune,
                    title = "节点切换与账号登录",
                    subtitle =
                        if (source.username.isNotBlank()) "${source.root} · ${source.username}"
                        else source.root,
                ) {
                    dismiss()
                    onEditAsmr(source.id)
                }
            } else if (kind == SourceKind.DLSITE) {
                WhispSheetRow(icon = WhispIcons.AutoMirrored.Outlined.Login, title = "重新登录") {
                    dismiss()
                    onReloginDlsite(source.id)
                }
            }
            WhispSheetRow(
                icon = WhispIcons.Outlined.DeleteOutline,
                title = if (kind == SourceKind.DLSITE) "退出账号" else "移除来源",
                tint = MaterialTheme.colorScheme.error,
            ) {
                dismiss()
                onRequestRemove(source)
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

private val NfsVersionOptions = listOf(3 to "NFS 3", 4 to "NFS 4.0", 42 to "NFS 4.2")

@Composable
internal fun RemoteSourceDialog(graph: AppGraph, kind: SourceKind, dismiss: () -> Unit) {
    var name by rememberSaveable(kind) { mutableStateOf("") }
    var address by rememberSaveable(kind) { mutableStateOf("") }
    var username by rememberSaveable(kind) { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var allowUnencryptedSmb by rememberSaveable(kind) { mutableStateOf(false) }
    var version by rememberSaveable(kind) { mutableIntStateOf(4) }
    var uid by rememberSaveable(kind) { mutableStateOf("65534") }
    var gid by rememberSaveable(kind) { mutableStateOf("65534") }
    var connecting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val discoveredServices by
        remember(context, kind) { LanDiscovery.discover(context, kind) }
            .collectAsStateWithLifecycle(initialValue = emptyList())
    val title =
        when (kind) {
            SourceKind.SMB -> "SMB"
            SourceKind.NFS -> "NFS"
            else -> "WebDAV"
        }
    WhispSheet(onDismissRequest = { if (!connecting) dismiss() }, dismissible = !connecting) { close
        ->
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .navigationBarsPadding()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val ext = whispColors
            Text(title, style = MaterialTheme.typography.headlineSmall, color = ext.textPrimary)
            if (discoveredServices.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "发现的局域网设备",
                        style = MaterialTheme.typography.labelLarge,
                        color = ext.textSecondary,
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(discoveredServices, key = { "${it.name}|${it.host}:${it.port}" }) {
                            svc ->
                            AssistChip(
                                onClick = {
                                    if (name.isBlank()) name = svc.name
                                    address = svc.suggestedUrl()
                                },
                                label = { Text("${svc.name} (${svc.host})") },
                                leadingIcon = {
                                    Icon(WhispIcons.Outlined.Lan, null, Modifier.size(16.dp))
                                },
                            )
                        }
                    }
                }
            }
            WhispTextField(name, { name = it }, label = "名称")
            WhispTextField(
                value = address,
                onValueChange = { address = it },
                label = "地址",
                placeholder =
                    when (kind) {
                        SourceKind.SMB -> "smb://nas.example/media/Audio/"
                        SourceKind.NFS -> "nfs://nas.example/media/Audio"
                        else -> "https://nas.example/Audio/"
                    },
            )
            if (kind == SourceKind.NFS) {
                WhispSegmentedRow(
                    options = NfsVersionOptions,
                    selected =
                        NfsVersionOptions.firstOrNull { it.first == version }
                            ?: NfsVersionOptions[1],
                    onSelect = { (value, _) -> version = value },
                    label = { it.second },
                    enabled = !connecting,
                    tickHaptic = false,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    WhispTextField(
                        uid,
                        { uid = it },
                        Modifier.weight(1f),
                        label = "UID",
                        keyboardType = KeyboardType.Number,
                    )
                    WhispTextField(
                        gid,
                        { gid = it },
                        Modifier.weight(1f),
                        label = "GID",
                        keyboardType = KeyboardType.Number,
                    )
                }
            } else {
                WhispTextField(username, { username = it }, label = "账号")
                WhispTextField(password, { password = it }, label = "密码", password = true)
                if (kind == SourceKind.SMB) {
                    WhispToggleRow(
                        label = stringResource(R.string.label_smb_compat),
                        checked = allowUnencryptedSmb,
                        enabled = !connecting,
                        onCheckedChange = { allowUnencryptedSmb = it },
                    )
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            WhispSheetFooter(
                confirmLabel = "连接",
                busy = connecting,
                confirmSpinner = true,
                onCancel = close,
                onConfirm = {
                    error = null
                    scope.launchGuarded(
                        onBusy = { connecting = it },
                        onError = { error = it.message ?: "连接失败" },
                    ) {
                        val id =
                            when (kind) {
                                SourceKind.SMB ->
                                    graph.library.addSmb(
                                        name,
                                        address,
                                        username,
                                        password,
                                        encrypt = if (allowUnencryptedSmb) false else null,
                                    )
                                SourceKind.NFS ->
                                    graph.library.addNfs(
                                        name,
                                        address,
                                        version,
                                        uid.trim().toIntOrNull() ?: error("UID 应为非负整数"),
                                        gid.trim().toIntOrNull() ?: error("GID 应为非负整数"),
                                    )
                                else -> graph.library.addWebDav(name, address, username, password)
                            }
                        graph.sync.scheduleScan(id, force = true)
                        close()
                    }
                },
            )
        }
    }
}
