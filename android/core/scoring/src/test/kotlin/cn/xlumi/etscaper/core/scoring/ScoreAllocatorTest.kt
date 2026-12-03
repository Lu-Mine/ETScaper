package cn.xlumi.etscaper.core.scoring

import cn.xlumi.etscaper.core.model.Question
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader
import java.util.Random
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

/**
 * 与 backend/ets100/tests_scoring.py 对齐的移植验收测试，外加真实卷面的 200 次随机种子回归。
 *
 * 期望值全部由 Python 权威实现（scoring.py）在同一输入下现场算出后抄录，因此这里任何
 * 一处偏差都意味着移植点错了小数位，而不是「测试写宽了」。
 */
class ScoreAllocatorTest {

    // ------------------------------------------------------------------
    // 构造题目的工具
    // ------------------------------------------------------------------

    private fun question(
        entityId: String,
        sectionCaption: String,
        sectionOrder: Int,
        point: Double,
        category: String,
        typeName: String,
        options: List<String> = emptyList(),
    ) = Question(
        order = 0,
        sectionOrder = sectionOrder,
        sectionCaption = sectionCaption,
        typeName = typeName,
        category = category,
        point = point,
        options = options,
        entityId = entityId,
    )

    private fun assertDoubles(expected: List<Double>, actual: List<Double>, message: String? = null) {
        assertEquals(message ?: "长度不一致", expected.size, actual.size)
        for (index in expected.indices) {
            assertEquals(
                message ?: "第 $index 项不一致",
                expected[index],
                actual[index],
                0.0,
            )
        }
    }

    // ------------------------------------------------------------------
    // 1. 随机数：java.util.Random 即 scoring.py:_JavaRandom
    // ------------------------------------------------------------------

    @Test
    fun randomSequenceMatchesPythonJavaRandom() {
        val doubleRng = Random(20250308L)
        assertDoubles(
            listOf(0.5215262719375248, 0.43430749963847703, 0.8362629482854744),
            List(3) { doubleRng.nextDouble() },
            "next_double 序列",
        )

        val intRng = Random(20250308L)
        assertEquals(listOf(3, 3, 0, 5, 0), List(5) { intRng.nextInt(7) })

        val gaussianRng = Random(20250308L)
        val expectedGaussian = listOf(0.8760269679917175, -2.673403089885757, 0.25699999817030283)
        for (expected in expectedGaussian) {
            assertEquals(expected, gaussianRng.nextGaussian(), 1e-15)
        }
    }

    // ------------------------------------------------------------------
    // 2. 小卷面：目标 ISE + 配平（tests_scoring.py 主体）
    // ------------------------------------------------------------------

    @Test
    fun smallPaperMatchesPythonAllocation() {
        val questions = List(5) {
            question("choice-$it", "听后选择", 0, 1.0, "choose", "听后选择", listOf("A", "B", "C", "D"))
        } + List(5) {
            question("oral-$it", "模仿朗读", 1, 5.0, "read_sentence", "模仿朗读")
        }
        val fullPoints = questions.map { it.point }
        val objectiveFlags = questions.map {
            ScoreAllocator.classifyQuestionType(it.category, it.typeName, it.options).second
        }
        assertEquals(List(10) { it < 5 }, objectiveFlags)

        val targetTotal = fullPoints.sum() * 0.90
        assertEquals(27.0, targetTotal, 0.0)

        val (allocIse, allocAwarded) = ScoreAllocator.calcTargetIseScoresByFull(
            90.0,
            fullPoints,
            objectiveFlags,
            seed = 1L,
        )
        assertDoubles(
            listOf(5.0, 5.0, 5.0, 5.0, 5.0, 4.24, 4.37, 4.49, 4.49, 4.37),
            allocIse,
            "calc_target_ise_scores_by_full 的 ISE",
        )
        assertDoubles(
            listOf(1.0, 1.0, 1.0, 1.0, 1.0, 4.25, 4.38, 4.5, 4.5, 4.38),
            allocAwarded,
            "calc_target_ise_scores_by_full 的 awarded",
        )

        val (iseScores, awardedScores) = ScoreAllocator.reconcileIseScoresToTarget(
            allocIse,
            allocAwarded,
            fullPoints,
            targetTotal,
            objectiveFlags,
        )
        assertDoubles(
            listOf(4.99, 4.99, 4.99, 4.99, 4.99, 4.24, 4.37, 4.49, 4.49, 4.37),
            iseScores,
            "reconcile 后的 ISE",
        )
        assertDoubles(
            listOf(1.0, 1.0, 1.0, 1.0, 1.0, 4.25, 4.38, 4.5, 4.5, 4.38),
            awardedScores,
            "reconcile 后的 awarded",
        )

        val objectiveAwards = awardedScores.take(5)
        assertTrue("客观题只能 0 或满分：$objectiveAwards", objectiveAwards.all { it == 0.0 || it == 1.0 })
        val awardedTotal = awardedScores.sum()
        assertTrue(
            "awarded_total=$awardedTotal target=$targetTotal",
            Math.abs(awardedTotal - targetTotal) <= 0.01,
        )
        assertEquals(10, iseScores.size)
        assertEquals(10, awardedScores.size)
    }

    // ------------------------------------------------------------------
    // 3. score_detail JSON
    // ------------------------------------------------------------------

    @Test
    fun scoreDetailMatchesPython() {
        assertEquals(
            """{"total_score":"4.25","fluency_score":"4.17","accuracy_score":"4.21","integrity_score":"4.21","standard_score":"4.12","category":"choose","rate_scale":1,"choose":"B","choose_id":"choice-17"}""",
            ScoreXml.buildScoreDetail(4.25, "choose", "B", "choice-17"),
        )
        assertEquals(
            """{"total_score":"3.10","fluency_score":"3.04","accuracy_score":"3.07","integrity_score":"3.07","standard_score":"3.01","category":"read_sentence","rate_scale":1}""",
            ScoreXml.buildScoreDetail(3.1, "read_sentence", "", ""),
        )

        val profile = ScoreXml.profileForIse(4.25)
        assertEquals(4.25, profile.total, 0.0)
        assertEquals(4.25 * 0.99, profile.accuracy, 0.0)
        assertEquals(4.25 * 0.98, profile.fluency, 0.0)
        assertEquals(4.25 * 0.99, profile.integrity, 0.0)
        assertEquals(4.25 * 0.97, profile.standard, 0.0)
    }

    // ------------------------------------------------------------------
    // 4. 评分 XML
    // ------------------------------------------------------------------

    @Test
    fun scoreXmlMatchesPython() {
        val xml = ScoreXml.generateScoreXml(
            """The quick <brown> fox & the "slow" dog.""",
            ScoreXml.profileForIse(4.25),
            "read_sentence",
            seed = 20250308L,
        )
        assertEquals(
            """<?xml version="1.0" encoding="utf-8"?>
<xml_result><read_sentence><rec_paper total_score="4.25" accuracy_score="4.21" fluency_score="4.17" integrity_score="4.21" standard_score="4.25" stress_score="4.12" is_rejected="false" except_info="" content="The quick &lt;brown&gt; fox &amp; the &quot;slow&quot; dog."><sentence content="The quick &lt;brown&gt; fox &amp; the &quot;slow&quot; dog" total_score="4.23"><word content="The" total_score="4.43" dp_message="0"><syll content="θ" score="4.57"/><syll content="e" score="4.51"/></word><word content="quick" total_score="4.27" dp_message="0"><syll content="q" score="4.34"/><syll content="u" score="4.14"/><syll content="i" score="4.09"/><syll content="k" score="4.43"/></word><word content="&lt;brown&gt;" total_score="4.28" dp_message="0"><syll content="b" score="4.11"/><syll content="r" score="4.25"/><syll content="aʊ" score="4.47"/><syll content="n" score="4.43"/></word><word content="fox" total_score="4.13" dp_message="0"><syll content="f" score="4.05"/><syll content="o" score="4.33"/><syll content="x" score="4.33"/></word><word content="&amp;" total_score="4.39" dp_message="0"><syll content="*" score="4.40"/></word><word content="the" total_score="4.41" dp_message="0"><syll content="θ" score="4.29"/><syll content="e" score="4.37"/></word><word content="&quot;slow&quot;" total_score="3.96" dp_message="0"><syll content="s" score="3.86"/><syll content="l" score="3.86"/><syll content="aʊ" score="4.16"/></word><word content="dog" total_score="4.07" dp_message="0"><syll content="d" score="4.00"/><syll content="o" score="3.88"/><syll content="g" score="3.99"/></word></sentence></rec_paper></read_sentence></xml_result>""",
            xml,
        )

        val emptyXml = ScoreXml.generateScoreXml("", ScoreXml.profileForIse(5.0), "unknown_cat", seed = 7L)
        assertEquals(
            """<?xml version="1.0" encoding="utf-8"?>
<xml_result><read_chapter><rec_paper total_score="5.00" accuracy_score="4.95" fluency_score="4.90" integrity_score="4.95" standard_score="5.00" stress_score="4.85" is_rejected="false" except_info="" content=""><sentence content="" total_score="5.00"></sentence></rec_paper></read_chapter></xml_result>""",
            emptyXml,
        )

        // 与 Python 侧 ET.fromstring 同等口径：输出必须是合法 XML。
        val document = DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(InputSource(StringReader(xml)))
        assertEquals("xml_result", document.documentElement.tagName)
    }

    // ------------------------------------------------------------------
    // 5. 舍入语义
    // ------------------------------------------------------------------

    @Test
    fun roundingUsesKotlinSemantics() {
        assertDoubles(
            listOf(0.13, 0.01, -0.0, 2.68, 1.0, -0.0),
            listOf(0.125, 0.005, -0.005, 2.675, 1.005, -0.001).map { ScoreAllocator.round2(it) },
            "round2",
        )
        assertEquals("-0.00", ScoreAllocator.format2(-0.001))
        assertEquals(
            listOf("0.00", "-0.00", "4.25", "-0.00", "2.68", "0.13", "-3.46", "0.00"),
            listOf(0.0, -0.0, 4.25, -0.001, 2.675, 0.125, -3.456, 1e-9).map { ScoreAllocator.format2(it) },
        )
        assertEquals("NaN", ScoreAllocator.format2(Double.NaN))
        assertEquals("-Infinity", ScoreAllocator.format2(Double.NEGATIVE_INFINITY))
        assertEquals("Infinity", ScoreAllocator.format2(Double.POSITIVE_INFINITY))
    }

    // ------------------------------------------------------------------
    // 6. 官方 res.json 解析与映射
    // ------------------------------------------------------------------

    @Test
    fun officialResParsingMatchesPython() {
        assertNull(OfficialRes.parse(null))

        val resJson = buildJsonObject {
            put(
                "exam_type_list",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("exam_type_name", "听后选择")
                            put("exam_type_collect", "collector.choose")
                            put(
                                "exam_list",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put(
                                                "question_list",
                                                buildJsonArray {
                                                    add(
                                                        buildJsonObject {
                                                            put("question_score", 2.0)
                                                            put("question_count", 2)
                                                            put("question_order", 3)
                                                        },
                                                    )
                                                },
                                            )
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
        }

        val official = requireNotNull(OfficialRes.parse(resJson))
        // res.json 没给 set_score，Python 侧退回「逐题分值求和」，所以这里也是 2.0 而不是 4.0。
        assertEquals(2.0, official.setScore, 0.0)
        assertDoubles(listOf(1.0, 1.0), official.perQuestion)
        assertEquals(listOf(3, 4), official.orders)
        assertEquals(1, official.entryCount)
        assertEquals(1, official.examTypes.size)
        assertEquals("听后选择", official.examTypes[0].name)
        assertEquals("collector.choose", official.examTypes[0].collector)
        assertEquals(0.0, official.examTypes[0].examTypeScore, 0.0)

        val questions = listOf(
            question("choice-0", "听后选择", 0, 1.0, "choose", "听后选择", listOf("A", "B")),
            question("choice-1", "听后选择", 0, 1.0, "choose", "听后选择", listOf("A", "B")),
        )
        assertEquals(
            OfficialMapping(
                available = true,
                points = listOf(1.0, 1.0),
                orders = listOf(3, 4),
                mode = "positional",
                legacyMatch = false,
            ),
            OfficialRes.mapToQuestions(official, questions),
        )

        // 题数与逐题分值对不上时退回「按大题总分摊算」（scoring.py:855-858）
        val scaled = OfficialRes.mapToQuestions(official, questions + questions)
        assertTrue(scaled.available)
        assertEquals("section_scaled", scaled.mode)
        assertDoubles(listOf(0.5, 0.5, 0.5, 0.5), scaled.points)
        assertTrue(scaled.orders.isEmpty())

        // 大题数比官方多，且找不到可对齐的下一段 → 不可用
        val twoSections = questions + question("x", "听后选择", 1, 1.0, "choose", "听后选择", listOf("A", "B"))
        val unavailableMapping = OfficialRes.mapToQuestions(official, twoSections)
        assertFalse(unavailableMapping.available)
        assertEquals("", unavailableMapping.mode)
    }

    /**
     * 7. 真实 res.json 的常态：所有数字都是字符串（Tech.md §4.2），一个 exam_type 多个 exam、
     * 一个 exam 多道题。期望值取自 Python 对同一份 JSON 文本的解析结果。
     */
    @Test
    fun stringTypedResJsonMatchesPython() {
        val jsonText = """{"set_score":"7.5","exam_type_list":[{"exam_type_name":"Section A","exam_type_collect":"collector.choose","exam_type_score":"3","exam_list":[{"exam_id":"{{st1}}","exam_score":"1","exam_count":"2","question_list":[{"question_order":"1","question_count":"2","question_score":"2","evaluation_type":"choose"}]},{"exam_id":"{{st2}}","exam_score":"1","exam_count":"1","question_list":[{"question_order":"3","question_count":"1","question_score":"1"}]}]},{"exam_type_name":"朗读句子","exam_type_collect":"collector.read_sentence","exam_type_score":"1","exam_list":[{"exam_id":"{{st3}}","question_list":[{"question_order":"4","question_count":"1","question_score":"0.5"}]}]},{"exam_type_name":"简述和回答","exam_type_collect":"collector.3q5a","exam_type_score":"3.5","exam_list":[{"exam_id":"{{st4}}","question_list":[{"question_order":"5","question_count":"3","question_score":"3.5"}]}]}]}"""
        val resJson = Json.parseToJsonElement(jsonText) as JsonObject
        val official = requireNotNull(OfficialRes.parse(resJson))

        assertEquals(7.5, official.setScore, 0.0)
        assertDoubles(listOf(1.0, 1.0, 1.0, 0.5, 1.17, 1.17, 1.16), official.perQuestion)
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7), official.orders)
        // entry_count 是「包」的数量：Section A 两个包 + 朗读句子 + 简述和回答
        assertEquals(4, official.entryCount)
        assertEquals(3, official.examTypes.size)
        assertDoubles(listOf(1.0, 1.0, 1.0), official.examTypes[0].points)
        assertEquals(listOf(1, 2, 3), official.examTypes[0].orders)
        assertEquals(listOf(1, 1), official.examTypes[0].entryCounts)
        assertEquals(3.0, official.examTypes[0].examTypeScore, 0.0)
        assertDoubles(listOf(0.5), official.examTypes[1].points)
        assertDoubles(listOf(1.17, 1.17, 1.16), official.examTypes[2].points)

        val sevenQuestions = listOf(
            question("a0", "Section A", 0, 1.0, "choose", "听后选择"),
            question("a1", "Section A", 0, 1.0, "choose", "听后选择"),
            question("a2", "Section A", 0, 1.0, "choose", "听后选择"),
            question("r0", "朗读句子 1", 1, 0.5, "read_sentence", "朗读句子"),
            question("p0", "简述和回答", 2, 1.25, "3q5a", "简述和回答"),
            question("p1", "简述和回答", 2, 1.25, "3q5a", "简述和回答"),
            question("p2", "简述和回答", 2, 1.25, "3q5a", "简述和回答"),
        )
        assertEquals(
            OfficialMapping(
                available = true,
                points = listOf(1.0, 1.0, 1.0, 0.5, 1.17, 1.17, 1.16),
                orders = listOf(1, 2, 3, 4, 5, 6, 7),
                mode = "positional",
                legacyMatch = false,
            ),
            OfficialRes.mapToQuestions(official, sevenQuestions),
        )

        // 题数变了：按大题总分重新摊算（权重是每题满分）
        val sixQuestions = listOf(
            question("a0", "Section A", 0, 1.0, "choose", "听后选择"),
            question("a1", "Section A", 0, 1.5, "choose", "听后选择"),
            question("r0", "朗读句子 1", 1, 0.5, "read_sentence", "朗读句子"),
            question("p0", "简述和回答", 2, 1.25, "3q5a", "简述和回答"),
            question("p1", "简述和回答", 2, 1.25, "3q5a", "简述和回答"),
            question("p2", "简述和回答", 2, 1.25, "3q5a", "简述和回答"),
        )
        val scaled = OfficialRes.mapToQuestions(official, sixQuestions)
        assertTrue(scaled.available)
        assertEquals("section_scaled", scaled.mode)
        assertDoubles(listOf(1.2, 1.8, 0.5, 1.17, 1.17, 1.16), scaled.points)
        assertTrue(scaled.orders.isEmpty())

        // 大题名对不上，但 collector 键一致时仍然能对齐（scoring.py:761-768）
        val singleQuestion = listOf(question("z", "别的题型", 0, 1.0, "choose", "听后选择"))
        val byCollector = OfficialRes.mapToQuestions(official, singleQuestion)
        assertTrue(byCollector.available)
        assertEquals("section_scaled", byCollector.mode)
        assertDoubles(listOf(3.0), byCollector.points)
    }

    // ------------------------------------------------------------------
    // 8. 大题粒度
    // ------------------------------------------------------------------
    private fun sectionPaperQuestions(): List<Question> =
        List(4) { question("a-$it", "Section A", 0, 1.0, "choose", "听短对话选答案", listOf("A", "B")) } +
            List(4) { question("b-$it", "Section B", 1, 1.5, "choose", "听长对话选答案", listOf("A", "B", "C")) } +
            listOf(
                question("r-0", "朗读句子 1", 2, 0.5, "read_sentence", "朗读句子"),
                question("r-1", "朗读句子 2", 3, 0.5, "read_sentence", "朗读句子"),
                question("p-0", "简述和回答", 4, 1.25, "read_sentence", "简述和回答"),
                question("p-1", "简述和回答", 4, 1.25, "read_sentence", "简述和回答"),
            )

    @Test
    fun sectionGranularityMatchesPython() {
        val questions = sectionPaperQuestions()
        val fullPoints = questions.map { it.point }
        val objectiveFlags = questions.map {
            ScoreAllocator.classifyQuestionType(it.category, it.typeName, it.options).second
        }
        val sections = ScoreAllocator.groupQuestionsIntoSections(questions, fullPoints, objectiveFlags)

        assertEquals(4, sections.size)
        assertEquals(listOf("Section A", "Section B", "朗读句子", "简述和回答"), sections.map { it.name })
        assertEquals(listOf(0, 4, 8, 10), sections.map { it.startIndex })
        assertEquals(listOf(4, 4, 2, 2), sections.map { it.count })

        assertEquals("objective", sections[0].granularity.kind)
        assertEquals(1.0, sections[0].granularity.granularity, 0.0)
        assertDoubles(listOf(0.0, 1.0, 2.0, 3.0, 4.0), sections[0].granularity.validScores)
        assertEquals("客观题 · 每题 1 分（仅全对或零分）", sections[0].granularity.label)
        assertEquals(4.0, sections[0].maxScore, 0.0)

        assertEquals("objective", sections[1].granularity.kind)
        assertEquals(1.5, sections[1].granularity.granularity, 0.0)
        assertDoubles(listOf(0.0, 1.5, 3.0, 4.5, 6.0), sections[1].granularity.validScores)

        assertEquals("oral", sections[2].granularity.kind)
        assertEquals(0.125, sections[2].granularity.granularity, 0.0)
        assertEquals(1.0, sections[2].maxScore, 0.0)
        assertTrue("0.375 必须在可达分里", 0.375 in sections[2].granularity.validScores)
        assertEquals("口语题 · 最小粒度 0.125 分（1/8 分连续评分）", sections[2].granularity.label)

        assertEquals("oral", sections[3].granularity.kind)
        assertEquals(2.5, sections[3].maxScore, 0.0)

        // 异分客观段：可达和是子集和，粒度取分值公约数
        val mixedObjective = ScoreAllocator.describeSectionGranularity(
            listOf(1.0, 2.0, 2.0),
            listOf(true, true, true),
        )
        assertEquals("objective", mixedObjective.kind)
        assertEquals(1.0, mixedObjective.granularity, 0.0)
        assertEquals("客观题 · 含 1分 / 2分（仅按小题组合得分）", mixedObjective.label)
        assertDoubles(listOf(0.0, 1.0, 2.0, 3.0, 4.0, 5.0), mixedObjective.validScores)

        val mixedSection = ScoreAllocator.describeSectionGranularity(
            listOf(1.0, 2.0),
            listOf(true, false),
        )
        assertEquals("mixed", mixedSection.kind)
        assertEquals(0.125, mixedSection.granularity, 0.0)
        assertEquals("混合题型 · 客观题按题计分 + 口语题 0.125 分档", mixedSection.label)
        assertEquals(3.0, mixedSection.maxScore, 0.0)
        assertEquals(25, mixedSection.validScores.size)
        assertEquals(0.0, mixedSection.validScores.first(), 0.0)
        assertEquals(3.0, mixedSection.validScores.last(), 0.0)

        // 纯客观段：只能整题翻转
        val (subIse, subAwarded) = ScoreAllocator.allocateSectionScores(
            3.0,
            listOf(1.0, 2.0, 2.0),
            listOf(true, true, true),
            seed = 7L,
        )
        assertEquals(3.0, ScoreAllocator.round2(subAwarded.sum()), 0.0)
        assertTrue(subAwarded.all { it == 0.0 || it == 1.0 || it == 2.0 })
        assertTrue(subIse.all { it == 0.0 || it == 5.0 })

        // 三种分值混排：粒度取公约数 0.25，可达和是子集和
        val threePointValues = ScoreAllocator.describeSectionGranularity(
            listOf(1.0, 1.5, 1.25),
            listOf(true, true, true),
        )
        assertEquals(0.25, threePointValues.granularity, 0.0)
        assertEquals("客观题 · 含 1分 / 1.25分 / 1.5分（仅按小题组合得分）", threePointValues.label)
        assertDoubles(
            listOf(0.0, 1.0, 1.25, 1.5, 2.25, 2.5, 2.75, 3.75),
            threePointValues.validScores,
        )
        assertEquals(3.75, threePointValues.maxScore, 0.0)

        // 口语段满分不是 1/8 的整数倍：末尾要补一个精确满分
        assertDoubles(
            listOf(0.0, 0.125, 0.25, 0.375, 0.5, 0.625, 0.75, 0.875, 1.0, 1.1),
            ScoreAllocator.describeSectionGranularity(listOf(1.1), listOf(false)).validScores,
        )
        assertDoubles(
            listOf(0.0, 0.125, 0.25, 0.375, 0.5, 0.6),
            ScoreAllocator.describeSectionGranularity(listOf(0.6), listOf(false)).validScores,
        )

        // 空段：没有题目时只给一个 0 分档
        val emptySection = ScoreAllocator.describeSectionGranularity(emptyList(), listOf(true))
        assertEquals("oral", emptySection.kind)
        assertEquals("最小粒度 0.125 分", emptySection.label)
        assertDoubles(listOf(0.0), emptySection.validScores)
        assertEquals(0.0, emptySection.maxScore, 0.0)
    }

    /**
     * 9. 单大题分配的四个分支：异分客观（随机 DP）、同分客观（快路径）、纯口语（槽位微调）、
     * 混合段（先挑客观和再分别递归）、以及目标为满分的捷径。期望值同样取自 Python。
     */
    @Test
    fun sectionAllocationBranchesMatchPython() {
        // 异分客观：DP 选到 {1.0, 2.0}
        val (heteroIse, heteroAwarded) = ScoreAllocator.allocateSectionScores(
            3.0,
            listOf(1.0, 2.0, 2.0),
            listOf(true, true, true),
            seed = 7L,
        )
        assertDoubles(listOf(5.0, 0.0, 5.0), heteroIse)
        assertDoubles(listOf(1.0, 0.0, 2.0), heteroAwarded)

        // 同分客观：随机取 2 道
        val (flatIse, flatAwarded) = ScoreAllocator.allocateSectionScores(
            3.0,
            listOf(1.5, 1.5, 1.5, 1.5),
            listOf(true, true, true, true),
            seed = 21L,
        )
        assertDoubles(listOf(5.0, 0.0, 5.0, 0.0), flatIse)
        assertDoubles(listOf(1.5, 0.0, 1.5, 0.0), flatAwarded)

        // 纯口语
        val (oralIse, oralAwarded) = ScoreAllocator.allocateSectionScores(
            2.25,
            listOf(1.25, 1.25),
            listOf(false, false),
            seed = 11L,
        )
        assertDoubles(listOf(4.49, 4.49), oralIse)
        assertDoubles(listOf(1.13, 1.13), oralAwarded)

        // 混合段（客观 1.0 + 2.0，口语 1.5）
        val (mixedIse, mixedAwarded) = ScoreAllocator.allocateSectionScores(
            3.0,
            listOf(1.0, 2.0, 1.5),
            listOf(true, true, false),
            seed = 13L,
        )
        assertDoubles(listOf(0.0, 5.0, 3.33), mixedIse)
        assertDoubles(listOf(0.0, 2.0, 1.0), mixedAwarded)

        // 目标等于满分：客观题直给满分，口语题反推 ISE
        val (fullIse, fullAwarded) = ScoreAllocator.allocateSectionScores(
            4.5,
            listOf(1.0, 2.0, 1.5),
            listOf(true, true, false),
            seed = 13L,
        )
        assertDoubles(listOf(5.0, 5.0, 4.99), fullIse)
        assertDoubles(listOf(1.0, 2.0, 1.5), fullAwarded)

        // 目标为 0
        val (zeroIse, zeroAwarded) = ScoreAllocator.allocateSectionScores(
            0.0,
            listOf(1.0, 2.0),
            listOf(true, false),
            seed = 5L,
        )
        assertDoubles(listOf(0.0, 0.0), zeroIse)
        assertDoubles(listOf(0.0, 0.0), zeroAwarded)

        // 未传 full_points / objective_flags 时按题型自行推断
        val autoQuestions = listOf(
            question("a", "听后选择", 0, 1.0, "choose", "听后选择", listOf("A", "B")),
            question("b", "听后选择", 0, 1.5, "choose", "听后选择", listOf("A", "B")),
            question("c", "朗读句子 1", 1, 0.5, "read_sentence", "朗读句子"),
        )
        val autoSections = ScoreAllocator.groupQuestionsIntoSections(autoQuestions)
        assertEquals(2, autoSections.size)
        assertEquals("听后选择", autoSections[0].name)
        assertEquals(2, autoSections[0].count)
        assertDoubles(listOf(1.0, 1.5), autoSections[0].points)
        assertEquals(listOf(true, true), autoSections[0].objectiveFlags)
        assertEquals("objective", autoSections[0].granularity.kind)
        assertEquals(0.5, autoSections[0].granularity.granularity, 0.0)
        assertEquals("客观题 · 含 1分 / 1.5分（仅按小题组合得分）", autoSections[0].granularity.label)
        assertDoubles(listOf(0.0, 1.0, 1.5, 2.5), autoSections[0].granularity.validScores)
        assertEquals(2.5, autoSections[0].maxScore, 0.0)

        assertEquals("朗读句子", autoSections[1].name)
        assertEquals("oral", autoSections[1].granularity.kind)
        assertEquals(0.5, autoSections[1].maxScore, 0.0)
        assertDoubles(
            listOf(0.0, 0.125, 0.25, 0.375, 0.5),
            autoSections[1].granularity.validScores,
        )
    }

    // ------------------------------------------------------------------
    // 10. 按大题目标分配
    // ------------------------------------------------------------------
    @Test
    fun sectionTargetsMatchPython() {
        val questions = sectionPaperQuestions()
        val fullPoints = questions.map { it.point }
        val objectiveFlags = questions.map {
            ScoreAllocator.classifyQuestionType(it.category, it.typeName, it.options).second
        }

        val result = ScoreAllocator.allocateBySectionTargets(
            questions = questions,
            sectionTargets = mapOf(
                "Section A" to 0.75,
                "Section B" to 0.75,
                "朗读句子" to 0.75,
                "简述和回答" to 0.9,
            ),
            fullPoints = fullPoints,
            objectiveFlags = objectiveFlags,
            defaultRatio = 0.95,
            seed = 42L,
        )

        assertDoubles(
            listOf(5.0, 0.0, 5.0, 5.0, 5.0, 5.0, 5.0, 0.0, 3.74, 3.74, 4.49, 4.49),
            result.iseScores,
            "分大题 ISE",
        )
        assertDoubles(
            listOf(1.0, 0.0, 1.0, 1.0, 1.5, 1.5, 1.5, 0.0, 0.38, 0.38, 1.13, 1.13),
            result.awardedScores,
            "分大题 awarded",
        )

        val awardedScores = result.awardedScores
        assertEquals(3.0, ScoreAllocator.round2(awardedScores.take(4).sum()), 0.0)
        assertTrue(awardedScores.take(4).all { it == 0.0 || it == 1.0 })
        assertEquals(4.5, ScoreAllocator.round2(awardedScores.subList(4, 8).sum()), 0.0)
        assertTrue(awardedScores.subList(4, 8).all { it == 0.0 || it == 1.5 })
        assertEquals(0.76, ScoreAllocator.round2(awardedScores.subList(8, 10).sum()), 0.0)
        assertEquals(2.26, ScoreAllocator.round2(awardedScores.subList(10, 12).sum()), 0.0)

        assertEquals(4, result.sections.size)
        assertEquals("朗读句子", result.sections[2].name)
        assertEquals(1.0, result.sections[2].maxScore, 0.0)
        assertEquals(2.5, result.sections[3].maxScore, 0.0)

        // 「朗读句子 1 / 2」在 UI 与 Python 侧都会被归并；用带序号的名字也要命中同一段。
        val viaRawName = ScoreAllocator.allocateBySectionTargets(
            questions = questions,
            sectionTargets = mapOf(
                "Section A" to 0.75,
                "Section B" to 0.75,
                "朗读句子 2" to 0.75,
                "简述和回答" to 0.9,
            ),
            fullPoints = fullPoints,
            objectiveFlags = objectiveFlags,
            defaultRatio = 0.95,
            seed = 42L,
        )
        assertDoubles(result.iseScores, viaRawName.iseScores, "归一化后的大题名匹配")
        assertDoubles(result.awardedScores, viaRawName.awardedScores, "归一化后的大题名匹配")

        // 一个大题都不给时，全部退回 defaultRatio
        val defaults = ScoreAllocator.allocateBySectionTargets(
            questions = questions,
            sectionTargets = emptyMap(),
            fullPoints = fullPoints,
            objectiveFlags = objectiveFlags,
            defaultRatio = 0.95,
            seed = 42L,
        )
        assertEquals(12, defaults.iseScores.size)
        assertTrue(defaults.awardedScores.sum() > 0.0)
    }

    /**
     * 12. 低目标得分率：丢掉大半槽位时会走到 capRatio 的 0.7 / 0.5 / 0.35 分支、
     * 上限放宽循环与大题补偿逻辑。期望值取自 Python，逐题精度到百分之一分。
     */
    @Test
    fun lowTargetRatesMatchPython() {
        val questions = realPaperQuestions()
        val paperTotal = 35.0
        val fullPoints = questions.map { it.point }
        val objectiveFlags = questions.map {
            ScoreAllocator.classifyQuestionType(it.category, it.typeName, it.options).second
        }

        fun run(ratePercent: Double, seed: Int): Pair<List<Double>, Double> {
            val targetTotal = ScoreAllocator.round2(paperTotal * ratePercent / 100.0)
            val (allocIse, allocAwarded) = ScoreAllocator.calcTargetIseScoresByFull(
                ratePercent,
                fullPoints,
                objectiveFlags,
                seed.toLong(),
            )
            val (iseScores, awardedScores) = ScoreAllocator.reconcileIseScoresToTarget(
                allocIse,
                allocAwarded,
                fullPoints,
                targetTotal,
                objectiveFlags,
            )
            val contribution = iseScores.indices.sumOf { index ->
                ScoreAllocator.officialContribution(iseScores[index], fullPoints[index])
            }
            return iseScores to ScoreAllocator.round2(contribution)
        }

        fun hundredths(value: Double): Int = Math.round(value * 100.0).toInt()

        val expectedTotals = mapOf(
            60.0 to listOf(2100, 2102, 2100, 2100, 2102),
            75.0 to listOf(2630, 2630, 2630, 2630, 2630),
            85.0 to listOf(2976, 2977, 2976, 2977, 2976),
            90.0 to listOf(3152, 3154, 3154, 3154, 3155),
        )
        for ((rate, expected) in expectedTotals) {
            val actual = (0 until 5).map { seed -> hundredths(run(rate, seed).second) }
            assertEquals("目标得分率 $rate% 的卷面终分", expected, actual)
        }

        // 60%：客观题撑起全部目标，口语段整段归零
        val (iseAt60, _) = run(60.0, 0)
        assertEquals(
            listOf(
                499, 0, 499, 499, 499, 499, 499, 499, 499, 499, 499, 499, 499, 0, 499, 499,
                0, 499, 499, 499, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            ),
            iseAt60.map { hundredths(it) },
        )

        // 75%：口语段按 1/8 分档铺开（1.24 / 0.62 / 0.41 …）
        val (iseAt75, _) = run(75.0, 3)
        assertEquals(
            listOf(
                499, 499, 499, 499, 499, 499, 499, 499, 499, 499, 499, 499, 499, 499, 499, 499,
                499, 499, 499, 499, 124, 0, 62, 62, 62, 41, 124, 0, 124, 124, 49, 49,
            ),
            iseAt75.map { hundredths(it) },
        )
    }

    // ------------------------------------------------------------------
    // 11. 真实卷面 200 次随机种子（Tech.md §4.2 的 32 题结构 / §11 的实测区间）
    // ------------------------------------------------------------------

    /** Tech.md 第四章那张表的 32 题结构：共 35 分。 */
    private fun realPaperQuestions(): List<Question> {
        val questions = ArrayList<Question>()
        fun add(
            caption: String,
            sectionOrder: Int,
            count: Int,
            point: Double,
            category: String,
            typeName: String,
            options: List<String> = emptyList(),
        ) {
            repeat(count) { index ->
                questions.add(
                    question("$caption-$index", caption, sectionOrder, point, category, typeName, options),
                )
            }
        }
        add("Section A", 0, 10, 1.0, "choose", "听短对话选答案", listOf("A", "B", "C", "D"))
        add("Section B", 1, 10, 1.5, "choose", "听长对话选答案", listOf("A", "B", "C", "D"))
        add("朗读句子 1", 2, 1, 0.5, "read_sentence", "朗读句子")
        add("朗读句子 2", 3, 1, 0.5, "read_sentence", "朗读句子")
        add("朗读段落", 4, 1, 1.0, "read_sentence", "朗读段落")
        add("情景提问", 5, 2, 1.0, "role", "情景提问")
        add("图片描述", 6, 1, 1.5, "picture", "图片描述")
        add("快速应答", 7, 4, 0.5, "dialogue", "快速应答")
        add("简述和回答", 8, 2, 1.25, "3q5a", "简述和回答")
        return questions
    }

    /** 200 次种子下 Python 算出的卷面终分（单位：百分之一分），用于逐种子比对。 */
    private val pythonFinalHundredths = intArrayOf(
        3328, 3329, 3329, 3328, 3329, 3331, 3328, 3330, 3329, 3329,
        3329, 3329, 3328, 3328, 3329, 3328, 3329, 3328, 3329, 3329,
        3330, 3328, 3329, 3329, 3329, 3329, 3328, 3329, 3328, 3328,
        3329, 3329, 3330, 3328, 3330, 3328, 3329, 3329, 3329, 3329,
        3329, 3328, 3329, 3328, 3328, 3328, 3330, 3328, 3328, 3328,
        3328, 3329, 3328, 3328, 3328, 3329, 3328, 3329, 3330, 3329,
        3328, 3328, 3328, 3329, 3329, 3329, 3328, 3330, 3329, 3329,
        3329, 3329, 3328, 3329, 3328, 3329, 3329, 3329, 3329, 3328,
        3329, 3330, 3328, 3329, 3330, 3329, 3329, 3329, 3328, 3329,
        3330, 3329, 3328, 3328, 3328, 3330, 3330, 3328, 3329, 3329,
        3328, 3328, 3329, 3328, 3329, 3329, 3328, 3330, 3330, 3328,
        3328, 3330, 3328, 3329, 3328, 3329, 3328, 3328, 3328, 3328,
        3329, 3329, 3330, 3328, 3329, 3330, 3329, 3329, 3328, 3329,
        3328, 3329, 3330, 3328, 3329, 3329, 3329, 3328, 3328, 3329,
        3328, 3329, 3328, 3330, 3329, 3329, 3329, 3328, 3329, 3328,
        3328, 3329, 3328, 3328, 3330, 3329, 3330, 3329, 3329, 3329,
        3328, 3328, 3328, 3330, 3328, 3328, 3329, 3330, 3330, 3328,
        3329, 3328, 3329, 3329, 3328, 3329, 3328, 3329, 3328, 3330,
        3328, 3329, 3330, 3329, 3328, 3329, 3328, 3329, 3329, 3329,
        3329, 3329, 3328, 3328, 3330, 3328, 3328, 3328, 3329, 3329,
    )

    @Test
    fun realPaperTwoHundredSeeds() {
        val questions = realPaperQuestions()
        val paperTotal = 35.0
        val fullPoints = questions.map { it.point }
        assertEquals(32, questions.size)
        assertEquals(paperTotal, fullPoints.sum(), 0.0)

        val objectiveFlags = questions.map {
            ScoreAllocator.classifyQuestionType(it.category, it.typeName, it.options).second
        }
        // 客观题只有 Section A / B 共 20 道（10×1.0 + 10×1.5 = 25 分），其余 12 道是口语。
        assertEquals(List(32) { it < 20 }, objectiveFlags)

        val sections = ScoreAllocator.groupQuestionsIntoSections(questions, fullPoints, objectiveFlags)
        assertEquals(
            listOf("Section A", "Section B", "朗读句子", "朗读段落", "情景提问", "图片描述", "快速应答", "简述和回答"),
            sections.map { it.name },
        )
        assertEquals(listOf(10, 10, 2, 1, 2, 1, 4, 2), sections.map { it.count })
        assertEquals(1.0, sections[0].granularity.granularity, 0.0)
        assertEquals(1.5, sections[1].granularity.granularity, 0.0)
        assertEquals(1.0, sections[2].maxScore, 0.0)
        assertEquals(35.0, sections.sumOf { it.maxScore }, 0.0)

        val targetTotal = ScoreAllocator.round2(paperTotal * 0.95)
        assertEquals(33.25, targetTotal, 0.0)
        val targetRatePercent = targetTotal / paperTotal * 100.0

        val finals = ArrayList<Double>(200)
        for (seed in 0 until 200) {
            val (allocIse, allocAwarded) = ScoreAllocator.calcTargetIseScoresByFull(
                targetRatePercent,
                fullPoints,
                objectiveFlags,
                seed.toLong(),
            )
            val (iseScores, _) = ScoreAllocator.reconcileIseScoresToTarget(
                allocIse,
                allocAwarded,
                fullPoints,
                targetTotal,
                objectiveFlags,
            )
            // 与 engine.build_ledger + report-score 同口径：官方记账的贡献分合计。
            val contribution = iseScores.indices.sumOf { index ->
                ScoreAllocator.officialContribution(iseScores[index], fullPoints[index])
            }
            finals.add(ScoreAllocator.round2(contribution))

            if (seed == 0) {
                assertDoubles(
                    listOf(
                        4.99, 4.99, 4.99, 4.99, 4.99, 4.99, 4.99, 4.99, 4.99, 4.99,
                        4.99, 4.99, 4.99, 4.99, 4.99, 4.99, 4.99, 4.99, 4.99, 4.99,
                        3.74, 3.74, 4.37, 4.37, 3.74, 3.74, 4.99, 3.74, 4.99, 4.99, 3.99, 3.99,
                    ),
                    iseScores,
                    "seed=0 ISE",
                )
            }
        }

        // 逐种子与 Python 完全一致
        val actualHundredths = finals.map { Math.round(it * 100.0).toInt() }
        assertEquals(pythonFinalHundredths.toList(), actualHundredths)

        // 0 次低于目标
        val belowTarget = finals.count { it < targetTotal - 1e-9 }
        assertEquals("0 次低于目标（实测 ${finals.minOrNull()} ~ ${finals.maxOrNull()}）", 0, belowTarget)

        // 达成率区间：Tech.md §11 记的是 95.09%–95.14%（33.28 ~ 33.30）。
        val rates = finals.map { it / paperTotal * 100.0 }
        assertTrue("达成率下限 ${rates.minOrNull()}", rates.minOrNull()!! >= 95.085)
        val inDocumentedBand = rates.count { ScoreAllocator.round2(it) in 95.09..95.14 }
        assertEquals("200 次中 199 次落在 95.09%–95.14%", 199, inDocumentedBand)
        // 唯一越界的一次是 33.31（95.17%），Python 同 seed 也是 33.31：1/8 分向上取整的尾差，不是移植错误。
        val outliers = finals.filter { ScoreAllocator.round2(it / paperTotal * 100.0) > 95.14 }
        assertEquals(listOf(33.31), outliers.map { ScoreAllocator.round2(it) })
        assertEquals(5, finals.indexOfFirst { ScoreAllocator.round2(it) == 33.31 })
    }
}

