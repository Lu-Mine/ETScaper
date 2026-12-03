package cn.xlumi.etscaper.core.engine

import cn.xlumi.etscaper.core.auth.TokenLock
import cn.xlumi.etscaper.core.model.ErrorMessages
import cn.xlumi.etscaper.core.model.EtsException
import cn.xlumi.etscaper.core.model.Homework
import cn.xlumi.etscaper.core.model.LoginRequiredException
import cn.xlumi.etscaper.core.model.Paper
import cn.xlumi.etscaper.core.model.Question
import cn.xlumi.etscaper.core.model.SubmittedRecord
import cn.xlumi.etscaper.core.model.TaskCancelledException
import cn.xlumi.etscaper.core.model.TaskProgress
import cn.xlumi.etscaper.core.paper.PaperParser
import cn.xlumi.etscaper.core.protocol.CdnDownloader
import cn.xlumi.etscaper.core.protocol.EtsClient
import cn.xlumi.etscaper.core.protocol.EtsConfig
import cn.xlumi.etscaper.core.protocol.EtsSignature
import cn.xlumi.etscaper.core.protocol.RangeUnavailable
import cn.xlumi.etscaper.core.protocol.RemoteZip
import cn.xlumi.etscaper.core.protocol.ZipPassword
import cn.xlumi.etscaper.core.protocol.arrOrEmpty
import cn.xlumi.etscaper.core.protocol.doubleAt
import cn.xlumi.etscaper.core.protocol.intAt
import cn.xlumi.etscaper.core.protocol.obj
import cn.xlumi.etscaper.core.protocol.strAt
import cn.xlumi.etscaper.core.scoring.OfficialRes
import cn.xlumi.etscaper.core.scoring.OfficialResData
import cn.xlumi.etscaper.core.scoring.ScoreAllocator
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.random.Random

// ---------------------------------------------------------------------------
// 运行期小对象（对齐 engine.py:61-93 的 dataclass）
// ---------------------------------------------------------------------------

/** 各步骤共用的依赖。 */
internal data class EngineDeps(
    val client: EtsClient,
    val tokenLock: TokenLock,
    val workDir: File,
    val downloader: CdnDownloader,
)

/** 对齐 engine.py:61 的 Session。 */
internal data class Session(val token: String, val parentId: String)

/** 对齐 engine.py:67 的 OfficialSnapshot。 */
internal data class OfficialSnapshot(
    val totalPoint: Double = 0.0,
    val scoreRows: List<JsonObject> = emptyList(),
    val pointBefore: Double? = null,
)

/** 对齐 engine.py:74 的 Readback。 */
internal data class Readback(
    val useTime: Int? = null,
    val submitTime: String? = null,
    val point: Double? = null,
)

/** 对齐 engine.py:81 的 FullPoints。 */
internal data class FullPoints(
    val total: Double,
    val points: List<Double>,
    val orders: List<Int>,
)

/** 对齐 engine.py:88 的 Ledger。 */
internal data class Ledger(
    val total: Double,
    val iseContributions: List<Double>,
    val recordedContributions: List<Double>,
)

/** 一份资源包的结构信息（对齐 engine.py:1571-1573 的 `_packages` 行）。 */
internal data class PackageInfo(
    val dir: String,
    val structure: String,
    val entityId: String,
)

/** 下载 + 解析的产物。[unparsedPackages] 给缺题对账用（engine.py:689）。 */
internal data class PaperFetchResult(
    val paper: Paper,
    val packages: List<PackageInfo>,
    val contentsTotal: Int,
    val unparsedPackages: List<String>,
)

/** 官方模板探针结果：原始 res.json + 解析后的分值表（engine.py:208-241）。 */
internal data class OfficialProbe(
    val resJson: JsonObject?,
    val data: OfficialResData?,
)

// ---------------------------------------------------------------------------
// 常量（对齐 engine.py:28-45）
// ---------------------------------------------------------------------------

internal const val OFFICIAL_ABS_TOLERANCE = 0.05
internal const val OFFICIAL_PERCENT_TOLERANCE = 2.0
internal const val OFFICIAL_MISMATCH_MATERIAL = 0.5

/** 两种计分口径的偏差容忍度（Tech.md §6.3：偏差 > 0.011 取小上报）。 */
internal const val LEDGER_DRIFT_TOLERANCE = 0.011

// ---------------------------------------------------------------------------
// 进度 / 取消 / 杂项
// ---------------------------------------------------------------------------

/** Python 的 stage(index, percent, label, current, total)：percent 在这里折成 stage/current。 */
internal fun stageOf(
    index: Int,
    label: String,
    current: Int = 0,
    total: Int = 0,
): TaskProgress = TaskProgress(
    stage = (index + 1).coerceIn(1, AutoCompleteEngine.STAGE_LABELS.size),
    stageCount = AutoCompleteEngine.STAGE_LABELS.size,
    label = label,
    current = current,
    total = total,
)

/**
 * 取消检查点（对齐 engine.py:153-158 `check_cancel`）。
 *
 * 同时看两件事：协程取消（ensureActive）与调用方传进来的 [CdnDownloader.CancellationSignal]。
 * 两者都翻成 [TaskCancelledException]，与 Python 的 `TaskCancelled` 等价。
 */
internal suspend fun checkpoint(
    cancelled: CdnDownloader.CancellationSignal?,
    where: String,
) {
    coroutineContext.ensureActive()
    if (cancelled?.isCancelled() == true) throw TaskCancelledException("任务已终止（$where）")
}

/** 逐题阶段的取消点：把「已提交 N/M 题、未上报总分」写进异常文案（engine.py:985-992）。 */
internal suspend fun checkpoint(
    cancelled: CdnDownloader.CancellationSignal?,
    where: String,
    synced: Int,
    total: Int,
) {
    coroutineContext.ensureActive()
    if (cancelled?.isCancelled() == true) {
        throw TaskCancelledException("任务已终止（$where）：已提交 $synced/$total 题，未上报总分")
    }
}

/** 下载进度节流：0.08 秒一条，末包强制发（对齐 engine.py:1289-1291 / 1450-1452）。 */
internal class ProgressThrottle(private val minNanos: Long = 80_000_000L) {
    private var last = 0L

    fun allowed(force: Boolean): Boolean {
        val now = System.nanoTime()
        if (force || now - last >= minNanos) {
            last = now
            return true
        }
        return false
    }
}

/** 对齐 engine.py:1250-1256 `_fmt_bytes`。 */
internal fun formatBytes(num: Long): String = when {
    num < 1024 -> "$num B"
    num < 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f KB", num / 1024.0)
    else -> String.format(java.util.Locale.US, "%.2f MB", num / (1024.0 * 1024.0))
}

/** 对齐 `datetime.now().strftime("%Y-%m-%d %H:%M:%S")`（engine.py:1012 / 1239）。 */
internal fun nowText(): String =
    LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))

/** 对齐 engine.py:973：`f"{int(time.time()*1000)}{random.randint(0,9999):04d}"`。 */
internal fun buildSeqId(): String =
    System.currentTimeMillis().toString() + Random.nextInt(0, 10000).toString().padStart(4, '0')

/** 对齐 engine.py:1626-1631 `_homework_id_value`：能转 int 就转，转不了留字符串。 */
internal fun homeworkIdValue(value: String): Any = value.trim().toIntOrNull() ?: value

/** 对齐 engine.py:1732-1733 `round4`。 */
internal fun round4(value: Double): Double = floor(value * 10000.0 + 0.5) / 10000.0

/**
 * 对齐 engine.py:100-102 `round2`：四舍五入远离零，实现落在 [ScoreAllocator.round2]。
 *
 * 本模块的所有分值都走这一个入口，避免 engine 侧再写一份舍入。
 */
internal fun round2(value: Double): Double = ScoreAllocator.round2(value)

internal fun randomHex(bytes: Int): String {
    val data = ByteArray(bytes).also { Random.nextBytes(it) }
    val out = StringBuilder(bytes * 2)
    for (byte in data) {
        val value = byte.toInt() and 0xFF
        out.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
    }
    return out.toString()
}

private const val HEX = "0123456789abcdef"

/** JsonElement 的宽松双精度取值；null / 非数字返回 null（对齐 engine.py:109-116）。 */
internal fun JsonElement?.doubleOrNullLoose(): Double? = when (this) {
    null, JsonNull -> null
    is JsonPrimitive -> content.toDoubleOrNull()
    else -> null
}

// ---------------------------------------------------------------------------
// 会话与请求（对齐 engine.py:164-202）
// ---------------------------------------------------------------------------

/**
 * 对齐 engine.py:164-171 `resolve_session`。
 *
 * Python 读 `state.token` / `state.parent_account_id`；Kotlin 读 [TokenLock.current]，
 * 由 data 层在登录 / 选账号后写进去。
 */
internal fun resolveSession(tokenLock: TokenLock): Session {
    val session = tokenLock.current
    if (session.token.isEmpty()) {
        throw EtsException("尚未登录 e 听说账号", EtsException.Kind.AUTH)
    }
    if (session.parentAccountId.isEmpty()) {
        throw EtsException("尚未获取 parent_account_id（请先登录）", EtsException.Kind.AUTH)
    }
    return Session(token = session.token, parentId = session.parentAccountId)
}

/**
 * 对齐 engine.py:197-202 `_call`：发请求，`20004` 时用新 token 重发一次。
 *
 * Kotlin 侧这段在 [TokenLock.withToken] 里做完（先 refreshToken，再 loginWithFallback），
 * 所以这里只负责把 common_params 和业务参数拼起来。
 */
internal suspend fun callApi(
    deps: EngineDeps,
    route: String,
    extra: Map<String, JsonElement> = emptyMap(),
): JsonObject = deps.tokenLock.withToken { token ->
    deps.client.post(route, deps.client.commonParams(token) + extra)
}

// ---------------------------------------------------------------------------
// 官方数据探针（对齐 engine.py:208-294）
// ---------------------------------------------------------------------------

/**
 * 官方模板探针：`paper_result.res_json` 命中就不发请求；否则退到 `m/homework/struct`
 * 找 `template_url`，下载模板包再取 `res.json`（engine.py:208-241）。
 */
internal suspend fun probeOfficialRes(
    deps: EngineDeps,
    homework: Homework,
    baseUrl: String,
    paperResJson: JsonObject?,
    cancelled: CdnDownloader.CancellationSignal?,
): OfficialProbe {
    if (paperResJson != null) {
        OfficialRes.parse(paperResJson)?.let { return OfficialProbe(paperResJson, it) }
    }
    val body = try {
        callApi(
            deps,
            "m/homework/struct",
            EtsSignature.paramsOf(
                "homework_id" to homeworkIdValue(homework.id),
                "resource_id" to homework.resourceId,
                "parent_account_id" to deps.tokenLock.current.parentAccountId,
            ),
        )
    } catch (exc: TaskCancelledException) {
        throw exc
    } catch (exc: Exception) {
        // 拿不到模板不是致命错误：分值会退回「卷面分摊平」口径（engine.py:223-224）。
        return OfficialProbe(null, null)
    }
    val struct = findStructDict(body) ?: return OfficialProbe(null, null)
    val templateUrl = struct.strAt("template_url").ifEmpty { struct.strAt("url") }
    if (templateUrl.isEmpty()) return OfficialProbe(null, null)

    val dest = File(deps.workDir, "template")
    val resJson = try {
        dest.deleteRecursively()
        fetchPackage(
            deps = deps,
            url = CdnDownloader.resolveCdnUrl(EtsConfig.CDN_BASE_URL, templateUrl),
            dest = dest,
            cancelled = cancelled,
        )
        findResJson(dest)
    } catch (exc: TaskCancelledException) {
        throw exc
    } catch (exc: LoginRequiredException) {
        // 对齐 `except Ets100Error`：AutoCompleteError（重登失败）也是 Ets100Error 的子类
        return OfficialProbe(null, null)
    } catch (exc: EtsException) {
        return OfficialProbe(null, null)
    } ?: return OfficialProbe(null, null)
    return OfficialProbe(resJson, OfficialRes.parse(resJson))
}

/** 对齐 engine.py:1634-1654 `_parse_struct_dict`：递归找第一个带模板地址的对象。 */
internal fun findStructDict(body: JsonObject): JsonObject? {
    for (key in listOf("struct", "data", "contents", "sets", "paper")) {
        when (val value = body[key]) {
            is JsonObject -> {
                if (value.strAt("template_url").isNotEmpty() || value.strAt("url").isNotEmpty()) {
                    return value
                }
                findStructDict(value)?.let { return it }
            }
            is JsonArray -> {
                for (item in value) {
                    val obj = item as? JsonObject ?: continue
                    if (obj.strAt("template_url").isNotEmpty() || obj.strAt("url").isNotEmpty()) {
                        return obj
                    }
                    findStructDict(obj)?.let { return it }
                }
            }
            else -> Unit
        }
    }
    if (body.strAt("template_url").isNotEmpty() || body.strAt("url").isNotEmpty()) return body
    return null
}

/** 对齐 engine.py:1657-1665 `_find_res_json`：深度遍历找第一个 res.json。 */
internal fun findResJson(root: File): JsonObject? {
    if (!root.exists()) return null
    val queue = ArrayDeque<File>()
    queue.add(root)
    while (queue.isNotEmpty()) {
        val dir = queue.removeFirst()
        val candidate = File(dir, "res.json")
        if (candidate.isFile) {
            val parsed = runCatching {
                EtsSignature.JSON.parseToJsonElement(candidate.readText())
            }.getOrNull()
            if (parsed is JsonObject) return parsed
        }
        dir.listFiles()?.filter { it.isDirectory }?.forEach { queue.add(it) }
    }
    return null
}

/** 官方记录快照（对齐 engine.py:243-267 `read_official_snapshot`）。 */
internal suspend fun readOfficialSnapshot(
    deps: EngineDeps,
    homeworkId: Any,
    resourceId: String,
): OfficialSnapshot {
    val body = try {
        callApi(
            deps,
            "m/homework/info",
            EtsSignature.paramsOf(
                "version" to "2",
                "homework_id" to homeworkId,
                "resource_id" to resourceId.ifEmpty { "58" },
                "parent_account_id" to deps.tokenLock.current.parentAccountId,
            ),
        )
    } catch (exc: TaskCancelledException) {
        throw exc
    } catch (exc: LoginRequiredException) {
        return OfficialSnapshot()
    } catch (exc: EtsException) {
        return OfficialSnapshot()
    }
    val rows = body["score"].arrOrEmpty().mapNotNull { it as? JsonObject }
    return OfficialSnapshot(
        totalPoint = body.doubleAt("total_point"),
        scoreRows = rows,
        pointBefore = body["point"]?.doubleOrNullLoose(),
    )
}

/** 提交后回读（对齐 engine.py:269-294 `read_homework_info`）。 */
internal suspend fun readHomeworkInfo(
    deps: EngineDeps,
    homeworkId: Any,
    resourceId: String,
): Readback {
    val body = try {
        callApi(
            deps,
            "m/homework/info",
            EtsSignature.paramsOf(
                "version" to "2",
                "homework_id" to homeworkId,
                "resource_id" to resourceId,
                "parent_account_id" to deps.tokenLock.current.parentAccountId,
            ),
        )
    } catch (exc: TaskCancelledException) {
        throw exc
    } catch (exc: LoginRequiredException) {
        return Readback()
    } catch (exc: EtsException) {
        return Readback()
    }
    val useTime = body.intAt("use_time").takeIf { it != 0 }
        ?: body.intAt("submit_use_time").takeIf { it != 0 }
        ?: body.intAt("homework_use_time").takeIf { it != 0 }
    return Readback(
        useTime = useTime,
        submitTime = body.strAt("submit_time").ifEmpty { null },
        point = body["point"]?.doubleOrNullLoose(),
    )
}

// ---------------------------------------------------------------------------
// 分值归一（对齐 engine.py:300-403）
// ---------------------------------------------------------------------------

/**
 * 逐题满分归一（engine.py:300-365 `normalize_full_points`）。
 *
 * 口径优先级：官方 res.json 映射 → 官方 info 的 `total_point` → 解析出的题面分之和
 * → 原始卷面分 → 北京 40 / 其它 30 的保底值。客观题不参与摊平后的「半对」。
 */
internal fun normalizeFullPoints(
    questions: List<Question>,
    official: OfficialResData?,
    snapshot: OfficialSnapshot,
    rawPaperPoint: Double,
    isPkOrVocab: Boolean,
    isBeijing: Boolean,
): FullPoints {
    val count = questions.size
    var points: List<Double> = questions.map { question ->
        var value = question.point
        if (value <= 0.0 || abs(value - 100.0) < 0.01) value = 1.0
        round2(value)
    }

    val sumQuestionsPoint = round2(points.sum())
    var paperTotal: Double = when {
        isPkOrVocab -> 100.0
        snapshot.totalPoint > 0.0 -> round2(snapshot.totalPoint)
        sumQuestionsPoint > 0.0 -> sumQuestionsPoint
        rawPaperPoint > 0.0 && abs(rawPaperPoint - 100.0) >= 0.01 -> rawPaperPoint
        isBeijing -> 40.0
        else -> 30.0
    }

    val mapping = OfficialRes.mapToQuestions(official, questions)
    var orders = mapping.orders
    if (mapping.mode == "section_scaled" && orders.isNotEmpty()) orders = emptyList()

    if (mapping.available && mapping.points.isNotEmpty()) {
        points = mapping.points.map { round2(it) }
        val officialSum = round2(points.sum())
        if (officialSum > 0.0) {
            paperTotal = if (
                snapshot.totalPoint <= 0.0 ||
                abs(officialSum - round2(snapshot.totalPoint)) <= 0.01 ||
                mapping.legacyMatch
            ) {
                officialSum
            } else {
                round2(snapshot.totalPoint)
            }
        }
    } else if (count > 0 && paperTotal > 0.0) {
        val weights = if (snapshot.scoreRows.isNotEmpty()) {
            officialWeights(questions, snapshot.scoreRows)
        } else {
            points.map { if (it > 0.0) it else 1.0 }
        }
        val sumWeight = weights.sum().takeIf { it != 0.0 } ?: count.toDouble()
        val scale = paperTotal / sumWeight
        points = weights.map { round2(it * scale) }
        val diff = round2(paperTotal - points.sum())
        if (diff != 0.0 && points.isNotEmpty()) {
            points = points.toMutableList().also { it[it.lastIndex] = round2(it.last() + diff) }
        }
    }

    if (points.size != count) {
        points = questions.map { question ->
            round2(if (question.point > 0.0) question.point else 1.0)
        }
    }

    return FullPoints(
        total = round2(paperTotal),
        points = points,
        orders = if (orders.size == count) orders else emptyList(),
    )
}

/**
 * 官方 `score[]` 反推大题权重（engine.py:367-403 `official_weights`）。
 *
 * 同一 `entity_id` 的多行取 `standard_score / real_score` 的均值，再乘行数当作该节总分；
 * 节内每题均分这个总分。
 */
internal fun officialWeights(questions: List<Question>, rows: List<JsonObject>): List<Double> {
    val byEntity = LinkedHashMap<String, MutableList<JsonObject>>()
    for (row in rows) {
        val key = row.strAt("entity_id")
        byEntity.getOrPut(key) { ArrayList() }.add(row)
    }

    fun sectionWeight(entityId: String): Double {
        val sectionRows = byEntity[entityId] ?: return 0.0
        val values = ArrayList<Double>(sectionRows.size)
        for (row in sectionRows) {
            for (key in listOf("standard_score", "real_score")) {
                val value = row[key]?.doubleOrNullLoose() ?: continue
                if (value > 0.0) {
                    values.add(value)
                    break
                }
            }
        }
        if (values.isEmpty()) return 0.0
        return values.sum() / values.size * sectionRows.size
    }

    val sectionOf = questions.map { question ->
        question.entityId.ifEmpty { question.sectionCaption.ifEmpty { "sec${question.sectionOrder}" } }
    }
    val counts = LinkedHashMap<String, Int>()
    for (key in sectionOf) counts[key] = (counts[key] ?: 0) + 1

    val weightsBySection = LinkedHashMap<String, Double>()
    for ((key, value) in counts) {
        val weight = sectionWeight(key)
        weightsBySection[key] = if (weight > 0.0) weight / value else 1.0
    }
    return sectionOf.map { weightsBySection[it] ?: 1.0 }
}

// ---------------------------------------------------------------------------
// 账本与官方回读判定（对齐 engine.py:409-460）
// ---------------------------------------------------------------------------

/** 对齐 engine.py:409-420 `build_ledger`。 */
internal fun buildLedger(records: List<SubmittedRecord>, points: List<Double>): Ledger {
    val ise = ArrayList<Double>(records.size)
    val recorded = ArrayList<Double>(records.size)
    records.forEachIndexed { index, record ->
        val point = if (index < points.size) points[index] else record.point
        ise.add(ScoreAllocator.officialContribution(record.ise, point))
        recorded.add(min(max(0.0, point), max(0.0, record.awarded)))
    }
    return Ledger(total = round2(ise.sum()), iseContributions = ise, recordedContributions = recorded)
}

/**
 * 账本 → 上报分（对齐 engine.py:1111-1122）。
 *
 * `ise_contribs` 与 `recorded` 两种口径偏差 > 0.011 时取小上报（Tech.md §6.3）：
 * 宁可少报，也别让官方回读的分数低于我们声称的分数。
 */
internal fun resolveFinalScore(
    records: List<SubmittedRecord>,
    points: List<Double>,
    paperTotal: Double,
): Pair<Double, Double> {
    val ledger = buildLedger(records, points)
    val recordedTotal = round2(ledger.recordedContributions.sum())
    val drift = ledger.iseContributions.indices.maxOfOrNull { index ->
        abs(ledger.iseContributions[index] - ledger.recordedContributions[index])
    } ?: 0.0
    var finalScore = ledger.total
    if (drift > LEDGER_DRIFT_TOLERANCE) finalScore = min(finalScore, recordedTotal)
    return finalScore to min(paperTotal, finalScore)
}

/** 演练模式的逐题账本行（engine.py 无对应；dryRun 用同一份记录口径）。 */
internal fun plannedRecords(
    questions: List<Question>,
    iseScores: List<Double>,
    awardedScores: List<Double>,
    points: List<Double>,
): List<SubmittedRecord> = questions.mapIndexed { index, question ->
    SubmittedRecord(
        order = index + 1,
        entityId = question.entityId,
        syncOrder = 0,
        point = round2(points.getOrElse(index) { 0.0 }),
        ise = round2(iseScores.getOrElse(index) { 0.0 }),
        awarded = round2(awardedScores.getOrElse(index) { 0.0 }),
    )
}

/** 对齐 engine.py:422-436 `classify_official_readback`：判定官方回读是分数还是百分制。 */
internal fun classifyOfficialReadback(
    point: Double?,
    reported: Double,
    scoreRatePct: Double,
    paperTotal: Double,
): Pair<String?, Double?> {
    if (point == null) return null to null
    if (abs(point - reported) <= OFFICIAL_ABS_TOLERANCE) return "absolute" to point
    if (point >= 0.0 && point <= 100.0 && abs(point - scoreRatePct) <= OFFICIAL_PERCENT_TOLERANCE) {
        val absolute = if (paperTotal > 0.0) {
            floor(point * paperTotal / 100.0 * 1000.0 + 0.5) / 1000.0
        } else {
            null
        }
        return "percent" to absolute
    }
    return "unknown" to null
}

/** 对齐 engine.py:438-454 `official_minus_reported`。 */
internal fun officialMinusReported(
    unit: String?,
    point: Double?,
    absolutePoint: Double?,
    reported: Double,
    paperTotal: Double,
): Double? {
    if (point == null) return null
    if ((unit == "absolute" || unit == "percent") && absolutePoint != null) {
        return round((absolutePoint - reported) * 1000.0) / 1000.0
    }
    if (unit == "unknown") {
        val ceiling = max(paperTotal, reported)
        if (point >= 0.0 && point <= ceiling) return round((point - reported) * 1000.0) / 1000.0
    }
    return null
}

/** 对齐 engine.py:456-460 `shareable_retry`：只有「绝对分口径且明显偏低」才值得重报一次。 */
internal fun shareableRetry(unit: String?, delta: Double?, paperTotal: Double): Boolean {
    if (delta == null || unit == "percent") return false
    val material = max(OFFICIAL_MISMATCH_MATERIAL, 0.01 * paperTotal)
    return delta < -material
}

// ---------------------------------------------------------------------------
// 写接口（对齐 engine.py:834-1188 的各步 route / 参数）
// ---------------------------------------------------------------------------

/** `g/homework/checkstart`：只返回 `resource_id`，失败当没拿到（engine.py:834-850）。 */
internal suspend fun checkstart(deps: EngineDeps, homeworkId: Any): String {
    val body = try {
        callApi(deps, "g/homework/checkstart", EtsSignature.paramsOf("homework_id" to homeworkId))
    } catch (exc: TaskCancelledException) {
        throw exc
    } catch (exc: Exception) {
        return ""
    }
    return body.strAt("resource_id").ifEmpty { body.strAt("id") }
}

/** `g/homework/score-drop`：清旧分，`resource_id` / `seq_id` 一律置空（engine.py:857-871）。 */
internal suspend fun scoreDrop(deps: EngineDeps, homeworkId: Any) {
    try {
        callApi(
            deps,
            "g/homework/score-drop",
            EtsSignature.paramsOf(
                "homework_id" to homeworkId,
                "resource_id" to "",
                "seq_id" to "",
            ),
        )
    } catch (exc: TaskCancelledException) {
        throw exc
    } catch (exc: LoginRequiredException) {
        // 重登失败也只告警：这一步失败不影响后续步骤（Python 里 AutoCompleteError 同样被吞）
    } catch (exc: EtsException) {
        // 失败仅告警
    }
}

/** `g/set/ppr-res`：绑定题目顺序，batch 是 `[{entity_id, order}]`（engine.py:948-963）。 */
internal suspend fun pprRes(deps: EngineDeps, batch: List<Pair<String, Int>>) {
    val payload = buildJsonArray {
        batch.forEach { (entityId, order) ->
            add(
                buildJsonObject {
                    put("entity_id", entityId)
                    put("order", order)
                },
            )
        }
    }
    try {
        callApi(deps, "g/set/ppr-res", EtsSignature.paramsOf("batch" to payload))
    } catch (exc: TaskCancelledException) {
        throw exc
    } catch (exc: LoginRequiredException) {
        // 重登失败也只告警：这一步失败不影响后续步骤（Python 里 AutoCompleteError 同样被吞）
    } catch (exc: EtsException) {
        // 失败仅告警
    }
}

/** `m/homework/set-use-time`：失败仅告警（engine.py:1127-1145）。 */
internal suspend fun setUseTime(
    deps: EngineDeps,
    homeworkId: Any,
    resourceId: String,
    useTime: Int,
) {
    try {
        callApi(
            deps,
            "m/homework/set-use-time",
            EtsSignature.paramsOf(
                "homework_id" to homeworkId,
                "resource_id" to resourceId,
                "use_time" to useTime,
                "reset" to 0,
                "end" to 1,
                "correct" to 0,
                "version" to 2,
            ),
        )
    } catch (exc: TaskCancelledException) {
        throw exc
    } catch (exc: LoginRequiredException) {
        // 重登失败也只告警：这一步失败不影响后续步骤（Python 里 AutoCompleteError 同样被吞）
    } catch (exc: EtsException) {
        // 失败仅告警
    }
}

/**
 * `g/homework/report-score`：`homework_score_rate` 是微单位整数
 * `round(score / paper_total * 1_000_000)`（Tech.md §6.4），失败必须向上抛。
 */
internal suspend fun reportScore(
    deps: EngineDeps,
    homeworkId: Any,
    resourceId: String,
    scoreRateMicro: Int,
    useTime: Int,
    parentAccountId: String,
) {
    callApi(
        deps,
        "g/homework/report-score",
        EtsSignature.paramsOf(
            "homework_id" to homeworkId,
            "homework_score_rate" to scoreRateMicro,
            "homework_complete_rate" to 1_000_000,
            "homework_use_time" to useTime,
            "seq_id" to "",
            "is_confirm_commit" to 1,
            "resource_id" to resourceId,
            "parent_account_id" to parentAccountId,
        ),
    )
}

/** `m/homework/submit`：辅助提交，失败忽略（engine.py:1172-1188）。 */
internal suspend fun submitHomework(
    deps: EngineDeps,
    homeworkId: Any,
    resourceId: String,
    useTime: Int,
) {
    try {
        callApi(
            deps,
            "m/homework/submit",
            EtsSignature.paramsOf(
                "homework_id" to homeworkId,
                "resource_id" to resourceId,
                "seq_id" to "",
                "use_time" to useTime,
            ),
        )
    } catch (exc: TaskCancelledException) {
        throw exc
    } catch (exc: LoginRequiredException) {
        // 失败忽略
    } catch (exc: EtsException) {
        // 失败忽略
    }
}

// ---------------------------------------------------------------------------
// 下载 + 解析（对齐 engine.py:1250-1618）
// ---------------------------------------------------------------------------

/**
 * 把一个资源包里的 json 落到 [dest]，返回写入字节数（engine.py:1353-1382 `_fetch_package`）。
 *
 * 优先 HTTP Range 只取需要的几 KB（资源包 99.8% 的体积是音视频素材）；CDN 不支持分段
 * 时回退整包下载 + zip4j 解压，两条路产出完全一致。
 */
internal suspend fun fetchPackage(
    deps: EngineDeps,
    url: String,
    dest: File,
    cancelled: CdnDownloader.CancellationSignal?,
    onProgress: ((Long, Long) -> Unit)? = null,
): Long {
    dest.mkdirs()
    val ranged = try {
        RemoteZip.open(url, cancelled = cancelled)
    } catch (exc: RangeUnavailable) {
        null
    }
    if (ranged != null) {
        val entries = ranged.readFiltered(EtsConfig.KEEP_EXTS)
        val written = ZipPassword.writeEntries(entries, dest)
        onProgress?.invoke(written, written)
        return written
    }

    val cache = File(deps.workDir, "pkgcache")
    cache.mkdirs()
    val archive = File(cache, randomHex(6) + ".zip")
    try {
        val size = deps.downloader.downloadToFile(url, archive, onProgress, cancelled)
        ZipPassword.extractZip(archive, dest, keepJsonOnly = true)
        return size
    } finally {
        runCatching { archive.delete() }
    }
}

/**
 * 下载官方模板包并取其中的 `res.json`（engine.py:1258-1351 `fetch_template_res`）。
 *
 * 作业列表的 `struct.template.url` 指向这份包；`res.json` 的 `exam_type_list` 定义了每个
 * 大题（`{{stN}}`）的题型名、题数、分值与题号，是逐题满分的权威来源。
 */
internal suspend fun fetchTemplateRes(
    deps: EngineDeps,
    homework: Homework,
    baseUrl: String,
    cancelled: CdnDownloader.CancellationSignal?,
    progress: (TaskProgress) -> Unit,
): JsonObject? {
    val url = homework.template.url
    if (url.isEmpty()) return null
    val base = baseUrl.ifBlank { EtsConfig.CDN_BASE_URL }
    val pkgTotal = homework.contents.size
    val dest = File(deps.workDir, "template")
    return try {
        progress(stageOf(1, "[2/8] 正在连接官方模板…", 0, pkgTotal))
        dest.deleteRecursively()
        val throttle = ProgressThrottle()
        fetchPackage(
            deps = deps,
            url = CdnDownloader.resolveCdnUrl(base, url),
            dest = dest,
            cancelled = cancelled,
        ) { done, total ->
            if (throttle.allowed(total > 0 && done >= total)) {
                val sizeText = if (total > 0) {
                    "${formatBytes(done)} / ${formatBytes(total)}"
                } else {
                    formatBytes(done)
                }
                progress(stageOf(1, "[2/8] 正在下载官方模板 ($sizeText)…", 0, pkgTotal))
            }
        }
        progress(stageOf(1, "[2/8] 正在解压官方模板…", 0, pkgTotal))
        findResJson(dest)
    } catch (exc: TaskCancelledException) {
        throw exc
    } catch (exc: LoginRequiredException) {
        null
    } catch (exc: EtsException) {
        null
    }
}

/** 读一份资源包的结构信息（engine.py:1550-1573）。 */
internal fun readPackageInfo(dir: File): PackageInfo {
    var structure = ""
    var entityId = ""
    val content = File(dir, "content.json")
    if (content.isFile) {
        val payload = runCatching {
            EtsSignature.JSON.parseToJsonElement(content.readText()) as? JsonObject
        }.getOrNull()
        if (payload != null) {
            structure = payload.strAt("structure_type")
            val info = payload.obj("info")
            entityId = info.strAt("stid")
                .ifEmpty { info.strAt("real_id") }
                .ifEmpty { info.strAt("entity_id") }
        }
    }
    return PackageInfo(dir = dir.name, structure = structure, entityId = entityId)
}

/**
 * 下载全部资源包 + 解析出题（engine.py:1384-1618 `download_paper`）。
 *
 * 关键约定（Tech.md §3.1）：云端每份资源包解压后是「平铺的一个大题包」，同名文件会互相
 * 覆盖，所以每份必须落在自己的 `paper_NN` 子目录里；解析器正是把「根目录下的每个子目录」
 * 当成一份资源包，并据此判定地区（3/7/10/13 份）。个别包多套一层包装目录，用
 * [PaperParser.paperRoot] 压平，否则整包会被跳过。
 */
internal suspend fun downloadPaper(
    deps: EngineDeps,
    homework: Homework,
    baseUrl: String,
    cancelled: CdnDownloader.CancellationSignal?,
    progress: (TaskProgress) -> Unit,
): PaperFetchResult {
    val base = baseUrl.ifBlank { EtsConfig.CDN_BASE_URL }
    var resJson = fetchTemplateRes(deps, homework, base, cancelled, progress)

    var totalScore = homework.paperTotal
    var region = homework.engineArea

    val dest = File(deps.workDir, "paper")
    dest.deleteRecursively()
    dest.mkdirs()

    val contents = homework.contents
    val pkgTotal = contents.size

    contents.forEachIndexed { index, content ->
        checkpoint(cancelled, "下载第 ${index + 1}/$pkgTotal 个资源包前")
        if (content.url.isEmpty()) return@forEachIndexed
        val fullUrl = CdnDownloader.resolveCdnUrl(base, content.url)
        val staging = File(dest, String.format(java.util.Locale.US, ".staging_%02d", index))
        val target = File(dest, String.format(java.util.Locale.US, "paper_%02d", index))

        val throttle = ProgressThrottle()
        val pkgSize = try {
            fetchPackage(deps, fullUrl, staging, cancelled) { done, total ->
                if (throttle.allowed(total > 0 && done >= total)) {
                    val sizeText = if (total > 0) {
                        "${formatBytes(done)} / ${formatBytes(total)}"
                    } else {
                        formatBytes(done)
                    }
                    progress(
                        stageOf(
                            1,
                            "[2/8] 正在下载资源包 ${index + 1}/$pkgTotal ($sizeText)",
                            index + 1,
                            pkgTotal,
                        ),
                    )
                }
            }
        } catch (exc: TaskCancelledException) {
            throw exc
        } catch (exc: EtsException) {
            throw EtsException("下载作业资源失败：${ErrorMessages.explain(exc)}", EtsException.Kind.NETWORK, exc)
        }

        progress(stageOf(1, "[2/8] 正在解密解压资源包 ${index + 1}/$pkgTotal…", index + 1, pkgTotal))

        val trueRoot = PaperParser.paperRoot(staging)
        if (trueRoot.absolutePath == staging.absolutePath) {
            if (!staging.renameTo(target)) {
                throw EtsException("资源包落地失败：${target.name}", EtsException.Kind.BUSINESS)
            }
        } else {
            if (!trueRoot.renameTo(target)) {
                throw EtsException("资源包落地失败：${target.name}", EtsException.Kind.BUSINESS)
            }
            staging.deleteRecursively()
        }

        progress(stageOf(1, "[2/8] 资源包 ${index + 1}/$pkgTotal 已就绪", index + 1, pkgTotal))
    }

    if (dest.listFiles().isNullOrEmpty()) {
        throw EtsException("下载到的资源包里没有任何文件", EtsException.Kind.BUSINESS)
    }

    progress(stageOf(1, "[2/8] 正在解析 $pkgTotal 份资源包题目…", pkgTotal, pkgTotal))

    // 记录每个包的题型与 entity_id：解析完之后用它判断哪些包没有产出题目。
    val packages = dest.listFiles().orEmpty()
        .filter { it.isDirectory }
        .sortedBy { it.name }
        .map { readPackageInfo(it) }

    val parsed = try {
        PaperParser.parsePaperDir(dest, resJson)
    } catch (exc: TaskCancelledException) {
        throw exc
    } catch (exc: Exception) {
        throw EtsException("解析试卷失败：${ErrorMessages.explain(exc)}", EtsException.Kind.BUSINESS, exc)
    }

    var questions = parsed.questions.mapIndexed { index, question -> question.copy(order = index) }
    if (parsed.resJson != null && resJson == null) resJson = parsed.resJson
    if (parsed.totalScore > 0.0) totalScore = parsed.totalScore
    if (parsed.region.isNotEmpty()) region = parsed.region

    val draft = Paper(
        questions = questions,
        totalScore = totalScore,
        resJson = resJson,
        region = region,
    )
    questions = runCatching { PaperParser.generateQuestions(draft) }.getOrDefault(questions)

    val produced = questions.map { it.entityId }.toSet()
    val unparsed = packages
        .filter { it.entityId.isEmpty() || it.entityId !in produced }
        .map { it.dir }

    progress(
        stageOf(
            1,
            "[2/8] 已解析 ${questions.size} 题，正在与官方模板对账…",
            pkgTotal,
            pkgTotal,
        ),
    )

    return PaperFetchResult(
        paper = draft.copy(questions = questions),
        packages = packages,
        contentsTotal = contents.size,
        unparsedPackages = unparsed,
    )
}

/** 只读入口的官方分值映射：把映射结果写进每题 `point`，UI 直接显示官方满分。 */
internal fun applyOfficialPoints(
    questions: List<Question>,
    official: OfficialResData?,
): List<Question> {
    val mapping = OfficialRes.mapToQuestions(official, questions)
    if (!mapping.available || mapping.points.size != questions.size) return questions
    return questions.mapIndexed { index, question ->
        question.copy(point = round2(mapping.points[index]))
    }
}

// ---------------------------------------------------------------------------
// 语音预取（对齐 engine.py:466-535 `prefetch_tts`）
// ---------------------------------------------------------------------------

/**
 * 语音预取，本次只走静音帧回退。
 *
 * Python 用 4 线程并发调 edge-tts，并在 `wait(pending, timeout=0.5)` 轮询里检查取消。
 * 移植阶段没有 edge-tts（真实合成是 P5，见 ANDROID.md §3.3），所以这里直接把每道
 * 非选择题映射到 [AutoCompleteEngine.SILENT_MP3_STUB]，轮询退化成逐题取消检查——
 * 取消语义与 Python 一致（"任务已终止（语音合成阶段）"改成带题号的文案），
 * 但**不伪造**任何合成音频。选择题跳过（`voice_mode` 只对口语题生效）。
 */
internal suspend fun prefetchAudio(
    questions: List<Question>,
    cancelled: CdnDownloader.CancellationSignal?,
    progress: (TaskProgress) -> Unit,
    tts: TtsSynthesizer = SilentTts,
    useTts: Boolean = false,
): Map<Int, ByteArray> {
    val audio = java.util.concurrent.ConcurrentHashMap<Int, ByteArray>()
    val targets = ArrayList<Int>()
    questions.forEachIndexed { index, question ->
        val isChoose = ScoreAllocator.classifyQuestionType(
            question.category,
            question.typeName,
            question.options,
        ).second
        if (isChoose) return@forEachIndexed
        val text = question.ttsText.ifEmpty { question.questionText }.trim()
        if (text.isEmpty()) return@forEachIndexed
        targets.add(index)
    }
    if (targets.isEmpty()) return audio

    val total = targets.size
    val done = java.util.concurrent.atomic.AtomicInteger(0)

    // 静音帧路径：逐题过一遍取消点即可，不联网、不耗时（ANDROID.md §3.3 的默认形态）。
    if (!useTts) {
        targets.forEach { index ->
            val step = done.incrementAndGet()
            progress(stageOf(2, "[3/8] 正在准备语音 $step/$total", step, total))
            checkpoint(cancelled, "语音合成阶段（第 $step/$total 题）")
            audio[index] = AutoCompleteEngine.SILENT_MP3_STUB
        }
        return audio
    }

    // 真实合成：照 tts.py 的 4 路并发预取，单句失败回退静音帧，绝不阻塞提交链路。
    val gate = kotlinx.coroutines.sync.Semaphore(TTS_WORKERS)
    kotlinx.coroutines.coroutineScope {
        targets.map { index ->
            async(kotlinx.coroutines.Dispatchers.IO) {
                gate.withPermit {
                    val step = done.incrementAndGet()
                    progress(stageOf(2, "[3/8] 正在合成语音 $step/$total", step, total))
                    checkpoint(cancelled, "语音合成阶段（第 $step/$total 题）")
                    val question = questions[index]
                    val text = question.ttsText.ifEmpty { question.questionText }.trim()
                    audio[index] = tts.synthesize(text) ?: AutoCompleteEngine.SILENT_MP3_STUB
                }
            }
        }.awaitAll()
    }
    return audio
}

/** 语音预取并发度，对齐 tts.py 的 TTS_WORKERS=4。 */
private const val TTS_WORKERS = 4
