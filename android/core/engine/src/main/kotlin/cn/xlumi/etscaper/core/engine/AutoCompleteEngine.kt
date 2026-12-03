package cn.xlumi.etscaper.core.engine

import cn.xlumi.etscaper.core.auth.EtsAuthService
import cn.xlumi.etscaper.core.auth.TokenLock
import cn.xlumi.etscaper.core.model.AutoConfig
import cn.xlumi.etscaper.core.model.AutoOutcome
import cn.xlumi.etscaper.core.model.Diagnostics
import cn.xlumi.etscaper.core.model.ErrorMessages
import cn.xlumi.etscaper.core.model.EtsException
import cn.xlumi.etscaper.core.model.Homework
import cn.xlumi.etscaper.core.model.ParseOutcome
import cn.xlumi.etscaper.core.model.Paper
import cn.xlumi.etscaper.core.model.SubmittedRecord
import cn.xlumi.etscaper.core.model.TaskProgress
import cn.xlumi.etscaper.core.protocol.CdnDownloader
import cn.xlumi.etscaper.core.protocol.EtsClient
import cn.xlumi.etscaper.core.scoring.ScoreAllocator
import cn.xlumi.etscaper.core.scoring.ScoreXml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.random.Random

/**
 * 自动完成编排层（逐函数对照 `backend/ets100/engine.py`）。
 *
 * 与 Python 的形态差异只有三处，其余是逐行平移：
 *
 * 1. 线程 → 协程：网络全是同步 OkHttp，所以整段跑在 [Dispatchers.IO]；进度用普通
 *    lambda 回调（UI 层自己包 StateFlow），不用 callbackFlow。
 * 2. token 刷新 → [TokenLock.withToken]：Python 的 `_renew` + `_call`（engine.py:173-202）
 *    在 Kotlin 侧由锁统一做「20004 → 刷 token → 重发一次」，engine 每次发请求都在锁内。
 * 3. 取消 → 抛 [cn.xlumi.etscaper.core.model.TaskCancelledException]：对应 Python 的
 *    `TaskCancelled`，由调用方落成 `TaskState.CANCELLED`。检查点与 engine.py 完全一致。
 *
 * 15 步提交链路的顺序见 [run]，任何一步都不能挪位。
 */
class AutoCompleteEngine(
    private val auth: EtsAuthService,
    private val client: EtsClient,
    private val tokenLock: TokenLock,
    private val workDir: File,
    private val downloader: CdnDownloader = CdnDownloader(),
    /** 语音合成实现：默认静音帧，data:local 会注入 edge-tts。 */
    private val tts: TtsSynthesizer = SilentTts,
) {

    /** 各步骤共用的依赖包（避免每个函数都拖 6 个参数）。 */
    private val deps = EngineDeps(
        client = client,
        tokenLock = tokenLock,
        workDir = workDir,
        downloader = downloader,
    )

    init {
        runCatching { workDir.mkdirs() }
    }

    // -------------------------------------------------------------------
    // 只读解析（对齐 engine.py:208-241 的官方探针 + engine.py:1384-1618 的下载解析）
    // -------------------------------------------------------------------

    /**
     * 只读：拉官方模板 `res.json` → 逐包下载（优先 Range 只取 json，失败回退整包）
     * → [cn.xlumi.etscaper.core.paper.PaperParser] 解析 → 官方分值映射。
     *
     * 不发任何写请求（`m/homework/struct` 探针也是读接口），所以不带取消信号；
     * 协程取消仍然有效——[CdnDownloader] 内部每 32 KB 检查一次 `ensureActive()`。
     *
     * 对应 Python `download_paper()`（engine.py:1384）+ `probe_official_res()`（engine.py:208）
     * + `build_diagnostics()`（engine.py:541）三段；Python 里它们散落在 run 的入口处，
     * Kotlin 这一层把「解析」抽成独立入口，提交链路只剩 [run]。
     */
    suspend fun parse(
        homework: Homework,
        baseUrl: String,
        progress: (TaskProgress) -> Unit = {},
        cancelled: CdnDownloader.CancellationSignal? = null,
    ): ParseOutcome = withContext(Dispatchers.IO) {
        checkpoint(cancelled, "解析启动前")
        progress(stageOf(0, STAGE_LABELS[0]))
        progress(stageOf(1, STAGE_LABELS[1], 0, homework.contents.size))

        val fetched = downloadPaper(
            deps = deps,
            homework = homework,
            baseUrl = baseUrl,
            cancelled = cancelled,
            progress = progress,
        )
        // 官方模板可能在下载阶段就落进 paper.resJson，这里的探针只在它为 null 时才发请求。
        val probe = probeOfficialRes(
            deps = deps,
            homework = homework,
            baseUrl = baseUrl,
            paperResJson = fetched.paper.resJson,
            cancelled = cancelled,
        )
        val questions = applyOfficialPoints(fetched.paper.questions, probe.data)
        val paper = fetched.paper.copy(questions = questions)
        val diagnostics = diagnosticsOf(paper, fetched.paper.resJson, fetched.unparsedPackages)
        progress(stageOf(1, "[2/8] 解析完成，共 ${questions.size} 题", questions.size, questions.size))
        ParseOutcome(paper = paper, diagnostics = diagnostics, fromCache = false)
    }

    // -------------------------------------------------------------------
    // 主流程（对齐 engine.py:791-1244）
    // -------------------------------------------------------------------

    /**
     * 真实提交，不可撤销。
     *
     * 顺序（engine.py:791 run() + Tech.md §七）：
     * 1 会话 → 2 下载/解析 → 3 checkstart → 4 `m/homework/info` 预读 → 5 score-drop
     * → 6 逐题满分归一 → 7 目标 ISE 分配 + 配平 → 8 ppr-res → 9 逐题 sync-v2
     * → 10 set-use-time → 11 report-score → 12 submit → 13 回读 info 校验（必要时重试）
     *
     * 取消点（与 engine.py 一致）：启动前、解析完成后、绑定题目顺序前、语音合成完成后、
     * 每题 sync-v2 之前、上报总分前。report-score 一旦发出就不再响应取消。
     *
     * `config.ttsEnabled` 本阶段刻意不看：真实语音合成是 P5（移植 edge-tts，见
     * ANDROID.md §3.3），无论开关都先走 [SILENT_MP3_STUB] 静音帧回退，不伪造合成结果。
     *
     * @param config 目标得分率上限 0.95、逐大题覆盖、自定义用时；`dryRun` 在分配完成后
     *   直接返回，一个写请求都不发。
     */
    suspend fun run(
        homework: Homework,
        baseUrl: String,
        config: AutoConfig,
        progress: (TaskProgress) -> Unit = {},
        cancelled: CdnDownloader.CancellationSignal? = null,
    ): AutoOutcome = withContext(Dispatchers.IO) {
        // ── 1 会话 ──（engine.py:800-803）
        checkpoint(cancelled, "启动前")
        resolveSession(tokenLock)
        progress(stageOf(0, STAGE_LABELS[0]))

        // ── 2 下载资源包 + 解析出题 ──（engine.py:805-823）
        progress(stageOf(1, STAGE_LABELS[1]))
        val fetched = downloadPaper(deps, homework, baseUrl, cancelled, progress)
        val questions = fetched.paper.questions
        if (questions.isEmpty()) {
            throw EtsException(
                "作业解析后没有任何题目，请确认该作业包含可作答的题型",
                EtsException.Kind.BUSINESS,
            )
        }
        checkpoint(cancelled, "解析完成后")

        val diagnostics = diagnosticsOf(fetched.paper, fetched.paper.resJson, fetched.unparsedPackages)

        var resourceId = homework.resourceId.ifEmpty { "58" }
        val setType = homework.setType
        val nameLower = homework.name.lowercase()
        val isPkOrVocab = homework.pk == 1 || setType == 6 ||
            listOf("词汇", "单词", "默写", "pk", "word").any { it in nameLower }
        val isBeijing = "北京" in homework.name
        val homeworkId = homeworkIdValue(homework.id)

        // ── 3 checkstart：官方会下发最新的 resource_id ──（engine.py:834-850）
        val nextResourceId = checkstart(deps, homeworkId)
        if (nextResourceId.isNotEmpty() && nextResourceId != "0") resourceId = nextResourceId

        // ── 4 官方分值表 + info 预读 ──（engine.py:852-855）
        val probe = probeOfficialRes(deps, homework, baseUrl, fetched.paper.resJson, cancelled)
        val official = probe.data
        var officialOrders = official?.orders ?: emptyList()
        val snapshot = readOfficialSnapshot(deps, homeworkId, resourceId)

        // ── 5 score-drop：清掉官方旧分，避免叠加 ──（engine.py:857-871）
        scoreDrop(deps, homeworkId)

        progress(stageOf(2, STAGE_LABELS[2], questions.size, 0))

        // ── 6 逐题满分归一（官方 res.json 优先，拿不到才摊平）──（engine.py:875-888）
        val fullPoints = normalizeFullPoints(
            questions = questions,
            official = official,
            snapshot = snapshot,
            rawPaperPoint = fetched.paper.totalScore,
            isPkOrVocab = isPkOrVocab,
            isBeijing = isBeijing,
        )
        if (fullPoints.orders.isNotEmpty()) officialOrders = fullPoints.orders

        val paperTotal = fullPoints.total
        if (paperTotal <= 0.0) {
            throw EtsException("该作业缺少卷面总分，无法生成目标分", EtsException.Kind.BUSINESS)
        }
        val ratio = config.targetRate.coerceIn(0.0, 0.95)

        // ── 7 目标 ISE + 配平（客观题只给 0 / 满分）──（engine.py:892-946）
        val allOrNothing = questions.map { question ->
            ScoreAllocator.classifyQuestionType(
                question.category,
                question.typeName,
                question.options,
            ).second
        }
        val sectionTargets = config.sectionTargets
        val scoreMode = if (sectionTargets.isNotEmpty()) "sections" else "ratio"

        var iseScores: List<Double>
        var awardedScores: List<Double>
        val targetTotal: Double

        if (sectionTargets.isNotEmpty()) {
            val alloc = ScoreAllocator.allocateBySectionTargets(
                questions = questions,
                sectionTargets = sectionTargets,
                fullPoints = fullPoints.points,
                objectiveFlags = allOrNothing,
                defaultRatio = ratio,
                seed = Random.nextLong(1L shl 62),
            )
            iseScores = alloc.iseScores
            awardedScores = alloc.awardedScores
            targetTotal = round2(awardedScores.sum())
        } else {
            targetTotal = round2(paperTotal * ratio)
            val autoTargetRate = if (paperTotal > 0.0) targetTotal / paperTotal * 100.0 else 0.0
            val allocated = ScoreAllocator.calcTargetIseScoresByFull(
                targetRatePercent = autoTargetRate,
                fullPoints = fullPoints.points,
                allOrNothing = allOrNothing,
                seed = Random.nextLong(1L shl 62),
            )
            val reconciled = ScoreAllocator.reconcileIseScoresToTarget(
                iseScores = allocated.first,
                awardedScores = allocated.second,
                fullPoints = fullPoints.points,
                targetTotal = targetTotal,
                objectiveFlags = allOrNothing,
            )
            iseScores = reconciled.first
            awardedScores = reconciled.second
        }
        if (iseScores.size != questions.size || awardedScores.size != questions.size) {
            iseScores = List(questions.size) { 0.0 }
            awardedScores = fullPoints.points
        }

        // 演练：分配已算完，一个写请求都不发（config.dryRun，engine.py 无对应分支）。
        if (config.dryRun) {
            val planned = plannedRecords(questions, iseScores, awardedScores, fullPoints.points)
            val (plannedFinal, plannedReported) = resolveFinalScore(planned, fullPoints.points, paperTotal)
            return@withContext AutoOutcome(
                finalScore = plannedReported,
                officialScore = null,
                targetScore = targetTotal,
                paperTotal = paperTotal,
                synced = 0,
                total = questions.size,
                cancelled = false,
                submissions = planned,
                message = "演练模式：未发送任何写请求。目标 ${ScoreAllocator.format2(targetTotal)}" +
                    "/${ScoreAllocator.format2(paperTotal)}，本地账本预计上报 " +
                    "${ScoreAllocator.format2(plannedFinal)}，共 ${questions.size} 题",
            )
        }

        // ── 8 ppr-res：非 PK / 非模拟卷才有 ──（engine.py:948-963）
        if (!isPkOrVocab && questions.isNotEmpty()) {
            checkpoint(cancelled, "绑定题目顺序前")
            val batch = questions.mapIndexed { index, question -> question.entityId to index }
            pprRes(deps, batch)
        }

        // ── 9 语音预取：本次只有静音帧回退 ──（engine.py:965-968 / 466-535）
        progress(stageOf(2, "[3/8] 正在合成语音...", 0, 0))
        val audioByIndex = prefetchAudio(questions, cancelled, progress, tts, config.ttsEnabled)
        checkpoint(cancelled, "语音合成完成后")

        // ── 10 逐题 sync-v2 ──（engine.py:970-1107）
        val actualSetId = homework.setId.ifEmpty { homework.id }
        val sessionSeqId = buildSeqId()
        val sectionOrders = sectionWiseOrders(questions)

        var cumulativeUseTime = 0
        val customTotalTime = if (config.useTime > 0) max(1, config.useTime) else null
        val timeWeights = allOrNothing.map { if (it) 10 else 15 }
        val totalTimeWeight = timeWeights.sum().takeIf { it > 0 } ?: max(1, questions.size)
        var cumTimeWeight = 0
        val records = ArrayList<SubmittedRecord>(questions.size)

        questions.forEachIndexed { index, question ->
            // 一旦动过 sync-v2，服务端就已经记账；终止要如实告诉用户进度到哪。
            checkpoint(cancelled, "第 ${index + 1} 题提交前", records.size, questions.size)

            val qPoint = fullPoints.points.getOrElse(index) { 0.0 }
            val qScore = iseScores.getOrElse(index) { 5.0 }
            val awarded = awardedScores.getOrElse(index) { round2(qPoint) }
            val isChoose = allOrNothing.getOrElse(index) { false }

            cumTimeWeight += timeWeights.getOrElse(index) { if (isChoose) 10 else 15 }
            if (customTotalTime != null) {
                cumulativeUseTime = if (index == questions.lastIndex) {
                    customTotalTime
                } else {
                    val projected = max(
                        1,
                        round(customTotalTime.toDouble() * cumTimeWeight / totalTimeWeight).toInt(),
                    )
                    max(cumulativeUseTime, min(customTotalTime, projected))
                }
            } else {
                cumulativeUseTime += if (isChoose) 10 else 15
            }

            val clientTime = nowText()
            val answers = question.answers
            val ansValue = if (isChoose) {
                question.choose.ifEmpty {
                    (answers.firstOrNull()?.trim()?.take(1) ?: "").ifEmpty { "A" }
                }
            } else {
                question.ttsText.ifEmpty { question.questionText }
            }
            val chooseId = if (isChoose) question.chooseId else ""
            val categoryForDetail = if (isChoose) "choose" else question.category
            val detailJson = ScoreXml.buildScoreDetail(
                ise = qScore,
                category = categoryForDetail,
                choose = if (isChoose) ansValue else "",
                chooseId = chooseId,
            )
            val answerText = if (isChoose) {
                question.questionText.ifEmpty { ansValue }
            } else {
                question.ttsText.ifEmpty { question.questionText }
            }
            val syncOrder = resolveSyncOrder(index, question, officialOrders, sectionOrders)

            val artifacts = tokenLock.withToken { token ->
                val uploaded = uploadArtifacts(
                    deps = deps,
                    token = token,
                    question = question,
                    text = answerText,
                    ise = qScore,
                    isChoose = isChoose,
                    index = index,
                    audio = audioByIndex[index],
                    cancelled = cancelled,
                )
                val params = buildSyncParams(
                    homeworkId = homeworkId,
                    resourceId = resourceId,
                    setId = actualSetId,
                    question = question,
                    syncOrder = syncOrder,
                    ise = qScore,
                    useTime = cumulativeUseTime,
                    detailJson = detailJson,
                    artifacts = uploaded,
                    seqId = sessionSeqId,
                    clientTime = clientTime,
                )
                try {
                    client.post("m/audio/sync-v2", client.commonParams(token) + params)
                } catch (exc: EtsException) {
                    throw EtsException(
                        "第 ${index + 1} 题云端答题同步失败：${ErrorMessages.explain(exc)}",
                        EtsException.Kind.BUSINESS,
                        exc,
                    )
                }
                uploaded
            }

            records.add(
                SubmittedRecord(
                    order = index + 1,
                    entityId = question.entityId,
                    syncOrder = syncOrder,
                    point = round2(qPoint),
                    ise = round2(qScore),
                    awarded = round2(awarded),
                ),
            )

            progress(
                stageOf(
                    3,
                    "[4/8] 正在处理第 ${index + 1}/${questions.size} 题: " +
                        (question.questionText.take(24).ifEmpty { question.typeName }),
                    index + 1,
                    questions.size,
                ),
            )
        }

        // ── 11 账本校验 + 上报总分 ──（engine.py:1109-1170）
        checkpoint(cancelled, "上报总分前")
        val (finalScore, reportedScore) = resolveFinalScore(records, fullPoints.points, paperTotal)
        val finalUseTime = cumulativeUseTime

        progress(stageOf(5, STAGE_LABELS[6], questions.size, questions.size))

        // set-use-time：失败仅告警（engine.py:1127-1145）
        setUseTime(deps, homeworkId, resourceId, finalUseTime)

        val scoreRate = min(
            1_000_000,
            max(
                0,
                round(finalScore / max(1.0, paperTotal) * 1_000_000.0).toInt(),
            ),
        )
        try {
            reportScore(
                deps = deps,
                homeworkId = homeworkId,
                resourceId = resourceId,
                scoreRateMicro = scoreRate,
                useTime = finalUseTime,
                parentAccountId = tokenLock.current.parentAccountId,
            )
        } catch (exc: EtsException) {
            throw EtsException("上报成绩失败：${ErrorMessages.explain(exc)}", EtsException.Kind.BUSINESS, exc)
        }

        // 辅助提交（忽略失败，engine.py:1172-1188）
        submitHomework(deps, homeworkId, resourceId, finalUseTime)

        // ── 12 回读 info 校验，明显偏低就裸重试一次 report-score ──（engine.py:1190-1222）
        progress(stageOf(6, STAGE_LABELS[7], questions.size, questions.size))
        delay(500L)

        var readback = readHomeworkInfo(deps, homeworkId, resourceId)
        var officialPoint = readback.point
        val scoreRatePct = round(reportedScore / max(1.0, paperTotal) * 1000.0) / 10.0
        var classified = classifyOfficialReadback(officialPoint, reportedScore, scoreRatePct, paperTotal)
        var delta = officialMinusReported(
            classified.first,
            officialPoint,
            classified.second,
            reportedScore,
            paperTotal,
        )

        if (shareableRetry(classified.first, delta, paperTotal)) {
            try {
                reportScore(
                    deps = deps,
                    homeworkId = homeworkId,
                    resourceId = resourceId,
                    scoreRateMicro = scoreRate,
                    useTime = finalUseTime,
                    parentAccountId = tokenLock.current.parentAccountId,
                )
                delay(500L)
                readback = readHomeworkInfo(deps, homeworkId, resourceId)
                officialPoint = readback.point
                classified = classifyOfficialReadback(
                    officialPoint,
                    reportedScore,
                    scoreRatePct,
                    paperTotal,
                )
                delta = officialMinusReported(
                    classified.first,
                    officialPoint,
                    classified.second,
                    reportedScore,
                    paperTotal,
                )
            } catch (exc: EtsException) {
                // 重试失败不影响已经落库的成绩
            }
        }

        progress(stageOf(7, "作业自动完成已顺利完成并提交成功！", questions.size, questions.size))

        val outcomeMessage = buildString {
            append("已提交 ${records.size}/${questions.size} 题")
            append("，上报 ${ScoreAllocator.format2(reportedScore)}/${ScoreAllocator.format2(paperTotal)}")
            append("（${ScoreAllocator.format2(if (paperTotal > 0) reportedScore / paperTotal * 100.0 else 0.0)}%）")
            officialPoint?.let { append("，官方回读 ${ScoreAllocator.format2(it)}") }
            append("，用时 ${readback.useTime ?: finalUseTime} 秒")
            if (diagnostics.summary.isNotEmpty() && diagnostics.summary != "题量与官方模板一致") {
                append("；${diagnostics.summary}")
            }
            if (delta != null && delta < 0.0) append("；回读差 ${ScoreAllocator.format2(delta)}")
            if (scoreMode == "sections") append("；按大题目标配平")
        }

        AutoOutcome(
            finalScore = reportedScore,
            officialScore = officialPoint,
            targetScore = targetTotal,
            paperTotal = paperTotal,
            synced = records.size,
            total = questions.size,
            cancelled = false,
            submissions = records,
            message = outcomeMessage,
        )
    }

    /**
     * 缺题对账（对齐 engine.py:541-703 的 `build_diagnostics`）。
     *
     * 期望值来自官方模板 `exam_type_list`（按大题名合并），实际值来自解析结果按
     * `sectionCaption` 聚合。见 Tech.md §9.2。
     *
     * 与 Python 的差别：Python 的返回体里还带着 `packages` / `contents_count` /
     * `template` / `tts` / `engine_area`，Kotlin 的 [Diagnostics] 只保留对账本体，
     * 未产出题目的包由调用方以 [unparsedPackages] 传入。
     */
    fun buildDiagnostics(
        paper: Paper,
        resJson: JsonObject?,
        unparsedPackages: List<String> = emptyList(),
    ): Diagnostics = diagnosticsOf(paper, resJson, unparsedPackages)

    companion object {
        /**
         * App 里 `voice_mode=silent` 同款静音 mp3 占位（对齐 engine.py:44）：
         * `bytes([0xFF, 0xFB, 0x90, 0x00]) + bytes(32)`，36 字节，已验证可被官方解码。
         *
         * 本次移植只实现这一条回退路径：`config.ttsEnabled = true` 时**也**先用静音帧，
         * 因为真实语音合成是 P5（移植 edge-tts，见 ANDROID.md §3.3），这里不伪造合成结果。
         */
        val SILENT_MP3_STUB: ByteArray =
            byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00) + ByteArray(32)

        /** 8 段进度文案（对齐 engine.py:32-41，一字不改）。 */
        val STAGE_LABELS: List<String> = listOf(
            "[1/8] 正在初始化 ETS 会话...",
            "[2/8] 正在拉取作业结构与题目信息...",
            "[3/8] 正在生成作答数据...",
            "[4/8] 正在逐题处理作答...",
            "[5/8] 正在提交作答数据...",
            "[6/8] 正在上报逐题成绩...",
            "[7/8] 正在同步用时并提交作业终审...",
            "[8/8] 正在核对云端作业成绩入库...",
        )
    }
}
