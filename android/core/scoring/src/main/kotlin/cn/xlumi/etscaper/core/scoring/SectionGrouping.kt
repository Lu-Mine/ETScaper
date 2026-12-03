package cn.xlumi.etscaper.core.scoring

import cn.xlumi.etscaper.core.model.Question
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.round

/**
 * 大题（section）粒度与分组。
 *
 * 数据结构是 engine / UI 直接消费的契约；[SectionGrouping] 内部方法对应 scoring.py 的
 * `normalize_section_name` / `get_question_section_name` / `_fmt_num` / `_objective_subset_sums` /
 * `_oral_valid_scores` / `describe_section_granularity` / `group_questions_into_sections`，
 * 公开入口仍挂在 [ScoreAllocator] 上。
 */

/** 某个大题的计分粒度。scoring.py:933-977 */
data class SectionGranularity(
    /** "objective" | "oral" | "mixed" */
    val kind: String,
    val granularity: Double,
    val label: String,
    val validScores: List<Double>,
    val maxScore: Double,
)

/** 一个大题。scoring.py:980-1025（Python 的 index+question_indices 在这里落成 startIndex + count） */
data class SectionGroup(
    val name: String,
    val startIndex: Int,
    val count: Int,
    val points: List<Double>,
    val objectiveFlags: List<Boolean>,
    val maxScore: Double,
    val granularity: SectionGranularity,
)

/** 按大题目标分配的结果。scoring.py:1231-1325 */
data class AllocResult(
    val iseScores: List<Double>,
    val awardedScores: List<Double>,
    val sections: List<SectionGroup>,
)

internal object SectionGrouping {

    /** scoring.py:879 `^朗读句子(?:\s*\d+|\s*[（(]\d+[)）])$` */
    private val READ_SENTENCE_NAME = Regex("^朗读句子(?:\\s*\\d+|\\s*[（(]\\d+[)）])$")

    /**
     * Python `round(value, scale)`：对二进制精确值做半偶（banker's）舍入。
     * 与 [ScoreAllocator.round2] 的 floor(x + 0.5) 语义不同，scoring.py 里两种语义并存，不能混用。
     */
    fun pyRound(value: Double, scale: Int): Double =
        BigDecimal(value).setScale(scale, RoundingMode.HALF_EVEN).toDouble()

    /** scoring.py:902/1033/1039 的 `int(round(x))`：同样是半偶语义。 */
    fun pyRoundInt(value: Double): Int = round(value).toInt()

    fun gcd(first: Int, second: Int): Int {
        var a = abs(first)
        var b = abs(second)
        while (b != 0) {
            val next = a % b
            a = b
            b = next
        }
        return a
    }

    /** scoring.py:876-881：与 UI 一致的大题名归一（把「朗读句子 1 / 朗读句子（2）」并成「朗读句子」）。 */
    fun normalizeSectionName(name: String?): String {
        val text = (name ?: "").trim()
        return if (READ_SENTENCE_NAME.matches(text)) "朗读句子" else text
    }

    /** scoring.py:884-890：大题名优先级 section_caption → type_name → category → 「未分类题目」。 */
    fun getQuestionSectionName(question: Question): String {
        val raw = question.sectionCaption.ifEmpty { question.typeName.ifEmpty { question.category } }
        return normalizeSectionName(raw).ifEmpty { "未分类题目" }
    }

    /** scoring.py:893-897：整数不带小数点，其余最多三位小数并去掉尾零。 */
    fun fmtNum(value: Double): String {
        val rounded = pyRound(value, 3)
        if (rounded == floor(rounded) && abs(rounded) < 1e15) return rounded.toLong().toString()
        return String.format(Locale.US, "%.3f", rounded).trimEnd('0').trimEnd('.')
    }

    /** scoring.py:900-915：客观题（全对或零分）所有可达的合计分。 */
    fun objectiveSubsetSums(points: List<Double>): List<Double> {
        val centsList = points.filter { it > 0.0 }.map { max(0, pyRoundInt(max(0.0, it) * 100.0)) }
        if (centsList.isEmpty()) return listOf(0.0)
        if (centsList.toSet().size == 1) {
            val unit = centsList.first()
            return (0..centsList.size).map { pyRound(it * unit / 100.0, 2) }
        }
        val total = centsList.sum()
        if (total > 100000) {
            val step = max(1, centsList.reduce { accumulated, next -> gcd(accumulated, next) })
            return (0..total step step).map { pyRound(it / 100.0, 2) }
        }
        val sums = HashSet<Int>()
        sums.add(0)
        for (cent in centsList) {
            val snapshot = sums.toList()
            for (value in snapshot) sums.add(value + cent)
        }
        return sums.sorted().map { pyRound(it / 100.0, 2) }
    }

    /** scoring.py:918-930：口语题按 1/8 分档从 0 到 max_score 的全部可达分。 */
    fun oralValidScores(maxScore: Double): List<Double> {
        val ceiling = max(0.0, maxScore)
        if (ceiling <= 0.0) return listOf(0.0)
        val steps = floor((ceiling + 1e-9) / GRADUATION).toInt()
        var values = (0..steps).map { pyRound(it * GRADUATION, 3) }.toMutableList()
        val roundedMax = ScoreAllocator.round2(ceiling)
        if (values.isEmpty() || abs(values.last() - roundedMax) > 1e-4) {
            if (values.isNotEmpty() && values.last() > roundedMax) {
                values = values.filter { it < roundedMax - 1e-4 }.toMutableList()
            }
            values.add(roundedMax)
        }
        return values
    }

    /** scoring.py:933-977：整段的题型构成决定最小粒度与全部可达分。 */
    fun describe(points: List<Double>, objectiveFlags: List<Boolean>): SectionGranularity {
        val objPoints = ArrayList<Double>()
        val oralPoints = ArrayList<Double>()
        // Python 用 zip()，短的一侧截断，这里保持一致。
        for ((point, flag) in points.zip(objectiveFlags)) {
            if (point <= 0.0) continue
            if (flag) objPoints.add(ScoreAllocator.round2(point)) else oralPoints.add(ScoreAllocator.round2(point))
        }
        val maxScore = ScoreAllocator.round2(points.sumOf { max(0.0, it) })

        if (objPoints.isNotEmpty() && oralPoints.isEmpty()) {
            val validScores = objectiveSubsetSums(objPoints)
            val uniquePoints = objPoints.toSortedSet().toList()
            if (uniquePoints.size == 1) {
                val granularity = uniquePoints.first()
                return SectionGranularity(
                    kind = "objective",
                    granularity = granularity,
                    label = "客观题 · 每题 ${fmtNum(granularity)} 分（仅全对或零分）",
                    validScores = validScores,
                    maxScore = maxScore,
                )
            }
            val cents = uniquePoints.map { max(1, pyRoundInt(it * 100.0)) }
            val granularity = pyRound(cents.reduce { accumulated, next -> gcd(accumulated, next) } / 100.0, 2)
            val pointsDesc = uniquePoints.joinToString(" / ") { "${fmtNum(it)}分" }
            return SectionGranularity(
                kind = "objective",
                granularity = granularity,
                label = "客观题 · 含 $pointsDesc（仅按小题组合得分）",
                validScores = validScores,
                maxScore = maxScore,
            )
        }

        if (oralPoints.isNotEmpty() && objPoints.isEmpty()) {
            return SectionGranularity(
                kind = "oral",
                granularity = GRADUATION,
                label = "口语题 · 最小粒度 ${fmtNum(GRADUATION)} 分（1/8 分连续评分）",
                validScores = oralValidScores(maxScore),
                maxScore = maxScore,
            )
        }

        if (objPoints.isNotEmpty() && oralPoints.isNotEmpty()) {
            val objSums = objectiveSubsetSums(objPoints)
            val oralMax = ScoreAllocator.round2(oralPoints.sum())
            val oralValues = oralValidScores(oralMax)
            val combined = sortedSetOf<Double>()
            for (objective in objSums) {
                for (oral in oralValues) combined.add(pyRound(objective + oral, 3))
            }
            return SectionGranularity(
                kind = "mixed",
                granularity = GRADUATION,
                label = "混合题型 · 客观题按题计分 + 口语题 ${fmtNum(GRADUATION)} 分档",
                validScores = combined.toList(),
                maxScore = maxScore,
            )
        }

        return SectionGranularity(
            kind = "oral",
            granularity = GRADUATION,
            label = "最小粒度 ${fmtNum(GRADUATION)} 分",
            validScores = listOf(0.0),
            maxScore = maxScore,
        )
    }

    /** scoring.py:980-1025：按连续同名题目切段，并回填粒度信息。 */
    fun group(
        questions: List<Question>,
        fullPoints: List<Double>?,
        objectiveFlags: List<Boolean>?,
    ): List<SectionGroup> {
        class Draft(val name: String, val startIndex: Int) {
            val points = ArrayList<Double>()
            val flags = ArrayList<Boolean>()
        }

        val drafts = ArrayList<Draft>()
        questions.forEachIndexed { index, question ->
            val name = getQuestionSectionName(question)
            val point = if (fullPoints != null && index < fullPoints.size) {
                fullPoints[index]
            } else {
                question.point
            }
            val isObjective = if (objectiveFlags != null && index < objectiveFlags.size) {
                objectiveFlags[index]
            } else {
                ScoreAllocator.classifyQuestionType(
                    question.category,
                    question.typeName,
                    question.options,
                ).second
            }
            val last = drafts.lastOrNull()
            if (last == null || last.name != name) {
                drafts.add(
                    Draft(name, index).apply {
                        points.add(ScoreAllocator.round2(point))
                        flags.add(isObjective)
                    },
                )
            } else {
                last.points.add(ScoreAllocator.round2(point))
                last.flags.add(isObjective)
            }
        }

        return drafts.map { draft ->
            val granularity = describe(draft.points, draft.flags)
            SectionGroup(
                name = draft.name,
                startIndex = draft.startIndex,
                count = draft.points.size,
                points = draft.points.toList(),
                objectiveFlags = draft.flags.toList(),
                maxScore = granularity.maxScore,
                granularity = granularity,
            )
        }
    }
}
