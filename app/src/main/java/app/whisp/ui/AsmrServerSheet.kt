// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.whisp.AppGraph
import app.whisp.data.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AsmrServerSheet(
    graph: AppGraph,
    existing: SourceEntity?,
    onChanged: (String) -> Unit = {},
    onSaved: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sources by graph.library.sourceList.collectAsStateWithLifecycle()
    var activeSourceId by rememberSaveable(existing?.id) { mutableStateOf(existing?.id) }
    val liveSource =
        remember(sources, activeSourceId, existing) {
            activeSourceId?.let { id ->
                sources.firstOrNull { it.id == id && it.kindType == SourceKind.ASMRONE }
            } ?: existing
        }

    var name by rememberSaveable(liveSource?.id) { mutableStateOf(liveSource?.name ?: "ASMR.ONE") }
    var root by
        rememberSaveable(liveSource?.id) {
            mutableStateOf(liveSource?.root ?: AsmrOneClient.API_ROOT)
        }
    var accountInput by rememberSaveable(liveSource?.id) { mutableStateOf("") }
    var passwordInput by remember(liveSource?.id) { mutableStateOf("") }
    var manualToken by remember(liveSource?.id) { mutableStateOf("") }

    val initialCustom =
        remember(liveSource?.id) {
            val host = liveSource?.root?.toHttpUrlOrNull()?.host
            existing == null || (host != null && !AsmrOneClient.isOfficialMirrorHost(host))
        }
    var showAdvanced by rememberSaveable(liveSource?.id) { mutableStateOf(initialCustom) }

    var probes by remember { mutableStateOf<Map<String, AsmrMirrorProbe>>(emptyMap()) }
    var probing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var infoMessage by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val scope = rememberCoroutineScope()
    val haptics = rememberWhispHaptics()

    LaunchedEffect(liveSource?.root) {
        liveSource?.root?.let { latestRoot -> if (!busy) root = latestRoot }
    }

    val candidateMirrors =
        remember(root) {
            val normalizedCustom = runCatching {
                AsmrOneClient.normalizeRootUrl(root.trim()).toString()
            }
                .getOrNull()
            if (normalizedCustom != null && normalizedCustom !in AsmrOneClient.MIRROR_PRESETS) {
                AsmrOneClient.MIRROR_PRESETS + normalizedCustom
            } else AsmrOneClient.MIRROR_PRESETS
        }

    val fastestReachable =
        remember(probes) {
            probes.values.filter { it.reachable }.minByOrNull { it.latencyMs ?: Long.MAX_VALUE }
        }

    fun runBusy(
        fallbackError: String,
        clearInfo: Boolean = true,
        block: suspend () -> Unit,
    ) {
        errorMessage = null
        if (clearInfo) infoMessage = null
        scope.launchGuarded(
            onBusy = { busy = it },
            onError = { errorMessage = it.message ?: fallbackError },
            block = block,
        )
    }

    var manualMirrorSeq by remember { mutableIntStateOf(0) }
    val currentLiveSource by rememberUpdatedState(liveSource)

    fun runProbe(autoSelectFastest: Boolean = false) {
        if (probing) return
        errorMessage = null
        val startSeq = manualMirrorSeq
        scope.launchGuarded(
            onBusy = { probing = it },
            onError = { errorMessage = it.message ?: "节点测速失败" },
        ) {
            val results = AsmrOneClient.probeMirrors(graph.onlineHttp, candidateMirrors)
            probes = results.associateBy { it.root.trimEnd('/') }
            if (autoSelectFastest && manualMirrorSeq == startSeq && !busy) {
                val best = results.firstOrNull { it.reachable }
                if (best == null) {
                    errorMessage = "所有候选节点均不可达，请检查网络设置"
                } else {
                    root = best.root
                    val src = currentLiveSource
                    if (src != null && src.root.trimEnd('/') != best.root.trimEnd('/')) {
                        val oldHost = src.root.toHttpUrlOrNull()?.host.orEmpty()
                        val newHost = best.root.toHttpUrlOrNull()?.host.orEmpty()
                        val clusterChanged =
                            oldHost.isNotEmpty() &&
                                newHost.isNotEmpty() &&
                                !AsmrOneClient.sameTrustCluster(oldHost, newHost)
                        val cleared = graph.library.switchAsmrMirror(src.id, best.root)
                        val resetUserScoped = cleared || clusterChanged
                        infoMessage =
                            if (cleared) "已切换至 ${best.host}（${best.latencyMs} ms），跨站点凭证已清除"
                            else "已切换至最快节点 ${best.host}（${best.latencyMs} ms）"
                        graph.refreshAsmrCatalogs(
                            src.id,
                            clearItems = true,
                            resetPlaylist = resetUserScoped,
                            resetReviews = resetUserScoped,
                        )
                        onChanged(src.id)
                    } else {
                        infoMessage = "当前最快节点：${best.host}（${best.latencyMs} ms）"
                    }
                }
            }
        }
    }

    fun selectPresetMirror(preset: String) {
        haptics.tick()
        manualMirrorSeq++
        root = preset
        val src = liveSource ?: return
        if (src.root.trimEnd('/') == preset.trimEnd('/') || busy) return
        runBusy("切换节点失败", clearInfo = false) {
            val oldHost = src.root.toHttpUrlOrNull()?.host.orEmpty()
            val newHost = preset.toHttpUrlOrNull()?.host.orEmpty()
            val clusterChanged =
                oldHost.isNotEmpty() &&
                    newHost.isNotEmpty() &&
                    !AsmrOneClient.sameTrustCluster(oldHost, newHost)
            val cleared = graph.library.switchAsmrMirror(src.id, preset)
            val resetUserScoped = cleared || clusterChanged
            val host = newHost.ifEmpty { preset }
            infoMessage = if (cleared) "已切换至 $host，跨站点登录凭证已清除" else "已切换节点至 $host"
            graph.refreshAsmrCatalogs(
                src.id,
                clearItems = true,
                resetPlaylist = resetUserScoped,
                resetReviews = resetUserScoped,
            )
            onChanged(src.id)
        }
    }

    val isLoggedIn = liveSource?.secret?.isNotBlank() == true

    val ext = whispColors
    WhispSheet(onDismissRequest = { if (!busy) onDismiss() }, dismissible = !busy) { close ->
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .navigationBarsPadding()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                if (liveSource != null) "ASMR.ONE 节点与账号" else "添加 Kikoeru / 镜像站",
                style = MaterialTheme.typography.headlineSmall,
                color = ext.textPrimary,
            )

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "服务器节点",
                    style = MaterialTheme.typography.labelLarge,
                    color = ext.textSecondary,
                    modifier = Modifier.weight(1f),
                )
                if (fastestReachable != null) {
                    TextButton(
                        enabled = !probing && !busy,
                        onClick = { runProbe(autoSelectFastest = true) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text("选最快", fontSize = 13.sp)
                    }
                }
                TextButton(
                    enabled = !probing && !busy,
                    onClick = {
                        runProbe(autoSelectFastest = fastestReachable == null && liveSource != null)
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.testTag("asmr-probe-btn"),
                ) {
                    if (probing) {
                        CircularProgressIndicator(
                            Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = ext.accent,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("测速中", fontSize = 13.sp)
                    } else {
                        Text(if (probes.isEmpty()) "测速优选" else "重测延迟", fontSize = 13.sp)
                    }
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AsmrOneClient.MIRROR_PRESETS.forEach { preset ->
                    val key = preset.trimEnd('/')
                    val selected = root.trim().trimEnd('/') == key
                    val probe = probes[key]
                    val hostLabel = preset.removePrefix("https://").trimEnd('/')
                    val chipText =
                        when {
                            probe == null -> hostLabel
                            probe.reachable -> "$hostLabel · ${probe.latencyMs}ms"
                            else -> "$hostLabel · 不可达"
                        }
                    FilterChip(
                        selected = selected,
                        enabled = !busy,
                        onClick = { selectPresetMirror(preset) },
                        label = {
                            Text(
                                chipText,
                                style = MaterialTheme.typography.labelMedium.tnum,
                                color =
                                    when {
                                        probe != null && !probe.reachable ->
                                            MaterialTheme.colorScheme.error
                                        selected -> ext.accent
                                        else -> ext.textPrimary
                                    },
                            )
                        },
                    )
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)

            Text(
                "ASMR.ONE 账号",
                style = MaterialTheme.typography.labelLarge,
                color = ext.textSecondary,
            )
            if (liveSource != null && isLoggedIn) {
                WhispCard(radius = 14.dp, padding = PaddingValues(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            WhispIcons.Outlined.AccountCircle,
                            null,
                            tint = ext.accent,
                            modifier = Modifier.size(22.dp),
                        )
                        Column(Modifier.weight(1f).padding(start = 10.dp)) {
                            Text(
                                liveSource.username.ifBlank { "已配置访问令牌" },
                                style = MaterialTheme.typography.titleSmall,
                                color = ext.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "登录凭证已本机加密，切换官方节点自动保留",
                                style = MaterialTheme.typography.bodySmall,
                                color = ext.textSecondary,
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                runBusy("会话校验失败") {
                                    val session = graph.library.verifyAsmrSession(liveSource.id)
                                    infoMessage = "会话有效：${session.username.ifBlank { "已认证" }}"
                                    graph.refreshAsmrCatalogs(liveSource.id, clearItems = true)
                                    onChanged(liveSource.id)
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("验证会话")
                        }
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                runBusy("退出失败") {
                                    graph.library.logoutAsmrOne(liveSource.id)
                                    infoMessage = "已退出当前账号"
                                    graph.refreshAsmrCatalogs(
                                        liveSource.id,
                                        clearItems = true,
                                        resetPlaylist = true,
                                        resetReviews = true,
                                    )
                                    onChanged(liveSource.id)
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("退出登录", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            } else {
                WhispTextField(
                    value = accountInput,
                    onValueChange = { accountInput = it },
                    label = "账号 / 邮箱",
                    enabled = !busy,
                    keyboardType = KeyboardType.Email,
                    modifier = Modifier.testTag("asmr-login-user"),
                )
                WhispTextField(
                    value = passwordInput,
                    onValueChange = { passwordInput = it },
                    label = "密码",
                    enabled = !busy,
                    password = true,
                    modifier = Modifier.testTag("asmr-login-pass"),
                )
                Button(
                    enabled = !busy && accountInput.isNotBlank() && passwordInput.isNotEmpty(),
                    onClick = {
                        manualMirrorSeq++
                        runBusy("登录失败") {
                            val (targetId, session) =
                                if (liveSource != null) {
                                    liveSource.id to
                                        graph.library.loginAsmrOne(
                                            sourceId = liveSource.id,
                                            username = accountInput,
                                            password = passwordInput,
                                            rootOverride = root,
                                        )
                                } else {
                                    graph.library.addAndLoginAsmrOne(
                                        name = name,
                                        root = root,
                                        username = accountInput,
                                        password = passwordInput,
                                    )
                                }
                            activeSourceId = targetId
                            passwordInput = ""
                            infoMessage = "登录成功：${session.username}"
                            graph.refreshAsmrCatalogs(
                                targetId,
                                clearItems = true,
                                resetPlaylist = true,
                            )
                            onChanged(targetId)
                            if (existing == null) onSaved(targetId)
                        }
                    },
                    modifier =
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("asmr-login-submit"),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(WhispIcons.AutoMirrored.Outlined.Login, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (busy) "登录中" else "登录账号", fontWeight = FontWeight.SemiBold)
                }
            }

            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { showAdvanced = !showAdvanced }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "自定义服务器与手动令牌",
                    style = MaterialTheme.typography.labelLarge,
                    color = ext.textSecondary,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    if (showAdvanced) WhispIcons.Outlined.KeyboardArrowUp
                    else WhispIcons.Outlined.KeyboardArrowDown,
                    null,
                    tint = ext.textSecondary,
                    modifier = Modifier.size(20.dp),
                )
            }

            WhispExpandVisibility(visible = showAdvanced) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    WhispTextField(name, { name = it }, label = "名称", enabled = !busy)
                    WhispTextField(
                        value = root,
                        onValueChange = {
                            manualMirrorSeq++
                            root = it
                        },
                        label = "API 地址（HTTPS）",
                        placeholder = "https://api.asmr-200.com/",
                        enabled = !busy,
                    )
                    WhispTextField(
                        value = manualToken,
                        onValueChange = { manualToken = it },
                        label =
                            if (isLoggedIn) "手动覆盖令牌（留空保持现有，输入空格清除）"
                            else "Bearer Token（私有 Kikoeru 可选）",
                        enabled = !busy,
                        password = true,
                    )
                }
            }

            infoMessage?.let {
                Text(it, color = ext.accent, style = MaterialTheme.typography.bodySmall)
            }
            errorMessage?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            val hasConfigChanges =
                liveSource == null ||
                    name.trim() != liveSource.name ||
                    root.trim().trimEnd('/') != liveSource.root.trimEnd('/') ||
                    manualToken.isNotEmpty()

            WhispSheetFooter(
                cancelLabel = if (liveSource == null) "取消" else "完成",
                confirmLabel = if (hasConfigChanges) (if (busy) "保存中" else "保存配置") else null,
                busy = busy,
                onCancel = close,
                onConfirm =
                    if (hasConfigChanges) {
                        {
                            manualMirrorSeq++
                            runBusy("保存失败", clearInfo = false) {
                                val src = liveSource
                                var resetUserScoped = false
                                val id =
                                    if (src != null) {
                                        val nextToken =
                                            when {
                                                manualToken.isEmpty() -> null
                                                manualToken.isBlank() -> ""
                                                else -> manualToken.trim()
                                            }
                                        val oldHost = src.root.toHttpUrlOrNull()?.host.orEmpty()
                                        val newHost = root.trim().toHttpUrlOrNull()?.host.orEmpty()
                                        val clusterChanged =
                                            oldHost.isNotEmpty() &&
                                                newHost.isNotEmpty() &&
                                                !AsmrOneClient.sameTrustCluster(oldHost, newHost)
                                        val cleared =
                                            graph.library.updateAsmrOneConfig(
                                                src.id,
                                                name,
                                                root,
                                                nextToken,
                                            )
                                        if (cleared) {
                                            graph.messages.tryEmit("已切换至新站点，原登录凭证已自动清除")
                                        }
                                        resetUserScoped =
                                            cleared || clusterChanged || nextToken != null
                                        src.id
                                    } else {
                                        graph.library.addAsmrOne(name, root, manualToken.trim())
                                    }
                                graph.refreshAsmrCatalogs(
                                    id,
                                    clearItems = true,
                                    resetPlaylist = resetUserScoped,
                                    resetReviews = resetUserScoped,
                                )
                                onChanged(id)
                                onSaved(id)
                            }
                        }
                    } else null,
            )
        }
    }
}
