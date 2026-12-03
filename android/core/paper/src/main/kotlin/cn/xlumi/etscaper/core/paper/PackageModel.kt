package cn.xlumi.etscaper.core.paper

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * paper.py 第 188-196 行的 `_Package`：一份解压好的资源包在解析期内部的全部原料。
 *
 * `content` 是 content.json 与 content2.json 互补后的结果，`info` 是 content.json 的
 * `info` 节点再被 info.json 补过的那份，`structure` 已经按 content.json → ctrl.json →
 * info.json → category 映射的顺序定好，`stid` 是提交用的 entity_id。
 *
 * 只在模块内部流转：共享模型 `core:model.Question` 缺一个「包」的概念，这里用中间
 * 结构承载，不给共享模型加字段。
 */
internal class _Package(
    val path: File,
    val content: JsonObject,
    val info: JsonObject,
    val metadata: JsonObject,
    val ctrl: JsonElement?,
    val structure: String,
    val stid: String,
)

/**
 * paper.py 第 287-295 行的 `_TemplateSection`：官方 res.json 里的一个 `exam_list` 项。
 *
 * `points` 允许 null——模板没写题分时不能伪造成 0，否则「未知分」会被当成「零分」。
 * `index` 是排序后的下标，`_choose_template` 用它做「这道大题已经配过模板」的标记。
 */
internal class _TemplateSection(
    val structure: String,
    val title: String,
    val order: Int,
    var index: Int,
    val questionNumbers: List<Int>,
    val points: List<Double?>,
    val syncOrders: List<Int>,
    /** exam_id 里抠出来的 `st{N}`（paper.py:307）；纯数字编号时为空串。 */
    val codeId: String,
) {
    /** 这一大题的题数：优先官方题号个数，其次分值个数（与 engine.build_diagnostics 一致）。 */
    val count: Int get() = if (questionNumbers.isNotEmpty()) questionNumbers.size else points.size

    /** 这一大题的分值：把已知题分相加。 */
    val score: Double get() = _round(points.filterNotNull().sum(), 2)
}

/**
 * 公开的模板大题视图：`templateSections()` 的返回值，engine 用它做缺题对账。
 *
 * 与 Python 的 `_TemplateSection` 一一对应（一个 `exam_list` 项一条），字段名按 Kotlin
 * 侧的契约固定：`examTypeName` / `collect` / `score` / `count` / `codeIds` / `orders` / `points`。
 *
 * 映射关系：
 * - `examTypeName` ← exam_type_list[i].exam_type_name（Python 的 section.title）
 * - `collect` ← exam_type_list[i].exam_type_collect（Python 的 section.structure）
 * - `score` ← 该大题各题分之和（Python 没有这个字段，是 engine 对账时算出来的）
 * - `count` ← `len(question_numbers) or len(points)`（同 engine.build_diagnostics）
 * - `codeIds` ← exam_list[i].exam_id 里的 `{{stN}}` → `"stN"`；拿不到就是空表
 * - `orders` ← Python 的 section.question_numbers（卷面题号）
 * - `points` ← Python 的 section.points，未知记 0.0（精确版看 [pointsOrNull]）
 */
data class TemplateSection(
    val examTypeName: String,
    val collect: String,
    val score: Double,
    val count: Int,
    val codeIds: List<String>,
    val orders: List<Int>,
    val points: List<Double>,
    /** Python 的 section.order：官方大题次序（exam_type_order，缺失时按出现顺序）。 */
    val order: Int = 0,
    /** Python 的 section.index：排序后的下标，模板匹配的占用标记。 */
    val index: Int = 0,
    /** Python 的 section.sync_orders：每题提交用的 sync-v2 order。 */
    val syncOrders: List<Int> = emptyList(),
    /** Python 的 section.points 原样：null 表示官方没给这一题的分数。 */
    val pointsOrNull: List<Double?> = points.map { it },
) {
    /** Python 的 section.title；`examTypeName` 的别名，供按 title 分组的调用点使用。 */
    val title: String get() = examTypeName

    /** Python 的 section.structure；`collect` 的别名。 */
    val structure: String get() = collect
}

/** `_TemplateSection` → 公开视图。 */
internal fun _TemplateSection.toPublic(): TemplateSection = TemplateSection(
    examTypeName = title,
    collect = structure,
    score = score,
    count = count,
    codeIds = if (codeId.isEmpty()) emptyList() else listOf(codeId),
    orders = questionNumbers,
    points = points.map { it ?: 0.0 },
    order = order,
    index = index,
    syncOrders = syncOrders,
    pointsOrNull = points,
)
