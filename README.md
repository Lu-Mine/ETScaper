# e听说自动完成（网页版）

把 `上游客户端` 那个 Android App 里「云端模式 + 自动完成」的协议链路搬到 PC 上跑，用一个本地网页当操作台。
不装 App、不需要 Root / Shizuku、不需要他们的会员授权。

**实现原理、协议细节、移植方法见 [Tech.md](./Tech.md)。**

## 启动

```bat
start.bat
```

或者手动：

```powershell
cd backend
python -m uvicorn app:app --host 127.0.0.1 --port 8760
```

浏览器打开 <http://127.0.0.1:8760>。

依赖（已装可跳过）：`pip install -r backend/requirements.txt`

## 用法

1. 输入手机号 + 密码登录（走 e听说官方 `/user/login`）。若账号被设备绑定拦住，界面会让你补一个短信验证码。
2. 左侧选「当前作业 / 历史作业」，点一份作业。
3. **预览题目与答案** —— 只下载解析、不提交，先看清这份卷子长什么样。
4. **开始自动完成** —— 设好目标得分率（默认 95%，最高也只能到 95%），确认后真提交。

进度条会实时显示走到哪一步。跑完会给出上报成绩、官方回读分数、用时和逐题明细。

## 它到底做了什么

```
登录 → 取 parent_account_id → 拉作业列表
     → 下载试卷 ZIP（密码由文件尾部 336 字节种子两次 MD5 推出）→ 解压 → 解析 content.json 出题
     → g/homework/checkstart 拿最新 resource_id
     → 官方 res.json 探针（逐题满分的权威来源）
     → m/homework/info 预读（total_point / score[]）
     → g/homework/score-drop 清掉官方旧分
     → 逐题满分归一 → 按目标得分率分配 ISE 分并配平（客观题只能 0 或满分）
     → g/set/ppr-res 绑定题目顺序
     → 逐题：m/file/pre-upload → system/oss-config → 上传静音 mp3 占位 + 伪造评分 XML → m/audio/sync-v2 报分
     → m/homework/set-use-time → g/homework/report-score → m/homework/submit
     → 回读 m/homework/info 校验，官方分数明显偏低就用同一份载荷裸重试一次
```

关键点：**它不录音**。口语题上传的是 4 字节静音 MP3 占位，评分 XML 是本地按 ISE 分反推出来的，
分数是 `sync-v2` 直接报上去的。

签名是 `md5(pid + timestamp + base64(body) + secret)`，`pid` 和 `secret` 写死在官方客户端里，见 `backend/ets100/client.py`。

## 目录

```
backend/
  app.py              FastAPI 控制台（登录 / 作业列表 / 解析 / 自动完成 / 任务轮询）
  ets100/
    client.py         签名、POST、CDN 下载、OSS 直传、ZIP 密码与解压
    auth.py           device_code、登录、设备绑定、ecard、作业列表
    paper.py          试卷解析（structure_type 分发、地区识别、文本清洗）→ 题目列表
    scoring.py        题型分类、ISE 分配与配平、score_detail、评分 XML、官方 res.json 探针
    engine.py         自动完成主流程
    tests_paper.py    解析器自测（用仓库里的北京/广东真实样例）
    tests_scoring.py  评分模块自测
frontend/index.html   单页操作台
start.bat             一键启动
```

自测：

```powershell
cd backend
python -m ets100.tests_paper
python -m ets100.tests_scoring
```

## 已知限制

- **地区覆盖**：北京初中（10 包）与广东初中（7 包）用真实样例验证过。北京高中（13 包）、广东高中（3 包）的解析分支是照文档和结构实现的，缺真实数据验证。
- **`entity_id` 来源**：取 `content.json` 的 `info.stid`，缺失时退回 `real_id` / `entity_id`。这个键和 `order` 一起定位题目，错了会导致整卷提交失败 —— 所以先用「预览题目与答案」确认题目和答案对得上，再提交。
- **原版 Kotlin 的答案提取托管在 `libresolver.so`（只有 ARM 库，没有源码）**，本项目的解析器是依据公开 Kotlin 代码、文档和真实样例重建的，不能声称与 native 分支逐位一致。
- **多份资源包合并**：所有资源包解压到同一根目录后整体解析一次（地区识别靠根目录下的资源文件夹数量，拆开就判不出地区）。
- 目标得分率上限 95%，实际配平会有 ±0.01 的舍入抖动（原版同样如此）。

## 注意

自动完成会以你自己的账号**真实提交**，并改写该作业在官方服务端的成绩，提交后不可恢复。
账号密码保存在 `backend/session.json`（明文，本地文件），不用了删掉即可。
