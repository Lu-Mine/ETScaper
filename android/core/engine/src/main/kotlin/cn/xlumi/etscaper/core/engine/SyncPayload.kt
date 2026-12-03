package cn.xlumi.etscaper.core.engine

import cn.xlumi.etscaper.core.model.EtsException
import cn.xlumi.etscaper.core.model.LoginRequiredException
import cn.xlumi.etscaper.core.model.Question
import cn.xlumi.etscaper.core.protocol.CdnDownloader
import cn.xlumi.etscaper.core.protocol.EtsSignature
import cn.xlumi.etscaper.core.protocol.OssUploader
import cn.xlumi.etscaper.core.protocol.strAt
import cn.xlumi.etscaper.core.scoring.ScoreAllocator
import cn.xlumi.etscaper.core.scoring.ScoreXml
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * 逐题上传产物（对齐 engine.py:709-785 `upload_artifacts`）。
 *
 * 四步：`m/file/pre-upload` 拿 audio id → `system/oss-config` 拿 OSS 直传配置 →
 * 传 mp3 → 再来一轮拿 detail id 传 xml。每一步失败都只留空值继续跑：分数由
 * `m/audio/sync-v2` 直接报，音频与 XML 只是过格式/时长检查的载体，不能因为它让整卷失败。
 */
internal data class Artifacts(
    val uploadFileId: String = "",
    val uploadFileUrl: String = "",
    val detailFileId: String = "",
    val detailFileUrl: String = "",
)

/** `system/oss-config` 响应 → [OssUploader.OssConfig]（对齐 engine.py:735-747）。 */
internal fun ossConfig(config: JsonObject): OssUploader.OssConfig = OssUploader.OssConfig(
    host = config.strAt("host"),
    dir = config.strAt("dir"),
    accessId = config.strAt("accessid"),
    policy = config.strAt("policy"),
    signature = config.strAt("signature"),
    callback = config.strAt("callback"),
)

/**
 * 上传一道题的音频与评分 XML（engine.py:709-785）。
 *
 * [cancelled] 在「上传作答文件前」检查一次（engine.py:725），与 Python 的取消点对齐。
 * 20004 走 [LoginRequiredException] 上抛给 TokenLock 重登后重试整块，其余业务错误吞掉。
 */
internal suspend fun uploadArtifacts(
    deps: EngineDeps,
    token: String,
    question: Question,
    text: String,
    ise: Double,
    isChoose: Boolean,
    index: Int,
    audio: ByteArray?,
    cancelled: CdnDownloader.CancellationSignal?,
): Artifacts {
    checkpoint(cancelled, "上传作答文件前")

    var uploadFileId = ""
    var uploadFileUrl = ""
    var detailFileId = ""
    var detailFileUrl = ""

    try {
        uploadFileId = deps.client.post("m/file/pre-upload", deps.client.commonParams(token)).strAt("id")
    } catch (exc: LoginRequiredException) {
        throw exc
    } catch (exc: EtsException) {
        // 拿不到 id 就跳过音频，返回空串
    }

    if (!isChoose && uploadFileId.isNotEmpty()) {
        try {
            val config = deps.client.post(
                "system/oss-config",
                deps.client.commonParams(token) +
                    EtsSignature.paramsOf("type" to "audio", "id" to uploadFileId),
            )
            uploadFileUrl = OssUploader.upload(
                config = ossConfig(config),
                fileName = "$uploadFileId.mp3",
                content = audio ?: AutoCompleteEngine.SILENT_MP3_STUB,
            )
        } catch (exc: LoginRequiredException) {
            throw exc
        } catch (exc: EtsException) {
            // 上传失败不阻断提交链路
        }
    }

    // 评分 XML 本地伪造：分数靠 sync-v2 直接报（Tech.md §七.11）。
    val profile = ScoreXml.profileForIse(ise)
    val xml = ScoreXml.generateScoreXml(
        text = text,
        profile = profile,
        category = question.category,
        seed = index.toLong(),
    )

    try {
        detailFileId = deps.client.post("m/file/pre-upload", deps.client.commonParams(token)).strAt("id")
    } catch (exc: LoginRequiredException) {
        throw exc
    } catch (exc: EtsException) {
        // 同上
    }

    if (detailFileId.isNotEmpty()) {
        try {
            val config = deps.client.post(
                "system/oss-config",
                deps.client.commonParams(token) +
                    EtsSignature.paramsOf("type" to "xml", "id" to detailFileId),
            )
            detailFileUrl = OssUploader.upload(
                config = ossConfig(config),
                fileName = "$detailFileId.xml",
                content = xml.toByteArray(Charsets.UTF_8),
            )
        } catch (exc: LoginRequiredException) {
            throw exc
        } catch (exc: EtsException) {
            // 同上
        }
    }

    return Artifacts(
        uploadFileId = uploadFileId,
        uploadFileUrl = uploadFileUrl,
        detailFileId = detailFileId,
        detailFileUrl = detailFileUrl,
    )
}

/**
 * `m/audio/sync-v2` 的参数（对齐 engine.py:1048-1072）。
 *
 * 逐字照抄，包括 `graduation=0.125`、`serial_id="0"`、`mark_service=1`、
 * `mark_trace_id={"engine":"cloud"}` 这些看起来无意义的常量——少一个官方就记不上账。
 */
internal fun buildSyncParams(
    homeworkId: Any,
    resourceId: String,
    setId: String,
    question: Question,
    syncOrder: Int,
    ise: Double,
    useTime: Int,
    detailJson: String,
    artifacts: Artifacts,
    seqId: String,
    clientTime: String,
): Map<String, JsonElement> = EtsSignature.paramsOf(
    "homework_id" to homeworkId,
    "resource_id" to resourceId,
    "set_id" to setId,
    "entity_id" to question.entityId,
    "order" to syncOrder,
    "score" to ScoreAllocator.format2(ise),
    "correct" to 1,
    "auto_submit" to 1,
    "use_time" to useTime,
    "graduation" to 0.125,
    "upload_file_id" to artifacts.uploadFileId,
    "upload_file_url" to artifacts.uploadFileUrl,
    "detail_file_id" to artifacts.detailFileId,
    "detail_file_url" to artifacts.detailFileUrl,
    "score_detail" to detailJson,
    "serial_id" to "0",
    "mistake_id" to "",
    "client_time" to clientTime,
    "version" to "2",
    "mark_service" to 1,
    "seq_id" to seqId,
    "spx_file_url" to "",
    "mark_trace_id" to MARK_TRACE_ID,
)

private const val MARK_TRACE_ID = """{"engine":"cloud"}"""

/**
 * 每节内部从 1 开始的题号（对齐 engine.py:1696-1711 `_section_wise_orders`）。
 *
 * 官方按 `entity_id + order` 定位某题，所以节键优先用 `entity_id`；缺 `entity_id` 时
 * 才退回 `section_order`。按 `entity_id` 分组可以免疫多资源包合并后 `section_order`
 * 重号的问题（Tech.md §五）。
 */
internal fun sectionWiseOrders(questions: List<Question>): List<Int> {
    val counter = LinkedHashMap<String, Int>()
    val orders = ArrayList<Int>(questions.size)
    for (question in questions) {
        val key = question.entityId.ifEmpty { "sec${question.sectionOrder}" }
        val next = (counter[key] ?: 0) + 1
        counter[key] = next
        orders.add(next)
    }
    return orders
}

/**
 * 逐题 `order`（对齐 engine.py:1714-1721 `_resolve_sync_order`）。
 *
 * 优先级：官方 `res.json` 的题号顺序 → 节内 1-based → `sub_order + 1`。
 */
internal fun resolveSyncOrder(
    index: Int,
    question: Question,
    officialOrders: List<Int>,
    sectionWiseOrders: List<Int>,
): Int {
    if (officialOrders.isNotEmpty() && index < officialOrders.size) return officialOrders[index]
    if (index < sectionWiseOrders.size) return sectionWiseOrders[index]
    return question.subOrder + 1
}
