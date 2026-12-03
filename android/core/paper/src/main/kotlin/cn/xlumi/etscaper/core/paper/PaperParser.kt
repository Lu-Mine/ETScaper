package cn.xlumi.etscaper.core.paper

import cn.xlumi.etscaper.core.model.Paper
import cn.xlumi.etscaper.core.model.Question
import cn.xlumi.etscaper.core.protocol.arr
import cn.xlumi.etscaper.core.protocol.obj
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * 试卷解析层：content.json(+content2.json/info.json/ctrl.json) → [Paper]。
 *
 * 逐函数对照 `backend/ets100/paper.py`（635 行）移植，行号写在每个函数的 KDoc 里。
 * 只依赖 `java.io.File` 与 kotlinx JSON，不碰任何 Android API，可以直接在单元测试里跑。
 *
 * 三个层次（Tech.md 第三章）：
 * 1. 每个非隐藏子目录是一份资源包，包内结构随 `structure_type` 变化（§3.3）；
 * 2. 按包数量与题型分布判地区，再拿官方 res.json 的大题表对齐题号与分值（§3.1）；
 * 3. 文本统一清洗：去 `ets_th{n}` 占位符、剥 HTML、去零宽空格、`</p><p>` 转换行。
 */

// ---------------------------------------------------------------------------
// 常量表（paper.py:49-90）
// ---------------------------------------------------------------------------

/** paper.py:49 `_ST_NAMES`：res.json 没给名字时，按大题序号兜底的题型名。 */
internal val ST_NAMES: Map<Int, String> = mapOf(
    1 to "模仿朗读",
    2 to "听选信息",
    3 to "听选信息",
    4 to "听选信息",
    5 to "回答问题",
    6 to "信息转述",
    7 to "询问信息",
)

/** paper.py:53 `_REGION_ORDER`：没有官方模板时，各大题在卷面上的先后顺序。 */
internal val REGION_ORDER: Map<String, List<String>> = mapOf(
    "广东高中" to listOf("模仿朗读", "3问5答"),
    "广东初中" to listOf("模仿朗读", "听选信息", "回答问题", "信息转述", "询问信息", "提问"),
    "北京初中" to listOf("听后选择", "听后回答", "听后转述", "短文朗读"),
    "北京高中" to listOf("听后选择", "听后记录", "听后转述", "回答问题", "短文朗读"),
)

/** paper.py:59 `_GENERIC_NAMES`：地区推不出名字时的通用题型名。 */
internal val GENERIC_NAMES: Map<String, String> = mapOf(
    "collector.read" to "朗读",
    "collector.word" to "句子朗读",
    "collector.role" to "问答",
    "collector.3q5a" to "3问5答",
    "collector.choose" to "选择题",
    "collector.fill" to "填空",
    "collector.dialogue" to "回答问题",
    "collector.picture" to "转述",
    "collector.repeat_essay" to "短文复述",
    "collector.repeat_dialogue" to "短文复述",
    "word.choice" to "词汇选择",
    "word.write" to "单词拼写",
    "word.read" to "单词跟读",
    "word.dictation" to "词汇听写",
    "word.translate_en_cn" to "英译中",
    "word.translate_cn_en" to "中译英",
)

/** paper.py:70 `_CATEGORIES`：structure_type → 提交时用的 category。 */
internal val CATEGORIES: Map<String, String> = mapOf(
    "collector.read" to "read_sentence",
    "collector.word" to "read_sentence",
    "collector.role" to "role",
    "collector.choose" to "choose",
    "collector.picture" to "read_sentence",
    "collector.fill" to "fill",
    "collector.3q5a" to "read_sentence",
    "collector.dialogue" to "dialogue",
    "collector.repeat_essay" to "read_sentence",
    "collector.repeat_dialogue" to "read_sentence",
    "word.choice" to "choose",
    "word.write" to "fill",
    "word.read" to "word.read",
    "word.dictation" to "word.dictation",
    "word.translate_en_cn" to "fill",
    "word.translate_cn_en" to "fill",
)

/** paper.py:80 `_ORAL_CATEGORIES`：口语题型（要合成语音）。 */
internal val ORAL_CATEGORIES: Set<String> = setOf(
    "role", "read_sentence", "dialogue", "picture", "3q5a", "read_chapter",
    "talk_recite", "talk_free", "repeat_essay", "repeat_dialogue", "word_read",
    "word.read", "word.dictation",
)

/** paper.py:85 `_ORAL_KEYWORDS`：题型名里出现这些词也算口语。 */
internal val ORAL_KEYWORDS: List<String> = listOf(
    "听选信息", "模仿朗读", "信息转述", "三问五答", "3问5答", "回答问题",
    "短文复述", "跟读", "口语", "朗读", "角色扮演", "提问", "询问", "看图说", "听后回答", "听后转述",
)

/** paper.py:89 `_CHOICE_CATEGORIES`：要按选择题提交的 category（fill 也算）。 */
internal val CHOICE_CATEGORIES: Set<String> = setOf("choose", "select", "choice", "fill")

/** paper.py:90 `_CHOICE_KEYWORDS`：题型名里出现这些词也算选择题。 */
internal val CHOICE_KEYWORDS: List<String> = listOf(
    "听后选择", "听选信息", "选择", "单选", "多选", "词汇选择", "填空", "记录",
)

/** paper.py:216 的 category → structure_type 反推表。 */
private val CATEGORY_STRUCTURES: Map<String, String> = mapOf(
    "read_chapter" to "collector.read",
    "simple_expression_ufi" to "collector.role",
    "simple_expression_ufk" to "collector.role",
    "simple_expression_ufj" to "collector.role",
    "topic" to "collector.picture",
    "choose" to "collector.choose",
    "fill" to "collector.fill",
)

/** paper.py:240 的异常间隔阈值：相邻两包 stid 差超过它就算换卷。 */
private const val PACKAGE_ID_GAP = 13

/** paper.py:243 的单卷包数量：3/7/10/13 才是完整的广东/北京卷。 */
private val COMPLETE_GROUP_SIZES = setOf(3, 7, 10, 13)

/** `_parsePackage` 里「整个 info 就是一道题」的题型（paper.py:457）。 */
private val WHOLE_INFO_STRUCTURES = setOf(
    "collector.picture", "collector.read", "collector.repeat_essay", "collector.repeat_dialogue",
)

/** `_parsePackage` 里从 `info.question[]` 取题的题型（paper.py:451）。 */
private val QUESTION_LIST_STRUCTURES = setOf("collector.role", "collector.3q5a", "collector.dialogue")

/** 解析期最小的「一个包的一批题」中间结构（对应 Python 的 `(title, index, source_order, questions)`）。 */
private class ParsedSection(
    val title: String,
    val index: Int,
    val sourceOrder: Int,
    val questions: List<Pair<Question, Int>>,
)

/**
 * 试卷解析入口。engine 只认这个对象的五个成员，名字与参数逐字固定。
 */
object PaperParser {

    /**
     * 对应 `paper.py:514 parse_paper_dir`。
     *
     * `packagesDir` 下的每个非隐藏子目录算一份资源包；目录本身若直接含 content.json /
     * content2.json，也当成一份包（单包场景，paper.py:519）。然后按包数量与题型分布判地区、
     * 用官方 res.json 对齐题号与分值、清洗文本。
     *
     * @param packagesDir 解压后的父目录（每份包在自己的子目录里，见 Tech.md §3.1）。
     * @param resJson 官方模板 res.json 原文；为 null 时从目录里找 res.json（paper.py:523）。
     * @throws IllegalArgumentException 目录不存在（Python 抛 NotADirectoryError，信息同文）。
     *
     * 与 Python 一致，返回前会跑一遍 [generateQuestions]（paper.py:591），所以 `questions`
     * 已经是 `ttsText` / `isOral` / `isChoose` / `syncOrder` 都补好的最终形态；重复调用
     * [generateQuestions] 幂等。
     */
    fun parsePaperDir(packagesDir: File, resJson: JsonObject? = null): Paper {
        if (!packagesDir.isDirectory) {
            throw IllegalArgumentException("资源目录不存在: ${packagesDir.path}")
        }
        val folders = mutableListOf<File>()
        if (File(packagesDir, "content.json").isFile || File(packagesDir, "content2.json").isFile) {
            folders.add(packagesDir)
        }
        folders.addAll(
            packagesDir.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.sortedBy { it.name }
                .orEmpty(),
        )

        val packages = folders.mapNotNull { _loadPackage(it) }

        // 模板来源：显式传入优先，否则从根目录与每个包里找 res.json（paper.py:522-529）。
        val templates = mutableListOf<JsonObject>()
        if (resJson != null) {
            templates.add(resJson)
        } else {
            for (dir in listOf(packagesDir) + folders) {
                val template = _readJson(File(dir, "res.json")) as? JsonObject ?: continue
                if (templates.none { it == template }) templates.add(template)
            }
        }

        val allQuestions = mutableListOf<Question>()
        val regions = mutableListOf<String>()
        val scores = mutableListOf<Double>()
        var chosenRes: JsonObject? = null
        var sectionCounter = 0

        for (group in _packageGroups(packages)) {
            val region = _region(group)
            regions.add(region)
            var template: JsonObject? =
                templates.firstOrNull { _templateMatches(region, _templateSections(it)) }
            if (template == null && resJson != null) template = resJson
            if (template != null && chosenRes == null) chosenRes = template
            val sections = _templateSections(template)

            // stid 与官方 {{stN}} 的对应关系：base_stid 是最小 stid，编号差 1 对齐一个 st{N}。
            val numericIds = group.map { _positiveIntOf(it.stid) }
            val baseStid = numericIds.filterNotNull().minOrNull()
            val completeGroup = sections.isNotEmpty() && group.size == sections.size
            val structureByOrder = sections.associate { it.order to it.structure }
            val reliableIds = completeGroup && baseStid != null && group.all { packageItem ->
                val number = _positiveIntOf(packageItem.stid)
                number != null && structureByOrder[number - baseStid + 1] == packageItem.structure
            }

            val used = mutableSetOf<Int>()
            val parsed = mutableListOf<ParsedSection>()
            for ((sourceOrder, packageItem) in group.withIndex()) {
                // paper.py:556-560
                val matched = _chooseTemplate(packageItem, sections, baseStid, used, completeGroup, reliableIds)
                var title = when {
                    matched != null && matched.title.isNotEmpty() -> matched.title
                    matched != null && region == "广东初中" -> ST_NAMES[matched.order] ?: ""
                    else -> ""
                }
                if (title.isEmpty()) title = _inferredName(region, packageItem)
                val questions = _parsePackage(packageItem, title, matched)
                if (questions.isNotEmpty()) {
                    parsed.add(
                        ParsedSection(
                            title = title,
                            index = matched?.index ?: sourceOrder,
                            sourceOrder = sourceOrder,
                            questions = questions,
                        ),
                    )
                }
            }

            // paper.py:564-569：同名大题合并，顺序优先官方模板下标，其次地区大题表。
            val names = parsed.map { it.title }.distinct().toMutableList()
            if (sections.isNotEmpty()) {
                val firstIndex = mutableMapOf<String, Int>()
                for (entry in parsed) {
                    val existing = firstIndex[entry.title]
                    if (existing == null || entry.index < existing) firstIndex[entry.title] = entry.index
                }
                names.sortBy { firstIndex[it] ?: Int.MAX_VALUE }
            } else {
                val preferred = REGION_ORDER[region].orEmpty()
                names.sortBy { name ->
                    preferred.indexOf(name).let { if (it >= 0) it else preferred.size }
                }
            }

            for (name in names) {
                // paper.py:571-576：同名的包按模板下标、来源顺序排，题号唯一时再按题号排。
                val entries = parsed.filter { it.title == name }
                    .sortedWith(compareBy({ it.index }, { it.sourceOrder }))
                    .flatMap { it.questions }
                val displays = entries.map { it.second }
                val ordered = if (displays.toSet().size == displays.size) {
                    entries.sortedBy { it.second }
                } else {
                    entries
                }
                for ((subOrder, entry) in ordered.withIndex()) {
                    allQuestions.add(
                        entry.first.copy(
                            order = allQuestions.size,
                            sectionOrder = sectionCounter,
                            subOrder = subOrder,
                        ),
                    )
                }
                sectionCounter += 1
            }

            // paper.py:583-587：总分优先官方 set_score，其次模板逐题分之和，最后退回逐题累加。
            var totalScore: Double? = _positiveNumber(template?.get("set_score"))
            if (totalScore == null && template != null) {
                val allPoints = sections.flatMap { it.points }.filterNotNull()
                if (allPoints.isNotEmpty()) totalScore = allPoints.sum()
            }
            scores.add(
                totalScore
                    ?: allQuestions.filter { it.sectionOrder >= sectionCounter - names.size }
                        .sumOf { it.point },
            )
        }

        val region = when {
            regions.isEmpty() -> ""
            regions.toSet().size == 1 -> regions.first()
            else -> "混合"
        }
        val paper = Paper(
            questions = allQuestions.toList(),
            totalScore = _round(scores.sum(), 2),
            resJson = chosenRes ?: templates.firstOrNull(),
            region = region,
        )
        // paper.py:591：Python 在这里就把题目交给了 generate_questions。
        return paper.copy(questions = generateQuestions(paper))
    }

    /**
     * 对应 `paper.py:595 generate_questions`：补齐提交字段，不动稳定 ID 与官方题号。
     *
     * 幂等：对已经是最终形态的题表再跑一次结果不变（`tests_paper.py:33` 断言过这一点）。
     */
    fun generateQuestions(paper: Paper): List<Question> {
        val result = mutableListOf<Question>()
        val counters = mutableMapOf<Int, Int>()
        for ((index, original) in paper.questions.withIndex()) {
            val question = original.copy(
                order = index,
                options = original.options.toList(),
                answers = original.answers.toList(),
            )
            var questionText = _clean(question.questionText)
            val answers = question.answers.mapNotNull { _clean(it, splitPipes = true).ifEmpty { null } }
            val options = question.options.mapNotNull { _clean(it).ifEmpty { null } }
            if (questionText.isEmpty() && answers.isNotEmpty()) {
                questionText = answers.joinToString(" ")
            }
            var category = question.category
            if (category.lowercase().contains("choose")) category = "choose"
            val cat = category.lowercase()
            val typeName = question.typeName.lowercase()
            val isOral = cat in ORAL_CATEGORIES || ORAL_KEYWORDS.any { typeName.contains(it) }
            val isChoose = cat in CHOICE_CATEGORIES ||
                CHOICE_KEYWORDS.any { typeName.contains(it) } ||
                options.isNotEmpty()
            val ttsText = if (cat == "choose") "" else pyStrip(answers.firstOrNull() ?: questionText)
            var choose = pyStrip(question.choose)
            // paper.py:617-621：答案里能对上的那个选项，取它的标签字母。
            if (choose.isEmpty() && options.isNotEmpty() && answers.isNotEmpty()) {
                for (option in options) {
                    if (option in answers || answers.any { option.contains(it) }) {
                        choose = option.take(1)
                        break
                    }
                }
            }
            if (choose.isEmpty() && answers.isNotEmpty()) {
                val first = pyStrip(answers.first())
                if (first.length == 1 && "ABCDEFG".contains(first.uppercase())) {
                    choose = first.uppercase()
                } else if (RE_CHOOSE_PREFIX.containsMatchIn(first)) {
                    choose = first.take(1).uppercase()
                }
            }
            val seen = (counters[question.sectionOrder] ?: 0) + 1
            counters[question.sectionOrder] = seen
            result.add(
                question.copy(
                    questionText = questionText,
                    answers = answers,
                    options = options,
                    category = category,
                    isOral = isOral,
                    isChoose = isChoose,
                    ttsText = ttsText,
                    choose = choose,
                    syncOrder = if (question.syncOrder <= 0) seen else question.syncOrder,
                    point = if (_positiveNumber(question.point) == null) 1.0 else question.point,
                ),
            )
        }
        return result
    }

    /** 对应 `paper.py:341 template_sections`：把官方 res.json 展开成大题清单（对账用）。 */
    fun templateSections(resJson: JsonObject?): List<TemplateSection> =
        _templateSections(resJson).map { it.toPublic() }

    /**
     * 对应 `engine.py:1675 _paper_root`：剥掉多余的包装目录，返回**含 content.json 的那一层
     * 目录本身**，不是父目录。
     *
     * 最多下钻 4 层；中途遇到「不是唯一一个非隐藏条目」或「唯一那个不是目录」就停下。
     */
    fun paperRoot(dir: File): File {
        var current = dir
        repeat(4) {
            if (hasPackageFiles(current)) return current
            val entries = current.listFiles()?.filter { !it.name.startsWith(".") } ?: return current
            if (entries.size != 1) return current
            val candidate = entries.first()
            if (!candidate.isDirectory) return current
            current = candidate
        }
        return current
    }

    /** 对应 `engine.py:1667 _has_package_files`：该目录本身就是一份资源包吗。 */
    fun hasPackageFiles(dir: File): Boolean =
        File(dir, "content.json").exists() || File(dir, "content2.json").exists()
}

// ---------------------------------------------------------------------------
// 包加载与地区判定
// ---------------------------------------------------------------------------

/**
 * 对应 `paper.py:199 _load_package`：读一个包的四份 JSON，互补出 content/info，
 * 再按 content → ctrl → info.json → category 的顺序定 structure_type 与 stid。
 */
internal fun _loadPackage(path: File): _Package? {
    var content = _dict(_readJson(File(path, "content.json")))
    val content2 = _dict(_readJson(File(path, "content2.json")))
    if (content.isEmpty() && content2.isEmpty()) return null
    content = _supplement(content, content2) as? JsonObject ?: JsonObject(emptyMap())
    val metadata = _infoMetadata(_readJson(File(path, "info.json")))
    val ctrl = _readJson(File(path, "ctrl.json"))
    var info = content.obj("info")
    // 有些 info.json 把真正的 info 对象塞在 code_json_obj 里，摊平后落在这些键下。
    for (key in listOf("content_choose", "content", "info")) {
        val candidate = metadata[key]
        if (candidate is JsonObject) info = _supplement(info, candidate) as? JsonObject ?: info
    }
    info = _supplement(
        info,
        JsonObject(metadata.filterKeys { it == "stid" || it == "value" }),
    ) as? JsonObject ?: info

    var structure = _text(content["structure_type"])
    if (structure.isEmpty()) structure = _ctrlStructure(ctrl)
    if (structure.isEmpty()) structure = _text(metadata["structure_type"])
    if (structure.isEmpty()) {
        val category = _text(firstTruthy(content["category"], info["category"], metadata["category"]))
        structure = CATEGORY_STRUCTURES[category] ?: ""
    }
    // sync-v2 的 entity_id 来自 content.json 的 info.stid，不是目录哈希、展示题号或模板 {{stN}}。
    var stid = _text(info["stid"])
    if (stid.isEmpty()) stid = _text(content["real_id"])
    if (stid.isEmpty()) stid = _text(content["entity_id"])
    if (stid.isEmpty()) stid = _text(metadata["real_id"])
    if (stid.isEmpty()) stid = _text(metadata["entity_id"])
    return _Package(path, content, info, metadata, ctrl, structure, stid)
}

/**
 * 对应 `paper.py:230 _package_groups`：按 stid 间隔切出「不同的整卷」。
 *
 * 只有切成多组、且每组包数都是 3/7/10/13（完整卷）时才真的分组，否则当成一卷。
 */
internal fun _packageGroups(packages: List<_Package>): List<List<_Package>> {
    if (packages.isEmpty()) return emptyList()
    val numericIds = packages.associateWith { _positiveIntOf(it.stid) }
    if (numericIds.values.any { it == null }) return listOf(packages)
    val sorted = packages.sortedWith(
        compareBy({ numericIds[it] }, { it.path.name }),
    )
    val groups = mutableListOf(mutableListOf(sorted.first()))
    for (packageItem in sorted.drop(1)) {
        val previous = groups.last().last()
        val gap = numericIds.getValue(packageItem)!! - numericIds.getValue(previous)!!
        if (gap > PACKAGE_ID_GAP) groups.add(mutableListOf())
        groups.last().add(packageItem)
    }
    if (groups.size > 1 && groups.all { it.size in COMPLETE_GROUP_SIZES }) return groups
    return listOf(sorted)
}

/** 对应 `paper.py:248 _region`：按题型分布判地区，判不出再看包数量。 */
internal fun _region(packages: List<_Package>): String {
    val types = packages.groupingBy { it.structure }.eachCount()
    fun countOf(name: String): Int = types[name] ?: 0
    if (countOf("collector.fill") > 0 || countOf("collector.dialogue") > 0) return "北京高中"
    if (countOf("collector.3q5a") > 0) return "广东高中"
    if (countOf("collector.role") > 0 && countOf("collector.picture") > 0 &&
        (packages.size == 7 || countOf("collector.choose") == 0)
    ) {
        return "广东初中"
    }
    if (countOf("collector.choose") > 0) return "北京初中"
    return mapOf(3 to "广东高中", 7 to "广东初中", 10 to "北京初中", 13 to "北京高中")[packages.size]
        ?: "通用"
}

/**
 * 对应 `paper.py:263 _inferred_name`：没有官方大题名时推断题型名。
 *
 * 广东初中的 `collector.role` 一包三态（听选信息 / 回答问题 / 询问信息），靠 `ask` 里的
 * `<br>` 与有没有 `askaudio` 区分（paper.py:274-283）。
 */
internal fun _inferredName(region: String, packageItem: _Package): String {
    val structure = packageItem.structure
    if (region == "广东初中" && structure == "collector.role") {
        val first = _dict(_list(packageItem.info["question"]).firstOrNull())
        val ask = _text(first["ask"])
        val audio = _text(first["askaudio"])
        if (RE_BR_TAG.containsMatchIn(ask) && audio.isNotEmpty()) return "听选信息"
        if (audio.isNotEmpty()) return "回答问题"
        if (RE_CJK.containsMatchIn(ask)) return "询问信息"
        return "听选信息"
    }
    val named = INFERRED_NAMES[region]?.get(structure)
    if (!named.isNullOrEmpty()) return named
    return GENERIC_NAMES[structure] ?: structure.ifEmpty { "未知题型" }
}

/** paper.py:265-273 的地区 → 题型名表。 */
private val INFERRED_NAMES: Map<String, Map<String, String>> = mapOf(
    "广东高中" to mapOf("collector.read" to "模仿朗读", "collector.3q5a" to "3问5答"),
    "广东初中" to mapOf("collector.read" to "模仿朗读", "collector.picture" to "信息转述"),
    "北京初中" to mapOf(
        "collector.choose" to "听后选择",
        "collector.role" to "听后回答",
        "collector.picture" to "听后转述",
        "collector.read" to "短文朗读",
    ),
    "北京高中" to mapOf(
        "collector.choose" to "听后选择",
        "collector.fill" to "听后记录",
        "collector.picture" to "听后转述",
        "collector.dialogue" to "回答问题",
        "collector.read" to "短文朗读",
    ),
)

// ---------------------------------------------------------------------------
// 官方模板 res.json
// ---------------------------------------------------------------------------

/**
 * 对应 `paper.py:298 _template_sections`：exam_type_list → 每个 exam 一条大题。
 *
 * 题号优先用 exam_info 里的 `value`（"1." → 1）；没有就按 exam_count / exam_order 生成。
 * 题分按 question_list 的 question_count 均分，余数补在最后一题（paper.py:326-329）。
 */
internal fun _templateSections(res: JsonObject?): List<_TemplateSection> {
    val result = mutableListOf<_TemplateSection>()
    if (res == null) return result
    for (rawType in res.arr("exam_type_list")) {
        val examType = _dict(rawType)
        var exams: List<JsonElement> = examType.arr("exam_list")
        if (exams.isEmpty() && truthy(examType["exam_id"])) exams = listOf(examType)
        for (rawExam in exams) {
            val exam = _dict(rawExam)
            val idMatch = RE_ST_CODE.find(_text(exam["exam_id"]))
            val order = idMatch?.groupValues?.get(1)?.toIntOrNull() ?: (result.size + 1)
            val codeId = idMatch?.value.orEmpty()
            val numbers = mutableListOf<Int>()
            for (raw in exam.arr("exam_info")) {
                val value = _text(_dict(raw)["value"]).trimEnd('.', '。')
                _positiveIntOf(value)?.let { numbers.add(it) }
            }
            if (numbers.isEmpty()) {
                val count = _positiveInt(exam["exam_count"])
                val examOrder = _positiveInt(exam["exam_order"])
                if (count != null && examOrder != null) {
                    numbers.addAll(((examOrder - 1) * count + 1)..(examOrder * count))
                }
            }
            val points = mutableListOf<Double?>()
            val syncOrders = mutableListOf<Int>()
            for (rawQuestion in exam.arr("question_list")) {
                val item = _dict(rawQuestion)
                val count = _positiveInt(item["question_count"]) ?: 1
                val score = _positiveNumber(item["question_score"])
                val start = _positiveInt(item["question_order"]) ?: (points.size + 1)
                if (score != null) {
                    val share = _round(score / count, 2)
                    val shares = MutableList<Double?>(count) { share }
                    if (count > 1) {
                        val head = shares.dropLast(1).filterNotNull().sum()
                        shares[count - 1] = _round(score - head, 2)
                    }
                    points.addAll(shares)
                } else {
                    repeat(count) { points.add(null) }
                }
                for (offset in 0 until count) syncOrders.add(start + offset)
            }
            result.add(
                _TemplateSection(
                    structure = _text(examType["exam_type_collect"]),
                    title = _text(examType["exam_type_name"]),
                    order = order,
                    index = result.size,
                    questionNumbers = numbers,
                    points = points,
                    syncOrders = syncOrders,
                    codeId = codeId,
                ),
            )
        }
    }
    val sorted = result.sortedBy { it.order }
    sorted.forEachIndexed { index, section -> section.index = index }
    return sorted
}

/**
 * 对应 `paper.py:346 _template_matches`：这份模板能不能用于这个地区的卷子。
 *
 * 判据是「模板里有没有这个地区的招牌题型」，不是 setName。
 */
internal fun _templateMatches(region: String, sections: List<_TemplateSection>): Boolean {
    if (sections.isEmpty()) return false
    val types = sections.groupingBy { it.structure }.eachCount()
    fun countOf(name: String): Int = types[name] ?: 0
    return when (region) {
        "北京高中" -> countOf("collector.fill") > 0 || countOf("collector.dialogue") > 0
        "北京初中" -> countOf("collector.choose") > 0
        "广东高中" -> countOf("collector.3q5a") > 0
        "广东初中" -> countOf("collector.role") > 0 && countOf("collector.picture") > 0 &&
            countOf("collector.fill") == 0 && countOf("collector.dialogue") == 0 &&
            (sections.size == 7 || countOf("collector.choose") == 0)

        else -> true
    }
}

/**
 * 对应 `paper.py:363 _choose_template`：给一个包挑它对应的官方大题。
 *
 * 先按 `stid - base_stid + 1 == section.order` 精确对齐（只在整卷齐全且序号可靠时），
 * 对不上就退回「同题型的第一个还没被占用的」。
 */
internal fun _chooseTemplate(
    packageItem: _Package,
    sections: List<_TemplateSection>,
    baseStid: Int?,
    used: MutableSet<Int>,
    completeGroup: Boolean,
    reliableIds: Boolean,
): _TemplateSection? {
    val matches = sections.filter { it.structure == packageItem.structure && it.index !in used }
    val number = _positiveIntOf(packageItem.stid)
    val wanted: Int? = if (reliableIds && number != null && baseStid != null) {
        number - baseStid + 1
    } else {
        null
    }
    var match = matches.firstOrNull { wanted != null && it.order == wanted }
    if (match == null && matches.isNotEmpty() &&
        (completeGroup || sections.count { it.structure == packageItem.structure } == 1)
    ) {
        match = matches.first()
    }
    if (match != null) used.add(match.index)
    return match
}

// ---------------------------------------------------------------------------
// 包 → 题
// ---------------------------------------------------------------------------

/**
 * 对应 `paper.py:446 _parse_package`：把一个包按 structure_type 拆成题。
 *
 * 返回「题目 + 展示题号」，展示题号只在合并同名大题时用于排序（paper.py:574-576）。
 */
internal fun _parsePackage(
    packageItem: _Package,
    title: String,
    template: _TemplateSection?,
): List<Pair<Question, Int>> {
    val info = packageItem.info
    val structure = packageItem.structure
    val category = CATEGORIES[structure] ?: structure
    val defaults = _score(info, packageItem.content, packageItem.metadata) ?: 1.0

    // Tech.md §3.3：答案位置随 structure_type 变。
    val rawQuestions: List<JsonObject> = when {
        structure in QUESTION_LIST_STRUCTURES -> info.arr("question").map { _dict(it) }
        structure == "collector.choose" -> info.arr("xtlist").map { _dict(it) }
        structure == "collector.fill" -> info.arr("std").map { _dict(it) }
        structure in WHOLE_INFO_STRUCTURES -> listOf(info)
        else -> {
            val direct = info.arr("question").ifEmpty { info.arr("xtlist") }.map { _dict(it) }
            when {
                direct.isNotEmpty() -> direct
                truthy(info["value"]) || truthy(info["std"]) -> listOf(info)
                else -> direct
            }
        }
    }

    val result = mutableListOf<Pair<Question, Int>>()
    for ((index, item) in rawQuestions.withIndex()) {
        var questionText = ""
        var options: List<String> = emptyList()
        var answers: List<String> = emptyList()
        var choose = ""
        var chooseId = ""
        when {
            structure == "collector.choose" || (structure == "word.choice" && item.isNotEmpty()) -> {
                questionText = _clean(firstTruthy(item["xt_nr"], item["question"], item["ask"]))
                val parsedOptions = _parseOptions(item)
                options = parsedOptions.first
                val optionIds = parsedOptions.second
                choose = _text(firstTruthy(item["correct_option"], item["answer"])).uppercase()
                answers = _answers(firstTruthy(item["answers"], item["answer"]))
                chooseId = _text(item["choose_id"]).ifEmpty { optionIds[choose].orEmpty() }
            }

            structure == "collector.fill" -> {
                questionText = _clean(firstTruthy(item["question"], item["ask"]))
                    .ifEmpty { "第${_displayNumber(item, index + 1)}题" }
                answers = _answers(firstTruthy(item["answers"], item["value"], item["answer"]))
            }

            structure == "collector.read" -> {
                questionText = _clean(firstTruthy(info["value"], packageItem.metadata["value"]))
                answers = _answers(firstTruthy(info["std"], info["answers"]))
            }

            structure in WHOLE_INFO_STRUCTURES -> {
                questionText = _clean(firstTruthy(info["topic"], info["question"], info["value"]))
                answers = _answers(firstTruthy(info["std"], info["answers"]))
            }

            else -> {
                questionText = _clean(firstTruthy(item["ask"], item["question"], item["value"]))
                answers = _answers(firstTruthy(item["std"], item["answers"], item["answer"]))
            }
        }
        if (questionText.isEmpty()) {
            // 选择题的题干在官方资源里只有 `ets_thN` 占位符，清洗后是空的。
            // 这时要展示选项让用户能核对，绝不能拿答案字母去冒充题干（Tech.md §4.3）。
            questionText = when {
                options.isNotEmpty() -> options.joinToString(" ")
                answers.isNotEmpty() -> answers.joinToString(" ")
                else -> ""
            }
        }
        if (questionText.isEmpty() && answers.isEmpty() && options.isEmpty()) continue

        var display = _displayNumber(item, index + 1)
        var point: Double = _score(item) ?: _ctrlScore(packageItem.ctrl, index) ?: defaults
        var syncOrder = index + 1
        if (template != null) {
            if (index < template.questionNumbers.size) {
                display = template.questionNumbers[index]
            }
            if (index < template.points.size) {
                val templatePoint = template.points[index]
                if (templatePoint != null && templatePoint != 0.0) point = templatePoint
            }
            if (index < template.syncOrders.size) {
                syncOrder = template.syncOrders[index]
            }
        }
        result.add(
            Question(
                order = 0,
                sectionOrder = 0,
                sectionCaption = title,
                typeName = title,
                questionText = questionText,
                category = category,
                point = point,
                options = options,
                entityId = packageItem.stid,
                answers = answers,
                choose = choose,
                chooseId = chooseId,
                syncOrder = syncOrder,
            ) to display,
        )
    }
    return result
}
