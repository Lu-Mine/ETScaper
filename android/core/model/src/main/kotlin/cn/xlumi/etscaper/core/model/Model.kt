package cn.xlumi.etscaper.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * 领域模型：core:* 与 data:* 之间唯一的共享契约。
 *
 * 字段名与 backend/ets100 下的 dataclass 一一对应（Python 的 snake_case 在这里
 * 变成 camelCase，序列化到磁盘时由 Kotlin 侧字段名决定，不做线上协议映射）。
 */

/** 一道题。对应 paper.py 的 Question。 */
@Serializable
data class Question(
    val order: Int = 0,
    val sectionOrder: Int = 0,
    val sectionCaption: String = "",
    val typeName: String = "",
    val questionText: String = "",
    val category: String = "",
    val point: Double = 0.0,
    val options: List<String> = emptyList(),
    val entityId: String = "",
    val subOrder: Int = 0,
    val ttsText: String = "",
    val answers: List<String> = emptyList(),
    val choose: String = "",
    val chooseId: String = "",
    val isOral: Boolean = false,
    val isChoose: Boolean = false,
    val syncOrder: Int = 0,
)

/** 一份解析结果。对应 paper.py 的 Paper；resJson 是官方模板包里的 res.json 原文。 */
@Serializable
data class Paper(
    val questions: List<Question> = emptyList(),
    val totalScore: Double = 0.0,
    val resJson: JsonObject? = null,
    val region: String = "",
)

/** 作业列表里的一个资源包。对应 auth.py 里 contents 的每一项。 */
@Serializable
data class HomeworkContent(
    val groupName: String = "",
    val url: String = "",
    val realId: String = "",
    val codeId: String = "",
    val firstTypeName: String = "",
)

/** 官方模板包引用（struct.template）。 */
@Serializable
data class TemplateRef(
    val url: String = "",
    val size: Long = 0,
    val id: String = "",
)

/** 一项作业。对应 auth.py get_homework_list 的每一项。 */
@Serializable
data class Homework(
    val id: String = "",
    val name: String = "",
    val contents: List<HomeworkContent> = emptyList(),
    val setType: Int = 0,
    val pk: Int = 0,
    val resourceId: String = "",
    val setId: String = "",
    val totalScore: Double = 0.0,
    val point: Double? = null,
    val useTime: Int = 0,
    val status: String = "",
    val endTime: String = "",
    val startTime: String = "",
    val template: TemplateRef = TemplateRef(),
    val totalPoint: Double = 0.0,
    val engineArea: String = "",
) {
    /** 官方卷面总分优先，缺失才退回 total_score。 */
    val paperTotal: Double get() = if (totalPoint > 0.0) totalPoint else totalScore
}

@Serializable
data class HomeworkListPage(
    val baseUrl: String = "",
    val homeworks: List<Homework> = emptyList(),
)

enum class HomeworkStatus(val code: String) {
    CURRENT("1"),
    HISTORY("2"),
    EXPIRED("3"),
}

/** ecard/list 里的一个 e 听说账号。对应 auth.py 的 EcardAccount。 */
@Serializable
data class EcardAccount(
    val key: String = "",
    val id: String = "",
    val parentId: String = "",
    val userAccountId: String = "",
    val name: String = "",
    val grade: String = "",
    val status: String = "",
    val mobileStatus: String = "",
    val outOfDate: String = "",
    val classId: String = "",
    val className: String = "",
    val machineCodeStatus: String = "",
) {
    val isValid: Boolean
        get() = status == "0" && outOfDate == "0" && classId.isNotEmpty() && mobileStatus == "1"
}

/** ecard/list 的选择结果。对应 auth.py get_ecard_selection 的返回值。 */
@Serializable
data class EcardSelection(
    val parentAccountId: String = "",
    val selected: EcardAccount = EcardAccount(),
    val accounts: List<EcardAccount> = emptyList(),
)

// ---------------------------------------------------------------------------
// 运行形态
// ---------------------------------------------------------------------------

/** 两种运转形态：本地协议栈 / 托管服务端。 */
enum class AppMode {
    /** 协议栈直接跑在手机上，不依赖任何服务器。 */
    LOCAL,

    /** 连 ets.xlumi.cn，身份走 xLumi ID（未上线期间用站点口令过渡）。 */
    HOSTED,
}

/**
 * 一份本地/托管账号档案。
 *
 * 本地模式：etsPhone 是 ETS 手机号，凭据密文在 SecretVault 里；
 * 托管模式：baseUrl 是服务端地址，credentialKey 指向 Bearer token 与 xLumi sub。
 */
@Serializable
data class Profile(
    val id: String = "",
    val mode: AppMode = AppMode.LOCAL,
    val displayName: String = "",
    val baseUrl: String = "",
    val etsPhone: String = "",
    val ecardId: String = "",
    val deviceCode: String = "",
    val createdAt: Long = 0L,
    val lastUsedAt: Long = 0L,
)

// ---------------------------------------------------------------------------
// 任务账本
// ---------------------------------------------------------------------------

enum class TaskKind { PARSE, AUTO }

enum class TaskState { RUNNING, DONE, FAILED, CANCELLED }

/** 进度回调的载荷：阶段序号 + 阶段名 + 当前/总量（字节或题号）。 */
@Serializable
data class TaskProgress(
    val stage: Int = 0,
    val stageCount: Int = 0,
    val label: String = "",
    val current: Int = 0,
    val total: Int = 0,
) {
    val fraction: Float
        get() {
            val stagePart = if (stageCount > 0) stage.toFloat() / stageCount else 0f
            val innerPart = if (total > 0) (current.toFloat() / total).coerceIn(0f, 1f) else 0f
            return ((stagePart + innerPart / (stageCount.coerceAtLeast(1))) / 1f).coerceIn(0f, 1f)
        }
}

/** 一道已提交题目的账本行。 */
@Serializable
data class SubmittedRecord(
    val order: Int = 0,
    val entityId: String = "",
    val syncOrder: Int = 0,
    val point: Double = 0.0,
    val ise: Double = 0.0,
    val awarded: Double = 0.0,
)

/** 缺题对账结果。对应 engine.build_diagnostics()。 */
@Serializable
data class DiagnosticsSection(
    val name: String = "",
    val expectedCount: Int = 0,
    val expectedScore: Double = 0.0,
    val actualCount: Int = 0,
    val actualScore: Double = 0.0,
    val status: String = "",
)

@Serializable
data class Diagnostics(
    val sections: List<DiagnosticsSection> = emptyList(),
    val missingQuestions: Int = 0,
    val missingSections: List<String> = emptyList(),
    val unparsedPackages: List<String> = emptyList(),
    val summary: String = "",
)

/** 一条任务账本记录（杀掉进程后仍可回看）。 */
@Serializable
data class TaskRecord(
    val id: String = "",
    val kind: TaskKind = TaskKind.PARSE,
    val homeworkId: String = "",
    val homeworkName: String = "",
    val profileId: String = "",
    val state: TaskState = TaskState.RUNNING,
    val progress: TaskProgress = TaskProgress(),
    val startedAt: Long = 0L,
    val finishedAt: Long = 0L,
    val summary: String = "",
    val error: String = "",
    val paperTotal: Double = 0.0,
    val targetRate: Double = 0.0,
    val finalScore: Double? = null,
    val officialScore: Double? = null,
    val cancelled: Boolean = false,
    val syncedCount: Int = 0,
    val totalCount: Int = 0,
    val questions: List<Question> = emptyList(),
    val submissions: List<SubmittedRecord> = emptyList(),
    val diagnostics: Diagnostics? = null,
)

// ---------------------------------------------------------------------------
// 提交配置与结果
// ---------------------------------------------------------------------------

/** 自动完成的目标配置。对应前端 #autoPageView 的输入项。 */
@Serializable
data class AutoConfig(
    /** 目标得分率，上限 0.95。 */
    val targetRate: Double = 0.9,
    /** 逐大题目标得分率覆盖（section_caption -> rate）。 */
    val sectionTargets: Map<String, Double> = emptyMap(),
    /** 是否合成语音；false 时用静音帧。 */
    val ttsEnabled: Boolean = false,
    /** 自定义用时（秒），0 表示按官方 begin 计算。 */
    val useTime: Int = 0,
    /** 只跑到 report-score 之前的只读演练（不发写请求）。 */
    val dryRun: Boolean = false,
)

/** 自动完成的结果。 */
@Serializable
data class AutoOutcome(
    val finalScore: Double = 0.0,
    val officialScore: Double? = null,
    val targetScore: Double = 0.0,
    val paperTotal: Double = 0.0,
    val synced: Int = 0,
    val total: Int = 0,
    val cancelled: Boolean = false,
    val submissions: List<SubmittedRecord> = emptyList(),
    val message: String = "",
)

/** 解析结果。 */
@Serializable
data class ParseOutcome(
    val paper: Paper = Paper(),
    val diagnostics: Diagnostics? = null,
    /** 命中解析缓存时不再下载。 */
    val fromCache: Boolean = false,
)

// ---------------------------------------------------------------------------
// 错误
// ---------------------------------------------------------------------------

/** 领域层统一异常。UI 只认 message 与 kind。 */
class EtsException(
    message: String,
    val kind: Kind = Kind.BUSINESS,
    cause: Throwable? = null,
) : Exception(message, cause) {
    enum class Kind { BUSINESS, NETWORK, AUTH, CANCELLED, CONFIG }
}

/** 未登录/登录态失效。 */
class LoginRequiredException(message: String = "登录态已失效，请重新登录") :
    Exception(message)

/** 用户主动终止。engine 捕获它并落成 TaskState.CANCELLED。 */
class TaskCancelledException(message: String = "任务已终止") : Exception(message)
