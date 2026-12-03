package cn.xlumi.etscaper.core.paper

import cn.xlumi.etscaper.core.model.Paper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 对应 `backend/ets100/tests_paper.py::_synthetic_tests`：六个自造临时目录用例。
 *
 * 该文件里依赖真实样本目录（`上游客户端/ets读取`，仓库里不存在）的那部分没有移植，
 * 全部断言改用本文件自建的 content.json / info.json / ctrl.json / res.json 夹具。
 */
class PaperParserTest {

    // -----------------------------------------------------------------------
    // 1. ctrl.json 兜底 structure_type、info.json 提供 stid、content2 补答案
    // -----------------------------------------------------------------------

    @Test
    fun ctrlStructureAndContent2Supplement() {
        withTempRoot { root ->
            val packageDir = File(root, "a")
            write(
                packageDir,
                "content.json",
                """{"info":{"question":[{"ask":"ets_th1 <p>First</p><p>line\u200b</p>"}]}}""",
            )
            write(packageDir, "content2.json", """{"info":{"question":[{"std":[{"value":"answer<br>second"}]}]}}""")
            write(packageDir, "info.json", """[{"code_id":"stid","code_value":"100"}]""")
            write(packageDir, "ctrl.json", """{"structure_type":"collector.dialogue","point":2.5}""")

            val paper = PaperParser.parsePaperDir(root)
            assertEquals(1, paper.questions.size)
            val question = paper.questions.single()
            assertEquals("First\nline", question.questionText)
            assertEquals(listOf("answer\nsecond"), question.answers)
            assertEquals("100", question.entityId)
            assertEquals(2.5, question.point, 1e-9)
            assertEquals(1, question.syncOrder)
            assertEquals(2.5, paper.totalScore, 1e-9)
            assertEquals("回答问题", question.typeName)
            assertEquals("dialogue", question.category)

            // generate_questions 幂等（tests_paper.py:33）。
            val once = PaperParser.generateQuestions(paper)
            assertEquals(once, PaperParser.generateQuestions(Paper(questions = once)))
        }
    }

    // -----------------------------------------------------------------------
    // 2. collector.choose + 官方模板：题号、均分、选项 ID 回填、模板歧义退化
    // -----------------------------------------------------------------------

    @Test
    fun chooseWithOfficialTemplate() {
        withTempRoot { root ->
            write(
                File(root, "q"),
                "content.json",
                """{"structure_type":"collector.choose","info":{"stid":"800","xtlist":[{"xt_nr":"ets_th1 Choose","answer":"B","xxlist":[{"xx_mc":"A","xx_nr":"No","id":"a-id"},{"xx_mc":"B","xx_nr":"Yes","id":"b-id"}]},{"xt_nr":"ets_th2 Next","answer":"A"}]}}""",
            )
            val template = jsonObject(
                """{"set_score":"3","exam_type_list":[{"exam_type_name":"听后选择","exam_type_collect":"collector.choose","exam_list":[{"exam_id":"{{st1}}","question_list":[{"question_order":"3","question_count":"2","question_score":"3"}]}]}]}""",
            )
            val paper = PaperParser.parsePaperDir(root, template)
            assertEquals(template, paper.resJson)
            assertEquals(3.0, paper.totalScore, 1e-9)
            assertEquals(
                listOf(Triple("800", 1.5, 3), Triple("800", 1.5, 4)),
                paper.questions.map { Triple(it.entityId, it.point, it.syncOrder) },
            )
            assertEquals("B", paper.questions[0].choose)
            assertEquals("b-id", paper.questions[0].chooseId)
            assertEquals(listOf("A. No", "B. Yes"), paper.questions[0].options)
            assertEquals("听后选择", paper.questions[0].typeName)

            // 模板多出第二份同题型大题、包数对不上时，模板不再匹配，退回默认分值。
            val ambiguousTemplate = jsonObject(
                """{"set_score":"3","exam_type_list":[{"exam_type_name":"听后选择","exam_type_collect":"collector.choose","exam_list":[{"exam_id":"{{st1}}","question_list":[{"question_order":"3","question_count":"2","question_score":"3"}]},{"exam_id":"{{st2}}","question_list":[{"question_order":"8","question_score":"9"}]}]}]}""",
            )
            val ambiguous = PaperParser.parsePaperDir(root, ambiguousTemplate)
            assertEquals(listOf(1.0 to 1, 1.0 to 2), ambiguous.questions.map { it.point to it.syncOrder })
        }
    }

    // -----------------------------------------------------------------------
    // 3. 七份包 → 广东初中；collector.role 的三种 inferred 名字
    // -----------------------------------------------------------------------

    @Test
    fun guangdongJuniorInferredNames() {
        withTempRoot { root ->
            val packages = listOf(
                """{"structure_type":"collector.read","info":{"stid":"100","value":"Reading"}}""",
                """{"structure_type":"collector.role","info":{"stid":"101","question":[{"ask":"ets_th1 Ask<br>choices","askaudio":"q.mp3","std":[{"value":"Yes"}]}]}}""",
                """{"structure_type":"collector.role","info":{"stid":"102","question":[{"ask":"Question","askaudio":"q.mp3","std":[{"value":"Answer"}]}]}}""",
                """{"structure_type":"collector.picture","info":{"stid":"103","topic":"Topic","std":[{"value":"Retell"}]}}""",
                """{"structure_type":"collector.role","info":{"stid":"104","question":[{"ask":"你好吗？","std":[{"value":"How are you?"}]}]}}""",
                """{"structure_type":"collector.role","info":{"stid":"105","question":[{"ask":"ets_th1 Ask<br>choices","askaudio":"q.mp3","std":[{"value":"Yes"}]}]}}""",
                """{"structure_type":"collector.role","info":{"stid":"106","question":[{"ask":"ets_th1 Ask<br>choices","askaudio":"q.mp3","std":[{"value":"Yes"}]}]}}""",
            )
            packages.forEachIndexed { index, json ->
                write(File(root, index.toString()), "content.json", json)
            }

            val paper = PaperParser.parsePaperDir(root)
            assertEquals("广东初中", paper.region)
            assertNull(paper.resJson)
            assertEquals(7, paper.questions.size)
            assertEquals(
                setOf("模仿朗读", "听选信息", "回答问题", "信息转述", "询问信息"),
                paper.questions.map { it.typeName }.toSet(),
            )
            assertTrue(paper.questions.all { it.point == 1.0 })
            assertTrue(paper.questions.all { it.entityId.isNotEmpty() && it.syncOrder > 0 })
        }
    }

    // -----------------------------------------------------------------------
    // 4. fill/dialogue/picture/read → 北京高中；fill 的占位题号与填空答案
    // -----------------------------------------------------------------------

    @Test
    fun beijingSeniorFillAndDialogue() {
        withTempRoot { root ->
            val packages = listOf(
                """{"structure_type":"collector.fill","info":{"stid":"100","std":[{"xth":"15","value":"Alpha"},{"xth":"16","value":"Beta"}]}}""",
                """{"structure_type":"collector.dialogue","info":{"stid":"101","question":[{"ask":"Question?","std":[{"value":"Answer"}]}]}}""",
                """{"structure_type":"collector.picture","info":{"stid":"102","std":[{"value":"Retell"}]}}""",
                """{"structure_type":"collector.read","info":{"stid":"103","value":"Read"}}""",
            )
            packages.forEachIndexed { index, json ->
                write(File(root, index.toString()), "content.json", json)
            }

            val paper = PaperParser.parsePaperDir(root)
            assertEquals("北京高中", paper.region)
            val fill = paper.questions.filter { it.category == "fill" }
            assertEquals(listOf(listOf("Alpha"), listOf("Beta")), fill.map { it.answers })
            assertTrue(fill.all { it.isChoose })
            assertEquals(listOf("第15题", "第16题"), fill.map { it.questionText })
        }
    }

    // -----------------------------------------------------------------------
    // 5. 单包直接摊在根目录：3 问 5 答，没有 stid
    // -----------------------------------------------------------------------

    @Test
    fun singlePackageAtRoot() {
        withTempRoot { root ->
            write(
                root,
                "content.json",
                """{"structure_type":"collector.3q5a","info":{"question":[{"ask":"Ask","std":[{"value":"One"},{"value":"Two"}]}]}}""",
            )
            val paper = PaperParser.parsePaperDir(root)
            assertEquals("广东高中", paper.region)
            assertEquals(1, paper.questions.size)
            assertEquals(listOf("One", "Two"), paper.questions[0].answers)
            assertEquals("", paper.questions[0].entityId)
            assertEquals("3问5答", paper.questions[0].typeName)
        }
    }

    // -----------------------------------------------------------------------
    // 6. category 反推 structure_type + ctrl.json 数组形态的题分
    // -----------------------------------------------------------------------

    @Test
    fun categoryFallbackAndCtrlScoreList() {
        withTempRoot { root ->
            write(
                File(root, "a"),
                "content.json",
                """{"category":"read_chapter","info":{"stid":"100","value":"Read"}}""",
            )
            write(
                File(root, "b"),
                "content.json",
                """{"structure_type":"collector.choose","info":{"stid":"900","xtlist":[{"xt_nr":"A?","answer":"A"},{"xt_nr":"B?","answer":"B"}]}}""",
            )
            write(File(root, "b"), "ctrl.json", """[{"question_score":2},{"question_score":3}]""")

            val paper = PaperParser.parsePaperDir(root)
            assertEquals("北京初中", paper.region)
            assertEquals(3, paper.questions.size)
            assertEquals(
                listOf("900" to 2.0, "900" to 3.0, "100" to 1.0),
                paper.questions.map { it.entityId to it.point },
            )
        }
    }

    // -----------------------------------------------------------------------
    // 7. 压平包装目录（engine.py:_paper_root）与官方模板大题展开
    // -----------------------------------------------------------------------

    @Test
    fun paperRootFlattensWrapperDirectory() {
        withTempRoot { root ->
            val inner = File(File(root, "wrapped"), "deep")
            write(inner, "content.json", """{"structure_type":"collector.read","info":{"value":"x"}}""")
            assertTrue(PaperParser.hasPackageFiles(inner))
            assertEquals(inner.canonicalFile, PaperParser.paperRoot(root).canonicalFile)
            // 含 content.json 的那一层直接返回自己，不再往下钻。
            assertEquals(inner.canonicalFile, PaperParser.paperRoot(inner).canonicalFile)
            // 同级出现第二个子目录时无法判断哪层是包根，停在原地。
            write(File(root, "other"), "content.json", """{}""")
            assertEquals(root.canonicalFile, PaperParser.paperRoot(root).canonicalFile)
        }
    }

    @Test
    fun templateSectionsExpandExamList() {
        val res = jsonObject(
            """{"set_score":"35","exam_type_list":[{"exam_type_name":"Section A","exam_type_collect":"collector.choose","exam_list":[{"exam_id":"{{st1}}","exam_info":[{"value":"1."},{"value":"2."}],"question_list":[{"question_order":"1","question_count":"2","question_score":"3"}]}]},{"exam_type_name":"朗读","exam_type_collect":"collector.read","exam_list":[{"exam_id":"{{st2}}","question_list":[{"question_order":"3","question_score":"0.5"}]}]}]}""",
        )
        val sections = PaperParser.templateSections(res)
        assertEquals(2, sections.size)

        assertEquals("Section A", sections[0].examTypeName)
        assertEquals("collector.choose", sections[0].collect)
        assertEquals(listOf("st1"), sections[0].codeIds)
        assertEquals(listOf(1, 2), sections[0].orders)
        assertEquals(listOf(1.5, 1.5), sections[0].points)
        assertEquals(3.0, sections[0].score, 1e-9)
        assertEquals(2, sections[0].count)
        assertEquals(listOf(1, 2), sections[0].syncOrders)
        assertEquals(1, sections[0].order)
        assertEquals(0, sections[0].index)

        assertEquals("朗读", sections[1].examTypeName)
        assertEquals(listOf("st2"), sections[1].codeIds)
        assertEquals(listOf(0.5), sections[1].points)
        assertEquals(0.5, sections[1].score, 1e-9)
        assertEquals(1, sections[1].index)
    }

    // -----------------------------------------------------------------------
    // 辅助
    // -----------------------------------------------------------------------

    private fun jsonObject(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun write(dir: File, name: String, json: String) {
        dir.mkdirs()
        File(dir, name).writeText(json, Charsets.UTF_8)
    }

    private fun withTempRoot(block: (File) -> Unit) {
        val root = Files.createTempDirectory("ets-paper").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
