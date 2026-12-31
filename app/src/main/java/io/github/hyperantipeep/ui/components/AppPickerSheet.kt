package io.github.hyperantipeep.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.hyperantipeep.config.AppFilterMode
import io.github.hyperantipeep.data.AppListRepository
import io.github.hyperantipeep.data.InstalledAppInfo
import io.github.hyperantipeep.ui.theme.LocalGlassBackdrop
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun AppPickerSheet(
    show: Boolean,
    filterMode: AppFilterMode,
    selectedPackages: Set<String>,
    onSelectionChanged: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val backdrop = LocalGlassBackdrop.current

    var allApps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    val searchState = rememberTextFieldState()
    var showSystemApps by remember { mutableStateOf(false) }
    var onlyShowSelected by remember { mutableStateOf(false) }

    LaunchedEffect(show) {
        if (show && allApps.isEmpty()) {
            loading = true
            allApps = AppListRepository.loadInstalledApps(context)
            loading = false
        }
    }

    // Snapshot initial selection order so toggling checkboxes doesn't yank rows out from under the finger
    val initialSelectedOrder = remember(show, onlyShowSelected, showSystemApps) { selectedPackages.toSet() }

    val mergedApps = remember(allApps, selectedPackages) {
        val knownPkgs = allApps.mapTo(HashSet(allApps.size)) { it.packageName }
        val orphanSelected = selectedPackages
            .asSequence()
            .filter { it !in knownPkgs }
            .sorted()
            .map { pkg ->
                InstalledAppInfo(
                    packageName = pkg,
                    label = pkg,
                    isSystemApp = false,
                    hasLauncherEntry = false,
                )
            }
            .toList()
        if (orphanSelected.isEmpty()) allApps else orphanSelected + allApps
    }

    val searchQuery = searchState.text.toString()
    val filteredApps = remember(mergedApps, searchQuery, showSystemApps, onlyShowSelected, selectedPackages, initialSelectedOrder) {
        val q = searchQuery.trim().lowercase()
        mergedApps
            .asSequence()
            .filter { app ->
                val isSelected = app.packageName in selectedPackages
                if (onlyShowSelected && !isSelected) return@filter false
                if (!showSystemApps && app.isSystemApp && !isSelected) return@filter false
                if (q.isEmpty()) {
                    true
                } else {
                    app.label.lowercase().contains(q) || app.packageName.lowercase().contains(q)
                }
            }
            .sortedWith { a, b ->
                val aSel = a.packageName in initialSelectedOrder
                val bSel = b.packageName in initialSelectedOrder
                if (aSel != bSel) bSel.compareTo(aSel) else 0
            }
            .toList()
    }

    val modeTitle = when (filterMode) {
        AppFilterMode.ONLY_SELECTED -> "选择要保护的应用"
        AppFilterMode.EXCLUDE_SELECTED -> "选择要排除的应用"
        AppFilterMode.ALL -> "管理应用名单"
    }

    GlassBottomSheet(
        show = show,
        backdrop = backdrop,
        title = modeTitle,
        onDismissRequest = onDismiss,
        startAction = if (selectedPackages.isNotEmpty()) {
            {
                Text(
                    text = "清空",
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.error,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onSelectionChanged(emptySet()) }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        } else {
            null
        },
        endAction = {
            Text(
                text = "完成",
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.SemiBold,
                color = MiuixTheme.colorScheme.primary,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onDismiss)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        },
        headerBottomContent = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 6.dp),
            ) {
                Text(
                    text = "已选择 ${selectedPackages.size} 个应用，修改将实时同步至系统进程",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Spacer(modifier = Modifier.height(10.dp))
                TextField(
                    state = searchState,
                    modifier = Modifier.fillMaxWidth(),
                    label = "搜索应用名称或包名",
                    useLabelAsPlaceholder = true,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null,
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier
                                .padding(start = 12.dp, end = 4.dp)
                                .size(20.dp),
                        )
                    },
                    trailingIcon = if (searchQuery.isNotEmpty()) {
                        {
                            IconButton(onClick = { searchState.clearText() }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "清除搜索",
                                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    } else {
                        null
                    },
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterToggleChip(
                        label = "仅看已选 (${selectedPackages.size})",
                        selected = onlyShowSelected,
                        onClick = { onlyShowSelected = !onlyShowSelected },
                    )
                    FilterToggleChip(
                        label = "显示系统应用",
                        selected = showSystemApps,
                        onClick = { showSystemApps = !showSystemApps },
                    )
                }
            }
        },
    ) { sheetPadding ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.76f)
                .padding(bottom = sheetPadding.calculateBottomPadding()),
        ) {
            MiuixDivider(horizontalPadding = 0.dp)
            if (loading) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        InfiniteProgressIndicator(color = MiuixTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "正在读取已安装应用列表…",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            } else if (filteredApps.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "未找到匹配的应用",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(vertical = 6.dp),
                ) {
                    items(items = filteredApps, key = { it.packageName }) { app ->
                        val checked = app.packageName in selectedPackages
                        AppPickerRow(
                            app = app,
                            checked = checked,
                            onToggle = {
                                val next = selectedPackages.toMutableSet()
                                if (checked) next.remove(app.packageName) else next.add(app.packageName)
                                onSelectionChanged(next)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterToggleChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val (accentBg, accentFg) = resolveToneColors(StatusTone.ACCENT)
    val bg = if (selected) accentBg else MiuixTheme.colorScheme.surfaceContainerHigh
    val fg = if (selected) accentFg else MiuixTheme.colorScheme.onSurfaceVariantSummary
    val border = if (selected) {
        BorderStroke(1.dp, MiuixTheme.colorScheme.primary)
    } else {
        BorderStroke(0.8.dp, MiuixTheme.colorScheme.dividerLine)
    }

    Surface(
        modifier = Modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(999.dp),
        color = bg,
        contentColor = fg,
        border = border,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = fg,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun AppPickerRow(
    app: InstalledAppInfo,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    val context = LocalContext.current
    val iconBitmap by produceState<ImageBitmap?>(initialValue = null, key1 = app.packageName) {
        value = AppListRepository.loadIconBitmap(context, app.packageName)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (iconBitmap != null) {
            Image(
                bitmap = iconBitmap!!,
                contentDescription = null,
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp)),
            )
        } else {
            Surface(
                modifier = Modifier.size(40.dp),
                shape = RoundedCornerShape(10.dp),
                color = MiuixTheme.colorScheme.surfaceContainerHigh,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Apps,
                        contentDescription = null,
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = app.label,
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (app.isSystemApp) {
                    StatusPill(
                        text = "系统",
                        tone = StatusTone.NEUTRAL,
                    )
                }
            }
            Text(
                text = app.packageName,
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        Checkbox(
            state = ToggleableState(checked),
            onClick = onToggle,
        )
    }
}
