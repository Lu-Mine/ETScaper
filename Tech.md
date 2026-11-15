# Tech

> **项目来源**：[`上游实现`](https://example.invalid/) —— 科大讯飞 e 听说（ETS100）作业答案提取与自动完成工具，Android / Kotlin / Jetpack Compose 实现。**本站是它的协议层 Python 复刻**，把这些能力搬到 PC 上，用 FastAPI 提供本地网页操作台。
>
> **用到的东西**：Python 3.12、FastAPI + Uvicorn（HTTP 服务）、requests（协议请求）、zipfile + hashlib（试卷解密解压）、原项目的 Kotlin 源码与 `ets读取/API_DOC.md`（协议规格）。

---

## 一、这个站做了什么

原项目是 Android App：登录 e 听说、拉作业、下载试卷包、解析题目与标准答案、按目标得分率伪造作答记录并提交。

本站把这些重新实现成三样东西：

| 层 | 文件 | 职责 |
|---|---|---|
| 协议层 | `backend/ets100/client.py` | 签名、POST、CDN 流式下载（可中断）、OSS 直传、ZIP 密码推导 |
| 业务层 | `backend/ets100/auth.py` | 登录、设备绑定、父账户、作业列表、共享 token 锁 |
| 解析层 | `backend/ets100/paper.py` | 试卷包 → 题目 / 答案 / 题型 / 分值 |
| 计算层 | `backend/ets100/scoring.py` | 分数分配与配平、评分 XML、官方分值表映射 |
| 语音层 | `backend/ets100/tts.py` | edge-tts 合成口语作答音频（内存缓存、失败回退静音） |
| 编排层 | `backend/ets100/engine.py` | 自动完成主流程、缺题对账、TTS 预取、协作式取消 |
| 接口层 | `backend/app.py` | 9 个 HTTP 接口 + 多任务表 + TXT 导出 |
| 界面层 | `frontend/index.html` | 单页操作台，零构建、零依赖 |

---

## 二、把 Android App 变成本站的原理

### 2.1 先读源码，别急着抓包

原项目虽然是闭源的商业 App，但仓库里留了完整的 Kotlin 源码和一份 26 KB 的 `ets读取/API_DOC.md`。**协议规格全在里面**，比抓包可靠得多——抓包只能看到结果，源码能看到为什么。

关键文件按重要性排序：

| Kotlin 文件 | 提供什么 |
|---|---|
| `ETS100ApiClient.kt` | 签名算法、请求头、端点常量 |
| `ETS100ApiJson.kt` | 响应解包规则（数组取首元素、body base64） |
| `ETS100Api.kt` | 登录 / 作业列表的完整参数 |
| `ZipPasswordGenerator.kt` | 试卷包解密算法 |
| `ETS100AnswerReader.kt` | content.json 解析（33 KB，最复杂） |
| `AutoCompleteEngine.kt` | 提交编排（800 行） |
| `AutoCompleteScoring.kt` | 分数配平 |
| `AutoCompleteUploader.kt` | 音频与评分 XML 上传 |

### 2.2 协议外壳：三层包装

e 听说的每个请求都要穿三层马甲：

```
业务参数
  ↓ 包成数组：[{"r": "路由名", "params": {...}}]
  ↓ 紧凑JSON（无空格）→ UTF-8 → Base64（不换行）
  ↓ 签名：md5(pid + timestamp + base64 + secret)    ← secret 写死在客户端里
  ↓ 最终体：{"body": "<base64>", "head": {"version","sign","pid","time"}}
```

对应 `client.py:138`：

```python
def build_payload(route: str, params: dict) -> str:
    timestamp = int(time.time())
    body_json = compact_json([{"r": route, "params": params}])
    body_b64 = base64.b64encode(body_json.encode("utf-8")).decode("ascii")
    sign = md5hex(PID + str(timestamp) + body_b64 + SECRET_KEY)
    head = compact_json({"version": "1.0", "sign": sign, "pid": PID, "time": timestamp})
    return '{"body":"' + body_b64 + '","head":' + head + "}"
```

**三个坑**：

1. `json.dumps` 必须 `separators=(",", ":")` + `ensure_ascii=False`。多一个空格，Base64 就变了，签名立刻失效。
2. 请求头要用 `User-Agent: libcurl-agent/1.0`，模拟原客户端。
3. 响应可能是 `[{...}]` 数组包一层，也可能是 base64 字符串，得两种都兼容（`extract_body`）。

### 2.3 怎么在不碰真数据的前提下验证签名

这是移植时最有用的一招：**拿一个不存在的手机号去登录**。

```python
client.post_raw("user/login", {"phone": "1880000001", "password": "x", ...})
# → {"msg": "账号或密码不正确", "code": 30001}
```

收到 `30001` 说明：签名对了、包装对了、服务端认了，只是账号不对。如果是签名错，服务端会返回完全不同的错误（或 403）。**在拿到真实账号之前，这一次请求就能确认整条协议栈是通的。**

### 2.4 TLS：官方 CDN 的证书是错的

`cdn.subject.ets100.com` 的证书签发给 `default.chinanetcenter.com`，正常校验必然失败。原 App 的做法是 `TrustAllCerts` + 忽略主机名。Python 侧对应 `verify=False`：

```python
urllib3.disable_warnings(urllib3.exceptions.InsecureRequestWarning)
resp = _session.get(url, verify=False, ...)
```

### 2.5 试卷包解密：尾部 336 字节藏密码

作业资源是加密 ZIP，密码不通过接口下发，而是**从文件自身的尾部算出来**：

```
取文件最后 336 字节
  → 校验 footer[0:8] == "MSTCHINA" 或 footer[144:149] == "EPLAT"
  → 取 footer[16:144]（128 字节种子）
  → 第一次 MD5 → 32 位 hex → 转大写
  → 第二次 MD5（对上面那串大写 hex 的 ASCII）→ 32 位 hex → 转大写
  → 拼接 = 64 字符密码
```

`client.py:369` 的 `zip_password_from_bytes`。注意**第二次 MD5 的输入是大写 hex 的 ASCII 字节**，不是原始种子，这一步写错就解不开。

### 2.6 JSON 工具函数的对应关系

Kotlin 的 `org.json` 有一堆宽松语义，Python 的 `json` 更严格，得逐个对齐：

| Kotlin | Python 对应 | 注意 |
|---|---|---|
| `JSONObject.optString(k)` | `str(obj.get(k) or "")` | 缺失返回空串而非 None |
| `JSONObject.optInt(k, d)` | 显式类型转换 + 默认值 | 字符串 `"3"` 也要能转 |
| `String.parseJson()` | `parse_json()` | 数组要取 `[0]` |
| `extractBody()` | `extract_body()` | body 可能是对象或 base64 字符串 |
| `Number.toString()` | `json.dumps` 原样输出 | `1` 不能变 `1.0` |

`md5(pid + ts + b64 + secret)` 里 `ts` 是 `int`，Python 拼接前必须 `str(timestamp)`，否则 TypeError。

---

## 三、解析层：从 content.json 到题目

### 3.1 云端资源包是「平铺」的，不是嵌套的

这是**最容易踩死人的一个坑**，我在这里卡了很久。

资源包解压后长这样：

```
content.json      ← 题目与答案
content2.json
info.json
material/
  content.mp3
```

也就是**一个包直接摊在根目录**。而 `parse_paper_dir` 的契约是「父目录下的每个子目录算一个包」，因为地区识别靠包数量：

| 资源包数 | 地区 | 题型 |
|---|---|---|
| 3 | 广东高中 | 3 问 5 答 |
| 7 | 广东初中 | 听选 / 回答 / 转述 / 提问 |
| 10 | 北京初中 | 听后选择 / 回答 / 转述 / 朗读 |
| 13 | 北京高中 | 选择 / 记录 / 转述 / 回答 / 朗读 |

所以每份 ZIP 必须解压到**自己的子目录**：

```python
client.extract_zip(data, os.path.join(dest, f"paper_{index:02d}"))
```

如果图省事把所有 ZIP 解到同一个目录，同名文件（`content.json`、`info.json`、`material/`）会互相覆盖，最后只剩一份——表现出来就是「30 多题的卷子只识别出几道题」。

### 3.2 有些包会多套一层包装目录

少数资源包解开后是 `wrapped/content.json`。解析器会把 `wrapped` 当包、在里面找不到 `content.json`，整包跳过。所以解压后要做一次压平：

```python
def _paper_root(root: str) -> str:
    """找到真正含 content.json 的那一层。"""
    current = root
    for _ in range(4):
        if _has_package_files(current):
            return current
        entries = [e for e in os.listdir(current) if not e.startswith(".")]
        if len(entries) != 1:
            return current
        candidate = os.path.join(current, entries[0])
        if not os.path.isdir(candidate):
            return current
        current = candidate
    return current
```

注意语义：返回的是**包根本身**（含 `content.json` 的目录），不是父目录。

### 3.3 structure_type 决定怎么取答案

`content.json` 的结构随题型变化，靠 `structure_type` 分发：

| structure_type | 答案在哪 |
|---|---|
| `collector.choose` | `info.xtlist[].answer`，选项在 `xxlist[]` |
| `collector.role` / `dialogue` / `3q5a` | `info.question[].std[].value` |
| `collector.fill` | `info.std[].value` |
| `collector.picture` | `info.std[].value`，标题在 `topic` |
| `collector.read` | 无答案，朗读原文在 `info.value` |
| `collector.word` | 文本在 `info.value` |

文本还要清洗：去掉 `ets_th{n}` 前缀、剥 HTML 标签、去零宽空格 `\u200B`、`</p><p>` 转换行。

---

## 四、官方分值表：最关键的发现

### 4.1 别去 `m/homework/struct` 找模板

我一开始按 `AutoCompleteEngine.kt` 的思路，调 `m/homework/struct` 想拿官方模板包地址，结果这个作业一直返回 `91002 作业不存在`，于是误判成「拿不到官方分值」，只能把卷面分摊平到题数上（35 ÷ 32 ≈ 1.09 分/题）。

**真正的地址在作业列表里**。`g/homework/list` 返回的每一项都带着：

```json
{
  "id": "111999727",
  "total_point": 35.0,          ← 官方卷面总分
  "engine_area": "shanghai",    ← 考试地区
  "struct": {
    "set_name": "复旦附属中学高二英语听说测试07",
    "template": {               ← 官方模板包！
      "id": "1437",
      "size": 10413064,
      "url": "2df451b085261be6e86c325030d978d2.zip"
    },
    "contents": [
      {
        "code_id": "st1",           ← 模板里的 {{st1}} 指的就是它
        "real_id": "526803",        ← 对应 content.json 的 info.stid
        "group_name": "Section A",
        "first_type_name": "听短对话选答案",
        "url": "460dec49253138eba46ab1f15f3f78ca.zip"
      }
    ]
  }
}
```

下载 `template.url` 解开，里面就有 `res.json`——官方逐题分值表。

### 4.2 res.json 的结构

```json
{
  "set_score": "35",
  "exam_type_list": [
    {
      "exam_type_order": "1",
      "exam_type_name": "Section A",
      "exam_type_collect": "collector.choose",
      "exam_type_score": "10",
      "exam_type_count": "2",
      "exam_list": [
        {
          "exam_id": "{{st1}}",
          "exam_score": "5",
          "exam_count": "5",
          "exam_info": [{"id": "ets_th1", "value": "1."}],
          "question_list": [{
            "question_order": "1",
            "question_count": "5",
            "question_score": "5",
            "evaluation_type": "choose",
            "engine_area": "shanghai"
          }]
        }
      ]
    }
  ]
}
```

映射链：`res.json 的 {{st1}}` → `contents[code_id=st1].real_id=526803` → `content.json 的 info.stid=526803`。

有了这张表，题型名、题数、每包分值、题号顺序全部是官方的。这个上海卷最终跑出来：

| 大题 | 包 | 题数 | 每题 | 小计 |
|---|---|---|---|---|
| Section A | st1, st2 | 5 + 5 | 1.0 | 10 |
| Section B | st3, st4, st5 | 3 + 3 + 4 | 1.5 | 15 |
| 朗读句子 1 / 2 | st6, st7 | 1 / 1 | 0.5 | 1 |
| 朗读段落 | st8 | 1 | 1.0 | 1 |
| 情景提问 | st9 | 2 | 1.0 | 2 |
| 图片描述 | st10 | 1 | 1.5 | 1.5 |
| 快速应答 | st11 | 4 | 0.5 | 2 |
| 简述和回答 | st12 | 2 | 1.25 | 2.5 |
| | | **32 题** | | **35** |

### 4.3 选择题的题干是占位符

`collector.choose` 的 `xt_nr` 字段值就是 `"ets_th1"` 这种占位符，真实的听力材料在 `xt_value`（对话文本）。清洗掉前缀后题干是空字符串。

原来的代码在题干为空时拿答案去补，界面上就成了「题干：C」。正确做法是展示选项：

```python
if not question_text:
    # 选择题题干官方只有 ets_thN 占位符，绝不能拿答案字母冒充题干
    if options:
        question_text = " ".join(options)
```

---

## 五、题目定位：entity_id + order

`m/audio/sync-v2` 靠两个键定位一道题：

- `entity_id`：来自 `content.json` 的 `info.stid`（如 `526803`），**一个包一个**
- `order`：该 `entity_id` 内部的 1-based 题号

所以同一个包的 5 道题共用 `entity_id=526803`，`order` 是 1..5。分节计数必须按 `entity_id` 而不是 `section_order`——多资源包合并后 `section_order` 会重号：

```python
def _section_wise_orders(questions: list) -> list[int]:
    counter: dict[str, int] = {}
    orders: list[int] = []
    for question in questions:
        entity = str(getattr(question, "entity_id", "") or "")
        key = entity or f"sec{int(getattr(question, 'section_order', 0) or 0)}"
        nxt = counter.get(key, 0) + 1
        counter[key] = nxt
        orders.append(nxt)
    return orders
```

优先级：官方 `res.json` 的 `exam_info` 顺序 → 节内 1-based → `sub_order + 1`。

---

## 六、分数怎么算的

### 6.1 两条独立的分数线

这是理解整个系统的关键：**卷面分和过程分是分开的**。

| 线 | 是什么 | 用在哪 |
|---|---|---|
| ISE 分（0–5） | 口语题的语音评分分档 | `sync-v2` 的 `score` 字段 |
| 卷面分 | 该题在整卷里的满分 | `report-score` 的分母 |

官方把 ISE 分按该题满分折算成贡献分。所以**改音频不会改分数**，改 ISE 才会。

### 6.2 分配与配平

目标：卷面总分 × 目标得分率（上限 95%）。

```
full_points        ← 官方 res.json 的每题满分（拿不到才摊平）
target_total       = round2(paper_total × ratio)
all_or_nothing[i]  ← 客观题只能 0 或满分，口语题可在 0–5 连续取值
ise_scores         ← 按题序随机分配，使 Σ贡献分 ≈ target_total
reconcile          ← 迭代收敛到 target_total
```

客观题必须二值化，否则每题 1.09 分这种「半对」在官方口径里不存在，账本会对不上。

### 6.3 账本校验

提交前先在本地算一遍官方会怎么记账，再决定报多少分：

```python
ise_contribs[i] = official_contribution(ise_scores[i], points[i])
recorded[i]     = min(points[i], awarded[i])
```

如果两种口径偏差超过 0.011 分，取较小的那个上报——宁可少报，也别让官方回读的分数低于我们声称的分数。

### 6.4 上报形式

`g/homework/report-score` 的 `homework_score_rate` 是**微单位整数**：

```python
score_rate = round(final_score / paper_total * 1_000_000)   # 95% → 950000
```

---

## 七、提交编排

```
1. 会话            token + parent_account_id
2. 模板            struct.template.url → 下载 → res.json
3. 下载试卷        每包解压到 paper_{NN}，压平包装层
4. 解析            content.json + 官方模板 → 32 题，每题带官方分值
5. checkstart      拿最新 resource_id
6. 预读 info       total_point / score[]（历史作答记录）
7. score-drop      清掉官方旧分，避免叠加
8. 归一            逐题满分（官方模板优先）
9. 分配            目标 ISE + 配平（客观题二值化）
10. ppr-res        绑定题目顺序
11. 逐题 sync-v2   见下
12. set-use-time   上报累计用时
13. report-score   总分（微单位）
14. submit         辅助提交
15. 回读 info      校验官方分数，明显偏低就用同一份载荷重试一次
```

### 11 展开：逐题 sync-v2 做了什么

对每道题：

```
m/file/pre-upload          → upload_file_id
system/oss-config(audio)   → OSS 直传配置
  上传 {id}.mp3            → edge-tts 合成的英文语音（失败才回退静音帧）
scoring.generate_score_xml → 按 ISE 反推五维分 + 逐句逐词逐音素
m/file/pre-upload          → detail_file_id
system/oss-config(xml)     → 上传 {id}.xml
m/audio/sync-v2            → score / score_detail / upload_file_* / detail_file_* / use_time
```

音频由 `tts.py` 合成：`edge-tts`、音色 `en-US-AriaNeural`、`rate=-4%`，输出 24 kHz 单声道
MP3（帧头 `FF F3`）。合成在提交循环之前用 4 线程并发预取，同一句文本在一次任务内只合成
一次（内存字典，不落盘）。任何一句失败都回退 36 字节静音帧
（`bytes([0xFF,0xFB,0x90,0x00]) + bytes(32)`），保证提交链路不因合成失败而中断；连续失败
3 次后本轮直接跳过合成。评分 XML 本地伪造，分数靠 `sync-v2` 直接报。

合成的文本取 `question.tts_text`（`generate_questions` 已把它设为「首个参考答案，缺则题干」），
选择题不合成。这条链路仍然不录音。

---

## 八、接口清单

| 路由 | 用途 | 关键参数 |
|---|---|---|
| `user/login` | 登录 | `phone` / `password` / `device_code` |
| `user/rebind-code` | 设备绑定、token 刷新 | `version=2`、`device_name=1337` |
| `m/ecard/list` | 父账户 | 返回 `body["0"].parent_id` |
| `g/homework/list` | 作业列表 | **含 template / total_point / engine_area** |
| `m/homework/info` | 总分、逐题记录、用时 | `version=2` + `parent_account_id` |
| `g/homework/checkstart` | 最新 resource_id | 只返回 `begin` 时间戳 |
| `g/homework/score-drop` | 清旧分 | `resource_id` / `seq_id` 置空 |
| `g/set/ppr-res` | 绑定题目顺序 | `batch[]` |
| `m/file/pre-upload` | 取文件 id | 返回 `id` |
| `system/oss-config` | OSS 直传配置 | `type=audio|xml` |
| `m/audio/sync-v2` | 逐题报分 | 见第七章 |
| `m/homework/set-use-time` | 上报用时 | `use_time` / `end=1` |
| `g/homework/report-score` | 总分 | `homework_score_rate`（微单位） |
| `m/homework/submit` | 提交 | |

固定常量：`sn=test`、`system=4`、`global_client_version=5.4.5`、`pid=grlx`、`sign_response=1`。

---

## 九、本站的 HTTP 接口

| 路由 | 说明 |
|---|---|
| `GET /` | 单页操作台 |
| `GET /api/state` | 登录态、账号列表、机器码 |
| `POST /api/login` | 登录（需短信验证时返回 428） |
| `POST /api/logout` | 清除会话 |
| `GET /api/homeworks?status=1\|2` | 当前 / 历史作业 |
| `POST /api/parse` | 启动解析任务（只读，不提交），返回 `task_id` |
| `POST /api/auto` | 启动自动完成（**真实提交**），返回 `task_id` |
| `GET /api/task?task_id=` | 单个任务明细（省略 `task_id` 取最新） |
| `GET /api/tasks` | 全部任务摘要 + 在跑数量 |
| `POST /api/stop?task_id=` | 终止指定任务；省略则终止全部 |
| `GET /api/export?task_id=` | 导出 TXT（附件下载，UTF-8 BOM） |

### 9.1 多任务模型

任务表以 `task_id` 为键（`{kind}-{homework_id}-{随机}`），不再有「新任务清空旧任务」。
每个任务带自己的 `threading.Event`，终止是协作式的：

```
下载资源包   每个 64 KB 块检查（client.download(cancel=...)）
语音合成     wait(pending, timeout=0.5) 轮询，取消即 cancel 未开始的 future
逐题提交     每题 sync-v2 之前检查
上报总分     之前检查（一旦 report-score 发出就不再响应终止）
```

终止时若已经发过若干 `sync-v2`，返回 `{cancelled, synced, total}`，界面明说「已提交 N/M 题、
未上报总分」，并提示重跑会用同一份载荷覆盖。

### 9.2 缺题对账

`engine.build_diagnostics()` 把官方模板 `exam_type_list` 按大题名合并成期望值（同名大题在
官方侧会拆成多个 `{{stN}}`，例如北京初中「听后选择」= st2/st3/st4），再与解析结果按
`section_caption` 聚合的实际值逐项比对，输出：

| 字段 | 含义 |
|---|---|
| `sections[]` | 每个大题：期望题数/分值、实际题数/分值、`ok / 缺题 / 整个大题缺失 / 模板外题型` |
| `missing_questions` | 比官方少几题 |
| `missing_sections` | 缺题的大题名 |
| `unparsed_packages` | 有 `content.json` 却没产出任何题目的资源包（按 `entity_id` 判定） |
| `summary` | 一句话结论，界面与 TXT 导出都用它 |

### 9.3 导出

`/api/export` 现算现给，不落盘：解析任务导出题干/选项/答案/参考答语/分值，自动完成任务导出
成绩汇总 + 逐题明细；已终止的任务导出终止说明。任务还在跑就返回 409。


---

## 十、怎么验证而不伤数据

按代价从低到高：

1. **假账号登录**：确认签名栈通（返回 `30001`）。
2. **假登录 + 真密码**：确认设备绑定与 ecard 链路。
3. **只调 `g/homework/list`**：看 `total_point` / `engine_area` / `template` 是否齐全。
4. **只调 `m/homework/info`**：确认 `total_point` 与官方 `score[]`。
5. **点「预览题目与答案」**：完整走一遍下载 → 解密 → 解析 → 官方模板映射，**不发任何写请求**。这一步能验证 90% 的逻辑。
6. **最后才是「开始自动完成」**：真实提交，不可撤销。

第 5 步是关键——它把「能不能解析对」和「要不要提交」彻底解耦了。

---

## 十一、实测结果

2026-11-16 对上海卷「高二(上)期中测试A」跑通完整流程（`/api/auto`），官方回读：

| 项 | 值 |
|---|---|
| 卷面分 | 35.0 |
| 实得 | **32.28（92.2%）** |
| 完整度 | 100 |
| 用时 | 380 秒 |
| 记账行数 | 32（`entity_id` + `order` 全部对上） |

客观题 20 道全部满分（10×1.0 + 10×1.5 = 25 分），口语题按 ISE 折算拿到 7.28 / 10 分。

### 一个已修正的问题

目标设的是 95%（33.25 分），那次实际拿到 92.2%，差 0.97 分。

**原因不是配平算法，而是当时用的是摊平分值。** 那次提交跑在我接入官方模板之前，`full_points` 还是把 35 分摊平到 32 题（约 1.09 分/题），配平按这个摊平口径算总量，官方却按自己的真实满分（1.0 / 1.5 / 0.5 / 1.25）折算 ISE，两边口径不一致，落地就低了。

接入 `struct.template` 之后 `full_points` 与官方一致，两边口径对齐。验证：

- 200 次随机种子（真实卷面结构）：总分区间 33.28 ~ 33.30，达成率 95.09% ~ 95.14%，**0 次低于目标**
- 20 次随机种子（真实试卷 + 官方模板 + 真实客观题标记）：全部 33.28 ~ 33.30

所以 `reconcile_ise_scores_to_target` 的「逐步调格 + 容差收敛」已经够用，不需要改成组合搜索。之前写在这里的「需要贪心或 DP」是误判——问题出在分值来源，不在配平逻辑。

唯一残留是 ±0.05 的舍入抖动（33.28 ~ 33.30 对 33.25），来自 `0.005 * count` 的容差项，属于可接受范围。

---

## 十二、遗留问题

- **地区覆盖**：上海卷（12 包 / 35 分）与北京、广东初中已用真实数据验证。北京高中（13 包）、广东高中（3 包）的解析分支照文档实现，缺真实数据验证。
- **简述和回答的分值**：官方 `exam_score=2.5 / exam_count=2`，摊出来是 1.25 + 1.25，但实际生成的是 1.0 + 1.5（两位小数舍入）。总和 2.5 正确，单题略偏。
- **`libresolver.so`**：原项目部分答案提取托管在 ARM 动态库，没有源码。本站解析器依据公开 Kotlin 代码、文档与真实样例重建，不保证与 native 分支逐位一致。
- **静音音频**：只在 TTS 不可用或单句合成失败时出现（见第七章）。若官方开始校验音频时长或可解码帧数，回退用的静音帧仍是被抓出来的那一类。
- **并行上限**：任务之间没有配额，同时开太多会自动重登互踩（同一账号只允许一个设备在线），建议一次不超过 3-4 个。
