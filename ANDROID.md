# ETScaper Android 原生客户端方案

> 目标：一个 APK，两种运转形态——**本地模式**（协议栈直接跑在手机上，不依赖任何服务器）与**托管模式**（连 `ets.xlumi.cn`，身份走 xLumi ID）。
> 前置依赖：`backend/` 现有 FastAPI 服务与 xLumi ID（`id.xlumi.cn`，OIDC Provider）上线。托管模式的登录现已按网页端同一套流程接入：先用 xLumi ID 验证身份，再用 e 听说手机号换 token。
>
> 本项目协议层来源见 [Tech.md](Tech.md)：上游是 Android/Kotlin/Compose 实现，`backend/` 是它的 Python 复刻。**Android 版是把 Python 复刻再搬回 Kotlin**，不是从零逆向——这是本方案能压低风险的根本原因。

---

## 一、形态取舍

  方案   本地运转   托管   APK 体积   启动/内存   维护成本   结论  
 --- --- --- --- --- --- --- 
  A. 单 APK 双模式：Kotlin 移植协议栈 + REST 客户端   是   是   ~12 MB   快 / 低   中（双实现，共享领域层）   **采用**  
  B. WebView 套壳（连自建服务器）   否   是   ~3 MB   快   低   否决：不满足「本地运转」  
  C. Chaquopy 内嵌 Python + FastAPI   是   是   ~55 MB+   慢 3–6s / 高   高（双语言、双依赖树）   否决：违反轻量化偏好，且 uvicorn 常驻内存在手机上不可接受  
  D. Termux 侧载后端 + 壳 App   半   是   ~3 MB   取决于 Termux   高（用户需自行装环境）   否决：普通用户装不起来  

**选 A 的三个理由**：本地模式省掉一台常开服务器（这是学生场景最实际的问题）；托管模式复用现有 9 个接口，服务端可热修协议变更；两种模式共享同一套领域模型与 Compose UI，只换 Repository 实现。

---

## 二、总体架构

```text
┌────────────────────────────────────────────────────────────┐
│ app/  Compose UI · Navigation · AppContainer(手写 DI)      │
│   LoginScreen / HomeworkList / Workbench(3 tabs) / Auto    │
└───────────────────────────┬────────────────────────────────┘
                            │ EtsRepository (interface)
        ┌───────────────────┴────────────────────┐
        │                                        │
┌───────▼─────────────────┐          ┌───────────▼──────────────┐
│ data:local  LocalRepo   │          │ data:remote  RemoteRepo  │
│ core:protocol           │          │ OkHttp + X-Session-Id     │
│ core:paper              │          │ OIDC（原生 OkHttp 流程）  │
│ core:scoring            │          │ 直连 ets.xlumi.cn /api/* │
│ core:engine             │          └───────────┬──────────────┘
└───────┬─────────────────┘                      │
        │ ETS100 云端协议                          │
        ▼                                          ▼
   api.ets100.com                          ets.xlumi.cn (FastAPI)
   cdn.subject.ets100.com                  id.xlumi.cn (xLumi ID)
```

模块划分（Gradle 多模块，按依赖方向单向）：

  模块   职责   对应 Python  
 --- --- --- 
  `core:protocol`   签名、POST、CDN 流式下载、OSS 直传、ZIP 密码与解压   `client.py`  
  `core:auth`   登录、设备绑定、父账户选择、token 锁   `auth.py`  
  `core:paper`   资源包 → 题目/答案/题型/分值   `paper.py`  
  `core:scoring`   分数分配配平、评分 XML、官方分值表映射   `scoring.py`  
  `core:engine`   自动完成编排、缺题对账、TTS 预取、协作式取消   `engine.py`  
  `data:local`   Room 缓存、Keystore 凭据、任务账本   `app.py` 的 `UserSession`/`task_store`  
  `data:remote`   REST 客户端 + OIDC 授权码流程 + 会话标识   `app.py` 的 HTTP 接口层  
  `app`   Compose UI、导航、主题、导出   `frontend/index.html`  

不引入 Hilt——`AppContainer` 手写单例足够，少一层注解处理与启动开销。

---

## 三、本地模式：协议栈 Kotlin 移植

### 3.1 文件映射

  Python   Kotlin   行数量级  
 --- --- --- 
  `client.py`   `EtsSignature.kt` / `EtsClient.kt` / `CdnDownloader.kt` / `RemoteZip.kt` / `ZipPassword.kt` / `OssUploader.kt`   ~900  
  `auth.py`   `EtsAuthService.kt`   ~400  
  `paper.py`   `PaperParser.kt` / `ContentJson.kt`   ~800  
  `scoring.py`   `ScoreAllocator.kt` / `ScoreXml.kt` / `SectionGrouping.kt`   ~1400  
  `engine.py`   `AutoCompleteEngine.kt`   ~1900  
  `tts.py`   `EdgeTts.kt`（可选，见 3.3）   ~250  

合计约 5500–6000 行 Kotlin。最大的一块是 `engine.py`（68 KB），它的主体是**线性流程 + 进度回调**，移植时几乎是逐段翻译，难点不在结构而在细节口径。

### 3.2 五个必须逐字复刻的细节

**① 签名与紧凑 JSON**

`sign = md5(pid + str(timestamp) + body_b64 + secret)`，`body_b64 = base64(compact_json([{"r": route, "params": params}]))`。多一个空格、`1` 变成 `1.0`，签名立刻失效。

```kotlin
// core/protocol/EtsSignature.kt
private const val PID = "grlx"

fun md5Hex(text: String): String = md5Hex(text.toByteArray(Charsets.UTF_8))

fun md5Hex(data: ByteArray): String =
    MessageDigest.getInstance("MD5").digest(data)
        .joinToString("") { "%02x".format(it) }

/**
 * 用 kotlinx.serialization 的 JsonElement 手工构造，而不是 @Serializable 数据类：
 * 数据类里 Int 会被推断成 Int 没问题，但任何 Float 字段都会被输出成 "1.0"，
 * 与 Python json.dumps 对 int 的 "1" 不一致。走 JsonPrimitive 能精确控制类型。
 */
fun buildPayload(route: String, params: Map<String, JsonElement>, secret: String): String {
    val timestamp = System.currentTimeMillis() / 1000
    val bodyJson = buildJsonArray {
        addJsonObject {
            put("r", route)
            put("params", JsonObject(params))
        }
    }.toString()                                   // kotlinx 默认无空格，等价 separators=(",",":")
    val bodyB64 = Base64.encodeToString(bodyJson.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    val sign = md5Hex(PID + timestamp.toString() + bodyB64 + secret)
    val head = buildJsonObject {
        put("version", "1.0"); put("sign", sign); put("pid", PID); put("time", timestamp)
    }.toString()
    return """{"body":"$bodyB64","head":$head}"""
}
```

配套的两个宽松语义：

```kotlin
/** 响应可能是 [{...}] 数组包一层，也可能是 base64 字符串（对齐 extract_body）。 */
fun extractBody(root: JsonElement): JsonObject {
    val obj = if (root is JsonArray) root.first() as JsonObject else root as JsonObject
    val body = obj["body"] ?: return obj
    return when {
        body is JsonObject -> body
        body is JsonPrimitive && body.isString -> runCatching {
            Json.parseToJsonElement(String(Base64.decode(body.content, Base64.DEFAULT), Charsets.UTF_8))
        }.getOrNull() as? JsonObject ?: JsonObject(emptyMap())
        else -> obj
    }
}

/** 对齐 Kotlin org.json 的 optInt(k, d)：字符串 "3" 也要能转。 */
fun JsonElement?.optInt(default: Int = 0): Int = when (this) {
    null, JsonNull -> default
    is JsonPrimitive -> content.toIntOrNull() ?: content.toDoubleOrNull()?.toInt() ?: default
    else -> default
}
```

**② TLS：官方 CDN 证书是错的**

`cdn.subject.ets100.com` 的证书签发给 `default.chinanetcenter.com`。Python 侧 `verify=False`；Android 侧**只对这两个域名放开**，不要全局 trustAll：

```kotlin
// core/protocol/EtsClient.kt
private val ALLOWED_HOSTS = setOf("cdn.subject.ets100.com", "api.ets100.com")

@SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
private val permissiveSsl = SSLContext.getInstance("TLS").apply {
    init(null, arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }), SecureRandom())
}.socketFactory

val etsClient: OkHttpClient = OkHttpClient.Builder()
    .sslSocketFactory(permissiveSsl, object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    })
    .hostnameVerifier { host, _ -> host.lowercase() in ALLOWED_HOSTS }
    .connectTimeout(30, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .build()
```

注意：托管模式的 OkHttpClient 必须用系统默认校验，两条链不共用一个 client。

请求头固定：`User-Agent: libcurl-agent/1.0`，CDN 请求额外带 `Host`。

**③ 试卷包密码：尾部 336 字节**

```kotlin
// core/protocol/ZipPassword.kt
private const val FOOTER = 336

/** 密码 = upper(md5(seed)) + upper(md5(那个大写 hex 的 ASCII))。第二步输入是大写 hex 的 ASCII，不是原始种子。 */
fun passwordFromFooter(footer: ByteArray): String? {
    if (footer.size < FOOTER) return null
    val sig1 = footer.copyOfRange(0, 8).contentEquals("MSTCHINA".toByteArray())
    val sig2 = footer.copyOfRange(144, 149).contentEquals("EPLAT".toByteArray())
    if (!sig1 && !sig2) return null
    val seed = footer.copyOfRange(16, 144)
    val first = md5Hex(seed).uppercase()
    return first + md5Hex(first.toByteArray(Charsets.US_ASCII)).uppercase()
}

fun passwordFromFile(file: File): String? {
    if (file.length() < FOOTER) return null
    val footer = RandomAccessFile(file, "r").use { raf ->
        raf.seek(file.length() - FOOTER); ByteArray(FOOTER).also { raf.readFully(it) }
    }
    return passwordFromFooter(footer)
}
```

解压用 **zip4j**（`java.util.zip` 不支持加密条目）：

```kotlin
ZipFile(zip, passwordFromFile(zip)?.toCharArray()).apply {
    setRunInThread(false)
}.extractAll(destDir, ExtractAllFilesTask().apply {
    // skip_media 等价：只落 .json，素材（mp3/mp4/jpg）直接跳过
    setExcludePatterns(arrayOf("(?i).*\\.(mp3 mp4 jpg jpeg png)$"))
})
```

**④ 只取 JSON，不下载十几 MB 音频**

`client.py:546 fetch_zip_entries` 用 HTTP Range 远程读 ZIP 中央目录，只拉需要的条目。手机上这个优化比在 PC 上更重要——一次解析从「十几 MB × N 包」降到几百 KB。移植为 `RemoteZip.kt`：

```kotlin
class RemoteZip(private val client: OkHttpClient, private val url: String) {
    private var totalSize = 0L
    /** 末尾 N 字节。 */
    fun tail(n: Int): ByteArray
    /** 中央目录解析出的条目表。 */
    fun entries(): List<ZipEntryMeta>
    /** 只读指定条目（先本地头，再取压缩数据，支持 STORED / DEFLATE）。 */
    fun read(entry: ZipEntryMeta): ByteArray
}
```

**⑤ 逐题提交链路的口径**

`engine.py:791 run()` 的 15 步顺序不能动（详见 Tech.md 第七章）：`checkstart → info 预读 → score-drop → 归一 → 分配 → ppr-res → 逐题 sync-v2 → set-use-time → report-score → submit → 回读 info 校验`。`report-score` 的 `homework_score_rate` 是**微单位整数**：`round(score / paper_total * 1_000_000)`。

取消语义要一并复刻：下载每 32 KB 检查一次、TTS 预取轮询 `pending`、每题 `sync-v2` 之前检查、`report-score` 一旦发出就不再响应取消。Android 侧把 `threading.Event` 换成 `kotlinx.coroutines.Job` + `ensureActive()`，进度用 `callbackFlow` 暴露。

### 3.3 TTS：默认静音帧，移植放最后

Tech.md 第七章结论是**改音频不改分数**——分数靠 `sync-v2` 的 ISE 直接报，音频只需要是官方能解码的 MP3。所以：

- 本地模式默认走静音帧（`bytes([0xFF,0xFB,0x90,0x00]) + bytes(32)`，36 字节，已验证可用），不联网、不耗时。
- 需要真实语音时（口语题留档更自然），三个选项：系统 `TextToSpeech`（输出 PCM/WAV，Android 无内置 MP3 编码器，需 MediaCodec 转 AAC——是否被官方接受**未验证**）；移植 edge-tts（`wss://speech.platform.bing.com/...` + `Sec-MS-GEC` DRM 签名，**有变更风险，标为不确定**）；托管模式由服务端合成（`tts.py` 已在跑，直接可用）。
- 决策：P2 阶段用静音帧跑通全链路，P5 再评估移植 edge-tts，不阻塞主线。

### 3.4 凭据与缓存

- **ETS 手机号/密码**：`relogin` 需要保存（现有后端 `sessions/*.json` 也存）。Android 侧用 Keystore AES-GCM 封装 `SecretVault`，密文进 Room，密钥不可导出：

```kotlin
object SecretVault {
    private const val ALIAS = "etscaper.vault.v1"
    private fun key(): SecretKey = (KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        .getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()

    fun seal(plain: String): String = /* iv + ciphertext, Base64 */ TODO()
    fun open(blob: String): String = TODO()
}
```

- **`ETS100_SECRET_KEY`**：官方客户端的固定签名密钥，直接内置在 `app/build.gradle.kts` → `buildConfigField`，开箱即可构建，不需要 `local.properties` 或 CI secret。R8 后仍可从 APK 提取，与上游 App 同风险级别，不额外加壳。

```kotlin
// app/build.gradle.kts
val etsSecret = "…"  // 与 backend/ets100/client.py 的 SECRET_KEY 同值
android.defaultConfig.buildConfigField("String", "ETS100_SECRET_KEY", "\"$etsSecret\"")
```

- **Room 表**：`profiles`（mode / baseUrl / etsPhone / ecardId）、`homework_cache`、`parsed_papers`（按 `homeworkId + fingerprint`）、`tasks`（本地任务账本，杀进程后仍可看历史——比现有内存 `task_store` 更进一步）、`oauth_state`。

---

## 四、托管模式：与 FastAPI + xLumi ID 对接

### 4.1 后端提供的身份接口（现状）

会话标识走 `X-Session-Id` 请求头（网页端每个标签页一个 sid，Android 常驻一个并存盘），
不依赖 Cookie——系统浏览器里的登录态与本机互不影响。

  接口   作用  
 --- --- 
  `GET /api/oidc/login`   302 到 `id.xlumi.cn` 的授权端点；state 与 PKCE verifier 都在服务端  
  `GET /api/auth/callback/xlumi`   换 token、验 ID Token 与 UserInfo，按 `sub` 读取已绑定的账号，302 到 `/#oidc_ticket=…`（30 秒有效）  
  `POST /api/oidc/claim`   用一次性 ticket 把身份写进本会话，返回 `ets_bound`  
  `POST /api/login`   `{phone, password, sms_code?, remember_binding}` → ETS token；428=需要短信验证码，401=`OIDC_REQUIRED`，400=官方账号侧说明  
  `POST /api/ets/unbind` / `POST /api/oidc/logout`   解除 e 听说绑定 / 退出身份会话  
  `GET /api/state`   只读会话状态：`oidc_required`、`oidc_authenticated`、`oidc_user`、`ets_bound`  

### 4.2 Android 侧实现：原生调 id.xlumi.cn，授权码流程在 OkHttp 里走完

不开 WebView、不唤起浏览器、不引 AppAuth。`data:remote/XlumiIdFlow.kt` 按网页端同一套接口
把这几步搬进 Kotlin：

| 步骤 | 请求 | 结果 |
|---|---|---|
| 取授权地址 | `GET {站点}/api/oidc/login`（不跟随跳转） | 302 的 `Location`：IdP 授权端点 + state/PKCE |
| 登录 | `POST {idp}/api/auth/sign-in/email` 或 `/sign-in/username`（含 `@` 走邮箱） | IdP 会话 Cookie；`twoFactorRedirect` 时转两步验证 |
| 邮箱验证码 | `POST {idp}/api/auth/email-otp/send-verification-otp` / `/sign-in/email-otp` | 同上 |
| 两步验证 | `POST {idp}/api/auth/two-factor/verify-totp` | 同上 |
| 授权 | `GET {idp}/api/auth/oauth2/authorize…` | 已授权则 302 到回调；白名单应用首屏要求确认 |
| 授权确认 | `POST {idp}/api/auth/oauth2/consent` `{accept:true, scope}` | 返回下一步 `url` |
| 回跳 | `GET {站点}/api/auth/callback/xlumi?code&state` | 服务端换 token 后 302 到 `/#oidc_ticket=…` |
| 认领 | `POST {站点}/api/oidc/claim` `{ticket}` | 身份写进本会话，返回 `ets_bound` |

跳转链在代码里逐跳走（`followRedirects(false)` + 12 跳上限），每跳只看 `Location`：
命中 `#oidc_ticket=` 就返回，命中 `#oidc_error=` 就抛可读说明，落在 IdP 的 HTML 上就
补一次授权确认。客户端只经手一次性 ticket，PKCE verifier 与换 token 都在服务端，
不需要内置 client_secret，也不用在 IdP 登记第二个回调。

IdP 会话 Cookie 只活在这个对象的内存里，App 退出即失效；账号密码不落盘。

失败文案按网页端 `ht()` 的策略来：服务端消息是中文就直接用，英文错误码
（`INVALID_EMAIL_OR_PASSWORD`、`EMAIL_NOT_VERIFIED` 等）翻成中文，
`invalid_signature`、429 单独给说明。被拒绝（`access_denied`、白名单未开通、ticket 过期）
都显示在原生表单上方，不透出原始错误串。

`data:remote` 里有 `XlumiIdFlowTest`：用两个本地 HTTP 服务模拟站点与 IdP，
断言「登录 → 授权确认 → 回调 → ticket」和两条拒绝路径。
### 4.3 两种模式的能力差异（要在 UI 上讲清，不要假装一样）

  能力   本地模式   托管模式  
 --- --- --- 
  需要服务器   否   是（`ets.xlumi.cn`）  
  需要 xLumi 账号   否   是（RESTRICTED 白名单）  
  多设备同时用   每设备独立   同一 `sub` 跨设备共享会话与任务账本  
  同一份卷子的解析结果复用   单机   服务端 `_ParsedStore` 跨用户共享，同班不重复下载  
  口语 TTS   静音帧（可选增强）   服务端 `edge-tts` 直接可用  
  协议变更应对   发新版 APK   服务端热修，App 不动  
  凭据落点   手机 Keystore   服务端按 `sub` 隔离的会话文件  

---

## 五、UI：屏幕映射

沿用 [DESIGN.md](DESIGN.md) 的 token（cobalt `#2563eb` / cool-slate canvas `#f8fafc` / 三语义色），Compose 侧映射成 `MaterialTheme` 的 `colorScheme` + 自定义 `EtsTypography`（正文 16sp、行高 1.65、`maxWidth = 68ch` 等价为 `widthIn(max = 620.dp)`）。

  屏幕   内容   对应现有前端  
 --- --- --- 
  `LoginScreen`   形态选择（本地 / 托管）→ 本地填 ETS 手机号+密码；托管只用 xLumi ID 登录（账密 / 邮箱验证码 / 两步验证），e 听说账号只在首次绑定时出现   `#loginView`  
  `HomeworkListScreen`   当前/历史筛选、同步按钮、作业卡片（名称/总分/地区/时间）   左栏 sidebar  
  `WorkbenchScreen`   三 tab：`试题与答案` / `提交成绩单` / `官方模板对账`，非破坏式保留状态   `#workbenchView` 的 `panelPaper/panelReport/panelDiag`  
  `AutoConfigScreen`   目标得分率滑杆（≤95%）、逐大题目标分、TTS 开关、自定义用时、**提交前确认弹窗**   `#autoPageView`  
  `TaskScreen`   进度条（阶段 + 字节/题号）、终止、已提交题号清单   任务条 + 轮询  
  `ExportSheet`   SAF `CreateDocument("text/plain")` 写 UTF-8 BOM TXT   `/api/export`  

响应式：手机单列（列表 → 工作台 push），平板/横屏/折叠屏展开为两栏（左 320dp 作业列表 + 右工作台），不做「缩小版桌面」。

必须保留的产品红线（PRODUCT.md）：任何触碰 ETS 账号的云端写操作都要显式确认；切 tab / 看缓存绝不发静默请求。

---

## 六、工程结构与构建

```text
android/
├── settings.gradle.kts
├── gradle/libs.versions.toml
├── core/protocol/    core/auth/    core/paper/    core/scoring/    core/engine/
├── data/local/       data/remote/
└── app/
```

```toml
# gradle/libs.versions.toml（版本以届时最新稳定版为准）
[versions]
agp = "8.7.x"; kotlin = "2.0.x"; composeBom = "2024.12.x"; ksp = "2.0.x-1.0.x"
okhttp = "4.12.0"; serialization = "1.7.x"; zip4j = "2.11.5"
room = "2.6.x"; datastore = "1.1.x"
minSdk = "26"; targetSdk = "35"
```

- 不引 Retrofit（OkHttp + kotlinx.serialization 一层够）、不引 Hilt（手写 `AppContainer`）、不引 Koin。
- 单元测试跑 `core:*`：`EtsSignatureTest`（对 Python 固定向量断言 md5）、`ZipPasswordTest`（真实 footer 样本）、`ScoreAllocatorTest`（把 `tests_scoring.py` 的 200 次随机种子用例搬过来）。
- 分发：`assembleRelease` + 自签名，GitHub Actions 出 APK 挂 Release；不上架商店（协议性质决定）。

---

## 七、分阶段落地

  阶段   内容   预估   验收标准  
 --- --- --- --- 
  **P0** 骨架   工程/主题/导航/双模式壳/`AppContainer`   1–2 天   两种模式空壳可切换，深色模式正常  
  **P1** 托管模式打通   REST 客户端 + xLumi ID 验证 + 原生账号表单 + 全流程 UI   3–4 天   手机上完成「登录 → 同步 → 解析 → 三 tab 浏览 → 导出」，与 PC 端页面结果一致  
  **P2** 本地模式只读   `core:protocol` + `core:auth` + `core:paper`，只发读请求   4–6 天   假账号探针返回 `30001`；同一作业解析结果与 `/api/parse` 逐字段一致  
  **P3** 本地模式提交   `core:scoring` + `core:engine` + OSS 上传 + 取消   4–6 天   真卷跑通一次 `ratio=0.5` 低风险提交，官方回读分数与本地账本误差 ≤0.05  
  **P4** xLumi ID 收尾   解除绑定 / 退出身份会话入口、backchannel logout 兜底、`sub` 级账号隔离复核   2–3 天   未授权账号被拒；改密后旧设备自动下线  
  **P5** 增强   edge-tts 移植评估、北京高中/广东高中地区验证、平板两栏打磨   按需   —  

P1 与 P2 可并行（不同模块）。P2 的只读阶段是关键——它把「解析对不对」和「要不要提交」彻底解耦（Tech.md 第十章的做法在 Android 上同样成立）。

---

## 八、验证方案

1. **签名探针**（零代价）：调试菜单里调 `user/login` 传不存在的手机号 `1880000001`，期望 `{"code":30001,"msg":"账号或密码不正确"}`。返回 403 或结构错误 = 签名/包装错。这是移植 `EtsSignature.kt` 的第一道门。APP 的「检测服务器连接」用的就是这条探针，但只报连通性，不把账号侧的回包当失败。
2. **解析回归 diff**：同一作业分别跑 PC 端 `/api/parse` 与本地模式，把两份 JSON 按 `questions[].order/answers/options/point/entity_id` 逐字段比对，差异即移植偏差。写成脚本进 CI。
3. **配平分复现**：`tests_scoring.py` 的 200 次随机种子用例转 Kotlin 单测，要求 0 次低于目标、达成率落在 95.09%–95.14%。
4. **兼容矩阵**：API 26 / 30 / 33 / 35 各一台真机或模拟器，重点验 Keystore、SAF 导出、Custom Tabs 回跳。
5. **托管模式**：用真实 xLumi ID 走一次「验证 → 首登填账号 → 重启直接进入」；再测拒绝路径（`access_denied`）、ticket 过期、短信验证码 428 三条分支。

---

## 九、风险与遗留

- **`libresolver.so` 分支**：上游部分答案提取在 ARM 动态库里，无源码。Android 版与 PC 版同样依据公开 Kotlin 与文档重建，风险等同，不会因为「回到 Kotlin」而消失。
- **地区覆盖**：上海卷、北京初中、广东初中已验证；北京高中（13 包）、广东高中（3 包）仍缺真实数据。
- **edge-tts 的 `Sec-MS-GEC` 签名**：若移植，微软侧策略变更会导致合成失败——已有静音帧回退，不影响提交链路。
- **协议变更**：托管模式是主要抗风险手段，本地模式需要跟版发 APK。
- **双实现漂移**：`core:*` 与 `backend/ets100/*` 会出现两份同源逻辑。用 §8.2 的 JSON diff 回归 + 每季度对齐一次作为约束，不做自动代码生成（Python→Kotlin 自动翻译在这类命令式流程上得不偿失）。
- **`ETS100_SECRET_KEY` 随 APK 分发**：已按此决策内置，暴露面与上游 App 同级，不做额外保护。

---

## 十、下一步

P0 骨架可以直接开工：建 `android/` 多模块工程、Compose 主题对齐 DESIGN.md token、`AppContainer` + `EtsRepository` 接口 + 两种模式空实现，随后按 P1 → P2 推进。
