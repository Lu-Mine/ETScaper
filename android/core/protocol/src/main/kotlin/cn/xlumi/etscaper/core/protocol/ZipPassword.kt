package cn.xlumi.etscaper.core.protocol

import cn.xlumi.etscaper.core.model.ErrorMessages
import cn.xlumi.etscaper.core.model.EtsException
import net.lingala.zip4j.ZipFile
import java.io.File

/**
 * 试卷包密码推导与解压（对应 client.py:663-760）。
 *
 * 密码不从接口下发，而是从文件尾部 336 字节算出来：
 *   取 footer[16:144] 的 128 字节种子
 *   → md5 → 32 位 hex → 转大写
 *   → 再对「那串大写 hex 的 ASCII」做一次 md5 → 转大写
 *   → 两串拼接 = 64 字符密码
 * 第二步的输入是大写 hex 的 ASCII，不是原始种子。这一步写错就解不开。
 */
object ZipPassword {

    private const val SEED_START = 16
    private const val SEED_END = 144 // 排他上界：footer[16:144] == 128 字节

    private val SIG_ONE = "MSTCHINA".toByteArray(Charsets.US_ASCII)
    private val SIG_TWO = "EPLAT".toByteArray(Charsets.US_ASCII)

    /** 从尾部 336 字节推导密码；不是加密包返回 null。 */
    fun passwordFromFooter(footer: ByteArray): String? {
        if (footer.size < EtsConfig.ZIP_FOOTER_SIZE) return null
        val sigOne = regionEquals(footer, 0, SIG_ONE)
        val sigTwo = regionEquals(footer, 144, SIG_TWO)
        if (!sigOne && !sigTwo) return null
        val seed = footer.copyOfRange(SEED_START, SEED_END)
        val first = EtsSignature.md5Hex(seed).uppercase()
        val second = EtsSignature.md5Hex(first.toByteArray(Charsets.US_ASCII)).uppercase()
        return first + second
    }

    /** 加密包的「逻辑长度」：整包减去尾部签名块。 */
    fun logicalSize(totalSize: Long, footer: ByteArray): Long {
        val signed = isSignedFooter(footer)
        return if (signed) totalSize - EtsConfig.ZIP_FOOTER_SIZE else totalSize
    }

    fun isSignedFooter(footer: ByteArray): Boolean {
        if (footer.size < EtsConfig.ZIP_FOOTER_SIZE) return false
        return regionEquals(footer, 0, SIG_ONE) || regionEquals(footer, 144, SIG_TWO)
    }

    /** 从磁盘文件尾部推导密码，不把整包读进内存。 */
    fun passwordFromFile(file: File): String? {
        if (!file.exists() || file.length() < EtsConfig.ZIP_FOOTER_SIZE) return null
        val footer = readFooter(file)
        return passwordFromFooter(footer)
    }

    fun readFooter(file: File): ByteArray {
        if (file.length() < EtsConfig.ZIP_FOOTER_SIZE) return ByteArray(0)
        return java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(file.length() - EtsConfig.ZIP_FOOTER_SIZE)
            ByteArray(EtsConfig.ZIP_FOOTER_SIZE).also { raf.readFully(it) }
        }
    }

    /**
     * 解压试卷包。
     *
     * [keepJsonOnly] = true 时只落 .json（解析只需要 json，素材占 99.8% 的体积），
     * 与 client.py 的 skip_media 等价。返回解压目录。
     */
    fun extractZip(
        zip: File,
        destDir: File,
        password: String? = passwordFromFile(zip),
        keepJsonOnly: Boolean = true,
    ): File {
        destDir.mkdirs()
        val archive = try {
            ZipFile(zip, password?.toCharArray())
        } catch (exc: Exception) {
            throw EtsException("试卷包不是有效 ZIP：${ErrorMessages.explain(exc)}")
        }
        archive.setCharset(Charsets.UTF_8)
        try {
            for (header in archive.fileHeaders) {
                if (header.isDirectory) continue
                val name = header.fileName.replace('\\', '/')
                if (name.startsWith("/") || ".." in name.split("/")) continue
                if (keepJsonOnly && !name.lowercase().endsWith(".json")) continue
                val target = File(destDir, name)
                target.parentFile?.mkdirs()
                try {
                    archive.getInputStream(header).use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                } catch (exc: Exception) {
                    val text = exc.message.orEmpty().lowercase()
                    if ("password" in text || "encrypt" in text || "wrong" in text) {
                        throw EtsException("试卷包解密失败（密码推导不匹配或使用了不支持的加密格式）")
                    }
                    throw EtsException("解压成员 $name 失败：${ErrorMessages.explain(exc)}", cause = exc)
                }
            }
        } finally {
            runCatching { archive.close() }
        }
        return destDir
    }

    /** 把 fetch_zip_entries 的结果落到目录，返回写入字节数。 */
    fun writeEntries(entries: Map<String, ByteArray>, destDir: File): Long {
        var written = 0L
        entries.forEach { (rawName, data) ->
            val name = rawName.replace('\\', '/')
            if (name.startsWith("/") || ".." in name.split("/")) return@forEach
            val target = File(destDir, name)
            target.parentFile?.mkdirs()
            target.writeBytes(data)
            written += data.size
        }
        return written
    }

    private fun regionEquals(data: ByteArray, offset: Int, expected: ByteArray): Boolean {
        if (data.size < offset + expected.size) return false
        for (index in expected.indices) {
            if (data[offset + index] != expected[index]) return false
        }
        return true
    }
}
