package cn.xlumi.etscaper.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import cn.xlumi.etscaper.AppContainer
import cn.xlumi.etscaper.BuildConfig
import cn.xlumi.etscaper.core.model.AppMode
import cn.xlumi.etscaper.core.model.AutoConfig
import cn.xlumi.etscaper.core.model.AutoOutcome
import cn.xlumi.etscaper.core.model.CancelProbe
import cn.xlumi.etscaper.core.model.EtsException
import cn.xlumi.etscaper.core.model.Homework
import cn.xlumi.etscaper.core.model.HomeworkStatus
import cn.xlumi.etscaper.core.model.ParseOutcome
import cn.xlumi.etscaper.core.model.Paper
import cn.xlumi.etscaper.core.model.RepoSnapshot
import cn.xlumi.etscaper.core.model.TaskCancelledException
import cn.xlumi.etscaper.core.model.TaskKind
import cn.xlumi.etscaper.core.model.TaskProgress
import cn.xlumi.etscaper.core.model.TaskRecord
import cn.xlumi.etscaper.core.model.TaskState
import cn.xlumi.etscaper.core.paper.PaperParser
import cn.xlumi.etscaper.core.protocol.EtsClient
import cn.xlumi.etscaper.core.protocol.EtsConfig
import cn.xlumi.etscaper.core.protocol.EtsSignature
import cn.xlumi.etscaper.data.remote.HostedAuthException
import cn.xlumi.etscaper.data.remote.XlumiIdException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** 诊断项的进度与结论：结果直接体现在这一行的状态标记上。 */
enum class ToolState { IDLE, RUNNING, OK, FAILED }

data class ToolStatus(
    val state: ToolState = ToolState.IDLE,
    val detail: String = "",
)

/** 一个页面看到的所有状态。 */
data class UiState(
    val mode: AppMode = AppMode.LOCAL,
    val snapshot: RepoSnapshot = RepoSnapshot(),
    val status: HomeworkStatus = HomeworkStatus.CURRENT,
    val homeworks: List<Homework> = emptyList(),
    val selected: Homework? = null,
    val paper: ParseOutcome? = null,
    val progress: TaskProgress? = null,
    val autoOutcome: AutoOutcome? = null,
    val lastTask: TaskRecord? = null,
    val history: List<TaskRecord> = emptyList(),
    val busy: String = "",
    val refreshingHomeworks: Boolean = false,
    val stopping: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val connect: ToolStatus = ToolStatus(),
    val tts: ToolStatus = ToolStatus(),
    /** 诊断项失败时的一次性提示：登录页用 Toast 显示，避免被底部面板挡住。 */
    val toolError: String? = null,
    /** 登录表单里的就地说明（不弹条），与网页端一致。 */
    val loginError: String? = null,
    /** e 听说要求短信验证码时，展开验证码输入。 */
    val needSmsCode: Boolean = false,
    /** xLumi ID 要求两步验证码。 */
    val xlumiTwoFactor: Boolean = false,
    /** 改用邮箱验证码登录。 */
    val xlumiOtpMode: Boolean = false,
    /** 邮箱验证码已发出。 */
    val xlumiOtpSent: Boolean = false,
    val tab: Int = 0,
)

class MainViewModel(private val container: AppContainer) : ViewModel() {

    private val _state = MutableStateFlow(
        UiState(mode = container.mode, snapshot = container.repository().snapshot()),
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var taskJob: Job? = null

    /** 协作式取消探针：engine 在每个安全检查点问一次。 */
    private val cancelFlag = AtomicBoolean(false)

    private val cancelProbe = CancelProbe { cancelFlag.get() }

    init {
        restoreLatestTask()
    }

    // -----------------------------------------------------------------------
    // 形态与登录
    // -----------------------------------------------------------------------

    fun switchMode(mode: AppMode) {
        if (mode == _state.value.mode) return
        container.switchMode(mode)
        _state.value = _state.value.copy(
            mode = mode,
            snapshot = container.repository().snapshot(),
            homeworks = emptyList(),
            selected = null,
            paper = null,
            autoOutcome = null,
            error = null,
            notice = null,
            loginError = null,
            needSmsCode = false,
            xlumiTwoFactor = false,
            xlumiOtpMode = false,
            xlumiOtpSent = false,
        )
    }

    fun loginLocal(phone: String, password: String) = launchBusy("正在登录") {
        val snapshot = container.localRepository.login(phone.trim(), password)
        _state.value = _state.value.copy(snapshot = snapshot, loginError = null)
    }

    /** 托管模式第二段：e 听说账号换 token；428 时服务端要求短信验证码。 */
    fun loginHosted(
        phone: String,
        etsPassword: String,
        smsCode: String = "",
        rememberBinding: Boolean = true,
    ) {
        if (_state.value.busy.isNotEmpty()) return
        viewModelScope.launch {
            _state.value = _state.value.copy(
                busy = "正在登录",
                error = null,
                notice = null,
                loginError = null,
            )
            try {
                val snapshot = container.remoteRepository.signIn(
                    phone = phone.trim(),
                    etsPassword = etsPassword,
                    smsCode = smsCode.trim().ifEmpty { null },
                    rememberBinding = rememberBinding,
                )
                _state.value = _state.value.copy(
                    snapshot = snapshot,
                    busy = "",
                    loginError = null,
                    needSmsCode = false,
                    notice = "已登录 e 听说账号",
                )
            } catch (exc: HostedAuthException) {
                _state.value = _state.value.copy(
                    busy = "",
                    loginError = ErrorText.of(exc),
                    needSmsCode = exc.needSms || _state.value.needSmsCode,
                    snapshot = container.remoteRepository.snapshot(),
                )
            } catch (exc: Exception) {
                _state.value = _state.value.copy(
                    busy = "",
                    loginError = ErrorText.of(exc),
                )
            }
        }
    }

    /** 托管模式第一段：直接用 xLumi ID 的登录接口换会话身份，不经过浏览器。 */
    fun xlumiSignIn(account: String, idPassword: String) = xlumiBusy("正在验证身份") {
        container.remoteRepository.xlumiSignIn(account, idPassword)
    }

    fun xlumiSendOtp(email: String) {
        if (_state.value.busy.isNotEmpty()) return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在发送验证码", loginError = null)
            try {
                container.remoteRepository.xlumiRequestEmailOtp(email)
                _state.value = _state.value.copy(
                    busy = "",
                    xlumiOtpSent = true,
                    notice = "验证码已发到邮箱，10 分钟内有效",
                )
            } catch (exc: Exception) {
                _state.value = _state.value.copy(busy = "", loginError = ErrorText.of(exc))
            }
        }
    }

    fun xlumiSignInOtp(email: String, code: String) = xlumiBusy("正在验证身份") {
        container.remoteRepository.xlumiSignInWithOtp(email, code)
    }

    fun xlumiVerifyTwoFactor(code: String) = xlumiBusy("正在验证两步验证码") {
        container.remoteRepository.xlumiVerifyTwoFactor(code)
    }

    private fun xlumiBusy(label: String, block: suspend () -> cn.xlumi.etscaper.core.model.RepoSnapshot) {
        if (_state.value.busy.isNotEmpty()) return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = label, loginError = null)
            try {
                val snapshot = block()
                _state.value = _state.value.copy(
                    snapshot = snapshot,
                    busy = "",
                    loginError = null,
                    needSmsCode = false,
                    xlumiTwoFactor = false,
                    xlumiOtpSent = false,
                    notice = when {
                        snapshot.etsBound -> "身份已验证，直接接着用上次的账号"
                        else -> "身份已验证，绑定一次 e 听说账号即可使用"
                    },
                )
            } catch (exc: XlumiIdException) {
                // 要求两步验证只是流程往下走一步：切到验证码输入，不当成错误提示。
                _state.value = _state.value.copy(
                    busy = "",
                    xlumiTwoFactor = exc.twoFactorRequired || _state.value.xlumiTwoFactor,
                    loginError = if (exc.twoFactorRequired) null else ErrorText.of(exc),
                )
            } catch (exc: HostedAuthException) {
                _state.value = _state.value.copy(
                    busy = "",
                    loginError = ErrorText.of(exc),
                    snapshot = container.remoteRepository.snapshot(),
                )
            } catch (exc: Exception) {
                _state.value = _state.value.copy(busy = "", loginError = ErrorText.of(exc))
            }
        }
    }

    /** 在「密码 / 邮箱验证码」之间切换时清掉上一步的残留。 */
    fun xlumiSwitchOtpMode(enabled: Boolean) {
        _state.value = _state.value.copy(
            xlumiOtpMode = enabled,
            xlumiOtpSent = false,
            xlumiTwoFactor = false,
            loginError = null,
        )
    }

    fun clearLoginError() {
        _state.value = _state.value.copy(loginError = null)
    }

    fun logout() {
        viewModelScope.launch {
            runCatching {
                when (_state.value.mode) {
                    AppMode.LOCAL -> container.localRepository.logout()
                    AppMode.HOSTED -> container.remoteRepository.logout()
                }
            }
            _state.value = _state.value.copy(
                snapshot = container.repository().snapshot(),
                homeworks = emptyList(),
                selected = null,
                paper = null,
                autoOutcome = null,
                lastTask = null,
                history = emptyList(),
                notice = "已退出登录",
            )
        }
    }

    // -----------------------------------------------------------------------
    // 作业列表
    // -----------------------------------------------------------------------

    fun loadHomeworks(status: HomeworkStatus = _state.value.status) {
        viewModelScope.launch {
            _state.value = _state.value.copy(
                status = status,
                busy = "正在刷新",
                refreshingHomeworks = true,
                error = null,
                notice = null,
            )
            try {
                val list = container.repository().homeworks(status)
                _state.value = _state.value.copy(status = status, homeworks = list)
            } catch (exc: Exception) {
                failWith(exc)
            } finally {
                _state.value = _state.value.copy(busy = "", refreshingHomeworks = false)
            }
        }
    }

    fun select(homework: Homework) {
        val same = _state.value.selected?.id == homework.id
        _state.value = _state.value.copy(
            selected = homework,
            paper = if (same) _state.value.paper else null,
            autoOutcome = if (same) _state.value.autoOutcome else null,
            tab = 0,
            error = null,
        )
        if (!same) restoreTaskFor(homework.id)
    }

    // -----------------------------------------------------------------------
    // 解析（只读）
    // -----------------------------------------------------------------------

    fun parseSelected() {
        val homework = _state.value.selected ?: return
        cancelFlag.set(false)
        taskJob = viewModelScope.launch {
            _state.value = _state.value.copy(
                busy = "正在解析",
                stopping = false,
                progress = TaskProgress(label = "准备中"),
                error = null,
            )
            val startedAt = System.currentTimeMillis()
            try {
                val outcome = container.repository().parse(
                    homework = homework,
                    progress = { progress -> _state.value = _state.value.copy(progress = progress) },
                    cancel = cancelProbe,
                )
                val record = TaskRecord(
                    id = "parse-${homework.id}-${UUID.randomUUID().toString().take(6)}",
                    kind = TaskKind.PARSE,
                    homeworkId = homework.id,
                    homeworkName = homework.name,
                    profileId = profileId(),
                    state = TaskState.DONE,
                    startedAt = startedAt,
                    finishedAt = System.currentTimeMillis(),
                    summary = buildString {
                        if (outcome.fromCache) append("已缓存 · ")
                        append("${outcome.paper.questions.size} 题 · 满分 ${fmt(outcome.paper.totalScore)} 分")
                        outcome.paper.region.takeIf { it.isNotEmpty() }?.let { append(" · $it") }
                    },
                    paperTotal = outcome.paper.totalScore,
                    totalCount = outcome.paper.questions.size,
                    questions = outcome.paper.questions,
                    diagnostics = outcome.diagnostics,
                )
                saveRecord(record)
                _state.value = _state.value.copy(
                    paper = outcome,
                    lastTask = record,
                    progress = null,
                    busy = "",
                    stopping = false,
                    tab = 0,
                    notice = record.summary,
                )
            } catch (exc: TaskCancelledException) {
                onCancelled(exc, TaskKind.PARSE, homework, startedAt)
            } catch (exc: Exception) {
                failWith(exc)
            }
        }
    }

    // -----------------------------------------------------------------------
    // 自动完成（真实提交）
    // -----------------------------------------------------------------------

    fun startAuto(config: AutoConfig) {
        val homework = _state.value.selected ?: return
        cancelFlag.set(false)
        val startedAt = System.currentTimeMillis()
        taskJob = viewModelScope.launch {
            _state.value = _state.value.copy(
                busy = if (config.dryRun) "正在试算" else "正在提交",
                stopping = false,
                progress = TaskProgress(label = "准备中"),
                error = null,
                autoOutcome = null,
            )
            try {
                val outcome = container.repository().autoComplete(
                    homework = homework,
                    config = config,
                    progress = { progress -> _state.value = _state.value.copy(progress = progress) },
                    cancel = cancelProbe,
                )
                val record = TaskRecord(
                    id = "${if (config.dryRun) "plan" else "auto"}-${homework.id}-${UUID.randomUUID().toString().take(6)}",
                    kind = TaskKind.AUTO,
                    homeworkId = homework.id,
                    homeworkName = homework.name,
                    profileId = profileId(),
                    state = if (outcome.cancelled) TaskState.CANCELLED else TaskState.DONE,
                    startedAt = startedAt,
                    finishedAt = System.currentTimeMillis(),
                    summary = outcome.message,
                    paperTotal = outcome.paperTotal,
                    targetRate = config.targetRate,
                    finalScore = outcome.finalScore,
                    officialScore = outcome.officialScore,
                    cancelled = outcome.cancelled,
                    syncedCount = outcome.synced,
                    totalCount = outcome.total,
                    submissions = outcome.submissions,
                )
                if (!config.dryRun) saveRecord(record) else _state.value = _state.value.copy(lastTask = record)
                _state.value = _state.value.copy(
                    autoOutcome = outcome,
                    lastTask = record,
                    progress = null,
                    busy = "",
                    stopping = false,
                    tab = 1,
                    notice = outcome.message,
                )
            } catch (exc: TaskCancelledException) {
                onCancelled(exc, TaskKind.AUTO, homework, startedAt, config)
            } catch (exc: Exception) {
                failWith(exc)
            }
        }
    }

    /**
     * 终止：先置协作式取消标记，等 engine 走到下一个安全检查点自己退出
     * （这样能拿到「已提交 N/M 题」的对账文案）；再点一次就硬取消协程。
     */
    fun stopTask() {
        if (taskJob == null) return
        if (!cancelFlag.get()) {
            cancelFlag.set(true)
            _state.value = _state.value.copy(
                stopping = true,
                notice = "正在停止，已提交的题目会保留",
            )
            return
        }
        taskJob?.cancel()
        _state.value = _state.value.copy(
            busy = "",
            stopping = false,
            progress = null,
            notice = "已强制停止",
        )
    }

    // -----------------------------------------------------------------------
    // 诊断：检测服务器连接 / 测试语音合成
    //
    // 两项都只看「这条链通不通」：不碰真实账号，也不把官方的账号侧报错
    // （密码错误、账号不存在）当成连接失败——那本来就不是这一项要回答的问题。
    // -----------------------------------------------------------------------

    fun runConnectProbe() {
        if (_state.value.connect.state == ToolState.RUNNING) return
        viewModelScope.launch {
            _state.value = _state.value.copy(
                connect = ToolStatus(ToolState.RUNNING),
                toolError = null,
            )
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    when (_state.value.mode) {
                        AppMode.LOCAL -> probeEtsLink()
                        AppMode.HOSTED -> {
                            container.remoteRepository.ping()
                            "托管服务可达 · ${container.remoteRepository.snapshot().oidcProvider.ifEmpty { "ets.xlumi.cn" }}"
                        }
                    }
                }
            }
            outcome.onSuccess { detail ->
                _state.value = _state.value.copy(
                    connect = ToolStatus(ToolState.OK, detail),
                    snapshot = container.repository().snapshot(),
                )
            }.onFailure { exc ->
                val text = ErrorText.of(exc)
                _state.value = _state.value.copy(
                    connect = ToolStatus(ToolState.FAILED, text),
                    toolError = text,
                )
            }
        }
    }

    /**
     * 本地模式的连通性探针：用空账号发一次签名请求。
     *
     * 只要拿到带 `code` 的响应，就说明域名解析、TLS、签名这三段都通了；官方回什么都
     * 不影响结论，所以这里刻意不带真实手机号和密码。
     */
    private fun probeEtsLink(): String {
        val secret = BuildConfig.ETS100_SECRET_KEY
        if (secret.isEmpty()) {
            throw EtsException("缺少本地签名配置，无法发起请求", EtsException.Kind.CONFIG)
        }
        val raw = EtsClient(secret).postRaw(
            "user/login",
            EtsSignature.paramsOf(
                "sn" to EtsConfig.SN,
                "phone" to "",
                "password" to "",
                "device_code" to "probe|probe",
                "device_name" to EtsConfig.DEVICE_NAME,
                "version" to EtsConfig.VERSION_LOGIN,
                "local_ip" to EtsConfig.LOCAL_IP,
                "system" to EtsConfig.SYSTEM,
                "global_client_version" to EtsConfig.GLOBAL_CLIENT_VERSION,
                "sign_response" to 1,
            ),
        )
        if (raw["code"] == null) {
            throw EtsException("服务器响应里没有状态码，接口可能已变更", EtsException.Kind.BUSINESS)
        }
        return "e 听说接口可达，签名校验通过"
    }

    /** 试合成一句：验证 edge-tts 这条链在这台机器、这个网络下能不能用。 */
    fun runTtsProbe() {
        if (_state.value.tts.state == ToolState.RUNNING) return
        viewModelScope.launch {
            _state.value = _state.value.copy(
                tts = ToolStatus(ToolState.RUNNING),
                toolError = null,
            )
            val outcome = withContext(Dispatchers.IO) {
                val tts = cn.xlumi.etscaper.core.engine.EdgeTts()
                val startedAt = System.currentTimeMillis()
                val audio = runCatching {
                    tts.synthesize("Hello, this is a synthesis check from ETScaper.")
                }.getOrNull()
                val cost = System.currentTimeMillis() - startedAt
                val stats = tts.stats()
                if (audio == null || audio.isEmpty()) {
                    Result.failure(
                        EtsException(
                            "语音合成不可用（${stats.disabledReason.ifEmpty { "连接失败" }}），提交时会自动改用静音占位",
                            EtsException.Kind.BUSINESS,
                        ),
                    )
                } else {
                    Result.success("语音合成正常：${audio.size} 字节 · 耗时 $cost ms")
                }
            }
            outcome.onSuccess { detail ->
                _state.value = _state.value.copy(tts = ToolStatus(ToolState.OK, detail))
            }.onFailure { exc ->
                val text = ErrorText.of(exc)
                _state.value = _state.value.copy(
                    tts = ToolStatus(ToolState.FAILED, text),
                    toolError = text,
                )
            }
        }
    }

    fun clearToolError() {
        _state.value = _state.value.copy(toolError = null)
    }

    // -----------------------------------------------------------------------
    // 离线示例卷（DEBUG）
    // -----------------------------------------------------------------------

    fun loadDemoPaper() {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = "正在准备示例试卷", error = null)
            try {
                val parsed = withContext(Dispatchers.IO) {
                    val dir = DemoPaper.materialize(container.cacheDir)
                    val paper = PaperParser.parsePaperDir(dir, null)
                    paper.copy(questions = PaperParser.generateQuestions(paper))
                }
                val diagnostics = container.localRepository.diagnostics(parsed)
                val total = if (parsed.totalScore > 0.0) parsed.totalScore else parsed.questions.sumOf { it.point }
                val homework = Homework(
                    id = "demo",
                    name = "示例试卷",
                    totalPoint = total,
                    totalScore = total,
                    engineArea = parsed.region,
                    status = HomeworkStatus.CURRENT.code,
                )
                val record = TaskRecord(
                    id = "parse-demo",
                    kind = TaskKind.PARSE,
                    homeworkId = homework.id,
                    homeworkName = homework.name,
                    profileId = profileId(),
                    state = TaskState.DONE,
                    startedAt = System.currentTimeMillis(),
                    finishedAt = System.currentTimeMillis(),
                    summary = "${parsed.questions.size} 题 · 满分 ${fmt(total)} 分",
                    paperTotal = total,
                    totalCount = parsed.questions.size,
                    questions = parsed.questions,
                    diagnostics = diagnostics,
                )
                saveRecord(record)
                _state.value = _state.value.copy(
                    selected = homework,
                    paper = ParseOutcome(paper = parsed.copy(totalScore = total), diagnostics = diagnostics),
                    lastTask = record,
                    busy = "",
                    tab = 0,
                )
            } catch (exc: Exception) {
                failWith(exc)
            }
        }
    }

    // -----------------------------------------------------------------------
    // 任务账本 / 工作台
    // -----------------------------------------------------------------------

    fun refreshHostedSession() {
        if (_state.value.mode != AppMode.HOSTED) return
        viewModelScope.launch {
            runCatching { container.remoteRepository.refreshState() }
                .onSuccess {
                    _state.value = _state.value.copy(
                        snapshot = container.remoteRepository.snapshot(),
                    )
                }
                .onFailure { exc ->
                    _state.value = _state.value.copy(error = ErrorText.of(exc))
                }
        }
    }

    /** 从账本回放一条任务：解析任务连题表一起恢复，提交任务恢复成绩单。 */
    fun openHistoryTask(record: TaskRecord) {
        val homework = Homework(
            id = record.homeworkId,
            name = record.homeworkName,
            totalPoint = record.paperTotal,
            totalScore = record.paperTotal,
        )
        val paper = if (record.questions.isNotEmpty()) {
            ParseOutcome(
                paper = Paper(
                    questions = record.questions,
                    totalScore = record.paperTotal,
                ),
                diagnostics = record.diagnostics,
                fromCache = true,
            )
        } else {
            null
        }
        _state.value = _state.value.copy(
            selected = homework,
            paper = paper ?: _state.value.paper,
            lastTask = record,
            autoOutcome = if (record.kind == TaskKind.AUTO) container.store.autoOutcome(record) else null,
            tab = if (record.kind == TaskKind.AUTO) 1 else 0,
        )
    }

    fun historyRecords(): List<TaskRecord> = container.store.tasks(profileId())

    fun selectTab(index: Int) {
        _state.value = _state.value.copy(tab = index)
    }

    /** 宽屏两栏模式下「返回」只是取消选中，把右栏清空。 */
    fun clearSelection() {
        _state.value = _state.value.copy(selected = null, paper = null, autoOutcome = null, tab = 0)
    }

    fun clearMessages() {
        _state.value = _state.value.copy(error = null, notice = null)
    }
    fun exportText(record: TaskRecord?): String {
        val target = record ?: _state.value.lastTask ?: return ""
        return container.store.exportText(target)
    }

    // -----------------------------------------------------------------------
    // 内部
    // -----------------------------------------------------------------------

    private fun profileId(): String = container.store.activeProfile()?.id ?: "anonymous"

    private fun restoreLatestTask() {
        val latest = runCatching { container.store.tasks(profileId()).firstOrNull() }.getOrNull() ?: return
        _state.value = _state.value.copy(lastTask = latest)
        if (latest.kind == TaskKind.AUTO) {
            runCatching { container.store.autoOutcome(latest) }.getOrNull()?.let { outcome ->
                _state.value = _state.value.copy(autoOutcome = outcome)
            }
        }
    }

    /** 换作业时把它自己的历史找回来（重启后成绩单 tab 不再是空的）。 */
    private fun restoreTaskFor(homeworkId: String) {
        val record = runCatching {
            container.store.tasks(profileId()).firstOrNull { it.homeworkId == homeworkId }
        }.getOrNull() ?: return
        _state.value = _state.value.copy(
            lastTask = record,
            autoOutcome = if (record.kind == TaskKind.AUTO) container.store.autoOutcome(record) else null,
        )
    }

    private fun onCancelled(
        exc: TaskCancelledException,
        kind: TaskKind,
        homework: Homework,
        startedAt: Long,
        config: AutoConfig? = null,
    ) {
        val message = exc.message.orEmpty().ifEmpty { "任务已终止" }
        val counts = CANCELLED_COUNTS.find(message)
        val synced = counts?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val total = counts?.groupValues?.getOrNull(2)?.toIntOrNull() ?: _state.value.paper?.paper?.questions?.size ?: 0
        val record = TaskRecord(
            id = "cancelled-${homework.id}-${UUID.randomUUID().toString().take(6)}",
            kind = kind,
            homeworkId = homework.id,
            homeworkName = homework.name,
            profileId = profileId(),
            state = TaskState.CANCELLED,
            startedAt = startedAt,
            finishedAt = System.currentTimeMillis(),
            summary = message,
            paperTotal = _state.value.paper?.paper?.totalScore ?: homework.paperTotal,
            targetRate = config?.targetRate ?: 0.0,
            cancelled = true,
            syncedCount = synced,
            totalCount = total,
        )
        saveRecord(record)
        _state.value = _state.value.copy(
            busy = "",
            progress = null,
            stopping = false,
            lastTask = record,
            notice = message,
            tab = if (kind == TaskKind.AUTO) 1 else _state.value.tab,
        )
    }

    private fun saveRecord(record: TaskRecord) {
        runCatching { container.store.saveTask(record) }
    }

    private fun launchBusy(label: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = label, error = null, notice = null)
            try {
                block()
            } catch (exc: Exception) {
                failWith(exc)
            } finally {
                _state.value = _state.value.copy(busy = "")
            }
        }
    }

    private fun failWith(exc: Exception) {
        _state.value = _state.value.copy(
            busy = "",
            progress = null,
            stopping = false,
            error = ErrorText.of(exc),
        )
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            MainViewModel(container) as T
    }

    private companion object {
        /** 从「已提交 3/32 题，未上报总分」里把两个数抠出来落账本。 */
        val CANCELLED_COUNTS = Regex("已提交\\s*(\\d+)\\s*/\\s*(\\d+)\\s*题")
    }
}
