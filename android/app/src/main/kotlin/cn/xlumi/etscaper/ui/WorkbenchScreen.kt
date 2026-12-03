package cn.xlumi.etscaper.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.FactCheck
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AssignmentTurnedIn
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.xlumi.etscaper.core.model.AutoConfig
import cn.xlumi.etscaper.core.model.AutoOutcome
import cn.xlumi.etscaper.core.model.Diagnostics
import cn.xlumi.etscaper.core.model.DiagnosticsSection
import cn.xlumi.etscaper.core.model.Question
import cn.xlumi.etscaper.core.model.TaskKind
import cn.xlumi.etscaper.core.model.TaskProgress
import cn.xlumi.etscaper.core.model.TaskRecord
import cn.xlumi.etscaper.core.model.TaskState
import cn.xlumi.etscaper.ui.theme.EtscaperTheme
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 工作台（Material 3）：
 * TopAppBar + PrimaryTabRow + HorizontalPager（题目 / 成绩 / 对账）+ ExtendedFAB。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkbenchScreen(
    state: UiState,
    wide: Boolean,
    onBack: () -> Unit,
    onParse: () -> Unit,
    onStartAuto: (AutoConfig) -> Unit,
    onTab: (Int) -> Unit,
    onExport: () -> Unit,
    onHistory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val homework = state.selected
    var showAutoSheet by remember { mutableStateOf(false) }
    var pendingConfirmConfig by remember { mutableStateOf<AutoConfig?>(null) }

    val pagerState = rememberPagerState(
        initialPage = state.tab.coerceIn(0, 2),
        pageCount = { 3 },
    )
    val scope = rememberCoroutineScope()

    LaunchedEffect(state.tab) {
        val target = state.tab.coerceIn(0, 2)
        if (pagerState.currentPage != target) {
            pagerState.animateScrollToPage(target)
        }
    }
    LaunchedEffect(pagerState.currentPage) {
        if (state.tab != pagerState.currentPage) {
            onTab(pagerState.currentPage)
        }
    }

    val paper = state.paper
    val questionCount = paper?.paper?.questions?.size ?: 0
    val subtitle = buildString {
        if (questionCount > 0) {
            append("$questionCount 题 · ")
        }
        homework?.let {
            append("满分 ${fmt(it.paperTotal)} 分")
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = if (wide) Icons.Rounded.Close else Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = if (wide) "关闭" else "返回",
                        )
                    }
                },
                title = {
                    Column {
                        Text(
                            text = homework?.name ?: "作业详情",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (subtitle.isNotEmpty()) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                },
                actions = {
                    TextButton(
                        onClick = onHistory,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("记录")
                    }
                    if (state.lastTask != null) {
                        TextButton(
                            onClick = onExport,
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FileDownload,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("导出")
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            val isBusy = state.busy.isNotEmpty()
            if (paper == null) {
                if (homework != null) {
                    ExtendedFloatingActionButton(
                        onClick = { if (!isBusy) onParse() },
                        icon = { Icon(Icons.Rounded.Download, contentDescription = null) },
                        text = { Text("解析题目") },
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            } else {
                ExtendedFloatingActionButton(
                    onClick = { if (!isBusy) showAutoSheet = true },
                    icon = { Icon(Icons.Rounded.PlayArrow, contentDescription = null) },
                    text = { Text("自动完成") },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                )
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            WorkbenchTabs(
                selected = pagerState.currentPage,
                onSelect = { index ->
                    onTab(index)
                    scope.launch { pagerState.animateScrollToPage(index) }
                },
            )

            HorizontalPager(
                state = pagerState,
                modifier = Modifier.weight(1f),
            ) { page ->
                when (page) {
                    0 -> QuestionsPane(
                        questions = paper?.paper?.questions.orEmpty(),
                    )
                    1 -> ReportPane(
                        outcome = state.autoOutcome,
                        summary = state.lastTask?.takeIf { it.kind == TaskKind.AUTO }?.summary.orEmpty(),
                    )
                    else -> DiagnosticsPane(
                        diagnostics = paper?.diagnostics,
                        hasTemplate = paper?.paper?.resJson != null,
                    )
                }
            }
        }
    }

    if (showAutoSheet) {
        AutoConfigSheet(
            paperTotal = paper?.paper?.totalScore ?: homework?.paperTotal ?: 0.0,
            sections = paper?.paper?.questions.orEmpty()
                .map { it.sectionCaption.ifEmpty { it.typeName } }
                .filter { it.isNotEmpty() }
                .distinct(),
            onDismiss = { showAutoSheet = false },
            onDryRun = { config ->
                showAutoSheet = false
                onStartAuto(config)
            },
            onRequestSubmit = { config ->
                showAutoSheet = false
                pendingConfirmConfig = config
            },
        )
    }

    pendingConfirmConfig?.let { config ->
        ConfirmSubmitDialog(
            config = config,
            paperTotal = paper?.paper?.totalScore ?: homework?.paperTotal ?: 0.0,
            onDismiss = { pendingConfirmConfig = null },
            onConfirm = {
                pendingConfirmConfig = null
                onStartAuto(config)
            },
        )
    }
}

private data class TabItem(val label: String, val icon: ImageVector)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkbenchTabs(selected: Int, onSelect: (Int) -> Unit) {
    val items = remember {
        listOf(
            TabItem("题目", Icons.AutoMirrored.Rounded.MenuBook),
            TabItem("成绩", Icons.Rounded.AssignmentTurnedIn),
            TabItem("对账", Icons.AutoMirrored.Rounded.FactCheck),
        )
    }
    PrimaryTabRow(
        selectedTabIndex = selected,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        items.forEachIndexed { index, item ->
            Tab(
                selected = selected == index,
                onClick = { onSelect(index) },
                text = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(item.label, maxLines = 1)
                    }
                },
            )
        }
    }
}

@Composable
private fun QuestionsPane(questions: List<Question>) {
    if (questions.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            EmptyState(
                icon = Icons.AutoMirrored.Rounded.MenuBook,
                title = "尚未解析题目",
                detail = "解析只读取题目与答案，不会提交成绩",
            )
        }
        return
    }

    val grouped = remember(questions) {
        questions.groupBy { it.sectionCaption.ifEmpty { it.typeName.ifEmpty { "题目" } } }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        grouped.forEach { (section, list) ->
            item(key = "header-$section") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp, bottom = 2.dp, start = 4.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = section,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    TabularText(
                        text = "${list.size} 题 · ${fmt(list.sumOf { it.point })} 分",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(list, key = { "${it.order}-${it.entityId}-${it.subOrder}" }) { question ->
                QuestionItemCard(question)
            }
        }
    }
}

@Composable
private fun QuestionItemCard(question: Question) {
    val answerKey = remember(question.choose, question.chooseId, question.answers) {
        question.choose.ifEmpty { question.chooseId }.trim().uppercase()
    }
    val showStem = remember(question.questionText, question.options) {
        val stem = question.questionText.trim()
        if (stem.isEmpty()) {
            false
        } else if (question.options.isEmpty()) {
            true
        } else {
            val normalizedStem = stem.replace(Regex("\\s+"), " ")
            val normalizedOpts = question.options.joinToString(" ").replace(Regex("\\s+"), " ").trim()
            normalizedStem != normalizedOpts
        }
    }
    val matchedOptionIndex = remember(question.options, answerKey) {
        if (answerKey.isEmpty() || question.options.isEmpty()) {
            -1
        } else {
            question.options.indexOfFirst { optionMatchesKey(it, answerKey) }
        }
    }
    val extraAnswers = remember(question.answers, answerKey, matchedOptionIndex) {
        if (matchedOptionIndex >= 0) {
            question.answers.filterNot { it.trim().equals(answerKey, ignoreCase = true) }
        } else {
            question.answers
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.large,
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.small,
                ) {
                    TabularText(
                        text = String.format(java.util.Locale.CHINA, "%02d", question.order + 1),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    text = question.typeName,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TabularText(
                    text = "${fmt(question.point)} 分",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            if (showStem) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = question.questionText.trim(),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.widthIn(max = 620.dp),
                )
            }

            if (question.options.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    question.options.forEachIndexed { idx, option ->
                        val isCorrect = idx == matchedOptionIndex
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = if (isCorrect) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                Color.Transparent
                            },
                            contentColor = if (isCorrect) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            shape = MaterialTheme.shapes.medium,
                        ) {
                            Row(
                                modifier = Modifier.padding(
                                    horizontal = if (isCorrect) 12.dp else 4.dp,
                                    vertical = if (isCorrect) 8.dp else 4.dp,
                                ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = option,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f),
                                )
                                if (isCorrect) {
                                    Icon(
                                        imageVector = Icons.Rounded.CheckCircle,
                                        contentDescription = "正确答案",
                                        modifier = Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.tertiary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (extraAnswers.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                        Text(
                            text = if (answerKey.isNotEmpty() && matchedOptionIndex < 0) "正确答案" else "参考答案",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = extraAnswers.joinToString("\n"),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
    }
}

private fun optionMatchesKey(option: String, key: String): Boolean {
    val trimmed = option.trim()
    if (trimmed.equals(key, ignoreCase = true)) return true
    if (trimmed.length > key.length && trimmed.startsWith(key, ignoreCase = true)) {
        val next = trimmed[key.length]
        if (next == '.' || next == ' ' || next == '、' || next == ')' || next == '）' || next == ':') {
            return true
        }
    }
    return false
}

@Composable
private fun ReportPane(outcome: AutoOutcome?, summary: String) {
    if (outcome == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (summary.isNotEmpty()) {
                    StatusBanner(
                        text = summary,
                        kind = BannerKind.INFO,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
                EmptyState(
                    icon = Icons.Rounded.AssignmentTurnedIn,
                    title = "暂无提交记录",
                    detail = "自动完成后可在此查看每题得分",
                )
            }
        }
        return
    }

    val ratio = if (outcome.paperTotal > 0.0) {
        (outcome.finalScore / outcome.paperTotal).toFloat().coerceIn(0f, 1f)
    } else {
        0f
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = MaterialTheme.shapes.extraLarge,
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        TabularText(
                            text = fmt(outcome.finalScore),
                            style = MaterialTheme.typography.displaySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(6.dp))
                        TabularText(
                            text = "/ ${fmt(outcome.paperTotal)} 分",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        progress = { ratio },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp),
                        strokeCap = StrokeCap.Round,
                    )
                    Spacer(Modifier.height(16.dp))
                    MetricRow("目标分", "${fmt(outcome.targetScore)} 分")
                    outcome.officialScore?.let {
                        Spacer(Modifier.height(8.dp))
                        MetricRow("官方成绩", "${fmt(it)} 分", valueColor = MaterialTheme.colorScheme.tertiary)
                    }
                    Spacer(Modifier.height(8.dp))
                    MetricRow("已提交题数", "${outcome.synced} / ${outcome.total}")
                    if (outcome.cancelled) {
                        Spacer(Modifier.height(12.dp))
                        StatusBanner(
                            text = "已停止，已提交的题目已保留，未上报总分",
                            kind = BannerKind.WARN,
                        )
                    }
                }
            }
        }

        if (outcome.submissions.isNotEmpty()) {
            item {
                Text(
                    text = "每题明细",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, top = 4.dp),
                )
            }
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.large,
                ) {
                    Column {
                        outcome.submissions.forEachIndexed { idx, row ->
                            ListItem(
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                headlineContent = {
                                    TabularText(
                                        text = "第 ${String.format(java.util.Locale.CHINA, "%02d", row.order + 1)} 题",
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                },
                                supportingContent = {
                                    TabularText(
                                        text = "满分 ${fmt(row.point)} · 评分 ${fmt(row.ise)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                },
                                trailingContent = {
                                    TabularText(
                                        text = "${fmt(row.awarded)} 分",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                },
                            )
                            if (idx < outcome.submissions.lastIndex) {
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
private fun DiagnosticsPane(diagnostics: Diagnostics?, hasTemplate: Boolean) {
    if (diagnostics == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            EmptyState(
                icon = Icons.AutoMirrored.Rounded.FactCheck,
                title = "暂无对账结果",
                detail = "解析题目后自动与官方模板比对",
            )
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            if (!hasTemplate) {
                StatusBanner(
                    text = "未获取到官方模板，以下仅显示已解析题量",
                    kind = BannerKind.WARN,
                )
            } else {
                val allOk = diagnostics.missingQuestions == 0 && diagnostics.missingSections.isEmpty()
                StatusBanner(
                    text = diagnostics.summary.ifEmpty { if (allOk) "题量与官方模板一致" else "存在题量差异" },
                    kind = if (allOk) BannerKind.OK else BannerKind.WARN,
                )
            }
        }

        if (diagnostics.sections.isNotEmpty()) {
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.large,
                ) {
                    Column {
                        diagnostics.sections.forEachIndexed { idx, section ->
                            DiagnosticsListRow(section = section, hasTemplate = hasTemplate)
                            if (idx < diagnostics.sections.lastIndex) {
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

        if (diagnostics.unparsedPackages.isNotEmpty()) {
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = EtscaperTheme.semantic.warnContainer,
                    contentColor = EtscaperTheme.semantic.onWarnContainer,
                    shape = MaterialTheme.shapes.large,
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "部分资源包未解析出题目",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = diagnostics.unparsedPackages.joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagnosticsListRow(section: DiagnosticsSection, hasTemplate: Boolean) {
    val ok = section.status == "ok"
    val supporting = if (hasTemplate && section.expectedCount > 0) {
        "模板 ${section.expectedCount} 题（${fmt(section.expectedScore)} 分）· 已解析 ${section.actualCount} 题（${fmt(section.actualScore)} 分）"
    } else {
        "已解析 ${section.actualCount} 题（${fmt(section.actualScore)} 分）"
    }
    val trailingLabel = when {
        ok -> "一致"
        !hasTemplate -> "已解析"
        else -> section.status
    }
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = {
            Icon(
                imageVector = if (ok || !hasTemplate) Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = if (ok || !hasTemplate) {
                    MaterialTheme.colorScheme.tertiary
                } else {
                    EtscaperTheme.semantic.warnAccent
                },
            )
        },
        headlineContent = {
            Text(
                text = section.name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = {
            TabularText(
                text = supporting,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = {
            Text(
                text = trailingLabel,
                style = MaterialTheme.typography.labelMedium,
                color = if (ok || !hasTemplate) {
                    MaterialTheme.colorScheme.tertiary
                } else {
                    EtscaperTheme.semantic.warnAccent
                },
            )
        },
    )
}

/** 自动完成参数配置（Material 3 ModalBottomSheet）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AutoConfigSheet(
    paperTotal: Double,
    sections: List<String>,
    onDismiss: () -> Unit,
    onDryRun: (AutoConfig) -> Unit,
    onRequestSubmit: (AutoConfig) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var rate by remember { mutableFloatStateOf(0.90f) }
    var tts by remember { mutableStateOf(false) }
    var useTime by remember { mutableStateOf("") }
    var expandSections by remember { mutableStateOf(false) }
    val sectionRates = remember { mutableStateMapOf<String, Float>() }

    fun buildConfig(dryRun: Boolean) = AutoConfig(
        targetRate = rate.toDouble(),
        sectionTargets = sectionRates.mapValues { it.value.toDouble() },
        ttsEnabled = tts,
        useTime = useTime.toIntOrNull() ?: 0,
        dryRun = dryRun,
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
        ) {
            Text(
                text = "自动完成",
                style = MaterialTheme.typography.headlineSmall,
            )

            Spacer(Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("目标得分率", style = MaterialTheme.typography.titleSmall)
                TabularText(
                    text = "${(rate * 100).roundToInt()}% · 预计 ${fmt(paperTotal * rate)} / ${fmt(paperTotal)} 分",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Slider(
                value = rate,
                onValueChange = { rate = it.coerceIn(0.1f, 0.95f) },
                valueRange = 0.1f..0.95f,
            )
            Text(
                text = "上限 95%，避免触发异常判定",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (sections.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column {
                        ListItem(
                            headlineContent = { Text("按大题调整", style = MaterialTheme.typography.titleSmall) },
                            supportingContent = {
                                Text(
                                    if (sectionRates.isEmpty()) "默认使用整体得分率" else "已自定义 ${sectionRates.size} 个大题",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            },
                            leadingContent = {
                                Icon(Icons.Rounded.Tune, contentDescription = null)
                            },
                            trailingContent = {
                                Icon(
                                    imageVector = if (expandSections) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                    contentDescription = if (expandSections) "收起" else "展开",
                                )
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable { expandSections = !expandSections },
                        )
                        AnimatedVisibility(
                            visible = expandSections,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut(),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                sections.take(8).forEach { name ->
                                    val value = sectionRates[name] ?: rate
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = name,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.width(88.dp),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Slider(
                                            value = value,
                                            onValueChange = { sectionRates[name] = it.coerceIn(0.1f, 0.95f) },
                                            valueRange = 0.1f..0.95f,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TabularText(
                                            text = "${(value * 100).roundToInt()}%",
                                            style = MaterialTheme.typography.labelMedium,
                                            modifier = Modifier.width(38.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                ListItem(
                    headlineContent = { Text("语音合成", style = MaterialTheme.typography.titleSmall) },
                    supportingContent = {
                        Text(
                            "关闭时使用静音占位，不影响得分",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    },
                    trailingContent = {
                        Switch(checked = tts, onCheckedChange = { tts = it })
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }

            Spacer(Modifier.height(12.dp))

            OutlinedTextField(
                value = useTime,
                onValueChange = { useTime = it.filter { ch -> ch.isDigit() } },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("作答用时（秒）") },
                placeholder = { Text("留空自动计算") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                shape = MaterialTheme.shapes.medium,
            )

            Spacer(Modifier.height(20.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = { onDryRun(buildConfig(dryRun = true)) },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Science,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("试算")
                }
                Button(
                    onClick = { onRequestSubmit(buildConfig(dryRun = false)) },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("提交成绩")
                }
            }
        }
    }
}

/** 真实提交前的二次确认（Material 3 AlertDialog + UX Writer 确认弹窗规范）。 */
@Composable
private fun ConfirmSubmitDialog(
    config: AutoConfig,
    paperTotal: Double,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val pct = (config.targetRate * 100).roundToInt()
    val est = fmt(paperTotal * config.targetRate)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = EtscaperTheme.semantic.warnAccent,
            )
        },
        title = { Text("确认提交这份作业？") },
        text = {
            Text(
                text = "将按 $pct% 目标得分率（预计 $est / ${fmt(paperTotal)} 分）向 e 听说上报成绩。提交后无法撤销。",
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text("确认提交")
            }
        },
    )
}

/** 任务进度弹窗（Material 3 AlertDialog）。 */
@Composable
fun TaskOverlay(
    progress: TaskProgress,
    busy: String,
    stopping: Boolean = false,
    onStop: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(busy.ifEmpty { "正在处理" }) },
        text = {
            Column {
                Text(
                    text = progress.label.ifEmpty { "准备中" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (progress.total > 0) {
                    Spacer(Modifier.height(4.dp))
                    TabularText(
                        text = "${progress.current} / ${progress.total}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(16.dp))
                if (progress.stageCount > 0) {
                    LinearProgressIndicator(
                        progress = { progress.fraction },
                        modifier = Modifier.fillMaxWidth(),
                        strokeCap = StrokeCap.Round,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        strokeCap = StrokeCap.Round,
                    )
                }
                if (stopping) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "将在当前步骤完成后停止，再点一次可强制停止",
                        style = MaterialTheme.typography.bodySmall,
                        color = EtscaperTheme.semantic.warnAccent,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onStop,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Stop,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(if (stopping) "强制停止" else "停止")
            }
        },
    )
}

/** 历史记录面板（Material 3 ModalBottomSheet，窄屏与宽屏共用）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistorySheet(
    records: List<TaskRecord>,
    onPick: (TaskRecord) -> Unit,
    onExport: (TaskRecord) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
        ) {
            Text(
                text = "历史记录",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            if (records.isEmpty()) {
                EmptyState(
                    icon = Icons.Rounded.History,
                    title = "暂无记录",
                    detail = "解析或提交后会自动保存在本机",
                )
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 460.dp),
                ) {
                    itemsIndexed(records, key = { _, r -> r.id }) { idx, record ->
                        val kindLabel = if (record.kind == TaskKind.PARSE) "解析" else "提交"
                        val stateLabel = when (record.state) {
                            TaskState.DONE -> "已完成"
                            TaskState.CANCELLED -> "已停止"
                            TaskState.FAILED -> "失败"
                            TaskState.RUNNING -> "进行中"
                        }
                        val meta = listOf(kindLabel, stateLabel, record.summary)
                            .filter { it.isNotEmpty() }
                            .joinToString(" · ")
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            leadingContent = {
                                Icon(
                                    imageVector = if (record.kind == TaskKind.PARSE) {
                                        Icons.Rounded.Description
                                    } else {
                                        Icons.Rounded.AssignmentTurnedIn
                                    },
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            },
                            headlineContent = {
                                Text(
                                    text = record.homeworkName.ifEmpty { record.homeworkId },
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            supportingContent = {
                                Text(
                                    text = meta,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            trailingContent = {
                                IconButton(onClick = { onExport(record) }) {
                                    Icon(
                                        imageVector = Icons.Rounded.FileDownload,
                                        contentDescription = "导出文本",
                                    )
                                }
                            },
                            modifier = Modifier.clickable { onPick(record) },
                        )
                        if (idx < records.lastIndex) {
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 24.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                            )
                        }
                    }
                }
            }
        }
    }
}
