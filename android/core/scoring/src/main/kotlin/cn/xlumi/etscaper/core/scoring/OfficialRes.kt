package cn.xlumi.etscaper.core.scoring

import cn.xlumi.etscaper.core.model.Question
import cn.xlumi.etscaper.core.protocol.arr
import cn.xlumi.etscaper.core.protocol.strAt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 官方模板包 res.json 里一个大题（exam_type）的分值明细。scoring.py:726-733 */
data class OfficialExamType(
    val name: String = "",
    val collector: String = "",
    val examTypeScore: Double = 0.0,
    val points: List<Double> = emptyList(),
    val orders: List<Int> = emptyList(),
    val entryCounts: List<Int> = emptyList(),
)

/** parse_official_res 的结果。scoring.py:741-748 */
data class OfficialResData(
    val setScore: Double,
    val perQuestion: List<Double>,
    val orders: List<Int>,
    val entryCount: Int,
    val examTypes: List<OfficialExamType>,
)

/** map_official_res_to_questions 的结果。scoring.py:807-873 */
data class OfficialMapping(
    val available: Boolean,
    val points: List<Double>,
    val orders: List<Int>,
    val mode: String,
    val legacyMatch: Boolean,
)

/** 内部用：待对齐的本地大题（同一个 section_order 下的一组题）。scoring.py:830-834 */
private data class LocalSectionGroup(
    val caption: String,
    val category: String,
    val questions: List<Question>,
)

/**
 * 官方分值表（res.json）解析与逐题映射。
 *
 * 对应 scoring.py:643-651（_json_number）、653-665（_official_question_count）、668-677（_parse_order）、
 * 680-688（_split_entry_score）、691-748（parse_official_res）、751-873（_question_attr / _collector_key /
 * _section_matches / _align_sections / _distribute_section_score / _exam_type_score /
 * map_official_res_to_questions）。Tech.md §4.2 的 `{{st1}} → contents.real_id` 映射不在这一层，
 * 这里只吃已经展开好的 res.json。
 */
object OfficialRes {

    /** scoring.py:691-748：`parse_official_res`。 */
    fun parse(resJson: JsonObject?): OfficialResData? {
        if (resJson == null) return null
        var rawTotal = jsonNumber(resJson["set_score"], 0.0)
        val examTypes = ArrayList<OfficialExamType>()

        for (examTypeElement in resJson.arr("exam_type_list")) {
            val examType = examTypeElement as? JsonObject ?: continue
            val points = ArrayList<Double>()
            val orders = ArrayList<Int>()
            val entryCounts = ArrayList<Int>()
            for (examElement in examType.arr("exam_list")) {
                val exam = examElement as? JsonObject ?: continue
                val questionList = exam["question_list"] as? JsonArray ?: JsonArray(emptyList())
                var size = 0
                for (questionElement in questionList) {
                    val question = questionElement as? JsonObject ?: continue
                    size += 1
                    val score = jsonNumber(question["question_score"], 0.0)
                    val entryCount = officialQuestionCount(question["question_count"])
                    val order = parseOrder(question["question_order"], orders.size + 1)
                    points.addAll(splitEntryScore(score, entryCount))
                    for (offset in 0 until entryCount) orders.add(order + offset)
                }
                entryCounts.add(size)
            }
            val name = examType.strAt("exam_type_name")
            val collector = examType.strAt("exam_type_collect")
            examTypes.add(
                OfficialExamType(
                    name = name,
                    collector = collector,
                    examTypeScore = jsonNumber(examType["exam_type_score"], 0.0),
                    points = points,
                    orders = orders,
                    entryCounts = entryCounts,
                ),
            )
        }

        val flatPoints = examTypes.flatMap { it.points }
        val flatOrders = examTypes.flatMap { it.orders }
        val flatCounts = examTypes.flatMap { it.entryCounts }
        if (flatPoints.isEmpty() && rawTotal <= 0.0) return null
        if (rawTotal <= 0.0) rawTotal = ScoreAllocator.kotlinRound(flatPoints.sum())
        return OfficialResData(
            setScore = ScoreAllocator.round2(rawTotal),
            perQuestion = flatPoints,
            orders = flatOrders,
            entryCount = flatCounts.size,
            examTypes = examTypes,
        )
    }

    /** scoring.py:807-873：`map_official_res_to_questions`。 */
    fun mapToQuestions(official: OfficialResData?, questions: List<Question>): OfficialMapping {
        val unavailable = OfficialMapping(
            available = false,
            points = emptyList(),
            orders = emptyList(),
            mode = "",
            legacyMatch = false,
        )
        if (official == null || questions.isEmpty() || official.perQuestion.isEmpty()) return unavailable

        val perQuestion = official.perQuestion
        val officialOrders = official.orders
        val legacyMatch = official.entryCount == questions.size
        if (perQuestion.size == questions.size) {
            return OfficialMapping(
                available = true,
                points = perQuestion,
                orders = if (officialOrders.size == perQuestion.size) officialOrders else emptyList(),
                mode = "positional",
                legacyMatch = legacyMatch,
            )
        }

        val grouped = LinkedHashMap<Int, MutableList<Question>>()
        for (question in questions) {
            grouped.getOrPut(question.sectionOrder) { ArrayList() }.add(question)
        }
        val groups = grouped.keys.sorted().map { sectionOrder ->
            val groupQuestions = grouped.getValue(sectionOrder)
            LocalSectionGroup(
                caption = groupQuestions.first().sectionCaption,
                category = groupQuestions.first().category,
                questions = groupQuestions,
            )
        }
        val sections = official.examTypes.filter { it.points.isNotEmpty() || it.examTypeScore > 0.0 }
        if (groups.isEmpty() || sections.isEmpty()) return unavailable.copy(legacyMatch = legacyMatch)

        val pairs = alignSections(groups, sections) ?: return unavailable.copy(legacyMatch = legacyMatch)

        val points = ArrayList<Double>()
        val orders = ArrayList<Int>()
        var mode = "section_expanded"
        for ((groupIndex, officialIndex) in pairs) {
            val group = groups[groupIndex]
            val section = sections[officialIndex]
            val ourCount = group.questions.size
            val sectionPoints: List<Double>
            val sectionOrders: List<Int>
            if (section.points.size == ourCount) {
                sectionPoints = section.points
                sectionOrders = section.orders
            } else if (examTypeScore(section) > 0.0) {
                sectionPoints = distributeSectionScore(examTypeScore(section), group.questions)
                sectionOrders = emptyList()
                mode = "section_scaled"
            } else {
                return unavailable.copy(legacyMatch = legacyMatch)
            }
            if (sectionPoints.size != ourCount) return unavailable.copy(legacyMatch = legacyMatch)
            points.addAll(sectionPoints)
            orders.addAll(sectionOrders)
        }
        if (points.size != questions.size) return unavailable.copy(legacyMatch = legacyMatch)

        return OfficialMapping(
            available = true,
            points = points,
            orders = if (orders.size == points.size) orders else emptyList(),
            mode = mode,
            legacyMatch = legacyMatch,
        )
    }

    // ------------------------------------------------------------------
    // 数值宽松解析（org.json / Python 的鸭子类型口径）
    // ------------------------------------------------------------------

    /** scoring.py:643-650：`_json_number`，布尔、null、非有限值都退回 default。 */
    private fun jsonNumber(element: JsonElement?, default: Double): Double {
        if (element == null || element is JsonNull) return default
        val primitive = element as? JsonPrimitive ?: return default
        val parsed = primitive.content.toDoubleOrNull() ?: return default
        return if (parsed.isNaN() || parsed.isInfinite()) default else parsed
    }

    /** scoring.py:653-665：`_official_question_count`，非法或非正数一律当 1 题。 */
    private fun officialQuestionCount(element: JsonElement?): Int {
        val primitive = element as? JsonPrimitive ?: return 1
        val raw = primitive.content.toDoubleOrNull() ?: return 1
        if (raw.isNaN() || raw.isInfinite()) return 1
        val parsed = raw.toInt()
        return if (parsed > 0) parsed else 1
    }

    /** scoring.py:668-677：`_parse_order`，解析失败用 fallback。 */
    private fun parseOrder(element: JsonElement?, fallback: Int): Int {
        if (element == null || element is JsonNull) return fallback
        val primitive = element as? JsonPrimitive ?: return fallback
        val raw = primitive.content.toDoubleOrNull() ?: return fallback
        if (raw.isNaN() || raw.isInfinite()) return fallback
        return raw.toInt()
    }

    /** scoring.py:680-688：`_split_entry_score`，把一个包的分数摊到 count 道题上，尾差补最后一题。 */
    private fun splitEntryScore(score: Double, count: Int): List<Double> {
        if (count <= 1) return listOf(ScoreAllocator.round2(score))
        val each = ScoreAllocator.round2(score / count)
        val shares = MutableList(count) { each }
        val difference = ScoreAllocator.round2(score - shares.sum())
        if (difference != 0.0) shares[count - 1] = ScoreAllocator.round2(shares[count - 1] + difference)
        return shares
    }

    // ------------------------------------------------------------------
    // 大题对齐与摊分
    // ------------------------------------------------------------------

    /** scoring.py:757-758：`_collector_key`。 */
    private fun collectorKey(value: String): String =
        value.trim().lowercase().removePrefix("collector.")

    /** scoring.py:761-768：`_section_matches`，先比大题名，再比 collector 键。 */
    private fun sectionMatches(group: LocalSectionGroup, section: OfficialExamType): Boolean {
        val ourName = group.caption.trim()
        val officialName = section.name.trim()
        if (ourName.isNotEmpty() && officialName.isNotEmpty() && ourName == officialName) return true
        val ourKey = collectorKey(group.category)
        val officialKey = collectorKey(section.collector)
        return ourKey.isNotEmpty() && officialKey.isNotEmpty() && ourKey == officialKey
    }

    /** scoring.py:771-786：`_align_sections`，先试同名同序，再按顺序找下一个匹配。 */
    private fun alignSections(
        groups: List<LocalSectionGroup>,
        sections: List<OfficialExamType>,
    ): List<Pair<Int, Int>>? {
        if (groups.size == sections.size &&
            groups.indices.all { sectionMatches(groups[it], sections[it]) }
        ) {
            return groups.indices.map { it to it }
        }
        val pairs = ArrayList<Pair<Int, Int>>()
        var cursor = 0
        for (groupIndex in groups.indices) {
            var found = -1
            var officialIndex = cursor
            while (officialIndex < sections.size) {
                if (sectionMatches(groups[groupIndex], sections[officialIndex])) {
                    found = officialIndex
                    break
                }
                officialIndex += 1
            }
            if (found < 0) return null
            pairs.add(groupIndex to found)
            cursor = found + 1
        }
        return pairs
    }

    /** scoring.py:789-799：`_distribute_section_score`，按每题满分权重摊一个包分。 */
    private fun distributeSectionScore(score: Double, questions: List<Question>): List<Double> {
        if (questions.isEmpty()) return emptyList()
        val weights = questions.map { question -> question.point.let { if (it > 0.0) it else 1.0 } }
        val weightSum = weights.sum()
        val totalWeight = if (weightSum != 0.0) weightSum else weights.size.toDouble()
        val points = weights.map { ScoreAllocator.round2(it / totalWeight * score) }.toMutableList()
        val difference = ScoreAllocator.round2(score - points.sum())
        if (difference != 0.0) {
            points[points.size - 1] = ScoreAllocator.round2(points[points.size - 1] + difference)
        }
        return points
    }

    /** scoring.py:802-804：`_exam_type_score`，逐题分值之和优先，缺了才用大题分。 */
    private fun examTypeScore(section: OfficialExamType): Double {
        val roundedSum = ScoreAllocator.kotlinRound(section.points.sum())
        return if (roundedSum > 0.0) roundedSum else section.examTypeScore
    }

}
