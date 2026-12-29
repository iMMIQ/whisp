// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.whisp.data.*
import java.text.NumberFormat
import java.util.Locale
import kotlinx.coroutines.launch

internal enum class WorkDetailTab(@param:StringRes val labelRes: Int) {
    TRACKS(app.whisp.R.string.tab_detail_tracks),
    DESCRIPTION(app.whisp.R.string.tab_detail_description),
    INFO(app.whisp.R.string.tab_detail_info),
}

private fun facetAction(
    filter: ((AsmrFacet) -> Unit)?,
    kind: String,
    value: String,
): (() -> Unit)? =
    if (filter != null && value.length <= 160 && '$' !in value) {
        { filter(AsmrFacet(kind, value)) }
    } else null

@Composable
internal fun OfficialCircle(details: DlsiteDetails?, filter: ((AsmrFacet) -> Unit)? = null) {
    val ext = whispColors
    details?.circle?.let { circle ->
        val action = facetAction(filter, "circle", circle)
        Row(
            Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(8.dp))
                .then(if (action != null) Modifier.clickable(onClick = action) else Modifier)
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                circle,
                Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.titleSmall,
                color = if (action != null) ext.accent else ext.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (action != null) {
                Icon(
                    WhispIcons.Outlined.ChevronRight,
                    null,
                    tint = ext.accent.copy(alpha = 0.8f),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
internal fun WorkContentTabs(
    tab: WorkDetailTab,
    select: (WorkDetailTab) -> Unit,
    onRefresh: (() -> Unit)? = null,
) {
    val ext = whispColors
    val workTabLabels = WorkDetailTab.entries.map { it to stringResource(it.labelRes) }
    val workTabOptions = remember(workTabLabels) { workTabLabels }
    WhispTabBar(
        options = workTabOptions,
        selected = tab,
        onSelect = select,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        trailing =
            onRefresh?.let { refresh ->
                {
                    IconAction(
                        WhispIcons.Outlined.Refresh,
                        if (tab == WorkDetailTab.DESCRIPTION) "刷新作品介绍" else "刷新作品资料",
                        ext.textSecondary,
                        action = refresh,
                    )
                }
            },
    )
}

@OptIn(ExperimentalLayoutApi::class)
internal fun LazyListScope.dlsiteContent(
    tab: WorkDetailTab,
    state: DlsiteUiState,
    rj: String?,
    onLoad: (part: String, force: Boolean) -> Unit,
    seed: DlsiteDetails? = null,
    filter: ((AsmrFacet) -> Unit)? = null,
) {
    val details = state.details ?: seed
    val part = if (tab == WorkDetailTab.DESCRIPTION) "description" else "statistics"
    val hasStatus =
        listOf("product", part).any { section ->
            section in state.loading || state.errors[section] != null
        }
    if (hasStatus) {
        item(key = "dlsite-status:${tab.name}") {
            val ext = whispColors
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
                for (section in listOf("product", part)) {
                    if (section in state.loading) {
                        Box(
                            Modifier.fillMaxWidth().padding(12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                Modifier.size(22.dp),
                                color = ext.accent,
                                strokeWidth = 2.dp,
                            )
                        }
                    }
                    state.errors[section]?.let { error ->
                        WhispErrorBanner(error) {
                            TextButton(onClick = { if (rj != null) onLoad(section, true) }) {
                                Text("重试")
                            }
                        }
                    }
                }
            }
        }
    }
    if (tab == WorkDetailTab.DESCRIPTION) {
        if (details?.description?.isNotEmpty() == true) {
            items(details.description.size, key = { "description:$it" }) { index ->
                val ext = whispColors
                val block = details.description[index]
                when (block.kind) {
                    "image" -> block.url?.let { OfficialImage(it, block.text) }
                    "heading" ->
                        Text(
                            block.text,
                            Modifier.padding(
                                start = 20.dp,
                                end = 20.dp,
                                top = 18.dp,
                                bottom = 8.dp,
                            ),
                            style = MaterialTheme.typography.titleLarge,
                            color = ext.textPrimary,
                        )
                    else ->
                        Text(
                            block.text,
                            Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.bodyLarge,
                            color = ext.textPrimary.copy(alpha = 0.92f),
                            lineHeight = 27.sp,
                        )
                }
            }
        } else {
            details?.summary?.takeIf(String::isNotBlank)?.let { summary ->
                item {
                    Text(
                        summary,
                        Modifier.padding(20.dp),
                        style = MaterialTheme.typography.bodyLarge,
                        color = whispColors.textPrimary.copy(alpha = 0.92f),
                        lineHeight = 27.sp,
                    )
                }
            }
            details?.images.orEmpty().forEachIndexed { index, url ->
                item(key = "sample:$index") { OfficialImage(url, "作品预览图") }
            }
            if (
                details?.descriptionFetchedAt?.let { it > 0 } == true &&
                    details.description.isEmpty()
            ) {
                item {
                    Text(
                        "暂无介绍",
                        Modifier.padding(20.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = whispColors.textSecondary,
                    )
                }
            }
        }
    } else if (details != null) {
        details.statistics?.let { stats ->
            val hasAnyStat =
                stats.rating != null ||
                    stats.downloads != null ||
                    stats.reviews != null ||
                    stats.priceYen != null
            if (hasAnyStat) {
                item(key = "dlsite-stats-card") {
                    StatsSummaryCard(stats)
                }
            }
        }
        item(key = "dlsite-metadata-card") {
            Column(
                Modifier.fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp)
                    .testTag("dlsite-information"),
            ) {
                details.circle?.let {
                    MetadataField(
                        if (details.rj.startsWith("VJ")) "品牌" else "社团",
                        it,
                        facetAction(filter, "circle", it),
                    )
                }
                details.credits
                    .groupBy { it.role }
                    .forEach { (_, credits) ->
                        credits.forEachIndexed { index, credit ->
                            MetadataField(
                                if (index == 0) credit.label else "",
                                credit.name,
                                if (credit.role == "voice_by")
                                    facetAction(filter, "va", credit.name)
                                else null,
                            )
                        }
                    }
                details.released?.let { MetadataField("发售", it) }
                details.ageRating?.let { MetadataField("分级", it) }
                details.workType?.let { MetadataField("形式", it) }
                details.series?.let { MetadataField("系列", it) }
                if (details.formats.isNotEmpty())
                    MetadataField("格式", details.formats.joinToString(" / "))
                details.packageBytes?.let {
                    MetadataField(
                        "作品容量",
                        android.text.format.Formatter.formatShortFileSize(LocalContext.current, it),
                    )
                }
                details.translationLanguage?.let { MetadataField("译本语言", dlsiteLanguage(it)) }
                MetadataField("作品编号", details.rj)
                val uri = LocalUriHandler.current
                val snackbar = LocalSnackbarHost.current
                val scope = rememberCoroutineScope()
                TextButton(
                    onClick = {
                        runCatching { uri.openUri(dlsiteWorkUrl(details.rj)) }
                            .onFailure {
                                scope.launch { snackbar?.showSnackbar("未找到可打开链接的应用") }
                            }
                    },
                    Modifier.align(Alignment.End),
                ) {
                    Text("DLsite")
                    Spacer(Modifier.width(6.dp))
                    Icon(WhispIcons.AutoMirrored.Outlined.OpenInNew, null, Modifier.size(16.dp))
                }
            }
        }
        if (details.genres.isNotEmpty()) {
            item(key = "dlsite-genres") {
                val ext = whispColors
                FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    details.genres.forEach { genre ->
                        val action = facetAction(filter, "tagw", genre.name)
                        if (action != null) {
                            SuggestionChip(
                                onClick = action,
                                enabled = true,
                                shape = RoundedCornerShape(10.dp),
                                label = {
                                    Text(genre.name, style = MaterialTheme.typography.labelMedium)
                                },
                            )
                        } else {
                            Box(
                                Modifier.clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                    .border(
                                        0.5.dp,
                                        MaterialTheme.colorScheme.outlineVariant,
                                        RoundedCornerShape(10.dp),
                                    )
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                            ) {
                                Text(
                                    genre.name,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = ext.textSecondary,
                                )
                            }
                        }
                    }
                }
            }
        }
        details.originalRj?.let { id -> item { RelatedLink("原作", DlsiteRelatedWork(id)) } }
        details.translationParentRj
            ?.takeUnless { it == details.originalRj }
            ?.let { id -> item { RelatedLink("翻译主版本", DlsiteRelatedWork(id)) } }
        if (details.languageEditions.isNotEmpty())
            item { RelatedWorks("语言版本", details.languageEditions) }
        if (details.relatedEditions.isNotEmpty())
            item { RelatedWorks("相关版本", details.relatedEditions) }
        if (details.seriesWorks.isNotEmpty()) item { RelatedWorks("同系列", details.seriesWorks) }
    }
}

@Composable
private fun StatsSummaryCard(stats: DlsiteStatistics) {
    val ext = whispColors
    val locale = androidx.compose.ui.platform.LocalLocale.current.platformLocale
    val nf = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val cells = buildList {
        stats.rating?.let {
            val sub = stats.ratings?.let { count -> "${nf.format(count)} 评" }
            add(Triple("评分", String.format(Locale.ROOT, "%.2f", it), sub))
        }
        stats.downloads?.let { add(Triple("销量", nf.format(it), null)) }
        stats.reviews?.let { add(Triple("评论", nf.format(it), null)) }
        stats.priceYen?.let { add(Triple("售价", "¥${nf.format(it)}", null)) }
    }
    WhispCardRow(
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
        radius = 16.dp,
        padding = PaddingValues(vertical = 14.dp, horizontal = 8.dp),
    ) {
        cells.forEach { (label, value, sub) ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
                Text(
                    value,
                    style = MaterialTheme.typography.titleMedium.tnum,
                    color = if (label == "评分") ext.accent else ext.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 4.dp),
                )
                if (sub != null) {
                    Text(
                        sub,
                        style = MaterialTheme.typography.labelSmall.tnum,
                        color = ext.textSecondary,
                        maxLines = 1,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MetadataField(label: String, value: String, click: (() -> Unit)? = null) {
    val ext = whispColors
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            Modifier.width(84.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = ext.textSecondary,
        )
        if (click != null) {
            Row(
                Modifier.heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(ext.accent.copy(alpha = 0.12f))
                    .border(0.5.dp, ext.accent.copy(alpha = 0.25f), RoundedCornerShape(10.dp))
                    .clickable(onClick = click)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    value,
                    Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ext.accent,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    WhispIcons.Outlined.ChevronRight,
                    null,
                    tint = ext.accent.copy(alpha = 0.8f),
                    modifier = Modifier.size(16.dp),
                )
            }
        } else {
            Text(
                value,
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium.tnum,
                color = ext.textPrimary,
                fontSize = 15.sp,
                lineHeight = 22.sp,
            )
        }
    }
}

@Composable
private fun OfficialImage(url: String, label: String) {
    var enlarged by remember { mutableStateOf(false) }
    var ratio by remember(url) { mutableFloatStateOf(1.45f) }
    val image = remember(url) { WhispImage.Official(stableId("dlsite-image|$url"), url) }
    val shape = RoundedCornerShape(14.dp)
    Artwork(
        image = image,
        description = label.ifBlank { "作品介绍图" },
        modifier =
            Modifier.fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .heightIn(max = 420.dp)
                .aspectRatio(ratio.coerceIn(0.68f, 2.4f))
                .clip(shape)
                .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant, shape)
                .clickable { enlarged = true },
        scale = ContentScale.Fit,
        onAspectRatio = { ratio = it },
    )
    if (enlarged) {
        WhispImageLightbox(
            image = image,
            title = label.ifBlank { "作品介绍图" },
            onDismiss = { enlarged = false },
        )
    }
}

@Composable
private fun RelatedWorks(label: String, works: List<DlsiteRelatedWork>) {
    val ext = whispColors
    var expanded by rememberSaveable(label) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Text(
            label,
            Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            style = MaterialTheme.typography.titleLarge,
            color = ext.textPrimary,
        )
        works.take(if (expanded) 100 else 4).forEach { RelatedLink(null, it) }
        if (works.size > 4) {
            TextButton(
                onClick = { expanded = !expanded },
                Modifier.align(Alignment.End).padding(end = 16.dp),
            ) {
                Text(if (expanded) "收起" else "查看全部 (${works.size})")
            }
        }
    }
}

@Composable
private fun RelatedLink(label: String?, work: DlsiteRelatedWork) {
    val ext = whispColors
    val uri = LocalUriHandler.current
    val snackbar = LocalSnackbarHost.current
    val scope = rememberCoroutineScope()
    Row(
        Modifier.fillMaxWidth()
            .clickable {
                runCatching { uri.openUri(dlsiteWorkUrl(work.rj)) }
                    .onFailure { scope.launch { snackbar?.showSnackbar("未找到可打开链接的应用") } }
            }
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            if (label != null) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = ext.textSecondary)
            }
            Text(
                work.title.ifBlank { work.rj },
                style = MaterialTheme.typography.bodyMedium,
                color = ext.textPrimary,
                fontSize = 15.sp,
                lineHeight = 22.sp,
            )
            if (work.languages.isNotEmpty()) {
                Text(
                    work.languages.joinToString(" / ", transform = ::dlsiteLanguage),
                    style = MaterialTheme.typography.bodySmall,
                    color = ext.textSecondary,
                )
            }
        }
        Icon(
            WhispIcons.AutoMirrored.Outlined.OpenInNew,
            "查看 DLsite 作品",
            Modifier.size(18.dp),
            tint = ext.textSecondary,
        )
    }
}
