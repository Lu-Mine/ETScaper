package cn.xlumi.etscaper.core.engine

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/** tts.py:24-28 的音色、语速与上限，口径一字不改。 */
private const val DEFAULT_VOICE = "en-US-AriaNeural"
private const val DEFAULT_RATE = "-4%"

/** tts.py:27：单句合成超时（秒）。 */
private const val SYNTH_TIMEOUT_SECONDS = 25L
private const val SYNTH_TIMEOUT_MS = SYNTH_TIMEOUT_SECONDS * 1000

/** tts.py:28：连续失败这么多次就熔断。 */
private const val FAILURE_LIMIT = 3

/** tts.py:33-34：进程内缓存上限。 */
private const val CACHE_MAX_BYTES = 32 * 1024 * 1024
private const val CACHE_MAX_ITEMS = 256

/** tts.py:138：短于这个字节数当作「空结果」。 */
private const val MIN_AUDIO_BYTES = 256

/** tts.py:44：熔断后多久自动重试。 */
private const val DISABLED_RECOVER_MS = 300L * 1000

/**
 * edge-tts 语音合成（`tts.py` 的 Kotlin 版，ANDROID.md §3.3 的 P5 增强项）。
 *
 * 职责边界：分数靠 `sync-v2` 的 ISE 直接报，音频只要官方能解码就行。所以这个实现
 * **只做增强**——本地模式默认仍然是 [SilentTts] / `AutoCompleteEngine.SILENT_MP3_STUB`
 * 静音帧，开关打开才进来合成，任何异常都 `return null`，调用方回退静音帧，提交链路不受影响。
 *
 * 与 `tts.py` 的一一对应：
 * - [normalize] ← tts.py:54-63（去标签、压空白、按整句截断到 600 字符）
 * - [synthesize] ← tts.py:103-153（内存缓存 → 熔断判断 → 合成 → 失败计数/缓存写入）
 * - 内存缓存 ← tts.py:296-307（LRU，32 MB / 256 条）
 * - 熔断与恢复 ← tts.py:90-100、44（连续失败 3 次停 300 秒）
 * - 统计 ← tts.py:309-327（`cache_stats` / `disabled_reason`）
 * - 握手签名 ← [EdgeTtsGec]（`edge_tts/drm.py`）、帧格式 ← [EdgeTtsProtocol]（`edge_tts/communicate.py`）
 *
 * 刻意没搬的两块：
 * - **磁盘缓存**（tts.py:36-41、156-293）。那是给机房整班同做一张卷准备的：服务端进程活着
 *   几个小时、几十个请求命中同一句英文，落盘 3 天能省掉重复合成。Android 这边一次任务
 *   只合成自己卷子上的几句，进程也不常驻，落盘只会在私有目录里留垃圾，命中率接近零。
 * - **`available()`**（tts.py:81-87）。那是探测 `import edge_tts` 能不能成功，Kotlin 侧没有
 *   可选依赖这回事；能不能用由 [stats] 的失败次数说话。
 */
class EdgeTts(
    private val voice: String = DEFAULT_VOICE,
    private val rate: String = DEFAULT_RATE,
    private val client: OkHttpClient = defaultHttpClient(),
    private val clock: () -> Long = { System.currentTimeMillis() },
) : TtsSynthesizer {

    override val name: String = "edge-tts"

    private val lock = Any()

    /** LRU：访问序 LinkedHashMap，命中即被挪到队尾（对应 tts.py:114 的 `move_to_end`）。 */
    private val cache = LinkedHashMap<String, ByteArray>(64, 0.75f, true)

    private var cacheBytes = 0
    private var failures = 0
    private var disabledReason = ""
    private var disabledAt = 0L

    private var requested = 0
    private var synthesized = 0
    private var cached = 0
    private var failed = 0
    private var skipped = 0

    /**
     * 时钟偏差（毫秒）。对应 `drm.py:492` 的 `clock_skew_seconds`：服务端回 403 时按响应头
     * `Date` 校正一次，避免手机时间飘几分钟就把整轮合成打死。
     */
    @Volatile
    private var clockSkewMillis = 0L

    /**
     * 合成一段英文，返回 MP3；失败返回 null（[TtsSynthesizer] 的约定，不抛异常）。
     *
     * 顺序照 tts.py:107-153：清洗 → 空文本直接跳过 → 命中缓存直接返回 → 熔断期内跳过 →
     * 合成（25 秒超时）→ 短结果算失败 → 成功则清失败计数并按 LRU 写缓存。
     */
    override suspend fun synthesize(text: String): ByteArray? {
        val plain = normalize(text)
        synchronized(lock) {
            requested++
            recoverIfDueLocked()
            if (plain.isEmpty()) {
                skipped++
                return null
            }
            val hit = cache[plain]
            if (hit != null) {
                cached++
                return hit
            }
            if (disabledReason.isNotEmpty()) {
                skipped++
                return null
            }
        }

        val audio = try {
            synthesizeAudio(plain)
        } catch (timeout: TimeoutCancellationException) {
            return recordFailure { count ->
                "合成连续失败 $count 次：${SYNTH_TIMEOUT_SECONDS}s 超时"
            }
        } catch (cancelled: CancellationException) {
            // 任务被取消就照实往上抛，别伪装成「合成失败」把取消吃掉。
            throw cancelled
        } catch (error: Throwable) {
            return recordFailure { count -> "合成连续失败 $count 次：$error" }
        }

        if (audio.size < MIN_AUDIO_BYTES) {
            return recordFailure { "合成结果为空或过短" }
        }

        synchronized(lock) {
            failures = 0
            storeLocked(plain, audio)
            synthesized++
        }
        return audio
    }

    override fun stats(): TtsStats = synchronized(lock) {
        TtsStats(
            requested = requested,
            synthesized = synthesized,
            cached = cached,
            failed = failed,
            skipped = skipped,
            disabledReason = disabledReason,
        )
    }

    /** 清空这一轮的合成状态（tts.py:315-322）：缓存、计数、熔断全部归零。 */
    override fun reset() {
        synchronized(lock) {
            cache.clear()
            cacheBytes = 0
            failures = 0
            disabledReason = ""
            disabledAt = 0L
            requested = 0
            synthesized = 0
            cached = 0
            failed = 0
            skipped = 0
        }
    }

    // -----------------------------------------------------------------
    // 失败与熔断（tts.py:90-153）
    // -----------------------------------------------------------------

    /**
     * 记一次失败并返回 null。
     *
     * @param describe 熔断时才用得到的文案（Python 的 `_disabled_reason`），入参是连续失败次数。
     */
    private fun recordFailure(describe: (Int) -> String): ByteArray? {
        synchronized(lock) {
            failed++
            failures++
            if (failures >= FAILURE_LIMIT) {
                disabledReason = describe(failures)
                disabledAt = clock()
            }
        }
        return null
    }

    /** tts.py:90-100：熔断到点自动恢复，不要求重启。 */
    private fun recoverIfDueLocked() {
        if (disabledReason.isEmpty() || disabledAt == 0L) return
        if (clock() - disabledAt < DISABLED_RECOVER_MS) return
        disabledReason = ""
        failures = 0
        disabledAt = 0L
    }

    /** tts.py:296-307：写入并按「字节数 / 条数」双上限淘汰最旧条目。 */
    private fun storeLocked(key: String, audio: ByteArray) {
        val previous = cache.remove(key)
        if (previous != null) cacheBytes -= previous.size
        cache[key] = audio
        cacheBytes += audio.size
        val iterator = cache.entries.iterator()
        while (iterator.hasNext() && (cacheBytes > CACHE_MAX_BYTES || cache.size > CACHE_MAX_ITEMS)) {
            val evicted = iterator.next()
            iterator.remove()
            cacheBytes -= evicted.value.size
        }
    }

    // -----------------------------------------------------------------
    // 真正联网的那一段（tts.py:66-78 → communicate.py:425-564）
    // -----------------------------------------------------------------

    private suspend fun synthesizeAudio(plain: String): ByteArray {
        val ssml = EdgeTtsProtocol.ssml(voice, rate, plain)
            ?: throw IllegalArgumentException("音色或语速不合法：voice=$voice rate=$rate")
        return try {
            openSocket(ssml)
        } catch (rejected: SocketRejected) {
            // communicate.py:590-597：403 说明时间漂了，按响应头 Date 校正一次再试。
            val serverMillis = rejected.serverDateMillis
            if (rejected.statusCode == 403 && serverMillis != null) {
                clockSkewMillis += serverMillis - clock()
                openSocket(ssml)
            } else {
                throw rejected
            }
        }
    }

    private suspend fun openSocket(ssml: String): ByteArray {
        val call = SocketCall(ssml)
        val socket = client.newWebSocket(
            EdgeTtsProtocol.request(
                gec = EdgeTtsGec.token((clock() + clockSkewMillis) / 1000.0),
                connectionId = EdgeTtsGec.connectionId(),
                muid = EdgeTtsGec.muid(),
            ),
            call,
        )
        return try {
            withTimeout(SYNTH_TIMEOUT_MS) { call.result.await() }
        } finally {
            socket.cancel()
        }
    }

    /** 一次 WebSocket 会话：发 `speech.config` + `ssml`，攒 `Path:audio` 的帧体。 */
    private inner class SocketCall(private val ssml: String) : WebSocketListener() {

        val result = CompletableDeferred<ByteArray>()

        private val audio = ByteArrayOutputStream(16 * 1024)

        override fun onOpen(webSocket: WebSocket, response: Response) {
            try {
                val timestamp = EdgeTtsProtocol.timestampString(clock() + clockSkewMillis)
                webSocket.send(EdgeTtsProtocol.speechConfigFrame(timestamp))
                webSocket.send(
                    EdgeTtsProtocol.ssmlFrame(EdgeTtsGec.connectionId(), timestamp, ssml),
                )
            } catch (error: Throwable) {
                result.completeExceptionally(error)
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val frame = EdgeTtsProtocol.parseBinaryFrame(bytes.toByteArray()) ?: return
            // 服务端在 turn.end 前会补一个只有头部的空帧，跳过即可（communicate.py:536-540）。
            if (frame.path != EdgeTtsProtocol.PATH_AUDIO || frame.payload.isEmpty()) return
            synchronized(audio) { audio.write(frame.payload) }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            when (EdgeTtsProtocol.pathOf(text)) {
                EdgeTtsProtocol.PATH_TURN_END -> complete()
                // turn.start / response / audio.metadata 都用不上：分数走 sync-v2，不看边界事件。
                else -> Unit
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            complete()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            complete()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            result.completeExceptionally(
                SocketRejected(response?.code, response?.header("Date"), t),
            )
        }

        private fun complete() {
            val snapshot = synchronized(audio) { audio.toByteArray() }
            result.complete(snapshot)
        }
    }

    /** 握手/连接失败；`statusCode` 与 `Date` 用来做 403 后的时钟校正。 */
    private class SocketRejected(
        val statusCode: Int?,
        dateHeader: String?,
        cause: Throwable,
    ) : IOException(cause.message ?: "edge-tts 连接失败", cause) {
        val serverDateMillis: Long? = parseServerDate(dateHeader)
    }

    companion object {

        /** tts.py:26：单句最长 600 字符（按码点算，与 Python 的 `len()` 一致）。 */
        const val MAX_CHARS: Int = 600

        private val TAG_PATTERN = Pattern.compile("<[^>]+>")

        /**
         * Python 的 `\s`：Unicode 空白 + `\x1c-\x1f`（后者只有 `str.isspace()` 认）。
         * 用 `UNICODE_CHARACTER_CLASS` 把 Java 的 `\s` 拉到 `\p{IsWhite_Space}`，再补四个字符。
         */
        // Android 的 java.util.regex 不支持 UNICODE_CHARACTER_CLASS（真机会抛
        // IllegalArgumentException），这里把 Python `\s` 认的空白字符逐个列进字符类：
        // Java 的 \s 已含 \t\n\x0B\f\r 与空格，再补 U+00A0/1680/2000-200A/2028/2029/202F/205F/3000
        // 与 Python 独有认的 \x1C-\x1F。
        private val WHITESPACE_PATTERN = Pattern.compile(
            "[\\s\\x1C-\\x1F\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+",
        )

        private val DATE_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)

        /**
         * tts.py:54-63 的 `normalize()`：清洗成适合朗读的纯文本。
         *
         * 口径逐条对齐：先删 `<...>` 标签（替一个空格）、再把零宽空格与 `&nbsp;` 换成空格、
         * 再把连续空白压成一个、去首尾；超过 [MAX_CHARS] 时按 `.` `?` `!` `;` 后跟空格的
         * 最后一个边界截断，边界不在后半段就直接硬截。
         */
        fun normalize(text: String?): String {
            var value = TAG_PATTERN.matcher(text ?: "").replaceAll(" ")
            value = value.replace("\u200B", " ").replace("&nbsp;", " ")
            value = stripWhitespace(WHITESPACE_PATTERN.matcher(value).replaceAll(" "))
            return truncate(value)
        }

        /** tts.py:59-62：按码点截断，边界必须是「标点 + 空格」且落在后半段。 */
        private fun truncate(value: String): String {
            val codePoints = value.codePoints().toArray()
            if (codePoints.size <= MAX_CHARS) return value
            val cut = codePoints.copyOf(MAX_CHARS)
            var boundary = -1
            for (index in 1 until cut.size) {
                if (cut[index] != ' '.code) continue
                val previous = cut[index - 1]
                if (previous == '.'.code || previous == '?'.code ||
                    previous == '!'.code || previous == ';'.code
                ) {
                    boundary = index - 1
                }
            }
            val end = if (boundary > MAX_CHARS / 2) boundary + 1 else MAX_CHARS
            return String(cut, 0, end)
        }

        /** RFC 2616 日期 → 毫秒（`drm.py:520-539` 的 `parse_rfc2616_date`）。 */
        private fun parseServerDate(date: String?): Long? {
            if (date.isNullOrBlank()) return null
            return try {
                ZonedDateTime.parse(date, DATE_FORMAT).toInstant().toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }

        /** 系统默认校验的客户端：不走 ETS 那套忽略证书的 TLS 配置。 */
        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(SYNTH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }
}
/** Python `str.strip()`：按 Unicode 空白裁边（Kotlin 的 trim() 只裁 ASCII 空白）。 */
private fun stripWhitespace(value: String): String {
    var start = 0
    var end = value.length
    while (start < end && value[start].isWhitespace()) start++
    while (end > start && value[end - 1].isWhitespace()) end--
    return value.substring(start, end)
}