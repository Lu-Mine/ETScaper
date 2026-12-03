package cn.xlumi.etscaper.core.engine

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * edge-tts 移植的固定向量测试。
 *
 * 期望值来自本机 `C:\Python312\python.exe` 上现跑的 `backend/ets100/tts.py` 与它依赖的
 * `edge_tts 7.3.1`（`drm.py` / `communicate.py`），不是猜的：
 * - `Sec-MS-GEC` 用 `edge_tts.drm.generate_sec_ms_gec_v2(unix_timestamp)` 按固定 tick 现算；
 * - `normalize()` 直接调 `ets100.tts.normalize()`；
 * - 握手 URL、`speech.config`、SSML 帧、二进制帧布局取自一次真实连接的原始帧。
 *
 * 合成本身要外网，所以这里不连微软：要么让 DNS 直接失败，要么把请求改写到本地假服务端。
 */
class EdgeTtsTest {

    // -----------------------------------------------------------------
    // ① Sec-MS-GEC
    // -----------------------------------------------------------------

    @Test
    fun `sec ms gec matches python for a fixed clock`() {
        // python: edge_tts.drm.generate_sec_ms_gec_v2(1730000000.0)
        assertEquals(
            "50065ABF67B90F95-49BDAF24D28ECEB38DAEEC84DEAA71E91F92945EA8A47921C58FB4F8F79A4F5E",
            EdgeTtsGec.token(1_730_000_000.0),
        )
        // python: generate_sec_ms_gec_v2(1700000000.0)
        assertEquals(
            "2CD23A2CA0B2595A-F3C846C370E05F9CC83ACC5F995C5F5D87A4D0F14CE8936A0F902E64099E38A2",
            EdgeTtsGec.token(1_700_000_000.0),
        )
        // python: generate_sec_ms_gec_v2(0.0)
        assertEquals(
            "52BC7A17B50DFEC9-28C4394775C8751CD2F6859C030C06DB1489ACAB3B3A7651831FC26895177ED6",
            EdgeTtsGec.token(0.0),
        )
    }

    @Test
    fun `ticks are windows file time floored to the five minute bucket`() {
        // python: f"{ticks:.0f}" —— 1.29e17 量级，double 里已经是整数
        assertEquals("133744734000000000", EdgeTtsGec.ticksString(1_730_000_000.0))
        assertEquals("116444736000000000", EdgeTtsGec.ticksString(0.0))
        // 同一个 300 秒桶里的零点几秒不改变 token
        assertEquals(
            EdgeTtsGec.token(1_730_000_000.0),
            EdgeTtsGec.token(1_730_000_047.913),
        )
    }

    @Test
    fun `handshake constants match edge tts`() {
        assertEquals("2-143.0.3650.75", EdgeTtsGec.SEC_MS_GEC_VERSION)
        assertEquals(32, EdgeTtsGec.TRUSTED_CLIENT_TOKEN.length)
        assertEquals(32, EdgeTtsGec.muid().length)
        assertEquals(32, EdgeTtsGec.connectionId().length)
        assertEquals("audio-24khz-48kbitrate-mono-mp3", EdgeTtsProtocol.OUTPUT_FORMAT)
    }

    // -----------------------------------------------------------------
    // ② normalize
    // -----------------------------------------------------------------

    @Test
    fun `normalize matches tts py`() {
        val cases = listOf(
            "The plate was found under the old table." to "The plate was found under the old table.",
            "  **Hello**   world!!   How\tare\nyou?  " to "**Hello** world!! How are you?",
            "A <b>bold</b> claim &nbsp; with\u200bzero-width and  multiple   spaces." to
                "A bold claim with zero-width and multiple spaces.",
            "Line one; line two; line three." to "Line one; line two; line three.",
            "emoji 😀 test 🚀 done" to "emoji 😀 test 🚀 done",
            "" to "",
            "\u3000full\u3000width\u3000space" to "full width space",
            "nbsp\u00A0here" to "nbsp here",
            "ctrl\u001Cchar\u001Fhere" to "ctrl char here",
        )
        for ((input, expected) in cases) {
            assertEquals(expected, EdgeTts.normalize(input))
        }
        assertEquals("", EdgeTts.normalize(null))
    }

    @Test
    fun `normalize cuts long text at the last sentence boundary`() {
        // python: len(normalize("First sentence ends here. " * 40)) == 597
        val sentences = EdgeTts.normalize("First sentence ends here. ".repeat(40))
        assertEquals(597, sentences.length)
        assertTrue(sentences.endsWith("here."))

        // 边界落在前半段就硬截到 600
        assertEquals(600, EdgeTts.normalize("No boundary ".repeat(80)).length)
        assertEquals(600, EdgeTts.normalize("x".repeat(605)).length)

        // python: len(normalize("Question? " * 100)) == 599
        val questions = EdgeTts.normalize("Question? ".repeat(100))
        assertEquals(599, questions.length)
        assertTrue(questions.endsWith("?"))

        // python: len(normalize("Semi; " * 120)) == 599
        val semis = EdgeTts.normalize("Semi; ".repeat(120))
        assertEquals(599, semis.length)
        assertTrue(semis.endsWith(";"))
    }

    // -----------------------------------------------------------------
    // ③ 失败语义
    // -----------------------------------------------------------------

    @Test
    fun `failures return null and trip the breaker`() = runBlocking {
        val tts = EdgeTts(client = offlineClient(), clock = { FIXED_MILLIS })

        assertNull(tts.synthesize(WIRE_TEXT))
        assertEquals(1, tts.stats().requested)
        assertEquals(1, tts.stats().failed)
        assertEquals(0, tts.stats().synthesized)
        assertTrue(tts.stats().disabledReason.isEmpty())

        assertNull(tts.synthesize(WIRE_TEXT))
        assertNull(tts.synthesize(WIRE_TEXT))
        val tripped = tts.stats()
        assertEquals(3, tripped.failed)
        assertTrue(tripped.disabledReason.contains("合成连续失败 3 次"))

        // 熔断后不再尝试：本轮直接 skipped
        assertNull(tts.synthesize("Another sentence."))
        assertEquals(1, tts.stats().skipped)
        assertEquals(3, tts.stats().failed)

        // reset 之后重新给一次机会
        tts.reset()
        assertEquals(TtsStats(), tts.stats())
        assertNull(tts.synthesize(WIRE_TEXT))
        assertEquals(1, tts.stats().failed)
        assertEquals(0, tts.stats().skipped)
    }

    @Test
    fun `blank text is skipped without touching the network`() = runBlocking {
        val tts = EdgeTts(client = offlineClient(), clock = { FIXED_MILLIS })
        assertNull(tts.synthesize("   "))
        assertNull(tts.synthesize("<b></b>"))
        assertEquals(2, tts.stats().requested)
        assertEquals(2, tts.stats().skipped)
        assertEquals(0, tts.stats().failed)
    }

    // -----------------------------------------------------------------
    // ④ 抓包里那一整套线上协议
    // -----------------------------------------------------------------

    @Test
    fun `synthesize follows the captured wire protocol and caches`() = runBlocking {
        val chunk = ByteArray(720) { (it % 251).toByte() }
        FakeSpeechServer(listOf(chunk, chunk)).use { server ->
            val tts = EdgeTts(client = clientTo(server), clock = { FIXED_MILLIS })
            val audio = tts.synthesize(WIRE_TEXT)!!

            assertEquals(1440, audio.size)

            // 请求行：签名、版本、ConnectionId 都在 query 里
            val requestLine = server.requestLine.get()
            assertTrue(
                requestLine,
                requestLine.startsWith("GET /consumer/speech/synthesize/readaloud/edge/v1?"),
            )
            assertTrue(
                requestLine,
                requestLine.contains(
                    "&Sec-MS-GEC=BB2B3ADE6A8DD1F3-B07567543B86F99C3539F563D8D3368C59A22CAF50BF1E35F42DA34792F80A76",
                ),
            )
            assertTrue(requestLine, requestLine.contains("&Sec-MS-GEC-Version=2-143.0.3650.75"))
            assertTrue(requestLine, requestLine.contains("&ConnectionId="))
            assertTrue(requestLine, requestLine.contains("?TrustedClientToken="))

            // 头部：muid cookie + output format
            val headers = server.requestHeaders.get()
            assertTrue(headers, Regex("Cookie: muid=[0-9A-F]{32};").containsMatchIn(headers))
            assertTrue(headers, headers.contains("X-Microsoft-OutputFormat: $OUTPUT_FORMAT"))
            assertTrue(
                headers,
                headers.contains("Origin: chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"),
            )

            // 帧：speech.config + ssml，一字不差
            val frames = server.clientFrames.toList()
            assertEquals(2, frames.size)
            assertEquals(expectedConfigFrame, frames[0])
            assertTrue(frames[1], frames[1].startsWith("X-RequestId:"))
            assertEquals(32, frames[1].substringAfter("X-RequestId:").substringBefore("\r\n").length)
            assertTrue(
                frames[1],
                frames[1].contains(
                    "\r\nContent-Type:application/ssml+xml\r\n" +
                        "X-Timestamp:Mon Nov 24 2025 16:00:00 GMT+0000 " +
                        "(Coordinated Universal Time)Z\r\nPath:ssml\r\n\r\n",
                ),
            )
            assertTrue(frames[1], frames[1].endsWith(expectedSsml))

            // 同句第二次必须走内存缓存，不再连
            val again = tts.synthesize("  The plate was found   under the old table.  ")
            assertArrayEquals(audio, again)
            val stats = tts.stats()
            assertEquals(2, stats.requested)
            assertEquals(1, stats.synthesized)
            assertEquals(1, stats.cached)
            assertEquals(0, stats.failed)
            assertEquals(1, server.connections.get())
        }
    }

    @Test
    fun `service sending no audio counts as a failure`() = runBlocking {
        FakeSpeechServer(emptyList()).use { server ->
            val tts = EdgeTts(client = clientTo(server), clock = { FIXED_MILLIS })
            assertNull(tts.synthesize("Silence please."))
            assertEquals(1, tts.stats().failed)
            assertEquals(0, tts.stats().synthesized)
            assertTrue(tts.stats().disabledReason.isEmpty())
        }
    }

    // -----------------------------------------------------------------
    // ⑤ 帧与文本清洗的细节
    // -----------------------------------------------------------------

    @Test
    fun `binary frame parsing matches the captured wire layout`() {
        val mp3 = byteArrayOf(0xFF.toByte(), 0xF3.toByte(), 0x64, 0xC4.toByte()) + ByteArray(716)
        val frame = audioFrameBytes(mp3)
        assertEquals(2 + 128 + 720, frame.size)

        val parsed = EdgeTtsProtocol.parseBinaryFrame(frame)
        assertNotNull(parsed)
        assertEquals("audio", parsed!!.path)
        assertArrayEquals(mp3, parsed.payload)

        // 头部长度越界、帧太短：都不抛，装成空
        assertNull(EdgeTtsProtocol.parseBinaryFrame(byteArrayOf(0x00, 0xFF.toByte(), 0x41)))
        assertNull(EdgeTtsProtocol.parseBinaryFrame(byteArrayOf(0x01)))
    }

    @Test
    fun `text frame paths are read like communicate py`() {
        val turnEnd = "X-RequestId:a7df41d25fcc4d9dae55d625e4f3ffc4\r\n" +
            "Content-Type:application/json; charset=utf-8\r\n" +
            "Path:turn.end\r\n\r\n{}"
        assertEquals("turn.end", EdgeTtsProtocol.pathOf(turnEnd))
        assertEquals(
            "audio.metadata",
            EdgeTtsProtocol.pathOf("Path:audio.metadata\r\n\r\n{\"Metadata\":[]}"),
        )
        assertEquals("", EdgeTtsProtocol.pathOf("nothing here"))
    }

    @Test
    fun `ssml body is byte identical to python mkssml`() {
        assertEquals(expectedSsml, EdgeTtsProtocol.ssml("en-US-AriaNeural", "-4%", WIRE_TEXT))
        assertEquals(
            "Microsoft Server Speech Text to Speech Voice (en-US, AriaNeural)",
            EdgeTtsProtocol.voiceElementName("en-US-AriaNeural"),
        )
        assertEquals(
            "Microsoft Server Speech Text to Speech Voice (zh-CN-liaoning, XiaobeiNeural)",
            EdgeTtsProtocol.voiceElementName("zh-CN-liaoning-XiaobeiNeural"),
        )
        // 语速或音色不合法 → null（Python 抛 ValueError，这里让上层当失败处理）
        assertNull(EdgeTtsProtocol.ssml("en-US-AriaNeural", "fast", WIRE_TEXT))
        assertNull(EdgeTtsProtocol.ssml("AriaNeural", "-4%", WIRE_TEXT))
    }

    @Test
    fun `text is cleaned the way communicate py cleans it`() {
        assertEquals("a b", EdgeTtsProtocol.removeIncompatibleCharacters("a\u0007b"))
        assertEquals("a  b", EdgeTtsProtocol.removeIncompatibleCharacters("a\u0001\u0002b"))
        assertEquals("a &amp; b &lt;c&gt;", EdgeTtsProtocol.escapeXml("a & b <c>"))
        assertEquals("&amp;amp;", EdgeTtsProtocol.escapeXml("&amp;"))
    }

    // -----------------------------------------------------------------
    // 测试脚手架
    // -----------------------------------------------------------------

    /** 所有 DNS 都失败：模拟断网，不发任何真实请求。 */
    private fun offlineClient(): OkHttpClient = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                throw UnknownHostException("offline-test")
        })
        .build()

    /** 把 wss 请求改写到本地假服务端；query 与头部原样保留，好断言语义没变。 */
    private fun clientTo(server: FakeSpeechServer): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val original = chain.request()
            val url = "http://127.0.0.1:${server.port}${original.url.encodedPath}" +
                "?${original.url.encodedQuery}"
            chain.proceed(original.newBuilder().url(url).build())
        }
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    /**
     * 本地假服务端：WS 握手 + 读两个客户端文本帧 + 回一串音频帧。
     *
     * 帧布局照真实抓包：`[2 字节大端头部长度][头部][音频]`，头部含 `Path:audio`，
     * 长度包含末尾的 `\r\n`；`turn.end` 之前先补一个只有头部的空帧。
     */
    private class FakeSpeechServer(private val audioChunks: List<ByteArray>) : Closeable {

        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))

        val connections = AtomicInteger()
        val requestLine = AtomicReference("")
        val requestHeaders = AtomicReference("")
        val clientFrames = CopyOnWriteArrayList<String>()
        val stage = AtomicReference("init")
        val error = AtomicReference<Throwable?>(null)

        private val thread = Thread {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    return@Thread
                }
                connections.incrementAndGet()
                try {
                    serve(client)
                } catch (failure: Throwable) {
                    // 断言在测试线程里做，这里只留痕
                    error.compareAndSet(null, failure)
                } finally {
                    runCatching { client.close() }
                }
            }
        }.apply {
            isDaemon = true
            name = "fake-speech-server"
        }

        val port: Int get() = socket.localPort

        init {
            thread.start()
        }

        override fun close() {
            runCatching { socket.close() }
            thread.join(5_000)
        }

        private fun serve(client: java.net.Socket) {
            client.soTimeout = 10_000
            stage.set("accepted")
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())

            val head = readHead(input)
            val lines = head.split("\r\n")
            requestLine.set(lines.first())
            requestHeaders.set(head)
            stage.set("head")
            val key = lines.firstOrNull { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
                ?.substringAfter(':')?.trim() ?: return

            output.write(
                (
                    "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: ${acceptKey(key)}\r\n\r\n"
                    ).toByteArray(Charsets.UTF_8),
            )
            output.flush()
            stage.set("upgraded")

            repeat(2) {
                val frame = readFrame(input) ?: return
                clientFrames.add(String(frame.second, Charsets.UTF_8))
            }
            stage.set("frames")

            writeFrame(output, OPCODE_TEXT, textFrame("turn.start", TURN_PAYLOAD_START))
            for (chunk in audioChunks) writeFrame(output, OPCODE_BINARY, audioFrameBytes(chunk))
            writeFrame(output, OPCODE_BINARY, emptyAudioFrameBytes())
            writeFrame(output, OPCODE_TEXT, textFrame("audio.metadata", "{\"Metadata\":[]}"))
            writeFrame(output, OPCODE_TEXT, textFrame("turn.end", "{}"))
            output.flush()
            stage.set("replied")
        }
    }

    private companion object {

        /** 2025-11-24T16:00:00Z，抓包用的固定时钟。 */
        const val FIXED_MILLIS = 1_764_000_000_000L

        const val OPCODE_TEXT = 0x1
        const val OPCODE_BINARY = 0x2

        const val WIRE_TEXT = "The plate was found under the old table."

        const val OUTPUT_FORMAT = "audio-24khz-48kbitrate-mono-mp3"

        const val TURN_PAYLOAD_START =
            "{\"context\":{\"serviceTag\":\"c72d713de2b64157b0fae555fb4db09f\"}}"

        /** python: mkssml(TTSConfig("en-US-AriaNeural", "-4%", "+0%", "+0Hz", "SentenceBoundary"), text) */
        const val expectedSsml =
            "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                "<voice name='Microsoft Server Speech Text to Speech Voice (en-US, AriaNeural)'>" +
                "<prosody pitch='+0Hz' rate='-4%' volume='+0%'>" +
                "The plate was found under the old table." +
                "</prosody></voice></speak>"

        /** 时间戳由固定时钟算出：python `strftime(...) + gmtime(1764000000)`。 */
        const val expectedTimestamp = "Mon Nov 24 2025 16:00:00 GMT+0000 (Coordinated Universal Time)"

        /** python: `send_command_request()` 发出的 speech.config 原文。 */
        val expectedConfigFrame: String =
            "X-Timestamp:$expectedTimestamp\r\n" +
                "Content-Type:application/json; charset=utf-8\r\n" +
                "Path:speech.config\r\n\r\n" +
                "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{" +
                "\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\"}," +
                "\"outputFormat\":\"$OUTPUT_FORMAT\"}}}}\r\n"

        /** 实测这一帧的头部正好 128 字节：X-RequestId + Content-Type + X-StreamId + Path。 */
        fun audioHeaderText(): String =
            "X-RequestId:a7df41d25fcc4d9dae55d625e4f3ffc4\r\n" +
                "Content-Type:audio/mpeg\r\n" +
                "X-StreamId:A146488FDF7F446BA7661F80D8878300\r\n" +
                "Path:audio\r\n"

        fun audioFrameBytes(mp3: ByteArray): ByteArray {
            val header = audioHeaderText().toByteArray(Charsets.UTF_8)
            val out = ByteArrayOutputStream(header.size + mp3.size + 2)
            out.write((header.size shr 8) and 0xFF)
            out.write(header.size and 0xFF)
            out.write(header)
            out.write(mp3)
            return out.toByteArray()
        }

        /** 服务端收尾时补的那个空帧：只有头部，没有 Content-Type。 */
        fun emptyAudioFrameBytes(): ByteArray {
            val header = (
                "X-RequestId:a7df41d25fcc4d9dae55d625e4f3ffc4\r\n" +
                    "Path:audio\r\n"
                ).toByteArray(Charsets.UTF_8)
            val out = ByteArrayOutputStream(header.size + 2)
            out.write((header.size shr 8) and 0xFF)
            out.write(header.size and 0xFF)
            out.write(header)
            return out.toByteArray()
        }

        fun textFrame(path: String, payload: String): ByteArray = (
            "X-RequestId:a7df41d25fcc4d9dae55d625e4f3ffc4\r\n" +
                "Content-Type:application/json; charset=utf-8\r\n" +
                "Path:$path\r\n\r\n" +
                payload
            ).toByteArray(Charsets.UTF_8)

        fun acceptKey(key: String): String {
            val digest = MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
            return Base64.getEncoder().encodeToString(digest)
        }

        fun readHead(input: InputStream): String {
            val buffer = ByteArrayOutputStream()
            var crlf = 0
            while (crlf < 4) {
                val byte = input.read()
                if (byte < 0) break
                buffer.write(byte)
                crlf = when {
                    (crlf == 0 || crlf == 2) && byte == 13 -> crlf + 1
                    (crlf == 1 || crlf == 3) && byte == 10 -> crlf + 1
                    else -> 0
                }
            }
            return buffer.toString("UTF-8")
        }

        fun readFully(input: InputStream, target: ByteArray) {
            var offset = 0
            while (offset < target.size) {
                val read = input.read(target, offset, target.size - offset)
                if (read < 0) throw IllegalStateException("连接提前关闭")
                offset += read
            }
        }

        /** 读一个客户端帧（客户端帧必带 mask）。 */
        fun readFrame(input: InputStream): Pair<Int, ByteArray>? {
            val first = input.read()
            if (first < 0) return null
            val second = input.read()
            if (second < 0) return null
            val masked = second and 0x80 != 0
            var length = second and 0x7F
            if (length == 126) {
                length = (input.read() shl 8) or input.read()
            } else if (length == 127) {
                var total = 0L
                repeat(8) { total = (total shl 8) or input.read().toLong() }
                length = total.toInt()
            }
            val mask = if (masked) ByteArray(4).also { readFully(input, it) } else null
            val payload = ByteArray(length)
            readFully(input, payload)
            if (mask != null) {
                for (index in payload.indices) {
                    payload[index] = (payload[index].toInt() xor mask[index % 4].toInt()).toByte()
                }
            }
            return (first and 0x0F) to payload
        }

        fun writeFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
            output.write(0x80 or opcode)
            when {
                payload.size < 126 -> output.write(payload.size)
                payload.size <= 0xFFFF -> {
                    output.write(126)
                    output.write((payload.size shr 8) and 0xFF)
                    output.write(payload.size and 0xFF)
                }
                else -> {
                    output.write(127)
                    for (shift in 7 downTo 0) {
                        output.write(((payload.size.toLong() ushr (shift * 8)) and 0xFF).toInt())
                    }
                }
            }
            output.write(payload)
        }
    }
}
