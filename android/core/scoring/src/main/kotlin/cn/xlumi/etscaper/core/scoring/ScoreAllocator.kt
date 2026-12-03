package cn.xlumi.etscaper.core.scoring

import cn.xlumi.etscaper.core.model.Question
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** 口语题 ISE 分（0–5）折算卷面分时的最小粒度：1/8 分。scoring.py:12 */
const val GRADUATION = 0.125

/** 损失槽位按满分占比倾斜的指数。scoring.py:13 */
internal const val LOSS_PROPENSITY_EXPONENT = 0.85

/** 错题偏好按满分占比倾斜的指数。scoring.py:14 */
internal const val LOSS_MISTAKE_EXPONENT = 1.8

/** 满分占比达到该值算「大题」，至少要丢一档。scoring.py:15 */
internal const val BIG_QUESTION_SHARE = 0.15

/** scoring.py:16-19 */
private val ORAL_CATEGORIES = setOf(
    "role", "read_sentence", "dialogue", "picture", "3q5a",
    "repeat_essay", "repeat_dialogue", "word_read", "word.read", "word.dictation",
)

/** scoring.py:20-23 */
private val ORAL_KEYWORDS = listOf(
    "听选信息", "模仿朗读", "信息转述", "三问五答", "回答问题",
    "短文复述", "跟读", "口语", "朗读", "角色扮演", "提问", "询问", "看图说",
)

/** scoring.py:24 */
private val CHOICE_CATEGORIES = setOf("choose", "select", "choice", "fill")

/** scoring.py:25-27 */
private val CHOICE_KEYWORDS = listOf(
    "听后选择", "听选信息", "选择", "单选", "多选", "词汇选择", "填空", "记录",
)

/**
 * 分数分配与配平。逐函数移植 backend/ets100/scoring.py（唯一权威实现）。
 *
 * 两条分数线是分开的（Tech.md §6.1）：ISE 分（0–5，口语题语音评分）走 `sync-v2` 的 score 字段；
 * 卷面分是 `report-score` 的分母。官方把 ISE 按该题满分折算成贡献分，所以配平要按
 * 「题库满分 → 槽位（1/8 分）→ 贡献分」这条链算，而不是直接摊分。
 *
 * 舍入有两套语义，不能混用：
 * - [round2] / `_round_points` / `_score_formatter_125` 用 Kotlin `Math.round` 的 floor(x+0.5)；
 * - `_fmt_num` / `_objective_subset_sums` / `_pick_objective_subset` 里的裸 `round()` 是 Python
 *   的半偶语义，落在 [SectionGrouping.pyRound] / [SectionGrouping.pyRoundInt] 上。
 */
object ScoreAllocator {

    // ------------------------------------------------------------------
    // 舍入与格式化
    // ------------------------------------------------------------------

    /** scoring.py:77-84：`_kotlin_round`，floor(x + 0.5)，不是 Python 的半偶 round。 */
    internal fun kotlinRound(value: Double): Double {
        if (value.isNaN() || value.isInfinite() || value == 0.0) return value
        val rounded = floor(value + 0.5)
        if (rounded == 0.0 && value < 0.0) return -0.0
        return rounded
    }

    /** scoring.py:87-89：`round2`，等价 Kotlin `round(v * 100) / 100.0`。 */
    fun round2(value: Double): Double {
        if (value.isNaN() || value.isInfinite()) return value
        return Math.round(value * 100.0) / 100.0
    }

    /**
     * scoring.py:92-103：`format2`，与 Python 走同一条路径
     * `Decimal(str(value)).quantize(0.01, ROUND_HALF_UP)`。
     *
     * 注意不是 Java 的 `String.format("%.2f")`：两者在二进制恰为半值的边界上会差 0.01
     * （如 4.165 → Python/这里给 "4.17"，Java 给 "4.16"）。权威实现是 scoring.py，故照抄它。
     * 负数舍到零保留负号（"-0.00"），与 Python 一致。
     */
    fun format2(value: Double): String {
        if (value.isNaN()) return "NaN"
        if (value.isInfinite()) return if (value < 0.0) "-Infinity" else "Infinity"
        val rounded = BigDecimal(value.toString()).setScale(2, RoundingMode.HALF_UP)
        val negative = (java.lang.Double.doubleToRawLongBits(value) and Long.MIN_VALUE) != 0L ||
            rounded.signum() < 0
        val body = rounded.abs().toPlainString()
        return if (negative) "-$body" else body
    }

    /** scoring.py:106-107：`_round_points`。 */
    internal fun roundPoints(value: Double): Double = floor(value * 100.0 + 0.5) / 100.0

    /** scoring.py:110-111：`_score_formatter_125`，向上取到 1/8 分档再两位小数。 */
    internal fun scoreFormatter125(value: Double): Double =
        roundPoints(GRADUATION * ceil(value / GRADUATION))

    /**
     * scoring.py:114-119：`_official_contribution`，ISE 分按满分折算成官方记账的贡献分。
     * cap=true 时不超过该题满分（官方口径），false 时只保证非负。
     */
    fun officialContribution(ise: Double, point: Double, cap: Boolean = true): Double {
        if (point <= 0.0) return 0.0
        val iseValue = min(5.0, max(0.0, ise))
        val value = scoreFormatter125(iseValue * point / 5.0)
        return if (cap) min(point, value) else max(0.0, value)
    }

    /** scoring.py:122-128：`_ise_for_score_slot`，槽位数反推 ISE 分。 */
    internal fun iseForScoreSlot(slot: Int, point: Double, graduation: Double = GRADUATION): Double {
        if (point <= 0.0 || graduation <= 0.0) return 5.0
        val raw = max(0, slot) * graduation * 5.0 / point - 0.0001
        if (raw >= 5.0) return 5.0
        return max(0.0, floor(raw * 100.0) / 100.0)
    }

    /** scoring.py:131-134：`_awarded_for_score_slot`。 */
    internal fun awardedForScoreSlot(slot: Int, point: Double, graduation: Double = GRADUATION): Double {
        if (point <= 0.0 || graduation <= 0.0) return 0.0
        return min(point, roundPoints(max(0, slot) * graduation))
    }

    /** scoring.py:137-138：`_contribution_for_score_slot`。 */
    internal fun contributionForScoreSlot(
        slot: Int,
        point: Double,
        graduation: Double = GRADUATION,
    ): Double = officialContribution(iseForScoreSlot(slot, point, graduation), point)

    // ------------------------------------------------------------------
    // 题型判定
    // ------------------------------------------------------------------

    /**
     * scoring.py:141-153：返回（归一化题型，是否客观题）。
     *
     * 客观题只能 0 或满分；口语题（含任何口语关键词、或落在口语题库类目里）永不参与二值化。
     */
    fun classifyQuestionType(
        category: String,
        typeName: String,
        options: List<String>,
    ): Pair<String, Boolean> {
        val normalized = if ("choose" in category.lowercase()) "choose" else category
        val cat = normalized.lowercase()
        val questionType = typeName.lowercase()
        val isOral = cat in ORAL_CATEGORIES || ORAL_KEYWORDS.any { it in questionType }
        val objective = !isOral && (
            cat in CHOICE_CATEGORIES ||
                CHOICE_KEYWORDS.any { it in questionType } ||
                options.isNotEmpty()
            )
        return normalized to objective
    }

    // ------------------------------------------------------------------
    // 失分槽位分配
    // ------------------------------------------------------------------

    /** scoring.py:156-163：`_loss_cap_ratio`，目标越高，单题可丢的比例越小。 */
    internal fun lossCapRatio(targetRate: Double): Double = when {
        targetRate >= 93.0 -> 0.25
        targetRate >= 88.0 -> 0.35
        targetRate >= 78.0 -> 0.5
        else -> 0.7
    }

    /** scoring.py:166-167：`_loss_jitter_sigma`。 */
    internal fun lossJitterSigma(deductionRatio: Double): Double = 0.26 + 0.45 * deductionRatio

    /** scoring.py:170-175：`_mistake_count`，这一轮大概错几道题。 */
    internal fun mistakeCount(lossSlots: Int, avgMaxSlots: Double, questionCount: Int): Int {
        if (lossSlots <= 0 || avgMaxSlots <= 0.0) return 0
        val raw = 1.0 + (lossSlots / avgMaxSlots) * 1.55
        val capped = max(1, kotlinRound(questionCount * 0.6).toInt())
        return max(1, min(questionCount, min(kotlinRound(raw).toInt(), capped)))
    }

    /** scoring.py:178-197：`_sample_weighted`，不放回加权抽样。 */
    internal fun sampleWeighted(rng: JavaRandom, weights: List<Double>, count: Int): List<Int> {
        val pool = MutableList(weights.size) { it }
        val picked = ArrayList<Int>()
        val target = max(0, min(count, pool.size))
        repeat(target) {
            var total = 0.0
            for (index in pool) total += weights[index]
            if (total <= 0.0) {
                picked.add(pool.removeAt(0))
                return@repeat
            }
            val threshold = rng.nextDouble() * total
            var running = 0.0
            var chosen = pool.last()
            for (index in pool) {
                running += weights[index]
                if (running >= threshold) {
                    chosen = index
                    break
                }
            }
            picked.add(chosen)
            pool.remove(chosen)
        }
        return picked
    }

    /** scoring.py:200-305：`_allocate_loss_slots`，把要丢的槽位铺到各题上。 */
    internal fun allocateLossSlots(
        fullPoints: List<Double>,
        lossSlots: Int,
        maxSlots: List<Int>,
        targetRate: Double,
        rng: JavaRandom,
    ): List<Int> {
        val count = fullPoints.size
        if (count <= 0 || lossSlots <= 0) return List(count) { 0 }
        val totalFull = fullPoints.sumOf { max(0.0, it) }
        if (totalFull <= 0.0) return List(count) { 0 }

        val shares = fullPoints.map { max(0.0, it) / totalFull }
        val propensity = shares.map { max(it, 1e-6).pow(LOSS_PROPENSITY_EXPONENT) }
        val mistakeBias = shares.map { max(it, 1e-6).pow(LOSS_MISTAKE_EXPONENT) }
        val totalMaxSlots = max(1, maxSlots.sum())
        val deductionRatio = lossSlots.toDouble() / totalMaxSlots
        val sigma = lossJitterSigma(deductionRatio)
        val rounds = mistakeCount(lossSlots, totalMaxSlots.toDouble() / count, count)
        val bigIndices = shares.indices.filter { shares[it] >= BIG_QUESTION_SHARE }

        val mistakes = ArrayList<Int>()
        if (bigIndices.isNotEmpty() && deductionRatio <= 0.4 && lossSlots >= bigIndices.size) {
            mistakes.addAll(bigIndices)
            val extra = max(0, rounds - mistakes.size)
            val others = (0 until count).filter { it !in mistakes }
            if (extra > 0 && others.isNotEmpty()) {
                val picked = sampleWeighted(rng, others.map { mistakeBias[it] }, extra)
                for (position in picked) mistakes.add(others[position])
            }
        } else {
            mistakes.addAll(sampleWeighted(rng, mistakeBias, rounds))
        }

        val mistakeShare = when {
            deductionRatio <= 0.15 -> 0.9
            deductionRatio <= 0.3 -> 0.82
            else -> 0.7
        }
        val mistakeSet = mistakes.toHashSet()
        val mistakeWeight = mistakes.sumOf { propensity[it] }.let { if (it == 0.0) 1.0 else it }
        val ordinary = (0 until count).filter { it !in mistakeSet }
        val ideal = DoubleArray(count)
        for (index in 0 until count) {
            val base = when {
                index in mistakeSet -> lossSlots * mistakeShare * propensity[index] / mistakeWeight
                ordinary.isNotEmpty() -> lossSlots * (1.0 - mistakeShare) / ordinary.size
                else -> 0.0
            }
            ideal[index] = if (sigma > 0.0) base * exp(sigma * rng.nextGaussian()) else base
        }

        val idealSum = ideal.sum()
        val scaledIdeal = if (idealSum > 0.0) {
            DoubleArray(count) { ideal[it] * (lossSlots / idealSum) }
        } else {
            ideal.copyOf()
        }
        val capRatio = lossCapRatio(targetRate)
        val headroom = maxSlots.map { max(0, it - 1) }
        val caps = IntArray(count) {
            max(0, min(headroom[it], floor(maxSlots[it] * capRatio).toInt()))
        }
        val losses = IntArray(count) { max(0, min(caps[it], floor(scaledIdeal[it]).toInt())) }
        var remaining = lossSlots - losses.sum()

        while (remaining > 0) {
            var victim = -1
            var bestResidual: Double? = null
            for (index in 0 until count) {
                if (losses[index] >= caps[index]) continue
                val residual = scaledIdeal[index] - losses[index]
                if (bestResidual == null || residual > bestResidual) {
                    victim = index
                    bestResidual = residual
                }
            }
            if (victim < 0) {
                var relaxed = false
                for (index in 0 until count) {
                    if (caps[index] < headroom[index]) {
                        caps[index] = headroom[index]
                        relaxed = true
                    }
                }
                if (!relaxed) {
                    for (index in 0 until count) {
                        if (caps[index] < maxSlots[index]) {
                            caps[index] = max(0, maxSlots[index])
                            relaxed = true
                        }
                    }
                }
                if (!relaxed) break
                continue
            }
            losses[victim] += 1
            remaining -= 1
        }

        // 大题（占比 ≥ 15%）能丢就至少丢一档，避免「满分大户」全程满分显得假。
        if (bigIndices.isNotEmpty() && lossSlots >= bigIndices.size) {
            for (index in bigIndices) {
                if (losses[index] > 0 || caps[index] < 1) continue
                var donorIndex = -1
                var donorLoss = -1
                for (other in 0 until count) {
                    if (other == index) continue
                    val candidate = losses[other]
                    if (candidate >= 2 || (candidate >= 1 && shares[other] < BIG_QUESTION_SHARE)) {
                        if (candidate > donorLoss) {
                            donorLoss = candidate
                            donorIndex = other
                        }
                    }
                }
                if (donorIndex < 0) continue
                losses[donorIndex] -= 1
                losses[index] += 1
            }
        }
        return losses.toList()
    }

    // ------------------------------------------------------------------
    // 目标 ISE + 配平
    // ------------------------------------------------------------------

    /**
     * scoring.py:308-386：`calc_target_ise_scores_by_full`。
     *
     * 客观题先按「满分^0.9 × 随机系数」排序，能在目标内吃下的整题直接给满分；剩下的目标
     * 交给连续题（口语题）按槽位分配。
     */
    fun calcTargetIseScoresByFull(
        targetRatePercent: Double,
        fullPoints: List<Double>,
        allOrNothing: List<Boolean>,
        seed: Long,
    ): Pair<List<Double>, List<Double>> {
        val count = fullPoints.size
        if (count <= 0) return emptyList<Double>() to emptyList()
        val rate = targetRatePercent / 100.0
        val totalFull = fullPoints.sumOf { max(0.0, it) }
        val maxSlots = fullPoints.map { ceil(max(0.0, it) / GRADUATION).toInt() }
        if (totalFull <= 0.0) return List(count) { 5.0 } to List(count) { 0.0 }

        val targetTotal = totalFull * rate
        val flags = List(count) { index -> allOrNothing.getOrElse(index) { false } }
        val binaryIndices = (0 until count).filter { flags[it] && fullPoints[it] > 0.0 }
        val contIndices = (0 until count).filter { it !in binaryIndices }
        if (binaryIndices.isEmpty()) {
            return continuousScores(
                fullPoints,
                maxSlots,
                targetTotal,
                targetRatePercent,
                JavaRandom(seed),
            )
        }

        val rng = JavaRandom(seed)
        val iseScores = DoubleArray(count)
        val awardedScores = DoubleArray(count)
        val contFull = contIndices.sumOf { max(0.0, fullPoints[it]) }
        val binaryFloor = max(0.0, targetTotal - contFull)
        // 随机系数在排序前按题序抽取，RNG 消耗顺序与 Python 的生成器表达式一致。
        val order = binaryIndices
            .map { index -> index to max(0.0, fullPoints[index]).pow(0.9) * (0.5 + rng.nextDouble()) }
            .sortedByDescending { it.second }

        val binaryFull = ArrayList<Int>()
        var binaryAwarded = 0.0
        for ((index, _) in order) {
            val point = max(0.0, fullPoints[index])
            if (binaryAwarded + point <= targetTotal + 1e-9) {
                binaryFull.add(index)
                binaryAwarded += point
            }
        }
        if (binaryAwarded < binaryFloor - 1e-9) {
            val rest = binaryIndices.filter { it !in binaryFull }
                .sortedBy { max(0.0, fullPoints[it]) }
            for (index in rest) {
                if (binaryAwarded >= binaryFloor - 1e-9) break
                val point = max(0.0, fullPoints[index])
                if (binaryAwarded + point <= targetTotal + 1e-9) {
                    binaryFull.add(index)
                    binaryAwarded += point
                } else {
                    if (abs(binaryAwarded + point - targetTotal) <= abs(binaryAwarded - targetTotal)) {
                        binaryFull.add(index)
                        binaryAwarded += point
                    }
                    break
                }
            }
        }
        binaryAwarded = binaryFull.sumOf { max(0.0, fullPoints[it]) }

        for (index in binaryIndices) {
            val point = max(0.0, fullPoints[index])
            if (index in binaryFull) {
                iseScores[index] = 5.0
                awardedScores[index] = min(point, roundPoints(point))
            } else {
                iseScores[index] = 0.0
                awardedScores[index] = 0.0
            }
        }

        if (contIndices.isNotEmpty()) {
            val contPoints = contIndices.map { fullPoints[it] }
            val contSlots = contIndices.map { maxSlots[it] }
            val contTarget = max(0.0, min(contFull, targetTotal - binaryAwarded))
            val (continuousIse, continuousAwarded) = continuousScores(
                contPoints,
                contSlots,
                contTarget,
                targetRatePercent,
                rng,
            )
            for (position in contIndices.indices) {
                val index = contIndices[position]
                iseScores[index] = if (position < continuousIse.size) continuousIse[position] else 5.0
                awardedScores[index] = if (position < continuousAwarded.size) continuousAwarded[position] else 0.0
            }
        }
        return iseScores.toList() to awardedScores.toList()
    }

    /** scoring.py:389-447：`_continuous_scores`，连续题按槽位分配并做 4n+8 轮微调。 */
    internal fun continuousScores(
        fullPoints: List<Double>,
        maxSlots: List<Int>,
        targetTotal: Double,
        targetRatePercent: Double,
        rng: JavaRandom,
    ): Pair<List<Double>, List<Double>> {
        val count = fullPoints.size
        val totalMaxSlots = maxSlots.sum()
        var targetSlots = kotlinRound(targetTotal / GRADUATION).toInt()
        targetSlots = max(0, min(totalMaxSlots, targetSlots))
        val loss = allocateLossSlots(
            fullPoints,
            totalMaxSlots - targetSlots,
            maxSlots,
            targetRatePercent,
            rng,
        )
        val slots = MutableList(count) { maxSlots[it] - loss[it] }

        fun awardFor(index: Int, slotCount: Int): Double {
            val full = max(0.0, fullPoints[index])
            if (full <= 0.0) return 0.0
            return min(full, roundPoints(slotCount * GRADUATION))
        }

        val awardedScores = MutableList(count) { awardFor(it, slots[it]) }
        var iteration = 0
        val maxIterations = 4 * count + 8
        while (iteration < maxIterations) {
            iteration += 1
            val gap = targetTotal - awardedScores.sum()
            if (abs(gap) <= 1e-9) break
            if (gap > 0.0) {
                var bestIndex = -1
                var bestGain = 0.0
                for (index in 0 until count) {
                    if (slots[index] >= maxSlots[index]) continue
                    val gain = awardFor(index, slots[index] + 1) - awardedScores[index]
                    if (gain <= 1e-9 || gain > gap + 1e-9) continue
                    if (gain > bestGain) {
                        bestIndex = index
                        bestGain = gain
                    }
                }
                if (bestIndex < 0) break
                slots[bestIndex] += 1
                awardedScores[bestIndex] = awardFor(bestIndex, slots[bestIndex])
            } else {
                val candidates = ArrayList<Int>()
                for (index in 0 until count) {
                    if (slots[index] <= 0) continue
                    val drop = awardedScores[index] - awardFor(index, slots[index] - 1)
                    if (drop <= 1e-9 || drop > -gap + 1e-9) continue
                    candidates.add(index)
                }
                if (candidates.isEmpty()) break
                val chosen = candidates[rng.nextInt(candidates.size)]
                slots[chosen] -= 1
                awardedScores[chosen] = awardFor(chosen, slots[chosen])
            }
        }
        return List(count) { iseForScoreSlot(slots[it], fullPoints[it]) } to awardedScores.toList()
    }

    /**
     * scoring.py:450-526：`reconcile_ise_scores_to_target`。
     *
     * 把已有槽位逐格上调/下调，直到官方口径的贡献分合计逼近 target_total。客观题只能整题
     * 翻转（0 ↔ 满分），口语题一次动一格。容差 0.005·n + 1/16 是 Tech.md §11 里 ±0.05 抖动的来源。
     */
    fun reconcileIseScoresToTarget(
        @Suppress("UNUSED_PARAMETER") iseScores: List<Double>,
        awardedScores: List<Double>,
        fullPoints: List<Double>,
        targetTotal: Double,
        objectiveFlags: List<Boolean>,
    ): Pair<List<Double>, List<Double>> {
        val count = fullPoints.size
        if (count == 0) return emptyList<Double>() to emptyList()
        val maxSlots = fullPoints.map { max(0, ceil(max(0.0, it) / GRADUATION).toInt()) }
        val slots = MutableList(count) { index ->
            val awarded = if (index < awardedScores.size) awardedScores[index] else 0.0
            max(0, min(maxSlots[index], kotlinRound(awarded / GRADUATION).toInt()))
        }

        fun objective(index: Int): Boolean = index < objectiveFlags.size && objectiveFlags[index]

        fun contributionAt(index: Int, slot: Int): Double = if (objective(index) && slot > 0) {
            officialContribution(5.0, fullPoints[index])
        } else {
            contributionForScoreSlot(slot, fullPoints[index])
        }

        var total = (0 until count).sumOf { contributionAt(it, slots[it]) }
        if (targetTotal <= 0.0) {
            return List(count) { iseForScoreSlot(slots[it], fullPoints[it]) } to
                List(count) { awardedForScoreSlot(slots[it], fullPoints[it]) }
        }

        val tolerance = 0.005 * max(1, count) + 0.5 * GRADUATION + 1e-9
        var steps = 0
        val maxSteps = 4 * count + 8
        while (abs(total - targetTotal) > tolerance && steps < maxSteps) {
            steps += 1
            val needMore = targetTotal - total > 0.0
            var bestIndex = -1
            var bestGain = Double.NEGATIVE_INFINITY
            for (index in 0 until count) {
                val slot = slots[index]
                if (needMore) {
                    if (slot >= maxSlots[index]) continue
                    val nextSlot = if (objective(index)) maxSlots[index] else slot + 1
                    if (nextSlot <= slot) continue
                    val gain = contributionAt(index, nextSlot) - contributionAt(index, slot)
                    if (gain > bestGain + 1e-12) {
                        bestGain = gain
                        bestIndex = index
                    }
                } else {
                    if (slot <= 0) continue
                    val nextSlot = if (objective(index)) 0 else slot - 1
                    if (nextSlot >= slot) continue
                    val loss = contributionAt(index, slot) - contributionAt(index, nextSlot)
                    if (bestIndex < 0 || loss < bestGain - 1e-12) {
                        bestGain = loss
                        bestIndex = index
                    }
                }
            }
            if (bestIndex < 0) break
            val slot = slots[bestIndex]
            val nextSlot = if (objective(bestIndex)) {
                if (needMore) maxSlots[bestIndex] else 0
            } else {
                slot + (if (needMore) 1 else -1)
            }
            total += contributionAt(bestIndex, nextSlot) - contributionAt(bestIndex, slot)
            slots[bestIndex] = nextSlot
        }

        return List(count) { iseForScoreSlot(slots[it], fullPoints[it]) } to
            List(count) { awardedForScoreSlot(slots[it], fullPoints[it]) }
    }

    // ------------------------------------------------------------------
    // 大题粒度与分组（公开入口，实现在 SectionGrouping）
    // ------------------------------------------------------------------

    /** scoring.py:933-977：`describe_section_granularity`。 */
    fun describeSectionGranularity(
        points: List<Double>,
        objectiveFlags: List<Boolean>,
    ): SectionGranularity = SectionGrouping.describe(points, objectiveFlags)

    /** scoring.py:980-1025：`group_questions_into_sections`。 */
    fun groupQuestionsIntoSections(
        questions: List<Question>,
        fullPoints: List<Double>? = null,
        objectiveFlags: List<Boolean>? = null,
    ): List<SectionGroup> = SectionGrouping.group(questions, fullPoints, objectiveFlags)

    // ------------------------------------------------------------------
    // 单大题内分配
    // ------------------------------------------------------------------

    /**
     * scoring.py:1028-1083：`_pick_objective_subset`，客观题里挑一组最接近 target_score 的组合。
     *
     * 同分题走随机取 k 个；异分题走随机顺序的 DP；超过 10 万厘或 80 题时退回
     * `calc_target_ise_scores_by_full` 的二值选择。
     */
    internal fun pickObjectiveSubset(
        points: List<Double>,
        targetScore: Double,
        rng: JavaRandom,
    ): List<Boolean> {
        val count = points.size
        if (count == 0) return emptyList()
        val cents = points.map { max(0, SectionGrouping.pyRoundInt(max(0.0, it) * 100.0)) }
        val positiveIndices = cents.indices.filter { cents[it] > 0 }
        if (positiveIndices.isEmpty()) return List(count) { false }

        val totalCents = positiveIndices.sumOf { cents[it] }
        val targetCents = max(
            0,
            min(totalCents, SectionGrouping.pyRoundInt(max(0.0, targetScore) * 100.0)),
        )
        if (targetCents == 0) return List(count) { false }
        if (targetCents >= totalCents) return cents.map { it > 0 }

        val uniquePositive = positiveIndices.map { cents[it] }.toSortedSet()
        if (uniquePositive.size == 1) {
            val unit = uniquePositive.first()
            val k = max(
                0,
                min(positiveIndices.size, kotlinRound(targetCents.toDouble() / unit).toInt()),
            )
            val pool = positiveIndices.toMutableList()
            val chosen = HashSet<Int>()
            repeat(k) { chosen.add(pool.removeAt(rng.nextInt(pool.size))) }
            return List(count) { it in chosen }
        }

        if (totalCents <= 100000 && positiveIndices.size <= 80) {
            val order = positiveIndices.toMutableList()
            for (index in order.size - 1 downTo 1) {
                val swapWith = rng.nextInt(index + 1)
                val held = order[index]
                order[index] = order[swapWith]
                order[swapWith] = held
            }
            val reachable = HashMap<Int, Pair<Int, Int>?>()
            reachable[0] = null
            for (index in order) {
                val cent = cents[index]
                for (existing in reachable.keys.toList()) {
                    val next = existing + cent
                    if (!reachable.containsKey(next)) reachable[next] = existing to index
                }
            }
            val bestSum = reachable.keys.minWith(
                compareBy<Int>({ abs(it - targetCents) }, { -it }),
            )
            val chosen = HashSet<Int>()
            var cursor = bestSum
            while (cursor > 0) {
                val step = reachable[cursor] ?: break
                chosen.add(step.second)
                cursor = step.first
            }
            return List(count) { it in chosen }
        }

        val (_, awarded) = calcTargetIseScoresByFull(
            targetCents.toDouble() / totalCents * 100.0,
            points,
            List(count) { true },
            rng.nextInt(1 shl 30).toLong(),
        )
        return List(count) { (awarded.getOrElse(it) { 0.0 }) > 0.0 }
    }

    /** scoring.py:1086-1126：`_tighten_oral_slots`，单格微调让贡献分合计更贴 target_total。 */
    internal fun tightenOralSlots(
        slots: List<Int>,
        maxSlots: List<Int>,
        fullPoints: List<Double>,
        targetTotal: Double,
    ): List<Int> {
        val count = fullPoints.size
        if (count == 0) return slots
        val working = slots.toMutableList()
        val currentContributions = MutableList(count) { contributionForScoreSlot(working[it], fullPoints[it]) }
        var currentSum = currentContributions.sum()
        var currentError = abs(currentSum - targetTotal)
        var iteration = 0
        val maxIterations = 4 * count + 8
        while (iteration < maxIterations) {
            iteration += 1
            if (currentError <= 0.011) break
            var bestIndex = -1
            var bestNextSlot = -1
            var bestNewError = currentError
            var bestNewContribution = 0.0
            for (index in 0 until count) {
                for (delta in intArrayOf(-1, 1)) {
                    val next = working[index] + delta
                    if (next < 0 || next > maxSlots[index]) continue
                    val newContribution = contributionForScoreSlot(next, fullPoints[index])
                    val newSum = currentSum - currentContributions[index] + newContribution
                    val newError = abs(newSum - targetTotal)
                    if (newError + 1e-6 < bestNewError) {
                        bestNewError = newError
                        bestIndex = index
                        bestNextSlot = next
                        bestNewContribution = newContribution
                    }
                }
            }
            if (bestIndex < 0) break
            working[bestIndex] = bestNextSlot
            currentSum = currentSum - currentContributions[bestIndex] + bestNewContribution
            currentContributions[bestIndex] = bestNewContribution
            currentError = bestNewError
        }
        return working
    }

    /**
     * scoring.py:1129-1228：`allocate_section_scores`。
     *
     * 纯客观段只能整题翻转；纯口语段走「目标 ISE → reconcile → 槽位微调」；混合段先按
     * (客观和, 口语目标) 的误差最小挑组合，再分别递归分配。
     */
    fun allocateSectionScores(
        targetScore: Double,
        fullPoints: List<Double>,
        objectiveFlags: List<Boolean>,
        seed: Long,
    ): Pair<List<Double>, List<Double>> {
        val count = fullPoints.size
        if (count <= 0) return emptyList<Double>() to emptyList()
        val sectionFull = round2(fullPoints.sumOf { max(0.0, it) })
        if (sectionFull <= 0.0) return List(count) { 5.0 } to List(count) { 0.0 }

        val clampedTarget = max(0.0, min(sectionFull, targetScore))
        if (clampedTarget <= 0.0) return List(count) { 0.0 } to List(count) { 0.0 }
        if (clampedTarget >= sectionFull - 1e-6) {
            val iseOut = ArrayList<Double>(count)
            val awardedOut = ArrayList<Double>(count)
            for (index in 0 until count) {
                val point = max(0.0, fullPoints[index])
                if (point <= 0.0) {
                    iseOut.add(5.0)
                    awardedOut.add(0.0)
                } else if (objectiveFlags.getOrElse(index) { false }) {
                    iseOut.add(5.0)
                    awardedOut.add(round2(point))
                } else {
                    val slots = max(0, ceil(point / GRADUATION).toInt())
                    iseOut.add(iseForScoreSlot(slots, point))
                    awardedOut.add(round2(point))
                }
            }
            return iseOut to awardedOut
        }

        val rng = JavaRandom(seed)
        val objectiveIndices = (0 until count).filter {
            objectiveFlags.getOrElse(it) { false } && fullPoints[it] > 0.0
        }
        val oralIndices = (0 until count).filter {
            !objectiveFlags.getOrElse(it) { false } && fullPoints[it] > 0.0
        }

        val iseScores = MutableList(count) { 0.0 }
        val awardedScores = MutableList(count) { 0.0 }

        if (objectiveIndices.isNotEmpty() && oralIndices.isEmpty()) {
            val objectivePoints = objectiveIndices.map { fullPoints[it] }
            val chosen = pickObjectiveSubset(objectivePoints, clampedTarget, rng)
            objectiveIndices.forEachIndexed { position, index ->
                if (chosen[position]) {
                    iseScores[index] = 5.0
                    awardedScores[index] = round2(fullPoints[index])
                } else {
                    iseScores[index] = 0.0
                    awardedScores[index] = 0.0
                }
            }
            return iseScores to awardedScores
        }

        if (oralIndices.isNotEmpty() && objectiveIndices.isEmpty()) {
            val oralPoints = oralIndices.map { fullPoints[it] }
            val oralFull = oralPoints.sum()
            val maxSlots = oralPoints.map { max(0, ceil(max(0.0, it) / GRADUATION).toInt()) }
            val ratePercent = if (oralFull > 0.0) clampedTarget / oralFull * 100.0 else 0.0
            val oralFlags = List(oralPoints.size) { false }
            val (allocIse, allocAwarded) = calcTargetIseScoresByFull(ratePercent, oralPoints, oralFlags, seed)
            val (reconciledIse, reconciledAwarded) = reconcileIseScoresToTarget(
                allocIse,
                allocAwarded,
                oralPoints,
                clampedTarget,
                oralFlags,
            )
            var slots = List(oralPoints.size) { index ->
                max(0, min(maxSlots[index], kotlinRound(reconciledAwarded[index] / GRADUATION).toInt()))
            }
            slots = tightenOralSlots(slots, maxSlots, oralPoints, clampedTarget)
            for (position in oralIndices.indices) {
                val index = oralIndices[position]
                iseScores[index] = iseForScoreSlot(slots[position], oralPoints[position])
                awardedScores[index] = awardedForScoreSlot(slots[position], oralPoints[position])
            }
            return iseScores to awardedScores
        }

        // 混合段：在客观题可达和里挑一组，使 (客观和 + 口语可得) 最贴目标。
        val objectivePoints = objectiveIndices.map { fullPoints[it] }
        val oralPoints = oralIndices.map { fullPoints[it] }
        val oralFull = round2(oralPoints.sum())
        val objectiveSums = SectionGrouping.objectiveSubsetSums(objectivePoints)
        val desiredObjectiveRatio = clampedTarget / sectionFull
        val objectiveTotal = objectivePoints.sum()
        val bestObjectiveSum = objectiveSums.minWith(
            compareBy<Double>(
                { abs(it + max(0.0, min(oralFull, clampedTarget - it)) - clampedTarget) },
                { abs(it / max(1e-9, objectiveTotal) - desiredObjectiveRatio) },
            ),
        )
        val oralTarget = max(0.0, min(oralFull, clampedTarget - bestObjectiveSum))

        val (objectiveIse, objectiveAwarded) = allocateSectionScores(
            bestObjectiveSum,
            objectivePoints,
            List(objectivePoints.size) { true },
            seed,
        )
        objectiveIndices.forEachIndexed { position, index ->
            iseScores[index] = objectiveIse[position]
            awardedScores[index] = objectiveAwarded[position]
        }

        val (oralIse, oralAwarded) = allocateSectionScores(
            oralTarget,
            oralPoints,
            List(oralPoints.size) { false },
            seed xor 0x9E3779B9L,
        )
        oralIndices.forEachIndexed { position, index ->
            iseScores[index] = oralIse[position]
            awardedScores[index] = oralAwarded[position]
        }

        return iseScores to awardedScores
    }

    /**
     * scoring.py:1231-1325：`allocate_by_section_targets`。
     *
     * Python 侧 `section_targets` 是 list[dict]（带 index / name / target_score / max_score /
     * question_indices）。Kotlin 侧收敛成 `Map<大题名, 目标得分率 0..1>`，匹配沿用
     * scoring.py:1249-1289 的分遍语义：先按归一化大题名，再忽略大小写与首尾空白匹配；
     * 同一个 key 只用一次，匹配不到的大题退回 defaultRatio。命中后目标分 = 段满分 × 得分率，
     * 与 Python 里 `target_score × (sec_full / max_score)` 的价格换算等价。
     */
    fun allocateBySectionTargets(
        questions: List<Question>,
        sectionTargets: Map<String, Double>,
        fullPoints: List<Double>,
        objectiveFlags: List<Boolean>,
        defaultRatio: Double,
        seed: Long,
    ): AllocResult {
        val count = questions.size
        val iseScores = MutableList(count) { 0.0 }
        val awardedScores = MutableList(count) { 0.0 }
        val sections = groupQuestionsIntoSections(questions, fullPoints, objectiveFlags)

        val matched = HashMap<Int, Double>()
        val usedKeys = HashSet<String>()
        for ((sectionIndex, section) in sections.withIndex()) {
            for ((key, rate) in sectionTargets) {
                if (key in usedKeys) continue
                if (SectionGrouping.normalizeSectionName(key) == section.name) {
                    matched[sectionIndex] = rate
                    usedKeys.add(key)
                    break
                }
            }
        }
        for ((sectionIndex, section) in sections.withIndex()) {
            if (sectionIndex in matched) continue
            for ((key, rate) in sectionTargets) {
                if (key in usedKeys) continue
                if (key.trim().equals(section.name, ignoreCase = true)) {
                    matched[sectionIndex] = rate
                    usedKeys.add(key)
                    break
                }
            }
        }

        for ((sectionIndex, section) in sections.withIndex()) {
            val indices = (section.startIndex until section.startIndex + section.count).toList()
            val sectionPoints = indices.map { fullPoints[it] }
            val sectionFlags = indices.map { objectiveFlags.getOrElse(it) { false } }
            val sectionFull = round2(sectionPoints.sum())
            val rate = matched[sectionIndex]
            val target = if (rate != null) {
                max(0.0, min(sectionFull, sectionFull * rate))
            } else {
                round2(sectionFull * max(0.0, min(defaultRatio, 1.0)))
            }
            val (sectionIse, sectionAwarded) = allocateSectionScores(
                target,
                sectionPoints,
                sectionFlags,
                seed + sectionIndex * 1009L,
            )
            indices.forEachIndexed { position, questionIndex ->
                if (questionIndex < count) {
                    iseScores[questionIndex] = sectionIse[position]
                    awardedScores[questionIndex] = sectionAwarded[position]
                }
            }
        }

        return AllocResult(iseScores, awardedScores, sections)
    }
}
