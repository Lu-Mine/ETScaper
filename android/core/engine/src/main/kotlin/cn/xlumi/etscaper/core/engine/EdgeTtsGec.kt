package cn.xlumi.etscaper.core.engine

/**
 * `Sec-MS-GEC` 签名与握手常量（复刻 `edge_tts/drm.py` + `edge_tts/constants.py`）。
 *
 * `backend/ets100/tts.py` 自己没有签名代码：tts.py:70 只是 `edge_tts.Communicate(...)`，
 * DRM 签名、`Sec-MS-GEC-Version`、`speech.config`、SSML 帧全在被依赖的 `edge_tts` 包里。
 * 所以这里的行号指向 `drm.py` / `communicate.py`，括号里注明 tts.py 的调用点。
 *
 * 协议现状（实测，见 [EdgeTtsTest] 与 ANDROID.md §3.3 的不确定项）：
 * - 老版本 edge-tts 的 token 是「Windows file time 取整后拼 DRM key 直接 SHA-256」的
 *   64 位大写 hex，配 `Sec-MS-GEC-Version: 1-130.0.2849.68`；**现在这套会被 403**。
 * - 现行 token 是 `<16 hex>-<64 hex>`（drm.py:461-484）：前段 CS64 摘要、后段一个改造过的
 *   SHA-256（drm.py:186-402），输入都是 `"<ticks><DRM key>"`，版本号 `2-143.0.3650.75`。
 * - 时间以 300 秒为桶，同桶内 token 恒定，跨桶即失效。
 */
internal object EdgeTtsGec {

    /** edge-tts 的 DRM key（constants.py:4）。 */
    const val TRUSTED_CLIENT_TOKEN: String = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"

    /** `Sec-MS-GEC-Version`，取自 constants.py:11-13（`2-` + CHROMIUM_FULL_VERSION）。 */
    const val SEC_MS_GEC_VERSION: String = "2-143.0.3650.75"

    /** Chromium 主版本号，只用于 User-Agent（constants.py:12）。 */
    const val CHROMIUM_MAJOR_VERSION: String = "143"

    /** constants.py:18：Unix 时间到 Windows file time 的秒差。 */
    private const val WIN_EPOCH = 11_644_473_600.0

    /** drm.py:19：秒 → 100 纳秒 tick 的换算（`S_TO_NS / 100` == 1e7）。 */
    private const val S_TO_NS_DIV_100 = 1.0E7

    /** drm.py:480：时间按 300 秒取整。 */
    private const val TICK_GRANULARITY = 300.0

    private const val MASK = 0xFFFFFFFFL

    @Volatile
    private var memoKey: String? = null

    @Volatile
    private var memo: String? = null

    private val memoLock = Any()

    /**
     * 生成 `Sec-MS-GEC`（drm.py:461-484 的 `generate_sec_ms_gec_v2`）。
     *
     * 逐位复刻的关键是浮点口径：Python 全程 float 运算，`ticks *= S_TO_NS / 100` 之后
     * 是 1.29e17 量级，早已超过 2^53，但该值在 double 里必然是整数，
     * `f"{ticks:.0f}"` 等价于取这个整数本身。这里用 [formatZeroDecimals] 走同一条路。
     *
     * @param unixSeconds 秒级时间戳；当前时间由 [EdgeTts] 的 `clock` 注入。
     */
    fun token(unixSeconds: Double): String {
        val ticks = ticksString(unixSeconds)
        // drm.py:453 `_token_hash` 带 lru_cache(maxsize=1)：同一 5 分钟桶内只算一次。
        synchronized(memoLock) {
            val cached = memo
            if (memoKey == ticks && cached != null) return cached
        }
        val hashed = tokenHash((ticks + TRUSTED_CLIENT_TOKEN).toByteArray(Charsets.US_ASCII))
        val value = "${hashed.first}-${hashed.second}"
        synchronized(memoLock) {
            memoKey = ticks
            memo = value
        }
        return value
    }

    /** ticks 口径（drm.py:476-482）：`(unix + WIN_EPOCH)` 按 300 秒取整，再换成 100 纳秒。 */
    internal fun ticksString(unixSeconds: Double): String {
        var ticks = unixSeconds
        ticks += WIN_EPOCH
        ticks -= ticks % TICK_GRANULARITY
        ticks *= S_TO_NS_DIV_100
        return formatZeroDecimals(ticks)
    }

    /** drm.py:587-594：`secrets.token_hex(16).upper()`，握手时塞进 `Cookie: muid=...;`。 */
    fun muid(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_UPPER[v ushr 4]).append(HEX_UPPER[v and 0x0F])
        }
        return sb.toString()
    }

    /** communicate.py:102-109：不带连字符的 uuid4。 */
    fun connectionId(): String = java.util.UUID.randomUUID().toString().replace("-", "")

    /**
     * `f"{value:.0f}"` 的等价实现：按 double 的**精确二进制值**、半偶舍入到 0 位小数。
     *
     * Python 的 `.0f` 对 double 的精确值做十进制舍入；Java 的 `%.0f` 是 HALF_UP。
     * 在 1e17 量级上两者没有差别（超过 2^53 的 double 本身已是整数），这里不赌口径，
     * 直接用 `BigDecimal(double)` 的精确展开 + HALF_EVEN。
     */
    internal fun formatZeroDecimals(value: Double): String =
        java.math.BigDecimal(value).setScale(0, java.math.RoundingMode.HALF_EVEN).toPlainString()

    /** drm.py:453-458：`(cs64, sha256)` 两段大写 hex。 */
    internal fun tokenHash(data: ByteArray): Pair<String, String> {
        val digest = sha256Digest(data)
        val cs64 = cs64Digest(data, digest)
        return leHexUpper(cs64.first, cs64.second) to hexUpper(digest)
    }

    private fun hexUpper(data: ByteArray): String {
        val sb = StringBuilder(data.size * 2)
        for (b in data) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_UPPER[v ushr 4]).append(HEX_UPPER[v and 0x0F])
        }
        return sb.toString()
    }

    /** drm.py:457：`struct.pack("<II", a, b).hex().upper()`，即两个小端字拼 hex。 */
    private fun leHexUpper(a: Long, b: Long): String {
        val sb = StringBuilder(16)
        for (word in longArrayOf(a, b)) {
            for (shift in intArrayOf(0, 8, 16, 24)) {
                val v = ((word ushr shift) and 0xFF).toInt()
                sb.append(HEX_UPPER[v ushr 4]).append(HEX_UPPER[v and 0x0F])
            }
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------------
    // CS64（drm.py:405-450）
    // ---------------------------------------------------------------------

    /** drm.py:405-450：把 data 与 digest 混成两个 32 位字。全程 32 位模运算。 */
    internal fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<Long, Long> {
        val keyA = leWord(digest, 0) or 1L
        val keyB = leWord(digest, 4) or 1L
        val factors = longArrayOf((keyA * CS64_FACTOR) and MASK, (keyB * CS64_FACTOR) and MASK)

        val terms = ArrayList<Long>(32)
        val offsets = ArrayList<Long>(32)
        for (index in CS64_COEFFICIENTS.indices) {
            val coefficient = CS64_COEFFICIENTS[index]
            terms.add((coefficient * factors[index % 2]) and MASK)
            offsets.add(CS64_OFFSETS[index])
        }

        val words = wordsLe4Even(byteArrayOf(0) + data)
        for (index in words.indices) {
            val word = words[index]
            val even = index % 2 == 0
            var term = word * (if (even) keyA else keyB)
            var offset = rol16(word) * (if (even) 0xEF0569FBL else 0xC31713DBL)
            if (index == 0) {
                term += CS64_ADJUSTMENT0 * factors[0]
                offset += CS64_ADJUSTMENT1
            }
            terms.add(term and MASK)
            offsets.add(offset and MASK)
        }

        var swapAcc = 0L
        var swapLast = 0L
        var state = 0L
        var acc = 0L
        var index = 0
        while (index < terms.size) {
            val x = terms[index]
            val y = terms[index + 1]

            var t = rol16((offsets[index] + x) and MASK)
            var q = (t * 0x76F50F34L) and MASK
            swapAcc = (swapAcc + ((rol16(q) * 0xC3EFEA97L + q) and MASK)) and MASK

            t = rol16((offsets[index + 1] + y) and MASK)
            q = (t * 0x1881CE3CL) and MASK
            swapLast = (rol16(q) * 0x35BD1EC9L + q) and MASK
            swapAcc = (swapAcc + swapLast) and MASK

            state = (state * keyA + x) and MASK
            state = (rol16(state) * 0xCF98B111L) and MASK
            state = (rol16(state) * 0x87085B9FL) and MASK
            state = (rol16(state) * 0x12CEB96DL) and MASK
            state = (rol16(state) * 0x257E1D83L) and MASK
            acc = (acc + state) and MASK

            t = (state * keyB + y) and MASK
            t = (rol16(t) * 0xA27416F5L) and MASK
            t = (rol16(t) * 0xD38396FFL) and MASK
            state = (rol16((rol16(t) * 0x7C932B89L) and MASK) * 0xBFA49F69L) and MASK
            acc = (acc + state) and MASK

            index += 2
        }
        return (swapLast xor state) to (swapAcc xor acc)
    }

    /** drm.py:155-158：32 位左循环移 16 位。 */
    private fun rol16(value: Long): Long = ((value shl 16) or (value ushr 16)) and MASK

    /** drm.py:161-169：小端 32 位字切分，补零到偶数个。 */
    internal fun wordsLe4Even(data: ByteArray): LongArray {
        val padded = data.copyOf(data.size + ((4 - data.size % 4) % 4))
        if (padded.isEmpty()) return LongArray(0)
        val count = padded.size / 4
        val words = LongArray(count)
        for (i in 0 until count) words[i] = leWord(padded, i * 4)
        return if (count % 2 == 1) words + 0L else words
    }

    private fun leWord(data: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 3 downTo 0) v = (v shl 8) or (data[offset + i].toLong() and 0xFF)
        return v and MASK
    }

    // ---------------------------------------------------------------------
    // 改造过的 SHA-256（drm.py:21-402）
    //
    // 不是标准 SHA-256：初始状态、第 15 项轮常量、两处 sigma 修正值都被改过，
    // 摘要与 hashlib.sha256 不同（实测不等），所以必须逐位移植，不能换成 MessageDigest。
    // ---------------------------------------------------------------------

    /** drm.py:388-402。 */
    internal fun sha256Digest(data: ByteArray): ByteArray {
        require(data.size >= 7) { "Token salt must contain at least seven bytes" }
        val length = 57 + data.size
        val tailLen = ((55 - length) % 64 + 64) % 64
        val padded = ByteArray((data.size - 7) + 1 + tailLen + 8)
        System.arraycopy(data, 7, padded, 0, data.size - 7)
        padded[data.size - 7] = 0x80.toByte()
        writeBe64(padded, padded.size - 8, length.toLong() * 8)

        var state = sha256Init(data)
        val words = LongArray(64)
        var offset = 0
        while (offset < padded.size) {
            for (i in 0 until 16) words[i] = beWord(padded, offset + i * 4)
            expandSchedule(words, 16)
            val working = sha256Rounds(state, words, 0)
            state = LongArray(8) { (state[it] + working[it]) and MASK }
            offset += 64
        }
        val out = ByteArray(32)
        for (i in 0 until 8) writeBe32(out, i * 4, state[i])
        return out
    }

    /** drm.py:349-385：用 data 前 7 字节预置的初始状态。 */
    private fun sha256Init(data: ByteArray): LongArray {
        val words = LongArray(64)
        words[14] = ((data[0].toLong() and 0xFF) shl 16) or
            ((data[1].toLong() and 0xFF) shl 8) or
            (data[2].toLong() and 0xFF)
        words[15] = beWord(data, 3)

        for (index in 16 until 30) {
            var value = SHA256_SCHEDULE[index - 16]
            if (index - 2 >= 14) {
                val s1 = sigma1(words[index - 2])
                value += if (index == 16) s1 xor SIGMA1_ADJUSTMENT else s1
            }
            if (index - 7 >= 14) value += words[index - 7]
            if (index - 15 >= 14) {
                val s0 = sigma0(words[index - 15])
                value += if (index == 29) s0 xor SIGMA0_ADJUSTMENT else s0
            }
            words[index] = value and MASK
        }

        words[30] = (sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
            SHA256_ADJUSTMENT - ROUND_CONSTANTS[14]) and MASK

        expandSchedule(words, 31)
        val working = sha256Rounds(SHA256_STATE, words, 14)
        return LongArray(8) { (SHA256_INITIAL[it] + working[it]) and MASK }
    }

    /** drm.py:338-346：消息扩展。 */
    private fun expandSchedule(words: LongArray, firstWord: Int) {
        for (index in firstWord until 64) {
            val x = words[index - 2]
            val y = words[index - 15]
            val s1 = (x ushr 17) xor (x shl 15) xor (x ushr 19) xor (x shl 13) xor (x ushr 10)
            val s0 = (y ushr 7) xor (y shl 25) xor (y ushr 18) xor (y shl 14) xor (y ushr 3)
            words[index] = (s1 + words[index - 7] + s0 + words[index - 16]) and MASK
        }
    }

    /** drm.py:186-335：64 轮压缩，可从中途（firstRound = 14）接手。 */
    private fun sha256Rounds(state: LongArray, words: LongArray, firstRound: Int): LongArray {
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        val constants = if (firstRound == 14) BLOCK_CONSTANTS else ROUND_CONSTANTS
        val aligned = minOf(64, ((firstRound + 7) / 8) * 8)

        // drm.py:199-213：从中途接手的 0~7 轮，逐轮滚动全部八个寄存器。
        for (index in firstRound until aligned) {
            val t1 = h + sigmaE(e) + (g xor (e and (f xor g))) + constants[index] + words[index]
            val t2 = sigmaA(a) + ((a and b) or (c and (a or b)))
            val nextA = (t1 + t2) and MASK
            val nextE = (d + t1) and MASK
            val oldA = a
            val oldB = b
            val oldC = c
            val oldF = e
            val oldG = f
            val oldH = g
            a = nextA
            b = oldA
            c = oldB
            d = oldC
            e = nextE
            f = oldF
            g = oldG
            h = oldH
        }

        // drm.py:214-334：每 8 轮只更新两个寄存器、靠表达式错位取代整体搬移。
        var index = aligned
        while (index < 64) {
            val t1 = h + sigmaE(e) + (g xor (e and (f xor g))) + constants[index] + words[index]
            d = (d + t1) and MASK
            h = (t1 + sigmaA(a) + ((a and b) or (c and (a or b)))) and MASK

            val t2 = g + sigmaE(d) + (f xor (d and (e xor f))) + constants[index + 1] + words[index + 1]
            c = (c + t2) and MASK
            g = (t2 + sigmaA(h) + ((h and a) or (b and (h or a)))) and MASK

            val t3 = f + sigmaE(c) + (e xor (c and (d xor e))) + constants[index + 2] + words[index + 2]
            b = (b + t3) and MASK
            f = (t3 + sigmaA(g) + ((g and h) or (a and (g or h)))) and MASK

            val t4 = e + sigmaE(b) + (d xor (b and (c xor d))) + constants[index + 3] + words[index + 3]
            a = (a + t4) and MASK
            e = (t4 + sigmaA(f) + ((f and g) or (h and (f or g)))) and MASK

            val t5 = d + sigmaE(a) + (c xor (a and (b xor c))) + constants[index + 4] + words[index + 4]
            h = (h + t5) and MASK
            d = (t5 + sigmaA(e) + ((e and f) or (g and (e or f)))) and MASK

            val t6 = c + sigmaE(h) + (b xor (h and (a xor b))) + constants[index + 5] + words[index + 5]
            g = (g + t6) and MASK
            c = (t6 + sigmaA(d) + ((d and e) or (f and (d or e)))) and MASK

            val t7 = b + sigmaE(g) + (a xor (g and (h xor a))) + constants[index + 6] + words[index + 6]
            f = (f + t7) and MASK
            b = (t7 + sigmaA(c) + ((c and d) or (e and (c or d)))) and MASK

            val t8 = a + sigmaE(f) + (h xor (f and (g xor h))) + constants[index + 7] + words[index + 7]
            e = (e + t8) and MASK
            a = (t8 + sigmaA(b) + ((b and c) or (d and (b or c)))) and MASK

            index += 8
        }
        return longArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun sigmaE(x: Long): Long = rotr(x, 6) xor rotr(x, 11) xor rotr(x, 25)

    private fun sigmaA(x: Long): Long = rotr(x, 2) xor rotr(x, 13) xor rotr(x, 22)

    private fun rotr(x: Long, n: Int): Long = ((x ushr n) or (x shl (32 - n))) and MASK

    /** drm.py:172-177。 */
    private fun sigma0(value: Long): Long =
        ((value ushr 7) xor (value shl 25) xor (value ushr 18) xor (value shl 14) xor (value ushr 3)) and MASK

    /** drm.py:179-183。 */
    private fun sigma1(value: Long): Long =
        ((value ushr 17) xor (value shl 15) xor (value ushr 19) xor (value shl 13) xor (value ushr 10)) and MASK

    private fun beWord(data: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 4) v = (v shl 8) or (data[offset + i].toLong() and 0xFF)
        return v and MASK
    }

    private fun writeBe32(out: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 4) {
            out[offset + i] = ((value ushr (24 - i * 8)) and 0xFF).toByte()
        }
    }

    private fun writeBe64(out: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            out[offset + i] = ((value ushr (56 - i * 8)) and 0xFF).toByte()
        }
    }

    private val HEX_UPPER = "0123456789ABCDEF".toCharArray()

    // drm.py:21-32 / 33-42 / 43-58
    private val SHA256_INITIAL = longArrayOf(
        0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
        0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L,
    )
    private val SHA256_STATE = longArrayOf(
        0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
        0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L,
    )
    private val SHA256_SCHEDULE = longArrayOf(
        0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL, 0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L,
        0xF9E70AB6L, 0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L, 0xD258B060L, 0x72766564L,
    )

    // drm.py:59-124
    private val ROUND_CONSTANTS = longArrayOf(
        0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L, 0x3956C25BL, 0x59F111F1L, 0x923F82A4L,
        0xAB1C5ED5L, 0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L, 0x72BE5D74L, 0x80DEB1FEL,
        0x9BDC06A7L, 0xC19BF174L, 0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL, 0x2DE92C6FL,
        0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL, 0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L,
        0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L, 0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL,
        0x53380D13L, 0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L, 0xA2BFE8A1L, 0xA81A664BL,
        0xC24B8B70L, 0xC76C51A3L, 0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L, 0x19A4C116L,
        0x1E376C08L, 0x2748774CL, 0x34B0BCB5L, 0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
        0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L, 0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L,
        0xC67178F2L,
    )

    /** drm.py:125-128：第 15 项（index 14）被换成 `_SHA256_ADJUSTMENT`。 */
    private val BLOCK_CONSTANTS = LongArray(64) {
        if (it == 14) SHA256_ADJUSTMENT else ROUND_CONSTANTS[it]
    }

    private const val SHA256_ADJUSTMENT = 0xC9DC06A7L
    private const val SIGMA0_ADJUSTMENT = 0x059C0B80L
    private const val SIGMA1_ADJUSTMENT = 0x000B92C0L

    // drm.py:132-150
    private val CS64_COEFFICIENTS = longArrayOf(
        0xE82E91B1L, 0x44DE24C6L, 0x3BEB65BCL, 0xC89C5933L, 0x8D1EC211L, 0x314EF5D5L, 0xE92491B1L,
        0xF0A5B9D5L, 0x06064CF3L, 0xDA79FA60L, 0xBED20560L, 0x89F9C9F8L, 0x35FA38C6L, 0xCB49E3C6L,
    )
    private val CS64_OFFSETS = longArrayOf(
        0xB32700D0L, 0x88DFF51DL, 0x29514038L, 0xB328CBDFL, 0xD405B4D5L, 0x26E55F3CL, 0x607801C6L,
        0x82B2C1FBL, 0xFA51A3DAL, 0x207CC464L, 0x3C3C74F3L, 0xD2D14B61L, 0xBB04A2C1L, 0xC5626167L,
    )
    private const val CS64_FACTOR = 0x82893933L
    private const val CS64_ADJUSTMENT0 = 0xF2F90B1AL
    private const val CS64_ADJUSTMENT1 = 0x0B1A0000L
}
