package cn.xlumi.etscaper.core.engine

import cn.xlumi.etscaper.core.model.Diagnostics
import cn.xlumi.etscaper.core.model.DiagnosticsSection
import cn.xlumi.etscaper.core.model.Paper
import cn.xlumi.etscaper.core.paper.PaperParser
import kotlinx.serialization.json.JsonObject

/**
 * 缺题对账（逐行对照 engine.py:541-703 `build_diagnostics`）。
 *
 * 期望值来自官方模板 `res.json` 的 `exam_type_list`，实际值来自解析结果按
 * `sectionCaption` 聚合（缺 caption 退回 `typeName`）。
 *
 * 同一个大题名在官方模板里可能拆成多个 section（北京初中「听后选择」= st2/st3/st4），
 * 解析侧又是按标题合并的，所以期望值也必须先按大题名合并，否则会误报「多题 + 缺题」。
 *
 * 与 Python 返回体的差别：`packages` / `contents_count` / `template` / `tts` /
 * `engine_area` 这几项不在 [Diagnostics] 契约里，未产出题目的包由调用方以
 * `unparsedPackages` 传入（engine.py:689 的那份列表）。
 */
internal fun diagnosticsOf(
    paper: Paper,
    resJson: JsonObject?,
    unparsedPackages: List<String>,
): Diagnostics {
    // ── 期望值：按大题名合并官方模板 ──（engine.py:552-579）
    val expected = ArrayList<ExpectedSection>()
    val templateSections = try {
        PaperParser.templateSections(resJson)
    } catch (exc: Exception) {
        emptyList()
    }
    for (section in templateSections) {
        // Python 的 section.points 里可能有 None（官方没给这一题分数），filter 掉再求和。
        val points = section.pointsOrNull.filterNotNull()
        val name = section.title.ifEmpty { section.structure }.ifEmpty { "大题${section.order}" }
        // PaperParser.TemplateSection.count 已经等于 `len(question_numbers) or len(points)`。
        val count = section.count
        val existing = expected.firstOrNull { it.name == name }
        if (existing == null) {
            expected.add(
                ExpectedSection(
                    name = name,
                    structure = section.structure,
                    count = count,
                    score = if (points.isNotEmpty()) round2(points.sum()) else null,
                ),
            )
        } else {
            existing.count += count
            if (points.isNotEmpty()) {
                existing.score = round2((existing.score ?: 0.0) + points.sum())
            }
        }
    }

    // ── 实际值：按 section_caption / type_name 聚合 ──（engine.py:581-603）
    val actual = ArrayList<ActualSection>()
    val byCaption = LinkedHashMap<String, ActualSection>()
    for (question in paper.questions) {
        val caption = question.sectionCaption.ifEmpty { question.typeName }
        val row = byCaption.getOrPut(caption) {
            ActualSection(
                name = caption.ifEmpty { "未命名题型" },
                structure = question.category,
            ).also { actual.add(it) }
        }
        row.count += 1
        row.score += question.point
    }
    for (row in actual) row.score = round2(row.score)

    // ── 逐项比对 ──（engine.py:605-651）
    val rows = ArrayList<DiagnosticsSection>(expected.size + actual.size)
    val unmatchedActual = actual.toMutableList()
    for (item in expected) {
        var match = unmatchedActual.firstOrNull { it.name == item.name }
        if (match == null && item.structure.isNotEmpty()) {
            match = unmatchedActual.firstOrNull { it.structure.isNotEmpty() && it.structure == item.structure }
        }
        if (match != null) unmatchedActual.remove(match)
        val got = match?.count ?: 0
        val status = when {
            got > 0 && got == item.count -> "ok"
            got < item.count -> if (got > 0) "缺题" else "整个大题缺失"
            else -> "多题"
        }
        rows.add(
            DiagnosticsSection(
                name = item.name,
                expectedCount = item.count,
                expectedScore = item.score ?: 0.0,
                actualCount = got,
                actualScore = round2(match?.score ?: 0.0),
                status = status,
            ),
        )
    }
    for (row in unmatchedActual) {
        rows.add(
            DiagnosticsSection(
                name = row.name,
                expectedCount = 0,
                expectedScore = 0.0,
                actualCount = row.count,
                actualScore = row.score,
                status = "模板外题型",
            ),
        )
    }

    // ── 结论 ──（engine.py:667-689）
    val missingQuestions = rows.sumOf { maxOf(0, it.expectedCount - it.actualCount) }
    val missingSections = rows
        .filter { it.status == "整个大题缺失" || it.status == "缺题" }
        .map { it.name }
    val extraQuestions = rows.sumOf { maxOf(0, it.actualCount - it.expectedCount) }
    val summary = when {
        rows.isEmpty() -> "未拿到官方模板，题量无法与官方对账"
        missingQuestions == 0 && extraQuestions == 0 -> "题量与官方模板一致"
        else -> buildList {
            if (missingQuestions > 0) {
                val names = missingSections.joinToString("、")
                add(
                    if (names.isEmpty()) {
                        "比官方模板少 $missingQuestions 题"
                    } else {
                        "比官方模板少 $missingQuestions 题：$names"
                    },
                )
            }
            if (extraQuestions > 0) add("比官方模板多 $extraQuestions 题")
        }.joinToString("；")
    }

    return Diagnostics(
        sections = rows,
        missingQuestions = missingQuestions,
        missingSections = missingSections,
        unparsedPackages = unparsedPackages,
        summary = summary,
    )
}

private class ExpectedSection(
    val name: String,
    val structure: String,
    var count: Int,
    var score: Double?,
)

private class ActualSection(
    val name: String,
    val structure: String,
    var count: Int = 0,
    var score: Double = 0.0,
)
