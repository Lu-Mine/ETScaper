package cn.xlumi.etscaper.data.remote

import cn.xlumi.etscaper.core.model.AppMode
import cn.xlumi.etscaper.core.model.AutoConfig
import cn.xlumi.etscaper.core.model.AutoOutcome
import cn.xlumi.etscaper.core.model.CancelProbe
import cn.xlumi.etscaper.core.model.Diagnostics
import cn.xlumi.etscaper.core.model.DiagnosticsSection
import cn.xlumi.etscaper.core.model.EcardAccount
import cn.xlumi.etscaper.core.model.EtsException
import cn.xlumi.etscaper.core.model.EtsRepository
import cn.xlumi.etscaper.core.model.Homework
import cn.xlumi.etscaper.core.model.HomeworkContent
import cn.xlumi.etscaper.core.model.HomeworkStatus
import cn.xlumi.etscaper.core.model.ParseOutcome
import cn.xlumi.etscaper.core.model.Paper
import cn.xlumi.etscaper.core.model.Question
import cn.xlumi.etscaper.core.model.RepoSnapshot
import cn.xlumi.etscaper.core.model.SubmittedRecord
import cn.xlumi.etscaper.core.model.TaskCancelledException
import cn.xlumi.etscaper.core.model.TaskProgress
import cn.xlumi.etscaper.core.model.TemplateRef
import cn.xlumi.etscaper.core.protocol.EtsSignature
import cn.xlumi.etscaper.core.protocol.arrOrEmpty
import cn.xlumi.etscaper.core.protocol.doubleAt
import cn.xlumi.etscaper.core.protocol.intAt
import cn.xlumi.etscaper.core.protocol.obj
import cn.xlumi.etscaper.core.protocol.objOrNull
import cn.xlumi.etscaper.core.protocol.objectEntries
import cn.xlumi.etscaper.core.protocol.str
import cn.xlumi.etscaper.core.protocol.strAt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** 托管模式的登录态快照。 */
data class HostedState(
    val loggedIn: Boolean = false,
    val sessionId: String = "",
    val phone: String = "",
    val parentAccountId: String = "",
    val selectedEcardId: String = "",
    val deviceCode: String = "",
    val accounts: List<EcardAccount> = emptyList(),
    val oidcRequired: Boolean = false,
    val oidcAuthenticated: Boolean = false,
    val oidcProvider: String = "",
    val oidcIdentity: String = "",
    val etsBound: Boolean = false,
)

/** 身份侧异常（外部身份未验证 / 需要短信验证码 / e 听说账号密码不对）。 */
class HostedAuthException(
    message: String,
    val needSms: Boolean = false,
    val needOidc: Boolean = false,
    val statusCode: Int = 0,
) : Exception(message)

/** 会话标识存哪里由上层决定：服务端按 `X-Session-Id` 认出同一个会话。 */
interface SessionIdStore {
    fun load(): String
    fun save(id: String)
}

class MemorySessionIdStore : SessionIdStore {
    private var id: String = ""

    override fun load(): String = id

    override fun save(id: String) {
        this.id = id
    }
}

/**
 * 托管模式：直接把 backend/app.py 的接口当后端用（ANDROID.md §4）。
 *
 * 登录流程与网页端一致，两段式：
 * 1. xLumi ID（OIDC，PKCE）验证身份 —— 应用内 WebView 完成，不跳出 App；
 * 2. 用 e 听说手机号 + 密码换取 ETS 会话 —— 原生表单提交，成功后服务端按 `sub` 记住绑定。
 *
 * 会话不靠 Cookie：服务端按 `X-Session-Id` 认会话（与网页端每个标签页一个 sid 同策略），
 * 所以本机保存一个 sid 就能在重启后接着用，也不会和系统浏览器的登录态互相踩。
 */
class RemoteRepository(
    private val baseUrl: String = DEFAULT_BASE_URL,
    cookieStore: CookieStore = MemoryCookieStore(),
    sessionStore: SessionIdStore = MemorySessionIdStore(),
) : EtsRepository {

    private val cookies = PersistentCookieJar(cookieStore)
    private val json = EtsSignature.JSON
    private val http: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookies)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    /** 与网页端相同的策略：每个客户端一个稳定 sid，服务端据此区分会话。 */
    val sessionId: String = sessionStore.load().ifEmpty {
        generateSessionId().also { sessionStore.save(it) }
    }

    private var state: HostedState = HostedState()

    /** 托管模式没有解析缓存表，解析到的题数记在内存里，供 auto 汇报总数。 */
    private val parsedCounts = mutableMapOf<String, Int>()

    override val mode: AppMode = AppMode.HOSTED

    override fun snapshot(): RepoSnapshot = RepoSnapshot(
        mode = AppMode.HOSTED,
        loggedIn = state.loggedIn,
        displayName = state.phone,
        etsPhone = state.phone,
        baseUrl = baseUrl,
        deviceCode = state.deviceCode,
        selectedEcardId = state.selectedEcardId,
        accounts = state.accounts,
        secretConfigured = true,
        oidcRequired = state.oidcRequired,
        oidcAuthenticated = state.oidcAuthenticated,
        oidcProvider = state.oidcProvider,
        oidcIdentity = state.oidcIdentity,
        etsBound = state.etsBound,
    )

    // -----------------------------------------------------------------------
    // 第一段：xLumi ID 原生登录（不开网页，直接调 id.xlumi.cn 的接口）
    // -----------------------------------------------------------------------

    private val xlumi = XlumiIdFlow(baseUrl)

    /** 账号密码登录 xLumi ID，成功后接着走完授权；返回需要两步验证时抛出对应标记。 */
    suspend fun xlumiSignIn(account: String, idPassword: String): RepoSnapshot {
        xlumi.prepare()
        val ok = xlumi.signInWithPassword(account, idPassword)
        if (!ok) throw XlumiIdException("该账号需要两步验证码", twoFactorRequired = true)
        return claimTicket(xlumi.authorize())
    }

    /** 邮箱验证码登录 xLumi ID（第一步：发码）。 */
    suspend fun xlumiRequestEmailOtp(email: String) {
        xlumi.prepare()
        xlumi.requestEmailOtp(email)
    }

    /** 邮箱验证码登录 xLumi ID（第二步：验码并走完授权）。 */
    suspend fun xlumiSignInWithOtp(email: String, code: String): RepoSnapshot {
        val ok = xlumi.signInWithEmailOtp(email, code)
        if (!ok) throw XlumiIdException("该账号需要两步验证码", twoFactorRequired = true)
        return claimTicket(xlumi.authorize())
    }

    /** 两步验证码通过后继续走完授权。 */
    suspend fun xlumiVerifyTwoFactor(code: String): RepoSnapshot {
        xlumi.verifyTwoFactor(code)
        return claimTicket(xlumi.authorize())
    }

    /** 一次性凭据换成会话身份；过期或无效时给出可操作的说明。 */
    suspend fun claimTicket(ticket: String): RepoSnapshot = withContext(Dispatchers.IO) {
        val result = execute(
            "POST",
            "/api/oidc/claim",
            buildJsonObject { put("ticket", ticket) },
        )
        if (result.code == 401) {
            throw HostedAuthException(
                "登录凭据已过期，请重新输入一次账号",
                needOidc = true,
                statusCode = 401,
            )
        }
        if (result.code !in 200..299) {
            throw HostedAuthException(
                extractMessage(result.text, "身份验证未完成，请重新登录"),
                needOidc = true,
                statusCode = result.code,
            )
        }
        refreshState()
        snapshot()
    }

    suspend fun refreshState(): HostedState = withContext(Dispatchers.IO) {
        state = parseState(request("GET", "/api/state"))
        state
    }

    private fun parseState(body: JsonObject): HostedState = HostedState(
        loggedIn = body.strAt("logged_in") == "true",
        sessionId = body.strAt("session_id").ifEmpty { sessionId },
        phone = body.strAt("phone"),
        parentAccountId = body.strAt("parent_account_id"),
        selectedEcardId = body.strAt("selected_ecard_id"),
        deviceCode = body.strAt("device_code"),
        accounts = body["accounts"].arrOrEmpty().mapNotNull { element ->
            element.objOrNull()?.let { parseAccount(it) }
        },
        oidcRequired = body.strAt("oidc_required") == "true",
        oidcAuthenticated = body.strAt("oidc_authenticated") == "true",
        oidcProvider = body.strAt("oidc_provider_name"),
        oidcIdentity = oidcIdentityOf(body["oidc_user"].objOrNull()),
        etsBound = body.strAt("ets_bound") == "true",
    )

    private fun oidcIdentityOf(user: JsonObject?): String {
        if (user == null) return ""
        val username = user.strAt("username")
        if (username.isNotEmpty()) return "@$username"
        return user.strAt("name")
            .ifEmpty { user.strAt("email") }
            .ifEmpty { user.strAt("sub") }
    }

    /** 诊断用：只读服务端状态，不碰 e 听说接口，也不需要任何凭据；超时压短，别让用户盯着转圈。 */
    suspend fun ping(): HostedState = withContext(Dispatchers.IO) {
        state = parseState(request("GET", "/api/state", timeoutMs = PING_TIMEOUT_MS))
        state
    }

    /**
     * 第二段：e 听说账号换 token。
     * 428 表示需要短信验证码，401 表示 xLumi ID 会话失效，400 是官方给出的账号侧说明。
     */
    suspend fun signIn(
        phone: String,
        etsPassword: String,
        smsCode: String? = null,
        rememberBinding: Boolean = true,
    ): RepoSnapshot = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("phone", phone)
            put("password", etsPassword)
            put("remember_binding", rememberBinding)
            if (!smsCode.isNullOrBlank()) put("sms_code", smsCode)
        }
        val result = execute("POST", "/api/login", payload)
        when {
            result.code == 428 -> throw HostedAuthException(
                "e 听说要求短信验证：请填写收到的验证码后再次登录",
                needSms = true,
                statusCode = 428,
            )
            result.code == 401 -> throw HostedAuthException(
                "xLumi ID 验证已失效，请重新验证",
                needOidc = true,
                statusCode = 401,
            )
            result.code == 403 -> throw HostedAuthException(
                extractMessage(result.text, "网站访问口令已停用，请改用 xLumi ID 验证"),
                statusCode = 403,
            )
            result.code !in 200..299 -> throw HostedAuthException(
                extractMessage(result.text, "登录失败，请检查手机号和密码"),
                statusCode = result.code,
            )
        }
        refreshState()
        snapshot()
    }

    override suspend fun login(id: String, secret: String): RepoSnapshot =
        signIn(phone = id, etsPassword = secret)

    override suspend fun logout() {
        withContext(Dispatchers.IO) {
            runCatching { execute("POST", "/api/logout", buildJsonObject { }) }
            cookies.clear()
        }
        state = HostedState()
    }

    override suspend fun homeworks(status: HomeworkStatus): List<Homework> = withContext(Dispatchers.IO) {
        val body = request("GET", "/api/homeworks?status=${status.code}")
        body["homeworks"].arrOrEmpty().mapNotNull { element ->
            element.objOrNull()?.let { parseHomework(it, status.code) }
        }
    }

    override suspend fun parse(
        homework: Homework,
        progress: (TaskProgress) -> Unit,
        cancel: CancelProbe,
    ): ParseOutcome = withContext(Dispatchers.IO) {
        val started = execute("POST", "/api/parse", buildJsonObject { put("homework_id", homework.id) })
        if (started.code == 409) throw EtsException("当前账号已有任务在跑，先终止它", EtsException.Kind.BUSINESS)
        if (started.code == 401) throw EtsException("请先登录", EtsException.Kind.AUTH)
        if (started.code !in 200..299) throw EtsException(extractMessage(started.text, "启动解析失败"))
        val taskId = EtsSignature.parseJson(started.text).strAt("task_id")
        val task = awaitTask(taskId, progress, cancel)
        val detail = task.obj("detail")
        val questions = detail["questions"].arrOrEmpty().mapNotNull { element ->
            element.objOrNull()?.let { parseQuestion(it) }
        }
        parsedCounts[homework.id] = questions.size
        ParseOutcome(
            paper = Paper(
                questions = questions,
                totalScore = detail.doubleAt("total_score"),
                region = detail.strAt("region"),
            ),
            diagnostics = detail["diagnostics"].objOrNull()?.let { parseDiagnostics(it) },
            fromCache = false,
        )
    }

    override suspend fun autoComplete(
        homework: Homework,
        config: AutoConfig,
        progress: (TaskProgress) -> Unit,
        cancel: CancelProbe,
    ): AutoOutcome = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("homework_id", homework.id)
            put("ratio", config.targetRate)
            put("tts", config.ttsEnabled)
            if (config.useTime > 0) put("use_time", config.useTime)
            // 逐大题目标必须走服务端的 sections 模式，否则自定义目标被丢掉，
            // 服务端会按整体 ratio 重算（AutoPayload.score_mode / section_scores）。
            if (config.sectionTargets.isNotEmpty()) {
                put("score_mode", "sections")
                put(
                    "section_scores",
                    buildJsonArray {
                        config.sectionTargets.forEach { (name, rate) ->
                            add(
                                buildJsonObject {
                                    put("name", name)
                                    put("target_score", rate)
                                },
                            )
                        }
                    },
                )
            }
        }
        val started = execute("POST", "/api/auto", payload)
        if (started.code == 409) throw EtsException("当前账号已有任务在跑，先终止它", EtsException.Kind.BUSINESS)
        if (started.code !in 200..299) throw EtsException(extractMessage(started.text, "启动自动完成失败"))
        val taskId = EtsSignature.parseJson(started.text).strAt("task_id")
        val task = awaitTask(taskId, progress, cancel)
        val taskState = task.strAt("state")
        val result = task.obj("result")
        val submissions = result["question_results"].arrOrEmpty().mapNotNull { element ->
            element.objOrNull()?.let { row ->
                SubmittedRecord(
                    order = row.intAt("order"),
                    entityId = row.strAt("entity_id"),
                    syncOrder = row.intAt("sync_order"),
                    point = row.doubleAt("point"),
                    ise = row.doubleAt("ise").let { if (it == 0.0) row.doubleAt("score") else it },
                    awarded = row.doubleAt("awarded"),
                )
            }
        }
        AutoOutcome(
            finalScore = result.doubleAt("score"),
            officialScore = result["official_point"].takeIf { it !is kotlinx.serialization.json.JsonNull }?.let { result.doubleAt("official_point") },
            targetScore = result.doubleAt("target_total"),
            paperTotal = result.doubleAt("max_score").let { if (it > 0) it else homework.paperTotal },
            synced = submissions.size,
            total = parsedCounts[homework.id] ?: submissions.size,
            cancelled = taskState == "stopped",
            submissions = submissions,
            message = when (taskState) {
                "stopped" -> "已终止：已提交 ${submissions.size} 题，未上报总分"
                "error" -> task.strAt("error").ifEmpty { "执行失败" }
                else -> "提交完成"
            },
        )
    }

    suspend fun stop(taskId: String): Unit = withContext(Dispatchers.IO) {
        runCatching { execute("POST", "/api/stop?task_id=$taskId", buildJsonObject { }) }
        Unit
    }

    // -----------------------------------------------------------------------
    // 任务轮询
    // -----------------------------------------------------------------------

    private suspend fun awaitTask(
        taskId: String,
        progress: (TaskProgress) -> Unit,
        cancel: CancelProbe,
    ): JsonObject {
        var lastLabel = ""
        while (true) {
            if (cancel.isCancelled()) {
                runCatching { execute("POST", "/api/stop?task_id=$taskId", buildJsonObject { }) }
                throw TaskCancelledException("已终止：服务端任务已请求停止，已提交的题仍写在官方记录里")
            }
            val body = request("GET", "/api/task?task_id=$taskId")
            val label = body.strAt("label")
            val step = body.intAt("step")
            val current = body.intAt("current")
            val total = body.intAt("total")
            if (label.isNotEmpty() && (label != lastLabel || current != 0)) {
                lastLabel = label
                progress(TaskProgress(stage = step, stageCount = 10, label = label, current = current, total = total))
            }
            when (body.strAt("state")) {
                "running", "stopping", "" -> delay(POLL_INTERVAL_MS)
                "done" -> return body
                "stopped" -> throw EtsException(label.ifEmpty { "任务已终止" }, EtsException.Kind.CANCELLED)
                else -> throw EtsException(body.strAt("error").ifEmpty { "任务失败" })
            }
        }
    }

    // -----------------------------------------------------------------------
    // HTTP
    // -----------------------------------------------------------------------

    private class HttpResponse(val code: Int, val text: String)

    private fun execute(
        method: String,
        path: String,
        body: JsonElement? = null,
        timeoutMs: Long = 0,
    ): HttpResponse {
        val url = baseUrl.trimEnd('/') + path
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "ETScaper-Android/0.2")
            .header(SESSION_HEADER, sessionId)
        if (method == "POST") {
            val payload = (body ?: buildJsonObject { }).toString()
            builder.post(payload.toRequestBody(JSON_MEDIA_TYPE))
        }
        val client = if (timeoutMs > 0) {
            http.newBuilder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()
        } else {
            http
        }
        client.newCall(builder.build()).execute().use { response ->
            return HttpResponse(response.code, response.body?.string().orEmpty())
        }
    }

    private fun request(
        method: String,
        path: String,
        body: JsonElement? = null,
        timeoutMs: Long = 0,
    ): JsonObject {
        val result = execute(method, path, body, timeoutMs)
        if (result.code == 401) {
            if (result.text.contains(OIDC_REQUIRED_CODE)) {
                throw HostedAuthException(
                    "xLumi ID 验证已失效，请重新验证",
                    needOidc = true,
                    statusCode = 401,
                )
            }
            throw HostedAuthException("登录状态已失效，请重新登录", statusCode = 401)
        }
        if (result.code !in 200..299) {
            throw HostedAuthException(
                extractMessage(result.text, "托管服务暂时不可用，请稍后重试"),
                statusCode = result.code,
            )
        }
        return EtsSignature.parseJson(result.text)
    }

    private fun extractMessage(text: String, fallback: String): String {
        val body = runCatching { EtsSignature.parseJson(text) }.getOrNull() ?: return fallback
        val detail = body["detail"]
        if (detail is JsonObject) {
            detail.strAt("message").takeIf { it.isNotEmpty() }?.let { return it }
        }
        body.strAt("detail").takeIf { it.isNotEmpty() }?.let { return it }
        body.strAt("message").takeIf { it.isNotEmpty() }?.let { return it }
        return fallback
    }

    // -----------------------------------------------------------------------
    // 映射（服务端是 Python 的 snake_case 形状）
    // -----------------------------------------------------------------------

    private fun parseAccount(raw: JsonObject): EcardAccount = EcardAccount(
        key = raw.strAt("key"),
        id = raw.strAt("id"),
        parentId = raw.strAt("parent_id"),
        userAccountId = raw.strAt("user_account_id"),
        name = raw.strAt("name"),
        grade = raw.strAt("grade"),
        status = raw.strAt("status"),
        mobileStatus = raw.strAt("mobile_status"),
        outOfDate = raw.strAt("out_of_date"),
        classId = raw.strAt("class_id"),
        className = raw.strAt("class_name"),
        machineCodeStatus = raw.strAt("machine_code_status"),
    )

    private fun parseHomework(raw: JsonObject, fallbackStatus: String): Homework {
        val struct = raw.obj("struct")
        val contents = raw["contents"].arrOrEmpty().ifEmpty { struct["contents"].arrOrEmpty() }
            .mapNotNull { element ->
                element.objOrNull()?.let { content ->
                    HomeworkContent(
                        groupName = content.strAt("group_name"),
                        url = content.strAt("url"),
                        realId = content.strAt("real_id").ifEmpty { content.strAt("entity_id") },
                        codeId = content.strAt("code_id"),
                        firstTypeName = content.strAt("first_type_name"),
                    )
                }
            }
        val template = raw.obj("template")
        return Homework(
            id = raw.strAt("id"),
            name = raw.strAt("name").ifEmpty { "未命名作业" },
            contents = contents,
            setType = raw.intAt("set_type"),
            pk = raw.intAt("pk"),
            resourceId = raw.strAt("resource_id"),
            setId = raw.strAt("set_id"),
            totalScore = raw.doubleAt("total_score"),
            point = if (raw["point"].let { it == null || it is kotlinx.serialization.json.JsonNull }) null else raw.doubleAt("point"),
            useTime = raw.intAt("use_time"),
            status = raw.strAt("status").ifEmpty { fallbackStatus },
            endTime = raw.strAt("end_time"),
            startTime = raw.strAt("start_time"),
            template = TemplateRef(
                url = template.strAt("url"),
                size = template.strAt("size").toLongOrNull() ?: 0L,
                id = template.strAt("id"),
            ),
            totalPoint = raw.doubleAt("total_point"),
            engineArea = raw.strAt("engine_area"),
        )
    }

    private fun parseQuestion(raw: JsonObject): Question = Question(
        order = raw.intAt("order"),
        sectionOrder = raw.intAt("section_order"),
        sectionCaption = raw.strAt("section_caption"),
        typeName = raw.strAt("type_name"),
        questionText = raw.strAt("question_text"),
        category = raw.strAt("category"),
        point = raw.doubleAt("point"),
        options = raw["options"].arrOrEmpty().map { it.str("") },
        entityId = raw.strAt("entity_id"),
        subOrder = raw.intAt("sub_order"),
        ttsText = raw.strAt("tts_text"),
        answers = raw["answers"].arrOrEmpty().map { it.str("") },
        choose = raw.strAt("choose"),
        chooseId = raw.strAt("choose_id"),
        isOral = raw["is_oral"].str("") == "true",
        isChoose = raw["is_choose"].str("") == "true",
        syncOrder = raw.intAt("sync_order"),
    )

    private fun parseDiagnostics(raw: JsonObject): Diagnostics = Diagnostics(
        sections = raw["sections"].arrOrEmpty().mapNotNull { element ->
            element.objOrNull()?.let { section ->
                DiagnosticsSection(
                    name = section.strAt("name"),
                    expectedCount = section.intAt("expected_count"),
                    expectedScore = section.doubleAt("expected_score"),
                    actualCount = section.intAt("actual_count"),
                    actualScore = section.doubleAt("actual_score"),
                    status = section.strAt("status"),
                )
            }
        },
        missingQuestions = raw.intAt("missing_questions"),
        missingSections = raw["missing_sections"].arrOrEmpty().map { it.str("") },
        unparsedPackages = raw["unparsed_packages"].arrOrEmpty().map { it.str("") },
        summary = raw.strAt("summary"),
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://ets.xlumi.cn"

        /** 与网页端同名同策略：会话标识走请求头，不依赖 Cookie。 */
        private const val SESSION_HEADER = "X-Session-Id"
        private const val OIDC_REQUIRED_CODE = "OIDC_REQUIRED"
        private const val POLL_INTERVAL_MS = 600L

        /** 诊断探针的预算：网络不通时也要在十几秒内给出结论。 */
        private const val PING_TIMEOUT_MS = 12_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** 32 位十六进制，与网页端 crypto.randomUUID().replace('-','') 同长度。 */
        fun generateSessionId(random: java.security.SecureRandom = java.security.SecureRandom()): String {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

/** Cookie 持久化：把 Cookie 字符串存哪里由上层决定。 */
interface CookieStore {
    fun load(): List<String>
    fun save(cookies: List<String>)
}

class MemoryCookieStore : CookieStore {
    private var items: List<String> = emptyList()

    override fun load(): List<String> = items

    override fun save(cookies: List<String>) {
        items = cookies
    }
}

/** 只留本服务端域名的 Cookie，并把它们按 [CookieStore] 存下来。 */
class PersistentCookieJar(private val store: CookieStore) : CookieJar {

    private val cache = LinkedHashMap<String, List<Cookie>>()

    init {
        store.load().forEach { line ->
            val parts = line.split("|", limit = 8)
            if (parts.size < 8) return@forEach
            val cookie = runCatching {
                Cookie.Builder()
                    .name(parts[0])
                    .value(parts[1])
                    .domain(parts[2])
                    .path(parts[3])
                    .expiresAt(parts[4].toLong())
                    .apply { if (parts[5] == "1") secure() }
                    .apply { if (parts[6] == "1") httpOnly() }
                    .build()
            }.getOrNull() ?: return@forEach
            cache[cookie.domain] = (cache[cookie.domain] ?: emptyList()) + cookie
        }
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val host = url.host
        cache[host] = (cache[host] ?: emptyList()).filter { existing ->
            cookies.none { it.name == existing.name }
        } + cookies
        persist()
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        return (cache[url.host] ?: emptyList()).filter { it.expiresAt > now }
    }

    fun clear() {
        cache.clear()
        persist()
    }

    private fun persist() {
        val lines = cache.values.flatten().map { cookie ->
            listOf(
                cookie.name,
                cookie.value,
                cookie.domain,
                cookie.path,
                cookie.expiresAt.toString(),
                if (cookie.secure) "1" else "0",
                if (cookie.httpOnly) "1" else "0",
                "",
            ).joinToString("|")
        }
        store.save(lines)
    }
}
