# ETScaper Android 原生客户端 · Demo 实现说明

按 [ANDROID.md](../ANDROID.md) 落地的可运行 demo：一个 APK、两种运转形态（本地协议栈 / 托管服务端），
领域模型与界面完全共用，只换 Repository 实现。

协议层不是逆向重写，而是把 `backend/ets100` 的 Python 复刻搬回 Kotlin —— 也就是 ANDROID.md 判断的
「风险最低的那条路」。移植时逐函数对照 Python 源文件，KDoc 里标了对应行号。

## 1. 工程结构

```text
android/
├── gradlew / gradle/wrapper        # Gradle 8.13 wrapper
├── core/model                      # 领域模型 + EtsRepository / CancelProbe 契约 + 任务账本
├── core/protocol                   # 签名 / TLS / CDN 下载 / RemoteZip / ZIP 密码 / OSS 直传
├── core/auth                       # 登录、设备绑定、父账户、作业列表、token 锁
├── core/paper                      # 资源包 → 题目 / 答案 / 题型 / 分值
├── core/scoring                    # 分数分配与配平、官方分值表映射、评分 XML
├── core/engine                     # 15 步提交编排、缺题对账、取消语义、edge-tts 合成
├── data/local                      # JSON 持久化 + Keystore 凭据 + 本地模式 Repository
├── data/remote                     # 托管模式 REST 客户端（Cookie 会话）
└── app                             # Compose UI、导航（窄屏）/ 两栏（宽屏）、主题、手写 AppContainer
```

界面是原生 Android UI：Kotlin + Jetpack Compose（Material 3），没有 WebView、没有套壳、没有任何 web 层。

## 2. 实现范围

| ANDROID.md 阶段 | 状态 |
|---|---|
| P0 骨架 | 完成：9 模块 Gradle 工程、Compose 主题（明/暗）、导航、两种模式 |
| P1 托管模式 | 完成：`/api/state`、`/api/login`、`/api/homeworks`、`/api/parse`、`/api/auto`（含 score_mode=sections）、`/api/task` 轮询、`/api/stop` 取消 |
| P2 本地模式只读 | 完成：签名、登录/绑定、作业列表、官方模板包、逐包下载、Range 只取 JSON、解析、对账、解析缓存 |
| P3 本地模式提交 | 完成：15 步链路 + 逐题 sync-v2 + 微单位总分 + 协作式取消 + dryRun 演练（**未用真实账号实跑**，见 §6） |
| P4 xLumi ID | 未接（等账号系统上线）：`AuthProvider` 位留着，manifest 已注册 `cn.xlumi.etscaper:/oauth2redirect` |
| P5 增强 | 完成：edge-tts 真实合成 + 静音帧回退、横屏/平板两栏 |

已落地的 5 个复刻要点（ANDROID.md §3.2）：紧凑 JSON 签名、只对两个 ETS host 放开的证书校验、
尾部 336 字节密码、HTTP Range 只取 json、`report-score` 微单位整数与取消语义。

## 3. 这一轮补齐的东西

1. **协作式取消打通**：`EtsRepository.parse/autoComplete` 新增 `cancel: CancelProbe`，engine 在每个
   安全检查点问一次；`stopTask()` 先置标记（走到安全点自己退出，能拿到「已提交 N/M 题」），再点一次才硬取消。
   `report-score` 发出后不再响应取消，与 `engine.py` 同位置。
2. **解析缓存**：`LocalStore.parsedPaper` 按 `homeworkId + fingerprint`（包清单 + 模板 id + 卷面总分）
   命中即回放，界面标「命中缓存」，不再重新下载整卷。
3. **托管模式补全**：`/api/auto` 按 `score_mode:"sections"` + `section_scores[]` 传逐大题目标；
   `total` 改成解析到的题数（原来是已提交数，永远自洽但永远是错的）；取消会调 `/api/stop`。
4. **对账不虚报**：没有官方模板（`struct.template` 缺失）时界面明说「期望列没有参考值」，不再拿 0 当基准。
5. **dryRun 入口**：提交弹窗多一个「演练（不发写请求）」，engine 算完分配直接返回，一个写请求都不发。
6. **宽屏两栏**：横屏或 ≥840dp 展开成「左 320dp 作业列表 + 右工作台」，窄屏仍是单列 push。
7. **任务账本 UI**：`历史` 打开账本（解析/提交都落盘），可回放任意一条（解析回放题表、提交回放成绩单），
   每条单独走 SAF 导出；重启后成绩单 tab 自动回填。
8. **edge-tts 移植**：`core/engine/EdgeTts.kt`（WebSocket + `Sec-MS-GEC` + 内存缓存 + 失败降级），
   `TtsSynthesizer` 抽象默认静音帧，`config.ttsEnabled` 打开才真合成，任何失败回退 36 字节静音帧。
9. **release 构建**：R8 + shrinkResources + proguard 规则，APK 22.5 MB → 2.2 MB（≈10%）。
10. **深色模式修完**：语义色有明暗两套（原来亮色底 `#ECFDF5` 直接搬到深色画布会白一块），
    根布局自己涂底色（Activity theme 的 windowBackground 是启动时读的，运行中切主题不会变）。

## 4. 与方案的偏差（都在预期内，没有偷偷改协议）

1. **持久化不用 Room**：`data/local` 用 app 私有目录下的 JSON 文件承载同样的逻辑表
   （profiles / homework_cache / parsed_papers / tasks / vault），少一层 KSP 与 schema 迁移。
   换 Room 只需替换 `LocalStore`，接口不变。
2. **托管模式用 Cookie 会话，不是 Bearer**：`ets.xlumi.cn` 现在就是 Cookie 会话（与网页端一致），
   ANDROID.md §4.1 的 Bearer 与 `/api/auth/oidc` 属于 P4。
3. **`ETS100_SECRET_KEY` 走 `local.properties` → `buildConfigField`**，`local.properties` 已 gitignore。
4. **Android 的 `java.util.regex` 不支持 `(?U)`（UNICODE_CHARACTER_CLASS）**：`paper.py` 与 `tts.py`
   各有一处 Unicode 词边界/空白匹配，真机会抛 `IllegalArgumentException` 直接崩在类初始化。
   两处都改成手写扫描 / 显式字符类（`stripEtsThPrefix`、`findEtsThNumber`、`EdgeTts.WHITESPACE_PATTERN`）。
   这是移植到 Android 才会暴露的坑，JVM 单测发现不了。
5. **release 用 debug keystore 签名**：只为能装到模拟器验证 R8，正式发版要换成自己的 jks。

## 5. 构建与测试

需要 JDK 17+（本机 `jdk-21.0.11`，`gradle.properties` 已指定）、Android SDK platform 36。

```powershell
$env:JAVA_HOME="C:\Program Files\Microsoft\jdk-21.0.11.10-hotspot"
cd android
.\gradlew.bat :app:assembleDebug     # app/build/outputs/apk/debug/app-debug.apk（22.5 MB）
.\gradlew.bat :app:assembleRelease   # app/build/outputs/apk/release/app-release.apk（2.2 MB）
.\gradlew.bat testDebugUnitTest      # 46 个用例
```

本地模式的签名密钥从 `local.properties` 读（不入库；缺失时登录页会明确提示）：

```properties
sdk.dir=D\:\\Android\\Sdk
ETS100_SECRET_KEY=…
```

单测覆盖：签名固定向量（与 Python `build_payload` 逐字节相同）、ZIP 双跳密码、解析器 8 个自造包用例、
分数分配 200 次随机种子（0 次低于目标，达成率 95.09%–95.17%，逐种子与 Python 相等）、
edge-tts 13 个用例（`Sec-MS-GEC` 固定 tick 真值、`normalize()` 清洗口径、失败降级路径）。

## 6. 模拟器上验证过什么

AVD `ImageClip_API34`（Android 14 / x86_64），截图在 `docs/shots/`：

| 截图 | 验的东西 |
|---|---|
| `01-login.png` | 双模式切换、登录表单、签名探针、示例卷、试合成入口 |
| `02-signature-probe.png` | **真实发到 `api.ets100.com` 并拿到 `{"msg":"账号或密码不正确","code":30001}`** —— 签名/包装/TLS 整条栈通 |
| `03-questions.png` | 合成示例卷走真实 `parsePaperDir → generateQuestions`：题型分组、选项顶题干、正确答案、题号 01 起 |
| `04-submit-empty.png` | 成绩单 tab 空态与不可撤销说明 |
| `05-auto-dialog.png` | 目标得分率（≤95%）、逐大题目标、TTS 开关、自定义用时、演练/确认两个出口 |
| `06-diagnostics.png` | 官方模板对账 tab（无模板时的提示与逐大题实际题量） |
| `07-hosted-connected.png` | **托管模式实连 `https://ets.xlumi.cn`**：`GET /api/state` 通了，服务端会话未登录 |
| `08-release.png` | release APK（R8 后 2.2 MB）装机启动，无 FATAL |
| `09-tts-probe.png` | **edge-tts 真合成**：24480 字节、1024 ms、帧头 `FF F3`（24 kHz MP3） |
| `10-two-pane.png` | 横屏两栏：左 320dp 作业列表 + 右工作台 |
| `11-dark-two-pane.png` | 深色模式两栏（语义色暗底、根布局底色、分区标题对比度） |
| `12-history.png` | 任务账本：回放 + 单条导出 |
| `13-export.png` | SAF 导出结果：`/sdcard/Download/etscaper-demo.txt`（UTF-8 BOM + 题干/选项/答案） |

模拟器走宿主机的代理才能访问那两个域名（本机 Clash 是 fake-ip TUN，模拟器里的 DNS 会拿到 198.18.x.x）：

```powershell
adb shell settings put global http_proxy 10.0.2.2:7899   # 指向宿主机 mihomo 的 HTTP 口
adb shell settings put global http_proxy :0              # 测完复原
```

## 7. 没验到的部分（需要真实 ETS 账号）

- 真卷的下载 / 解密 / 解析结果与 PC 端 `/api/parse` 的逐字段 diff（ANDROID.md §8.2）。
- 真实提交（`checkstart → … → report-score → submit → 回读`）与官方回读分数，以及真实提交过程中的
  「终止到第 N 题」链路。代码路径完整、单元级别有对账断言，但没有账号不可能跑。
- 兼容矩阵（API 26/30/33）：只有一台 API 34 x86_64 的 AVD，Keystore/SAF 行为在低版本上未实测。
- `libresolver.so` 分支的答案提取差异（上游也没有源码，与 PC 版同风险）。
