package cn.xlumi.etscaper.data.local

import cn.xlumi.etscaper.core.auth.EtsAuthService
import cn.xlumi.etscaper.core.auth.SmsVerificationRequiredException
import cn.xlumi.etscaper.core.auth.TokenLock
import cn.xlumi.etscaper.core.engine.AutoCompleteEngine
import cn.xlumi.etscaper.core.engine.EdgeTts
import cn.xlumi.etscaper.core.engine.TtsSynthesizer
import cn.xlumi.etscaper.core.model.AppMode
import cn.xlumi.etscaper.core.model.AutoConfig
import cn.xlumi.etscaper.core.model.AutoOutcome
import cn.xlumi.etscaper.core.model.CancelProbe
import cn.xlumi.etscaper.core.model.EtsException
import cn.xlumi.etscaper.core.model.EtsRepository
import cn.xlumi.etscaper.core.model.Homework
import cn.xlumi.etscaper.core.model.HomeworkStatus
import cn.xlumi.etscaper.core.model.ParseOutcome
import cn.xlumi.etscaper.core.model.Profile
import cn.xlumi.etscaper.core.model.RepoSnapshot
import cn.xlumi.etscaper.core.model.TaskProgress
import cn.xlumi.etscaper.core.protocol.CdnDownloader
import cn.xlumi.etscaper.core.protocol.EtsClient
import cn.xlumi.etscaper.core.protocol.EtsConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * 本地模式：协议栈直接跑在手机上（ANDROID.md §3）。
 *
 * 不依赖任何服务器；除「同一 ETS 账号同时只跑一个任务」外，与服务端无关。
 */
class LocalRepository(
    private val store: LocalStore,
    private val signingSecret: String,
    workDir: File,
    /** 语音合成：默认 edge-tts，失败自动回退 36 字节静音帧（ANDROID.md §3.3）。 */
    private val tts: TtsSynthesizer = EdgeTts(),
) : EtsRepository {

    private val client = EtsClient(signingSecret)
    private val auth = EtsAuthService(client)
    private val tokenLock = TokenLock(auth)
    private val engine = AutoCompleteEngine(
        auth = auth,
        client = client,
        tokenLock = tokenLock,
        workDir = workDir,
        tts = tts,
    )

    /** 这一轮用到的合成器统计（写进任务摘要，看出到底用了真语音还是静音帧）。 */
    fun ttsStats(): cn.xlumi.etscaper.core.engine.TtsStats = tts.stats()

    private var profile: Profile? = null
    private var baseUrl: String = EtsConfig.CDN_BASE_URL

    override val mode: AppMode = AppMode.LOCAL

    /** 启动时挂上已保存的档案（不自动联网，token 由下次操作触发刷新）。 */
    fun attachProfile(value: Profile?) {
        profile = value
        if (value == null) {
            tokenLock.clear()
            return
        }
        val password = store.readSecret("ets:${value.id}").orEmpty()
        val deviceCode = value.deviceCode.ifEmpty { auth.generateDeviceCode() }
        tokenLock.configure(
            deviceCode = deviceCode,
            phone = value.etsPhone,
            password = password,
            ecardId = value.ecardId,
            token = "",
            parentAccountId = "",
        )
        if (value.deviceCode.isEmpty()) {
            store.saveProfile(value.copy(deviceCode = deviceCode))
            profile = value.copy(deviceCode = deviceCode)
        }
    }

    override fun snapshot(): RepoSnapshot {
        val current = profile
        val session = tokenLock.current
        return RepoSnapshot(
            mode = AppMode.LOCAL,
            loggedIn = session.token.isNotEmpty() && session.parentAccountId.isNotEmpty(),
            displayName = current?.displayName.orEmpty(),
            etsPhone = current?.etsPhone.orEmpty(),
            baseUrl = baseUrl,
            deviceCode = session.deviceCode,
            selectedEcardId = current?.ecardId.orEmpty(),
            secretConfigured = signingSecret.isNotEmpty(),
        )
    }

    /** 本地登录：设备码 + 账密 → token → 父账户；密码进 Keystore 保险箱。 */
    override suspend fun login(id: String, secret: String): RepoSnapshot = withContext(Dispatchers.IO) {
        if (signingSecret.isEmpty()) {
            throw EtsException(
                "内置签名密钥为空，无法走本地模式",
                EtsException.Kind.CONFIG,
            )
        }
        val existing = profile
        val deviceCode = existing?.deviceCode?.takeIf { it.isNotEmpty() } ?: auth.generateDeviceCode()
        val token = try {
            auth.loginWithFallback(id, secret, deviceCode)
        } catch (exc: SmsVerificationRequiredException) {
            throw EtsException(exc.message.orEmpty(), EtsException.Kind.AUTH, exc)
        }
        val selection = auth.getEcardSelection(token, existing?.ecardId?.takeIf { it.isNotEmpty() })
        val saved = Profile(
            id = existing?.id ?: UUID.randomUUID().toString().replace("-", "").take(16),
            mode = AppMode.LOCAL,
            displayName = selection.selected.name.ifEmpty { id },
            baseUrl = EtsConfig.CDN_BASE_URL,
            etsPhone = id,
            ecardId = selection.selected.id,
            deviceCode = deviceCode,
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
            lastUsedAt = System.currentTimeMillis(),
        )
        store.saveProfile(saved)
        store.saveSecret("ets:${saved.id}", secret)
        store.setActiveProfile(saved.id)
        profile = saved
        tokenLock.configure(
            deviceCode = deviceCode,
            phone = id,
            password = secret,
            ecardId = selection.selected.id,
            token = token,
            parentAccountId = selection.parentAccountId,
        )
        snapshot().copy(accounts = selection.accounts)
    }

    override suspend fun logout() {
        withContext(Dispatchers.IO) {
            profile?.let { store.deleteProfile(it.id) }
            profile = null
            tokenLock.clear()
            store.setActiveProfile("")
        }
    }

    override suspend fun homeworks(status: HomeworkStatus): List<Homework> = withContext(Dispatchers.IO) {
        val page = tokenLock.withToken { token ->
            val parent = tokenLock.current.parentAccountId
            if (parent.isEmpty()) throw EtsException("缺少父账户，请重新登录", EtsException.Kind.AUTH)
            auth.getHomeworkList(token, parent, status)
        }
        baseUrl = page.baseUrl
        profile?.id?.let { store.cacheHomeworks(it, page.homeworks) }
        page.homeworks
    }

    override suspend fun parse(
        homework: Homework,
        progress: (TaskProgress) -> Unit,
        cancel: CancelProbe,
    ): ParseOutcome = withContext(Dispatchers.IO) {
        val profileId = profile?.id.orEmpty()
        val fingerprint = fingerprint(homework)

        // 同一份卷子（包清单 + 模板 id + 卷面总分相同）不再重新下载：直接回放缓存。
        if (profileId.isNotEmpty()) {
            val cached = store.parsedPaper(profileId, homework.id, fingerprint)
            if (cached != null && cached.questions.isNotEmpty()) {
                progress(TaskProgress(stage = 1, stageCount = 8, label = "命中解析缓存（${cached.questions.size} 题）"))
                return@withContext ParseOutcome(
                    paper = cached,
                    diagnostics = containerDiagnostics(cached),
                    fromCache = true,
                )
            }
        }

        val outcome = engine.parse(homework, baseUrl, progress, cancel.signal())
        if (profileId.isNotEmpty()) {
            runCatching { store.saveParsedPaper(profileId, homework.id, fingerprint, outcome.paper) }
        }
        outcome
    }

    override suspend fun autoComplete(
        homework: Homework,
        config: AutoConfig,
        progress: (TaskProgress) -> Unit,
        cancel: CancelProbe,
    ): AutoOutcome = withContext(Dispatchers.IO) {
        engine.run(homework, baseUrl, config, progress, cancel.signal())
    }

    /** 对账要用官方模板原文，缓存里的 paper 自带 resJson。 */
    private fun containerDiagnostics(paper: cn.xlumi.etscaper.core.model.Paper): cn.xlumi.etscaper.core.model.Diagnostics =
        runCatching { diagnostics(paper) }.getOrElse {
            cn.xlumi.etscaper.core.model.Diagnostics(summary = "缓存回放：官方模板对账未重算")
        }

    private fun CancelProbe.signal(): CdnDownloader.CancellationSignal =
        CdnDownloader.CancellationSignal { isCancelled() }

    /** 解析缓存键：包清单 + 模板 id + 卷面总分。 */
    private fun fingerprint(homework: Homework): String =
        (homework.contents.joinToString(",") { it.url } + "|" + homework.template.id + "|" + homework.paperTotal)
            .hashCode().toUInt().toString(16)

    /** 只读对账：拿官方模板与解析结果比题量与分值（不发任何请求）。 */
    fun diagnostics(paper: cn.xlumi.etscaper.core.model.Paper): cn.xlumi.etscaper.core.model.Diagnostics =
        engine.buildDiagnostics(paper, paper.resJson, emptyList())
}
