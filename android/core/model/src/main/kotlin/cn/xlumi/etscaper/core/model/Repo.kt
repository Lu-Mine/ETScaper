package cn.xlumi.etscaper.core.model

import kotlinx.serialization.Serializable

/** 当前登录快照。UI 用它决定显示登录页还是作业列表。 */
@Serializable
data class RepoSnapshot(
    val mode: AppMode = AppMode.LOCAL,
    val loggedIn: Boolean = false,
    val displayName: String = "",
    val etsPhone: String = "",
    val baseUrl: String = "",
    val deviceCode: String = "",
    val selectedEcardId: String = "",
    val accounts: List<EcardAccount> = emptyList(),
    /** 本地模式：内置签名密钥是否已注入（未注入时任何协议请求都发不出去）。 */
    val secretConfigured: Boolean = true,
    /** 托管模式：服务端是否要求先完成外部身份认证（xLumi ID）。 */
    val oidcRequired: Boolean = false,
    /** 托管模式：本会话是否已通过外部身份认证。 */
    val oidcAuthenticated: Boolean = false,
    /** 外部身份提供方名称，服务端下发。 */
    val oidcProvider: String = "",
    /** 已认证身份的可读标签（用户名 / 昵称 / 邮箱）。 */
    val oidcIdentity: String = "",
    /** 托管模式：服务端是否已保存 e 听说账号（下次验证身份后直接可用）。 */
    val etsBound: Boolean = false,
)

/**
 * 协作式取消探针。engine 在每个检查点问一次，返回 true 就抛 [TaskCancelledException]。
 *
 * 与「直接 cancel 协程」的区别：协程取消会让 IO 中途炸掉、拿不到「已提交 N/M 题」
 * 这种对账信息；协作式取消能让每一步走到安全点再退出（ANDROID.md §3.2 第 5 条）。
 */
fun interface CancelProbe {
    fun isCancelled(): Boolean

    companion object {
        val NEVER: CancelProbe = CancelProbe { false }
    }
}

/**
 * 两种形态的共同出口。data:local 与 data:remote 各实现一份，UI 只认这个接口。
 *
 * 与 ANDROID.md §二 的 EtsRepository 对应：只换 Repository 实现，领域模型与 Compose
 * 界面完全共用。
 */
interface EtsRepository {
    val mode: AppMode

    /** 读当前登录快照（不发网络请求）。 */
    fun snapshot(): RepoSnapshot

    /**
     * 登录。
     *
     * 本地模式：id 是 ETS 手机号，secret 是 ETS 密码（必要时自动走设备绑定）。
     * 托管模式：id 是站点口令用户，secret 是口令 / 或 OIDC access_token。
     */
    suspend fun login(id: String, secret: String): RepoSnapshot

    suspend fun logout()

    suspend fun homeworks(status: HomeworkStatus = HomeworkStatus.CURRENT): List<Homework>

    /** 只读解析：下载 → 解密 → 解析 → 官方模板映射，不发任何写请求。 */
    suspend fun parse(
        homework: Homework,
        progress: (TaskProgress) -> Unit = {},
        cancel: CancelProbe = CancelProbe.NEVER,
    ): ParseOutcome

    /** 自动完成：真实提交，不可撤销。调用方必须已拿到用户显式确认。 */
    suspend fun autoComplete(
        homework: Homework,
        config: AutoConfig,
        progress: (TaskProgress) -> Unit = {},
        cancel: CancelProbe = CancelProbe.NEVER,
    ): AutoOutcome
}
