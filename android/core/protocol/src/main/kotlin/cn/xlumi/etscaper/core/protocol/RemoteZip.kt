package cn.xlumi.etscaper.core.protocol

import cn.xlumi.etscaper.core.model.EtsException
import cn.xlumi.etscaper.core.model.TaskCancelledException
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 远端 ZIP 分段读取（对应 client.py:459-637 的 _RemoteZipFile + fetch_zip_entries）。
 *
 * ZIP 的中央目录在文件末尾，所以只读「末尾目录 + 需要的成员」就能拿到 content.json，
 * 占 99.8% 体积的 mp3/mp4 一个字节都不下载。一次解析从「十几 MB × N 包」降到几百 KB。
 *
 * CDN 不支持分段（非 206）时抛 [RangeUnavailable]，调用方回退整包下载 + zip4j 解压。
 */
class RemoteZip private constructor(
    private val reader: RangeReader,
    val entries: List<Entry>,
    private val password: String?,
) {

    data class Entry(
        val name: String,
        val method: Int,
        val flags: Int,
        val compressedSize: Long,
        val uncompressedSize: Long,
        val localHeaderOffset: Long,
    ) {
        val encrypted: Boolean get() = flags and 0x1 != 0
        val useDataDescriptor: Boolean get() = flags and 0x8 != 0
    }

    /** 只取满足 keepExts 的条目，其余字节不下载。 */
    suspend fun readFiltered(keepExts: List<String>): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        val wants = keepExts.map { it.lowercase() }
        for (entry in entries) {
            coroutineContext.ensureActive()
            val name = entry.name.replace('\\', '/')
            if (name.startsWith("/") || ".." in name.split("/")) continue
            if (name.endsWith("/")) continue
            if (wants.isNotEmpty() && wants.none { name.lowercase().endsWith(it) }) continue
            if (entry.compressedSize > MAX_ENTRY_BYTES) continue
            out[name] = readEntry(entry)
        }
        return out
    }

    private suspend fun readEntry(entry: Entry): ByteArray {
        // 先读本地头，拿到变长的文件名/扩展区长度。
        val header = reader.read(entry.localHeaderOffset, 30, allowShort = false)
        if (le32(header, 0) != LOCAL_SIG) {
            throw RangeUnavailable("本地头签名不符：${entry.name}")
        }
        val nameLen = le16(header, 26)
        val extraLen = le16(header, 28)
        val dataStart = entry.localHeaderOffset + 30 + nameLen + extraLen
        if (entry.compressedSize <= 0 && entry.uncompressedSize > 0) {
            throw RangeUnavailable("成员压缩长度未知：${entry.name}")
        }
        val raw = reader.read(dataStart, entry.compressedSize.toInt(), allowShort = false)
        val payload = if (entry.encrypted) {
            val pwd = password ?: throw EtsException("试卷包已加密但未推导出密码")
            ZipCrypto.decrypt(raw, pwd)
        } else {
            raw
        }
        return when (entry.method) {
            METHOD_STORED -> payload
            METHOD_DEFLATE -> inflate(payload, entry.uncompressedSize.toInt())
            else -> throw RangeUnavailable("不支持的压缩方式 ${entry.method}：${entry.name}")
        }
    }

    private fun inflate(data: ByteArray, expectedSize: Int): ByteArray {
        val inflater = Inflater(true)
        try {
            inflater.setInput(data)
            val out = java.io.ByteArrayOutputStream(if (expectedSize > 0) expectedSize else data.size * 4)
            val buffer = ByteArray(16384)
            while (!inflater.finished()) {
                val read = inflater.inflate(buffer)
                if (read <= 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buffer, 0, read)
                }
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    companion object {
        private const val LOCAL_SIG = 0x04034b50L
        private const val CENTRAL_SIG = 0x02014b50L
        private const val EOCD_SIG = 0x06054b50L
        private const val METHOD_STORED = 0
        private const val METHOD_DEFLATE = 8
        private const val MAX_ENTRY_BYTES = 8L * 1024 * 1024
        private const val MAX_EOCD_TAIL = 65557

        /**
         * 打开远端 ZIP。任何「CDN 不支持分段 / 结构异常 / 不支持的特性」都抛
         * [RangeUnavailable]，让调用方回退整包下载。
         */
        suspend fun open(
            url: String,
            http: OkHttpClient = EtsClient.companionClient,
            cancelled: CdnDownloader.CancellationSignal? = null,
        ): RemoteZip {
            val client = http.newBuilder()
                .readTimeout(EtsConfig.DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
            val reader = RangeReader.clientFor(url, client, cancelled)
            val total = reader.size()
            if (total <= EtsConfig.ZIP_FOOTER_SIZE) throw RangeUnavailable("文件过小")

            // 先看尾部 336 字节：加密包在 zip 之后挂了签名块，未加密包（部分大包和
            // 模板包）没有。判断错了会把 EOCD 一起截掉，ZIP 直接解析失败。
            val footer = reader.read(total - EtsConfig.ZIP_FOOTER_SIZE, EtsConfig.ZIP_FOOTER_SIZE, allowShort = true)
            val signed = ZipPassword.isSignedFooter(footer)
            val password = if (signed) ZipPassword.passwordFromFooter(footer) else null
            val logicalSize = if (signed) total - EtsConfig.ZIP_FOOTER_SIZE else total
            if (logicalSize <= 22) throw RangeUnavailable("文件过小")

            val tailLength = minOf(logicalSize, MAX_EOCD_TAIL.toLong()).toInt()
            val tail = reader.read(logicalSize - tailLength, tailLength, allowShort = false)
            val eocdIndex = findEocd(tail)
            if (eocdIndex < 0) throw RangeUnavailable("找不到 ZIP 中央目录结束记录")

            val entryCount = le16(tail, eocdIndex + 10)
            val cdSize = le32(tail, eocdIndex + 12)
            val cdOffset = le32(tail, eocdIndex + 16)
            if (cdOffset == 0xFFFFFFFFL || cdSize == 0xFFFFFFFFL || entryCount == 0xFFFF) {
                throw RangeUnavailable("ZIP64 不支持，回退整包下载")
            }
            if (cdOffset + cdSize > logicalSize) throw RangeUnavailable("中央目录越界")

            val directory = reader.read(cdOffset, cdSize.toInt(), allowShort = false)
            val entries = parseCentralDirectory(directory, entryCount)
            return RemoteZip(reader, entries, password)
        }

        private fun findEocd(tail: ByteArray): Int {
            if (tail.size < 22) return -1
            var index = tail.size - 22
            while (index >= 0) {
                if (le32(tail, index) == EOCD_SIG) return index
                index--
            }
            return -1
        }

        private fun parseCentralDirectory(data: ByteArray, expectedCount: Int): List<Entry> {
            val entries = ArrayList<Entry>(expectedCount)
            var offset = 0
            while (offset + 46 <= data.size) {
                if (le32(data, offset) != CENTRAL_SIG) break
                val flags = le16(data, offset + 8)
                val method = le16(data, offset + 10)
                val compressed = le32(data, offset + 20)
                val uncompressed = le32(data, offset + 24)
                val nameLen = le16(data, offset + 28)
                val extraLen = le16(data, offset + 30)
                val commentLen = le16(data, offset + 32)
                val localOffset = le32(data, offset + 42)
                val nameStart = offset + 46
                if (nameStart + nameLen > data.size) break
                val name = String(data, nameStart, nameLen, Charsets.UTF_8)
                entries.add(
                    Entry(
                        name = name,
                        method = method,
                        flags = flags,
                        compressedSize = compressed,
                        uncompressedSize = uncompressed,
                        localHeaderOffset = localOffset,
                    ),
                )
                offset = nameStart + nameLen + extraLen + commentLen
            }
            return entries
        }
    }
}

/** CDN 不支持分段下载时抛它，调用方回退整包下载。 */
class RangeUnavailable(message: String) : Exception(message)

/** 按区间读取远端文件，伪装成本地随机访问。 */
class RangeReader private constructor(
    private val url: String,
    private val client: OkHttpClient,
    private val size: Long,
    private val cancelled: CdnDownloader.CancellationSignal?,
) {

    fun size(): Long = size

    suspend fun read(start: Long, length: Int, allowShort: Boolean): ByteArray {
        coroutineContext.ensureActive()
        if (cancelled?.isCancelled() == true) throw TaskCancelledException("下载已终止")
        if (length <= 0) return ByteArray(0)
        if (start < 0 || start + length > size) {
            throw RangeUnavailable("区间越界 $start+$length/$size")
        }
        val host = if (url.contains("cdn.subject.ets100.com")) "cdn.subject.ets100.com" else "api.ets100.com"
        val request = Request.Builder()
            .url(url)
            .header("Host", host)
            .header("User-Agent", EtsClient.USER_AGENT)
            .header("Range", "bytes=$start-${start + length - 1}")
            .header("Accept", "*/*")
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (response.code != 206) throw RangeUnavailable("CDN 未返回分段内容（HTTP ${response.code}）")
                val body = response.body?.bytes() ?: throw RangeUnavailable("分段响应为空")
                if (!allowShort && body.size != length) {
                    throw RangeUnavailable("分段长度不符：期望 $length 实际 ${body.size}")
                }
                return body
            }
        } catch (exc: RangeUnavailable) {
            throw exc
        } catch (exc: TaskCancelledException) {
            throw exc
        } catch (exc: Exception) {
            throw RangeUnavailable("分段请求失败：${exc.message}")
        }
    }

    companion object {
        /** 探一次 bytes=0-0，用 Content-Range 的总长建立reader。 */
        suspend fun clientFor(
            url: String,
            client: OkHttpClient,
            cancelled: CdnDownloader.CancellationSignal?,
        ): RangeReader {
            val host = if (url.contains("cdn.subject.ets100.com")) "cdn.subject.ets100.com" else "api.ets100.com"
            val request = Request.Builder()
                .url(url)
                .header("Host", host)
                .header("User-Agent", EtsClient.USER_AGENT)
                .header("Range", "bytes=0-0")
                .header("Accept", "*/*")
                .get()
                .build()
            val total = try {
                client.newCall(request).execute().use { response ->
                    if (response.code != 206) throw RangeUnavailable("CDN 不支持分段下载（HTTP ${response.code}）")
                    val contentRange = response.header("Content-Range") ?: throw RangeUnavailable("缺少 Content-Range")
                    val totalText = contentRange.substringAfterLast('/', "").trim()
                    totalText.toLongOrNull() ?: throw RangeUnavailable("无法解析 Content-Range：$contentRange")
                }
            } catch (exc: RangeUnavailable) {
                throw exc
            } catch (exc: Exception) {
                throw RangeUnavailable("分段探测失败：${exc.message}")
            }
            if (cancelled?.isCancelled() == true) throw TaskCancelledException("下载已终止")
            return RangeReader(url, client, total, cancelled)
        }
    }
}

/** 传统 PKWARE 加密（ZipCrypto）解密，脚本包里用的就是这种。 */
object ZipCrypto {

    private val CRC_TABLE = LongArray(256).also { table ->
        for (index in 0 until 256) {
            var value = index.toLong()
            for (bit in 0 until 8) {
                value = if (value and 1L != 0L) (value ushr 1) xor 0xEDB88320L else value ushr 1
            }
            table[index] = value and 0xFFFFFFFFL
        }
    }

    private class Keys {
        var key0 = 0x12345678L
        var key1 = 0x23456789L
        var key2 = 0x34567890L

        fun update(plain: Int) {
            key0 = crc32(key0, plain)
            key1 = (key1 + (key0 and 0xFF)) and 0xFFFFFFFFL
            key1 = (key1 * 134775813L + 1) and 0xFFFFFFFFL
            key2 = crc32(key2, (key1 ushr 24).toInt() and 0xFF)
        }

        fun decryptByte(): Int {
            val temp = (key2 or 2L) and 0xFFFFL
            return ((temp * (temp xor 1L)) ushr 8).toInt() and 0xFF
        }

        private fun crc32(crc: Long, value: Int): Long =
            ((crc ushr 8) xor CRC_TABLE[((crc xor value.toLong()) and 0xFF).toInt()]) and 0xFFFFFFFFL
    }

    /** 输入整段加密数据（含 12 字节加密头），输出去掉头后的明文压缩数据。 */
    fun decrypt(cipher: ByteArray, password: String): ByteArray {
        val keys = Keys()
        password.toByteArray(Charsets.UTF_8).forEach { keys.update(it.toInt() and 0xFF) }
        val plain = ByteArray(cipher.size)
        for (index in cipher.indices) {
            val value = (cipher[index].toInt() and 0xFF) xor keys.decryptByte()
            keys.update(value)
            plain[index] = value.toByte()
        }
        if (plain.size <= ENCRYPTION_HEADER) return ByteArray(0)
        return plain.copyOfRange(ENCRYPTION_HEADER, plain.size)
    }

    private const val ENCRYPTION_HEADER = 12
}

internal fun le16(data: ByteArray, offset: Int): Int =
    (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

internal fun le32(data: ByteArray, offset: Int): Long =
    (data[offset].toLong() and 0xFFL) or
        ((data[offset + 1].toLong() and 0xFFL) shl 8) or
        ((data[offset + 2].toLong() and 0xFFL) shl 16) or
        ((data[offset + 3].toLong() and 0xFFL) shl 24)
