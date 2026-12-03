package cn.xlumi.etscaper.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.xlumi.etscaper.core.model.AppMode
import cn.xlumi.etscaper.core.model.Homework
import cn.xlumi.etscaper.core.model.HomeworkStatus

/**
 * 作业列表页（Material 3）：
 * TopAppBar + FilterChip + PullToRefreshBox + ListItem（宽屏选中走 M3 tonal 高亮）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeworkListScreen(
    state: UiState,
    wide: Boolean,
    onStatusChange: (HomeworkStatus) -> Unit,
    onSync: () -> Unit,
    onSelect: (Homework) -> Unit,
    onHistory: () -> Unit,
    onLogout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    var menuExpanded by remember { mutableStateOf(false) }

    val canAccountActions = state.snapshot.loggedIn || state.snapshot.deviceCode.isNotEmpty()
    val headerTitle = when {
        !state.snapshot.loggedIn && state.paper != null -> "示例试卷"
        state.snapshot.displayName.isNotEmpty() -> state.snapshot.displayName
        state.snapshot.loggedIn -> "作业"
        else -> "未登录"
    }
    val headerSubtitle = when {
        !state.snapshot.loggedIn && state.paper != null -> "离线预览"
        state.mode == AppMode.LOCAL -> "本地模式"
        else -> "托管模式"
    }

    val containerBg = if (wide) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        MaterialTheme.colorScheme.surface
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = containerBg,
        topBar = {
            TopAppBar(
                scrollBehavior = scrollBehavior,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = containerBg,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                title = {
                    Column {
                        Text(
                            text = headerTitle,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = headerSubtitle,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                },
                actions = {
                    TextButton(
                        onClick = onHistory,
                        contentPadding = PaddingValues(horizontal = 10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("记录")
                    }
                    if (canAccountActions) {
                        Box {
                            IconButton(onClick = { menuExpanded = true }) {
                                Icon(
                                    imageVector = Icons.Rounded.MoreVert,
                                    contentDescription = "更多操作",
                                )
                            }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text("刷新列表") },
                                    leadingIcon = {
                                        Icon(Icons.Rounded.Refresh, contentDescription = null)
                                    },
                                    enabled = state.busy.isEmpty(),
                                    onClick = {
                                        menuExpanded = false
                                        onSync()
                                    },
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            "退出登录",
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            Icons.AutoMirrored.Rounded.Logout,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.error,
                                        )
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        onLogout()
                                    },
                                )
                            }
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusChip(
                    label = "当前",
                    selected = state.status == HomeworkStatus.CURRENT,
                    onClick = { onStatusChange(HomeworkStatus.CURRENT) },
                )
                StatusChip(
                    label = "历史",
                    selected = state.status == HomeworkStatus.HISTORY,
                    onClick = { onStatusChange(HomeworkStatus.HISTORY) },
                )
                StatusChip(
                    label = "已过期",
                    selected = state.status == HomeworkStatus.EXPIRED,
                    onClick = { onStatusChange(HomeworkStatus.EXPIRED) },
                )
            }

            if (state.refreshingHomeworks && state.homeworks.isEmpty()) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            PullToRefreshBox(
                isRefreshing = state.refreshingHomeworks && state.homeworks.isNotEmpty(),
                onRefresh = onSync,
                modifier = Modifier.weight(1f),
            ) {
                if (state.homeworks.isEmpty() && !state.refreshingHomeworks) {
                    val emptyTitle = when (state.status) {
                        HomeworkStatus.CURRENT -> "暂无当前作业"
                        HomeworkStatus.HISTORY -> "暂无历史作业"
                        HomeworkStatus.EXPIRED -> "暂无已过期作业"
                    }
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        EmptyState(
                            icon = Icons.Rounded.Inbox,
                            title = emptyTitle,
                            action = if (canAccountActions) {
                                {
                                    FilledTonalButton(
                                        onClick = onSync,
                                        enabled = state.busy.isEmpty(),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Refresh,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text("刷新列表")
                                    }
                                }
                            } else {
                                null
                            },
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .navigationBarsPadding(),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        itemsIndexed(
                            items = state.homeworks,
                            key = { _, hw -> hw.id },
                        ) { index, homework ->
                            val selected = wide && state.selected?.id == homework.id
                            HomeworkListRow(
                                homework = homework,
                                selected = selected,
                                showChevron = !wide,
                                onClick = { onSelect(homework) },
                            )
                            val nextSelected = wide && state.homeworks.getOrNull(index + 1)?.id == state.selected?.id
                            if (index < state.homeworks.lastIndex && !selected && !nextSelected) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        leadingIcon = if (selected) {
            {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    modifier = Modifier.size(FilterChipDefaults.IconSize),
                )
            }
        } else {
            null
        },
    )
}

@Composable
private fun HomeworkListRow(
    homework: Homework,
    selected: Boolean,
    showChevron: Boolean,
    onClick: () -> Unit,
) {
    val metaParts = buildList {
        if (homework.engineArea.isNotEmpty()) add(homework.engineArea)
        val dates = listOf(homework.startTime, homework.endTime).filter { it.isNotEmpty() }
        if (dates.isNotEmpty()) add(dates.joinToString(" 至 "))
    }

    val containerModifier = if (selected) {
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .clip(MaterialTheme.shapes.large)
    } else {
        Modifier.fillMaxWidth()
    }

    Surface(
        modifier = containerModifier.clickable(onClick = onClick),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        shape = if (selected) MaterialTheme.shapes.large else MaterialTheme.shapes.extraSmall,
    ) {
        ListItem(
            colors = ListItemDefaults.colors(
                containerColor = Color.Transparent,
                headlineColor = if (selected) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                supportingColor = if (selected) {
                    MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            ),
            headlineContent = {
                Text(
                    text = homework.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            supportingContent = if (metaParts.isNotEmpty()) {
                {
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                null
            },
            trailingContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Column(horizontalAlignment = Alignment.End) {
                        TabularText(
                            text = "${fmt(homework.paperTotal)} 分",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (selected) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                        homework.point?.let { score ->
                            Spacer(Modifier.height(2.dp))
                            TabularText(
                                text = "已得 ${fmt(score)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                        }
                    }
                    if (showChevron) {
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            },
        )
    }
}
