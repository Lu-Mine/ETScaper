package cn.xlumi.etscaper.core.paper

import cn.xlumi.etscaper.core.protocol.arrOrEmpty
import cn.xlumi.etscaper.core.protocol.objOrEmpty
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * paper.py 的 JSON 取值与文本清洗底座（第 93-185 行 + 第 376-443 行）。
 *
 * Python 那边全部是动态 dict/list，这里统一落在 kotlinx 的 [JsonElement] 树上：
 * 强类型在结构不确定的云端资源包上会直接炸，所以每个取值点都保留 Python 的
 * 「类型不对就当空」语义。取值辅助来自 core:protocol 的 JsonLoose.kt（见 Tech.md §2.6）。
 */

// ---------------------------------------------------------------------------
// 清洗用的正则与常量
// ---------------------------------------------------------------------------

/** Python `re.sub(r"</p>\s*<p\b[^>]*>", "\n", ..., flags=re.I)`，paper.py:109。 */
internal val RE_PARAGRAPH_BREAK = Regex("</p>\\s*<p\\b[^>]*>", RegexOption.IGNORE_CASE)

/** Python `re.sub(r"<br\s*\/?>|<\/br>|<\/p>|<p\b[^>]*>", "\n", ...)`，paper.py:110。 */
internal val RE_LINE_BREAK_TAG = Regex("<br\\s*/?>|</br>|</p>|<p\\b[^>]*>", RegexOption.IGNORE_CASE)

/** Python `re.sub(r"<[^>]+>", "", ...)`，paper.py:111。 */
internal val RE_ANY_TAG = Regex("<[^>]+>")

/**
 * Python `re.sub(r"\bets_th\d+\b\s*[:：.、]?[ \t]*", "", flags=re.I)`，paper.py:112。
 *
 * 不用正则：Python 的 `\b` 在 str 模式按 Unicode 判定词边界，而 Android 的
 * java.util.regex 不支持 `(?U)`（UNICODE_CHARACTER_CLASS，真机上会抛
 * PatternSyntaxException），裸写 `\b` 又会让「题目ets_th3」这种紧贴中文的写法被误剥。
 * 这里手写扫描，把 Python 的语义原样复刻：前后必须是非词字符（字母/数字/下划线都算词字符）。
 */
internal fun stripEtsThPrefix(text: String): String {
    if (text.indexOf("ets_th", ignoreCase = true) < 0) return text
    val out = StringBuilder(text.length)
    var index = 0
    while (index < text.length) {
        val start = indexOfIgnoreCase(text, ETS_TH, index)
        if (start < 0) {
            out.append(text, index, text.length)
            break
        }
        val beforeIsWord = start > 0 && isWordChar(text[start - 1])
        var cursor = start + ETS_TH.length
        val digitsStart = cursor
        while (cursor < text.length && text[cursor].isDigit()) cursor++
        val hasDigits = cursor > digitsStart
        val afterIsWord = cursor < text.length && isWordChar(text[cursor])
        if (!beforeIsWord && hasDigits && !afterIsWord) {
            out.append(text, index, start)
            var end = cursor
            while (end < text.length && text[end].isWhitespace()) end++
            if (end < text.length && text[end] in ETS_TH_SEPARATORS) end++
            while (end < text.length && (text[end] == ' ' || text[end] == '\t')) end++
            index = end
        } else {
            out.append(text, index, cursor)
            index = cursor
        }
    }
    return out.toString()
}

/** Python `re.search(r"\bets_th(\d+)", ..., re.I)`，paper.py:422。 */
internal fun findEtsThNumber(text: String): Int? {
    var index = 0
    while (index < text.length) {
        val start = indexOfIgnoreCase(text, ETS_TH, index)
        if (start < 0) return null
        val beforeIsWord = start > 0 && isWordChar(text[start - 1])
        var cursor = start + ETS_TH.length
        val digitsStart = cursor
        while (cursor < text.length && text[cursor].isDigit()) cursor++
        if (!beforeIsWord && cursor > digitsStart) {
            return text.substring(digitsStart, cursor).toIntOrNull()
        }
        index = cursor.coerceAtLeast(start + 1)
    }
    return null
}

private const val ETS_TH = "ets_th"
private const val ETS_TH_SEPARATORS = ":：.、"

/** Python `\w` 在 Unicode 模式下的判定：字母、数字、下划线。 */
internal fun isWordChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_'

internal fun indexOfIgnoreCase(haystack: String, needle: String, from: Int): Int {
    if (needle.isEmpty()) return from
    val limit = haystack.length - needle.length
    var index = from
    while (index <= limit) {
        if (haystack.regionMatches(index, needle, 0, needle.length, ignoreCase = true)) return index
        index++
    }
    return -1
}

/** Python `re.search(r"<br\s*\/?>", ask, re.I)`，paper.py:277。 */
internal val RE_BR_TAG = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)

/** Python `re.search(r"[\u4e00-\u9fff]", ask)`，paper.py:281。 */
internal val RE_CJK = Regex("[\\u4e00-\\u9fff]")

/** Python `re.search(r"st(\d+)", exam_id, re.I)`，paper.py:307。 */
internal val RE_ST_CODE = Regex("st(\\d+)", RegexOption.IGNORE_CASE)

/** Python `re.match(r"^[A-F][.、]", first, re.I)`，paper.py:626。 */
internal val RE_CHOOSE_PREFIX = Regex("^[A-F][.、]", RegexOption.IGNORE_CASE)

/** Python `str.splitlines()` 的分行字符集合，paper.py:113。 */
internal val RE_LINE_SEPARATOR = Regex("[\\r\\n\\u000B\\u000C\\u001C\\u001D\\u001E\\u2028\\u2029]")

/** Python `re.sub(r"&(...);", ...)` 用到的实体形态；不含分号的旧式实体不处理。 */
private val RE_HTML_ENTITY = Regex("&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[a-zA-Z][a-zA-Z0-9]{0,31});")

/**
 * `html.unescape` 的具名实体表：Python 收录了 HTML5 全表（约 2231 项），这里内置
 * 资源包里实际会出现的常用集合；未知实体原样保留（Python 同样原样保留）。
 */
private val HTML_NAMED_ENTITIES: Map<String, String> = mapOf(
    "amp" to "&", "AMP" to "&", "lt" to "<", "LT" to "<", "gt" to ">", "GT" to ">",
    "quot" to "\"", "QUOT" to "\"", "apos" to "'", "nbsp" to "\u00a0",
    "ensp" to "\u2002", "emsp" to "\u2003", "thinsp" to "\u2009", "zwnj" to "\u200c",
    "zwj" to "\u200d", "lrm" to "\u200e", "rlm" to "\u200f",
    "ndash" to "\u2013", "mdash" to "\u2014", "horbar" to "\u2015",
    "lsquo" to "\u2018", "rsquo" to "\u2019", "sbquo" to "\u201a",
    "ldquo" to "\u201c", "rdquo" to "\u201d", "bdquo" to "\u201e",
    "dagger" to "\u2020", "Dagger" to "\u2021", "bull" to "\u2022", "hellip" to "\u2026",
    "permil" to "\u2030", "prime" to "\u2032", "Prime" to "\u2033",
    "lsaquo" to "\u2039", "rsaquo" to "\u203a", "oline" to "\u203e", "frasl" to "\u2044",
    "euro" to "\u20ac", "copy" to "\u00a9", "reg" to "\u00ae", "trade" to "\u2122",
    "deg" to "\u00b0", "plusmn" to "\u00b1", "times" to "\u00d7", "divide" to "\u00f7",
    "micro" to "\u00b5", "para" to "\u00b6", "sect" to "\u00a7", "middot" to "\u00b7",
    "laquo" to "\u00ab", "raquo" to "\u00bb", "frac12" to "\u00bd", "frac14" to "\u00bc",
    "frac34" to "\u00be", "sup1" to "\u00b9", "sup2" to "\u00b2", "sup3" to "\u00b3",
    "pound" to "\u00a3", "yen" to "\u00a5", "cent" to "\u00a2", "curren" to "\u00a4",
    "iexcl" to "\u00a1", "iquest" to "\u00bf", "szlig" to "\u00df",
    "agrave" to "\u00e0", "aacute" to "\u00e1", "acirc" to "\u00e2", "atilde" to "\u00e3",
    "auml" to "\u00e4", "aring" to "\u00e5", "aelig" to "\u00e6", "ccedil" to "\u00e7",
    "egrave" to "\u00e8", "eacute" to "\u00e9", "ecirc" to "\u00ea", "euml" to "\u00eb",
    "igrave" to "\u00ec", "iacute" to "\u00ed", "icirc" to "\u00ee", "iuml" to "\u00ef",
    "ntilde" to "\u00f1", "ograve" to "\u00f2", "oacute" to "\u00f3", "ocirc" to "\u00f4",
    "otilde" to "\u00f5", "ouml" to "\u00f6", "oslash" to "\u00f8", "ugrave" to "\u00f9",
    "uacute" to "\u00fa", "ucirc" to "\u00fb", "uuml" to "\u00fc", "yacute" to "\u00fd",
    "yuml" to "\u00ff", "Agrave" to "\u00c0", "Aacute" to "\u00c1", "Auml" to "\u00c4",
    "Ccedil" to "\u00c7", "Eacute" to "\u00c9", "Euml" to "\u00cb", "Iacute" to "\u00cd",
    "Ntilde" to "\u00d1", "Oacute" to "\u00d3", "Ouml" to "\u00d6", "Oslash" to "\u00d8",
    "Uacute" to "\u00da", "Uuml" to "\u00dc", "alpha" to "\u03b1", "beta" to "\u03b2",
    "gamma" to "\u03b3", "delta" to "\u03b4", "pi" to "\u03c0", "sigma" to "\u03c3",
    "omega" to "\u03c9", "infin" to "\u221e", "ne" to "\u2260", "le" to "\u2264",
    "ge" to "\u2265", "radic" to "\u221a", "rarr" to "\u2192", "larr" to "\u2190",
    "uarr" to "\u2191", "darr" to "\u2193", "harr" to "\u2194",
)

/** Python 里判空的字符；`str.strip()` 与 `\u00a0` 之类的不间断空格也要剥。 */
private fun isPythonSpace(char: Char): Boolean = char.isWhitespace() || Character.isSpaceChar(char)

/**
 * Python `str.strip()` 的等价实现。
 *
 * Kotlin 的 `trim()` 走 `Char.isWhitespace()`，不含 U+00A0/U+2007/U+202F 这类
 * 不间断空格，而 Python 的 `str.strip()` 会剥掉它们；资源包里 `&nbsp;` 洗出来正是
 * U+00A0，所以这里补上 `Character.isSpaceChar` 的并集。
 */
internal fun pyStrip(value: String): String {
    var start = 0
    var end = value.length
    while (start < end && isPythonSpace(value[start])) start++
    while (end > start && isPythonSpace(value[end - 1])) end--
    return if (start == 0 && end == value.length) value else value.substring(start, end)
}

/**
 * `html.unescape` 的等价实现（paper.py:106）。
 *
 * 单趟扫描：`&amp;lt;` 只会变成 `&lt;`，不会继续解码成 `<`，与 Python 一致。
 */
private fun htmlUnescape(text: String): String {
    if (text.indexOf('&') < 0) return text
    return RE_HTML_ENTITY.replace(text) { match ->
        val body = match.groupValues[1]
        when {
            body.startsWith("#x") || body.startsWith("#X") ->
                body.substring(2).toIntOrNull(16)?.let(::codePointToString) ?: match.value

            body.startsWith("#") ->
                body.substring(1).toIntOrNull()?.let(::codePointToString) ?: match.value

            else -> HTML_NAMED_ENTITIES[body] ?: match.value
        }
    }
}

/** 码点转字符串；非法码点按 Python 的行为落到 U+FFFD。 */
private fun codePointToString(value: Int): String =
    if (value in 1..0x10FFFF && !(value in 0xD800..0xDFFF)) String(Character.toChars(value)) else "\uFFFD"

// ---------------------------------------------------------------------------
// Python 的四则「宽松取值」
// ---------------------------------------------------------------------------

/** 对应 paper.py:93 `_dict`：不是对象就当空对象。 */
internal fun _dict(value: JsonElement?): JsonObject = value.objOrEmpty()

/** 对应 paper.py:97 `_list`：不是数组就当空数组。 */
internal fun _list(value: JsonElement?): JsonArray = value.arrOrEmpty()

/**
 * 对应 paper.py:101 `_text`：None / dict / list 一律空串，其余 `str(value).strip()`。
 *
 * 布尔值有已知偏差：Python `str(True)` 是 "True"，JSON 里存的是 "true"，这里保留
 * JSON 原文（资源包没有把布尔塞进文本字段的用法）。
 */
internal fun _text(value: JsonElement?): String = when (value) {
    null, is JsonNull -> ""
    is JsonObject, is JsonArray -> ""
    is JsonPrimitive -> pyStrip(value.content)
}

/**
 * 对应 paper.py:105 `_clean`。
 *
 * @param splitPipes True 时把 `|` 先换成换行（答案、选项的拆分语义）。
 */
internal fun _clean(value: JsonElement?, splitPipes: Boolean = false): String =
    cleanText(_text(value), splitPipes)

/** `_clean` 的字符串重载：generate_questions 里清洗的已经是 str。 */
internal fun _clean(value: String, splitPipes: Boolean = false): String =
    cleanText(pyStrip(value), splitPipes)

private fun cleanText(raw: String, splitPipes: Boolean): String {
    var text = htmlUnescape(raw).replace("\u200b", "")
    if (splitPipes) text = text.replace("|", "\n")
    text = RE_PARAGRAPH_BREAK.replace(text, "\n")
    text = RE_LINE_BREAK_TAG.replace(text, "\n")
    text = RE_ANY_TAG.replace(text, "")
    text = stripEtsThPrefix(text)
    val lines = text.split(RE_LINE_SEPARATOR).map(::pyStrip).filter { it.isNotEmpty() }
    return lines.joinToString("\n")
}

private fun finitePositive(number: Double?): Double? =
    number?.takeIf { it.isFinite() && it > 0.0 }

/** 对应 paper.py:116 `_positive_number`（树节点入口）：只认有限正数。 */
internal fun _positiveNumber(value: JsonElement?): Double? = when (value) {
    null, is JsonNull -> null
    is JsonObject, is JsonArray -> null
    is JsonPrimitive ->
        if (value.isString) finitePositive(pyStrip(value.content).toDoubleOrNull())
        else finitePositive(value.content.toDoubleOrNull())
}

/** `_positive_number` 的纯数值重载：generate_questions 校验 `question.point` 用。 */
internal fun _positiveNumber(value: Double?): Double? = finitePositive(value)

/** `_positive_number` 的文本重载：`_positive_int(_text(...).rstrip(".。"))` 这类调用用。 */
internal fun _positiveNumberOf(text: String?): Double? =
    finitePositive(text?.let { pyStrip(it).toDoubleOrNull() })

/** 对应 paper.py:124 `_positive_int`：只接受整数（`int(number) == number`，paper.py:126）。 */
internal fun _positiveInt(value: JsonElement?): Int? = asPositiveInt(_positiveNumber(value))

/** `_positive_int` 的文本重载。 */
internal fun _positiveIntOf(text: String?): Int? = asPositiveInt(_positiveNumberOf(text))

private fun asPositiveInt(number: Double?): Int? {
    if (number == null) return null
    val truncated = number.toLong()
    if (truncated.toDouble() != number) return null
    if (truncated < Int.MIN_VALUE || truncated > Int.MAX_VALUE) return null
    return truncated.toInt()
}

/**
 * 对应 paper.py:129 `_read_json`：utf-8-sig 读取；任何读取/解码/解析失败都返回 null。
 *
 * Python 只吞 OSError / UnicodeError / JSONDecodeError，这里放宽到 Exception：解析层
 * 的语义本来就是「这个文件不可用就当没有」。
 */
internal fun _readJson(path: File): JsonElement? {
    if (!path.isFile) return null
    return try {
        Json.parseToJsonElement(path.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
    } catch (error: Exception) {
        null
    }
}

/**
 * 对应 paper.py:137 `_supplement`：用 content2 补 content 缺失的值，绝不覆盖已有答案。
 *
 * Python 认为「缺失」= `None` 或 `""`；对象/数组按元素位置递归；空数组视为缺失。
 */
internal fun _supplement(primary: JsonElement?, secondary: JsonElement?): JsonElement? {
    if (primary is JsonObject && secondary is JsonObject) {
        val merged = LinkedHashMap<String, JsonElement>(primary)
        for ((key, value) in secondary) {
            merged[key] = _supplement(merged[key], value) ?: JsonNull
        }
        return JsonObject(merged)
    }
    if (primary is JsonArray && secondary is JsonArray) {
        if (primary.isEmpty()) return secondary
        return JsonArray(
            primary.mapIndexed { index, value ->
                _supplement(value, secondary.getOrNull(index)) ?: JsonNull
            },
        )
    }
    return if (isMissing(primary)) secondary else primary
}

private fun isMissing(value: JsonElement?): Boolean = when (value) {
    null, is JsonNull -> true
    is JsonPrimitive -> value.isString && value.content.isEmpty()
    else -> false
}

/**
 * 对应 paper.py:150 `_info_metadata`：把 info.json 摊成「code_id -> 值」的字典。
 *
 * info.json 有两种形态：直接一个对象（真身藏在 `info` 里），或者 `[{code_id, code_value,
 * code_json_obj}]` 列表。列表形态里 `code_json_obj`/`code_json_array` 是 JSON 源码字符串，
 * 解析失败就退回 `code_value`。
 */
internal fun _infoMetadata(raw: JsonElement?): JsonObject {
    if (raw is JsonObject) {
        val info = _dict(raw["info"])
        return if (info.isNotEmpty()) info else raw
    }
    val result = LinkedHashMap<String, JsonElement>()
    for (entry in _list(raw)) {
        val item = _dict(entry)
        val code = _text(item["code_id"])
        if (code.isEmpty()) continue
        var value: JsonElement? = item["code_value"]
        for (key in listOf("code_json_obj", "code_json_array")) {
            val candidate = item[key]
            if (!truthy(candidate)) continue
            value = parseJsonOrNull(_text(candidate)) ?: value
            break
        }
        result[code] = value ?: JsonNull
    }
    return JsonObject(result)
}

private fun parseJsonOrNull(text: String): JsonElement? {
    if (text.isEmpty()) return null
    return try {
        Json.parseToJsonElement(text)
    } catch (error: Exception) {
        null
    }
}

/**
 * 对应 paper.py:171 `_ctrl_structure`：ctrl.json 里 structure_type 可能在
 * `info` / `metadata` / `ctrl` 任意一层，对象和数组都要下钻。
 */
internal fun _ctrlStructure(value: JsonElement?): String {
    when (value) {
        is JsonObject -> {
            val direct = _text(value["structure_type"])
            if (direct.isNotEmpty()) return direct
            for (key in listOf("info", "metadata", "ctrl")) {
                val found = _ctrlStructure(value[key])
                if (found.isNotEmpty()) return found
            }
        }

        is JsonArray -> {
            for (item in value) {
                val found = _ctrlStructure(item)
                if (found.isNotEmpty()) return found
            }
        }

        else -> Unit
    }
    return ""
}

/**
 * Python 的真值语义（`if item.get(key):` / `x or y` 用）。
 *
 * 空串、空对象、空数组、数字 0、JSON 布尔 false 为假；其余为真。
 */
internal fun truthy(value: JsonElement?): Boolean = when (value) {
    null, is JsonNull -> false
    is JsonObject -> value.isNotEmpty()
    is JsonArray -> value.isNotEmpty()
    is JsonPrimitive -> when {
        value.isString -> value.content.isNotEmpty()
        value.content == "false" || value.content == "null" -> false
        else -> (value.content.toDoubleOrNull() ?: 1.0) != 0.0
    }
}

/**
 * Python `a or b or c` 的取值结果：第一个为真的值。
 *
 * Python 在所有值都假时会返回**最后一个假值**（如 `""` / `[]`）；这里的调用点后面都经过
 * `_text` / `_clean` / `_answers`，两种结果等价，故统一返回 null。
 */
internal fun firstTruthy(vararg values: JsonElement?): JsonElement? =
    values.firstOrNull { truthy(it) }

/**
 * 对应 paper.py:376 `_answers`：答案可能是数组、单值、或 `{value|answer|text}` 对象。
 *
 * `split_pipes=true`：官方把多个填空答案用 `|` 串在一个字符串里。
 */
internal fun _answers(raw: JsonElement?): List<String> {
    val items: List<JsonElement?> = when (raw) {
        null, is JsonNull -> emptyList()
        is JsonArray -> raw.toList()
        else -> listOf(raw)
    }
    val result = mutableListOf<String>()
    for (item in items) {
        val value: JsonElement? =
            if (item is JsonObject) firstTruthy(item["value"], item["answer"], item["text"])
            else item
        val answer = _clean(value, splitPipes = true)
        if (answer.isNotEmpty()) result.add(answer)
    }
    return result
}

/** paper.py:389 `_score` 的取值顺序。 */
private val SCORE_KEYS = listOf("point", "score", "question_score", "full_score", "full_mark", "points")

/** 对应 paper.py:389 `_score`：按固定顺序取第一个正的分数。 */
internal fun _score(vararg objects: JsonObject?): Double? {
    for (obj in objects) {
        if (obj == null) continue
        for (key in SCORE_KEYS) {
            val number = _positiveNumber(obj[key])
            if (number != null) return number
        }
    }
    return null
}

/**
 * 对应 paper.py:400 `_ctrl_score`：ctrl.json 可能是 `{questions:[...]}` 也可能是题目数组。
 *
 * 对象形态先按题目下标取，再退回整体；数组形态先挑出带分数的项——只有一项就用它，
 * 否则按小标取。
 */
internal fun _ctrlScore(ctrl: JsonElement?, index: Int): Double? {
    if (ctrl is JsonObject) {
        for (key in listOf("questions", "question", "question_list")) {
            val questions = _list(ctrl[key])
            if (index < questions.size) {
                val score = _score(_dict(questions[index]))
                if (score != null) return score
            }
        }
        return _score(ctrl)
    }
    if (ctrl is JsonArray) {
        val candidates = ctrl.filter { _score(_dict(it)) != null }
        if (candidates.size == 1) return _score(_dict(candidates[0]))
        if (index < candidates.size) return _score(_dict(candidates[index]))
    }
    return null
}

/** paper.py:416 `_display_number` 的显式题号字段。 */
private val DISPLAY_NUMBER_KEYS = listOf("no", "xth", "xh", "xt_xh", "question_order", "order")

/**
 * 对应 paper.py:416 `_display_number`：先看显式题号字段，再从 `ets_thN` 占位符里抠。
 */
internal fun _displayNumber(item: JsonObject, default: Int): Int {
    for (key in DISPLAY_NUMBER_KEYS) {
        val number = _positiveInt(item[key])
        if (number != null) return number
    }
    for (key in listOf("ask", "xt_nr", "question")) {
        val number = findEtsThNumber(_text(item[key])) ?: continue
        return number
    }
    return default
}

/**
 * 对应 paper.py:428 `_parse_options`。
 *
 * @return 展示用选项列表（`"A. 文本"` / 只有标签）与「标签 -> 官方选项 ID」的映射。
 *
 * `xx_xh` 是内部序号，官方没把它当选项 ID 用，所以这里只认
 * `choose_id` / `id` / `option_id`（paper.py:435 的注释）。
 */
internal fun _parseOptions(item: JsonObject): Pair<List<String>, Map<String, String>> {
    val options = mutableListOf<String>()
    val ids = LinkedHashMap<String, String>()
    val raw = firstTruthy(item["xxlist"], item["options"])
    for ((index, entry) in _list(raw).withIndex()) {
        if (entry is JsonObject) {
            var label = _text(firstTruthy(entry["xx_mc"], entry["label"], entry["key"]))
            if (label.isEmpty()) label = ('A' + index).toString()
            val value = _clean(firstTruthy(entry["xx_nr"], entry["text"], entry["value"]))
            val optionId = _text(firstTruthy(entry["choose_id"], entry["id"], entry["option_id"]))
            if (optionId.isNotEmpty()) ids[label.uppercase()] = optionId
            options.add(if (value.isNotEmpty()) "$label. $value" else label)
        } else {
            val text = _clean(entry)
            if (text.isNotEmpty()) options.add(text)
        }
    }
    return options to ids
}

/**
 * Python `round(value, 2)` 的等价实现：按 IEEE-754 精确值做半偶数舍入。
 *
 * 用 BigDecimal(double) 而不是 String.format：`round(1.005, 2)` 在 Python 是 1.0，
 * 而 HALF_UP 的格式化会给出 1.01。
 */
internal fun _round(value: Double, scale: Int): Double =
    if (!value.isFinite()) value else BigDecimal(value).setScale(scale, RoundingMode.HALF_EVEN).toDouble()
