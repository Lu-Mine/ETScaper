package cn.xlumi.etscaper.core.scoring

import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** 五维评分画像。scoring.py:547-555（`profile_for_ise`） */
data class ScoreProfile(
    val total: Double,
    val accuracy: Double,
    val fluency: Double,
    val integrity: Double,
    val standard: Double,
)

/**
 * 评分 XML 与 score_detail JSON 的生成。
 *
 * 逐函数移植 scoring.py:529-544（build_score_detail）、547-555（profile_for_ise）、
 * 558-567（_xml_escape）、570-589（_phonemes）、592-640（generate_score_xml）。
 *
 * 随机数用同一个 JavaRandom(seed)，uniform() 的调用次序必须与 Python 完全一致，
 * 否则逐句/逐词/逐音素的分值会整体漂移。
 */
object ScoreXml {

    /** scoring.py:605：官方只认这四类节点名。 */
    private val CATEGORY_WHITELIST = setOf("read_sentence", "read_chapter", "talk_recite", "talk_free")

    /** scoring.py:574-578 */
    private val PHONEME_PAIRS = listOf(
        "th" to "θ", "sh" to "ʃ", "ch" to "tʃ", "wh" to "w", "ph" to "f", "ck" to "k",
        "ng" to "ŋ", "oo" to "uː", "ee" to "iː", "ea" to "iː", "ou" to "aʊ",
        "ow" to "aʊ", "ai" to "eɪ", "ay" to "eɪ", "oi" to "ɔɪ", "oy" to "ɔɪ",
    ).toMap()

    /** scoring.py:529-544：`build_score_detail`，逐题上报的 score_detail。 */
    fun buildScoreDetail(ise: Double, category: String, choose: String, chooseId: String): String {
        val total = min(5.0, max(0.0, ise))
        val builder = StringBuilder(256)
        builder.append('{')
        builder.append("\"total_score\":").append(jsonQuote(ScoreAllocator.format2(total)))
        builder.append(",\"fluency_score\":").append(jsonQuote(ScoreAllocator.format2(min(5.0, total * 0.98))))
        builder.append(",\"accuracy_score\":").append(jsonQuote(ScoreAllocator.format2(min(5.0, total * 0.99))))
        builder.append(",\"integrity_score\":").append(jsonQuote(ScoreAllocator.format2(min(5.0, total * 0.99))))
        builder.append(",\"standard_score\":").append(jsonQuote(ScoreAllocator.format2(min(5.0, total * 0.97))))
        builder.append(",\"category\":").append(jsonQuote(category))
        builder.append(",\"rate_scale\":1")
        if (choose.isNotEmpty()) builder.append(",\"choose\":").append(jsonQuote(choose))
        if (chooseId.isNotEmpty()) builder.append(",\"choose_id\":").append(jsonQuote(chooseId))
        builder.append('}')
        return builder.toString()
    }

    /** scoring.py:547-555：`profile_for_ise`，ISE 反推五维分。 */
    fun profileForIse(ise: Double): ScoreProfile {
        val total = min(5.0, max(0.0, ise))
        return ScoreProfile(
            total = total,
            accuracy = min(5.0, total * 0.99),
            fluency = min(5.0, total * 0.98),
            integrity = min(5.0, total * 0.99),
            standard = min(5.0, total * 0.97),
        )
    }

    /**
     * scoring.py:592-640：`generate_score_xml`。
     *
     * 结构：`<xml_result><{category}><rec_paper ...><sentence ...><word ...><syll .../>`。
     * 五维分是确定值，standard_score 与逐句/逐词/逐音素分是 seed 决定的抖动。
     */
    fun generateScoreXml(text: String, profile: ScoreProfile, category: String, seed: Long): String {
        val total = clampScore(profile.total)
        val accuracy = clampScore(profile.accuracy)
        val fluency = clampScore(profile.fluency)
        val integrity = clampScore(profile.integrity)
        val standardInput = clampScore(profile.standard)
        val categoryName = if (category in CATEGORY_WHITELIST) category else "read_chapter"

        val rng = JavaRandom(seed)
        fun uniform(minimum: Double, maximum: Double): Double =
            minimum + (maximum - minimum) * rng.nextDouble()

        val parts = StringBuilder(1024)
        parts.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        parts.append("<xml_result>")
        parts.append('<').append(categoryName).append('>')

        val standard = bounded(total + uniform(-0.1, 0.1))
        parts.append("<rec_paper")
        parts.append(" total_score=\"").append(ScoreAllocator.format2(total)).append('"')
        parts.append(" accuracy_score=\"").append(ScoreAllocator.format2(accuracy)).append('"')
        parts.append(" fluency_score=\"").append(ScoreAllocator.format2(fluency)).append('"')
        parts.append(" integrity_score=\"").append(ScoreAllocator.format2(integrity)).append('"')
        parts.append(" standard_score=\"").append(ScoreAllocator.format2(standard)).append('"')
        parts.append(" stress_score=\"").append(ScoreAllocator.format2(standardInput)).append('"')
        parts.append(" is_rejected=\"false\"")
        parts.append(" except_info=\"\"")
        parts.append(" content=\"").append(xmlEscape(text)).append("\">")

        var sentences = text.split(Regex("[.!?]+")).map { it.trim() }.filter { it.isNotEmpty() }
        if (sentences.isEmpty()) sentences = listOf(text)
        for (sentenceText in sentences) {
            val sentenceScore = bounded(total + uniform(-0.15, 0.15))
            parts.append("<sentence content=\"").append(xmlEscape(sentenceText))
            parts.append("\" total_score=\"").append(ScoreAllocator.format2(sentenceScore)).append("\">")
            val words = sentenceText.split(Regex("\\s+")).filter { it.trim().isNotEmpty() }
            for (wordText in words) {
                val wordScore = bounded(sentenceScore + uniform(-0.3, 0.3))
                parts.append("<word content=\"").append(xmlEscape(wordText))
                parts.append("\" total_score=\"").append(ScoreAllocator.format2(wordScore))
                parts.append("\" dp_message=\"0\">")
                for (symbol in phonemes(wordText)) {
                    val syllScore = bounded(wordScore + uniform(-0.2, 0.2))
                    parts.append("<syll content=\"").append(xmlEscape(symbol))
                    parts.append("\" score=\"").append(ScoreAllocator.format2(syllScore)).append("\"/>")
                }
                parts.append("</word>")
            }
            parts.append("</sentence>")
        }
        parts.append("</rec_paper></").append(categoryName).append("></xml_result>")
        return parts.toString()
    }

    /** scoring.py:602-603：`bounded`，五维分一律钳到 0..5。 */
    private fun bounded(value: Double): Double = max(0.0, min(5.0, value))

    /** scoring.py:593-596：profile 里的值先逐项钳位。 */
    private fun clampScore(value: Double): Double = min(5.0, max(0.0, value))

    /** scoring.py:558-567：`_xml_escape`，替换次序不能变（& 必须最先）。 */
    private fun xmlEscape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("\n", "&#10;")
        .replace("\r", "&#13;")
        .replace("\t", "&#9;")

    /** scoring.py:570-589：`_phonemes`，去掉非字母后按二元组贪心切分。 */
    private fun phonemes(word: String): List<String> {
        val cleaned = word.replace(Regex("[^a-zA-Z]"), "").lowercase(Locale.ROOT)
        if (cleaned.isEmpty()) return listOf("*")
        val result = ArrayList<String>(cleaned.length)
        var index = 0
        while (index < cleaned.length) {
            val pair = cleaned.substring(index, min(index + 2, cleaned.length))
            val symbol = if (pair.length == 2) PHONEME_PAIRS[pair] else null
            if (symbol != null) {
                result.add(symbol)
                index += 2
            } else {
                result.add(cleaned[index].toString())
                index += 1
            }
        }
        return result
    }

    /**
     * Python `json.dumps(..., ensure_ascii=False, separators=(",", ":"))` 的字符串转义：
     * 只转 `"` `\` 与 C0 控制字符，非 ASCII 原样输出。
     */
    private fun jsonQuote(value: String): String {
        val builder = StringBuilder(value.length + 2)
        builder.append('"')
        for (character in value) {
            when (character) {
                '"' -> builder.append("\\\"")
                '\\' -> builder.append("\\\\")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                '\b' -> builder.append("\\b")
                '\u000C' -> builder.append("\\f")
                else -> if (character < ' ') {
                    builder.append("\\u").append(String.format(Locale.US, "%04x", character.code))
                } else {
                    builder.append(character)
                }
            }
        }
        builder.append('"')
        return builder.toString()
    }
}
