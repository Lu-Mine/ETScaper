package cn.xlumi.etscaper.core.engine

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import okhttp3.Request

/**
 * 握手与帧格式（复刻 `edge_tts/communicate.py` 的 `Communicate.__stream`）。
 *
 * 对应关系：URL/头部 ← communicate.py:461-473；`speech.config` ← communicate.py:426-440；
 * SSML 帧 ← communicate.py:304-318、442-453；SSML 正文 ← communicate.py:263-285；
 * 二进制帧切分 ← communicate.py:50-71、502-555。tts.py 侧只调 `Communicate.stream()`
 * （tts.py:66-74），所以这些细节必须在这里重建。
 */
internal object EdgeTtsProtocol {

    /** communicate.py:438 的 `outputFormat`，与 tts.py 注释里的「24 kHz 单声道 MP3」一致。 */
    const val OUTPUT_FORMAT = "audio-24khz-48kbitrate-mono-mp3"

    const val PATH_AUDIO = "audio"
    const val PATH_TURN_END = "turn.end"

    /** constants.py:3、6：readaloud 的固定入口。 */
    private const val BASE_URL =
        "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"

    /** constants.py:24：Microsoft Edge 扩展的来源，服务端按这个认客户端。 */
    private const val ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"

    private val TIMESTAMP_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("EEE MMM dd yyyy HH:mm:ss", Locale.US)

    /**
     * communicate.py:296-301：`%Z` 拿不到「Eastern European Summer Time」那种全称，
     * Python 干脆把 `GMT+0000 (Coordinated Universal Time)` 硬编码在格式串里，照抄。
     */
    private const val TIMESTAMP_SUFFIX = " GMT+0000 (Coordinated Universal Time)"

    /**
     * communicate.py:465-472 的握手。
     *
     * 头部比 Python 少两个：`Sec-WebSocket-Version` 由 OkHttp 自己发（值相同），
     * `Accept-Encoding` 由 OkHttp 管（WS 帧不走 gzip，服务端不看这个头）。
     * 多一个 `X-Microsoft-OutputFormat`：readaloud 协议里输出格式由 `speech.config` 决定，
     * 这个头是 Azure Speech SDK 的写法，带着不冲突（实测握手不受影响），便于对照排查。
     */
    fun request(gec: String, connectionId: String, muid: String): Request {
        val url = BASE_URL +
            "?TrustedClientToken=" + EdgeTtsGec.TRUSTED_CLIENT_TOKEN +
            "&ConnectionId=" + connectionId +
            "&Sec-MS-GEC=" + gec +
            "&Sec-MS-GEC-Version=" + EdgeTtsGec.SEC_MS_GEC_VERSION
        val major = EdgeTtsGec.CHROMIUM_MAJOR_VERSION
        return Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", ORIGIN)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36" +
                    " (KHTML, like Gecko) Chrome/$major.0.0.0 Safari/537.36" +
                    " Edg/$major.0.0.0",
            )
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=$muid;")
            .header("X-Microsoft-OutputFormat", OUTPUT_FORMAT)
            .build()
    }

    /** communicate.py:288-301 + 315 的 `X-Timestamp`，UTC、英文缩写、`%d` 补零。 */
    fun timestampString(epochMillis: Long): String =
        TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(epochMillis).atZone(ZoneOffset.UTC)) +
            TIMESTAMP_SUFFIX

    /** communicate.py:426-440：`speech.config` 帧，注意结尾多一个 `\r\n`。 */
    fun speechConfigFrame(timestamp: String): String = buildString {
        append("X-Timestamp:").append(timestamp).append("\r\n")
        append("Content-Type:application/json; charset=utf-8\r\n")
        append("Path:speech.config\r\n\r\n")
        // tts.py 没传 boundary，Communicate 默认 SentenceBoundary，所以是 true/false。
        append(SPEECH_CONFIG_JSON)
        append("\r\n")
    }

    /** communicate.py:304-318 + 442-453：`Path:ssml` 帧，`X-Timestamp` 结尾要补一个 `Z`。 */
    fun ssmlFrame(requestId: String, timestamp: String, ssml: String): String = buildString {
        append("X-RequestId:").append(requestId).append("\r\n")
        append("Content-Type:application/ssml+xml\r\n")
        append("X-Timestamp:").append(timestamp).append("Z\r\n")
        append("Path:ssml\r\n\r\n")
        append(ssml)
    }

    /**
     * communicate.py:263-285 的 `mkssml`：属性顺序 `pitch` / `rate` / `volume` 不能动，
     * 音色名要用 `Microsoft Server Speech Text to Speech Voice (en-US, AriaNeural)` 这种长写法。
     *
     * @return 语音或语速不合法时返回 null（Python 会抛 ValueError，见 data_classes.py:66-83；
     *   调用方把 null 当一次合成失败处理，不抛给上层）。
     */
    fun ssml(voice: String, rate: String, text: String): String? {
        val voiceElement = voiceElementName(voice) ?: return null
        if (!RATE_PATTERN.matches(rate)) return null
        val escaped = escapeXml(removeIncompatibleCharacters(text))
        return "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
            "<voice name='$voiceElement'>" +
            "<prosody pitch='$DEFAULT_PITCH' rate='$rate' volume='$DEFAULT_VOLUME'>" +
            escaped +
            "</prosody>" +
            "</voice>" +
            "</speak>"
    }

    /**
     * data_classes.py:60-83：`en-US-AriaNeural` → `Microsoft Server Speech Text to Speech Voice (en-US, AriaNeural)`。
     * 带地区变体的音色（`zh-CN-liaoning-XiaobeiNeural`）会把 `liaoning` 并进地区段。
     */
    fun voiceElementName(voice: String): String? {
        val match = VOICE_PATTERN.matchEntire(voice)
        if (match != null) {
            val lang = match.groupValues[1]
            var region = match.groupValues[2]
            var name = match.groupValues[3]
            val dash = name.indexOf('-')
            if (dash != -1) {
                region = "$region-${name.substring(0, dash)}"
                name = name.substring(dash + 1)
            }
            return "Microsoft Server Speech Text to Speech Voice ($lang-$region, $name)"
        }
        return if (FULL_VOICE_PATTERN.matches(voice)) voice else null
    }

    /** communicate.py:74-99：把服务端不认的控制字符换成空格（否则整段合成报错）。 */
    fun removeIncompatibleCharacters(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            val code = ch.code
            val bad = code in 0..8 || code == 11 || code == 12 || code in 14..31
            sb.append(if (bad) ' ' else ch)
        }
        return sb.toString()
    }

    /** communicate.py:23 + `xml.sax.saxutils.escape`：只转 `&` `<` `>`，单遍不重复转义。 */
    fun escapeXml(text: String): String {
        val sb = StringBuilder(text.length + 16)
        for (ch in text) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * 文本帧的 `Path`（communicate.py:478-501）。
     *
     * `turn.start` / `response` / `audio.metadata` 都不需要处理；`turn.end` 表示这一轮结束。
     */
    fun pathOf(textFrame: String): String {
        val split = textFrame.indexOf(HEADER_END)
        val headerBlock = if (split < 0) textFrame else textFrame.substring(0, split)
        return header(headerBlock, "Path")
    }

    /** 二进制帧：`[2 字节大端头部长度][头部][音频]`（实测 850 = 2 + 128 + 720）。 */
    class BinaryFrame(val path: String, val payload: ByteArray)

    /**
     * communicate.py:502-555：二进制帧切分。
     *
     * 注意头部长度**不含**那 2 字节前缀：音频从 `2 + headerLength` 开始
     * （Python 写成 `data[header_length + 2:]`，同一个意思）。
     *
     * @return 结构不合法时返回 null（Python 会抛 UnexpectedResponse，这里让上层的
     *   「没有音频 → 失败」兜住，省一次无谓的异常）。
     */
    fun parseBinaryFrame(data: ByteArray): BinaryFrame? {
        if (data.size < 2) return null
        val headerLength = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        if (headerLength + 2 > data.size) return null
        val headerBlock = String(data, 2, headerLength, Charsets.UTF_8)
        val payload = data.copyOfRange(headerLength + 2, data.size)
        return BinaryFrame(header(headerBlock, "Path"), payload)
    }

    private fun header(headerBlock: String, name: String): String {
        var start = 0
        while (start < headerBlock.length) {
            var end = headerBlock.indexOf("\r\n", start)
            if (end < 0) end = headerBlock.length
            val line = headerBlock.substring(start, end)
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon) == name) {
                return line.substring(colon + 1)
            }
            start = end + 2
        }
        return ""
    }

    private const val HEADER_END = "\r\n\r\n"
    private const val DEFAULT_VOLUME = "+0%"
    private const val DEFAULT_PITCH = "+0Hz"

    private const val SPEECH_CONFIG_JSON =
        "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{" +
            "\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\"}," +
            "\"outputFormat\":\"$OUTPUT_FORMAT\"}}}}"

    private val VOICE_PATTERN = Regex("^([a-z]{2,})-([A-Z]{2,})-(.+Neural)$")
    private val FULL_VOICE_PATTERN = Regex("^Microsoft Server Speech Text to Speech Voice \\(.+,.+\\)$")
    private val RATE_PATTERN = Regex("^[+-]\\d+%$")
}
