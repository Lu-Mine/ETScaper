<div align="center">

# ETScaper

把 e听说（ETS100）云端协议搬到浏览器的本地操作台：免装 App、免 Root，支持看答案、对账与可控提交。

![Python](https://img.shields.io/badge/Python-3.12-3776ab?style=flat-square)
![Backend](https://img.shields.io/badge/FastAPI-Uvicorn-059669?style=flat-square)
![UI](https://img.shields.io/badge/Frontend-Single--File%20Web-0f172a?style=flat-square)

</div>

> [!CAUTION]
> 自动完成会以你的账号向官方服务端**真实提交成绩**，提交后不可撤销；建议先用「预览题目与答案」核对后再提交。

## ✨ 核心功能

- 🔐 **会话隔离与防顶号**：浏览器通过独立 Session 隔离不同用户，**不向磁盘保存登录凭据**；浏览本地缓存不触发静默云端请求，同一 ETS 账号同时仅允许运行一个任务
- 📖 **预览解析与缺题对账**：下载解密试卷后直接浏览题干、选项、听力原文与参考答案（支持「完整 / 简洁」双视图），并与官方 `res.json` 逐大题核对是否缺题，支持导出 UTF-8 TXT
- 🎯 **可控自动完成**：支持按**总目标得分率**（最高 95%）或**逐大题自定义目标分**提交，支持自定义作答用时；口语题可选 `edge-tts` 在线合成语音或静音占位
- ⏸️ **多作业与随时终止**：各作业任务独立追踪进度，支持在下载、合成或逐题提交阶段协作式终止，并如实列出已提交题号

## 🚀 快速开始

### 前置条件

- Python 3.12+
- 安装依赖：`pip install -r backend/requirements.txt`

### 启动控制台

```bat
start.bat
```

或手动启动：

```powershell
cd backend
python -m uvicorn app:app --host 127.0.0.1 --port 8760
```

打开浏览器访问 `http://127.0.0.1:8760`。生产环境建议使用单进程入口 `backend/serve.py`（`workers=1`），可通过环境变量 `ETSCAPER_SITE_PASSWORD` 配置访问口令；开发热重载可使用 `start-dev.bat`。

### 运行自测

```powershell
cd backend
python -m ets100.tests_paper
python -m ets100.tests_scoring
python -m ets100.tests_features
python -m ets100.tests_cancel
python tests_api.py
```

## ⚙️ 配置

云端请求的签名密钥（`ETS100_SECRET_KEY`）已经内置：[`backend/ets100/client.py`](backend/ets100/client.py) 与 Android 的 [`app/build.gradle.kts`](android/app/build.gradle.kts) 各写死一份，两处取值相同。克隆下来直接能跑，不需要环境变量或 `local.properties`。

唯一可选的是控制台访问口令：

| 环境变量 | 作用 | 是否必填 |
|---|---|---|
| `ETSCAPER_SITE_PASSWORD` | 控制台访问口令。未设置时每次启动生成随机临时口令并打印到控制台 | 可选 |
| `XLUMI_NOTIFY_URL` | 统一通知服务地址，默认 `https://n0t1fy.xlumi.cn`；本地联调改成 `http://127.0.0.1:8787` | 可选 |
| `XLUMI_NOTIFY_TOKEN` | 事件上报 token，与服务端 `SOURCE_TOKEN_XLUMI_APPS` 同一个值（也接受直接用后者这一变量名）。未配置时**完全不上报** | 可选 |
| `XLUMI_NOTIFY_ENVIRONMENT` | 事件里带的环境标记，默认 `prod` | 可选 |
| `ETSCAPER_NOTIFY_TASK_KINDS` | 收尾时上报的任务类型，默认 `auto,parse`；预解析这类后台缓存任务不推 | 可选 |
| `ETSCAPER_NOTIFY_ACCOUNTS` | 只推这些 ETS 账号（`parent_account_id` 或手机号）的任务；为空表示不限 | 可选 |
| `ETSCAPER_SITE_URL` | 消息里附带的站点链接，如 `https://ets.xlumi.cn`；留空则不带链接 | 可选 |

#### 长任务终态上报

任务状态在 `backend/app.py` 的 `_finish` 落定为 `done` / `error` 时，由 `backend/xlumi_notify.py` 往统一通知服务推一条 `task.finished` / `task.failed`，`meta` 带 `project_id`、`task_id`、`kind`、`duration_seconds`：

- 投递在锁外、守护线程里发出，异常只打印一行日志，**不影响任务本身**；没配 token 时静默跳过。
- 只推绑定过 ETS 账号的本人长任务；用户主动终止（`stopped`）、后台预解析、以及一次任务的重复收尾都不推。
- 上报字段在客户端按白名单收口，试卷内容、正文、原始日志、凭据类字段不可能进报文。

本地验证（先起通知服务，再让它自己发一条）：

```powershell
# 1) 起本地通知服务（mock 钉钉出口）
python -m xlumi_notify serve --dev   # 在 xLumi-Notify 仓库里执行，监听 127.0.0.1:8787

# 2) 在 ETScaper 里带上 token 起服务
$env:XLUMI_NOTIFY_URL="http://127.0.0.1:8787"
$env:XLUMI_NOTIFY_TOKEN="dev-token-xlumi-apps"
python -m uvicorn app:app --host 127.0.0.1 --port 8760   # 在 backend/ 下执行

# 3) 跑一次「解析试卷」长任务，任务收尾后通知服务应打印 task.finished 事件
#    纯静态验证：python tests_api.py 里的 test_task_terminal_notify 覆盖了缺 token / done / failed / stopped / kind 白名单 / 账号白名单
```

写进 `backend/.env.local`（该文件已被 `.gitignore` 排除）即可，`start.bat` / `start-dev.bat` 会自动加载。

## 📚 相关文档

- **协议与实现细节**：[Tech.md](Tech.md)
- **产品与设计规范**：[PRODUCT.md](PRODUCT.md) · [DESIGN.md](DESIGN.md)
- **原生 Android 客户端方案**：[ANDROID.md](ANDROID.md)

## 🙏 致谢

本项目的协议链路探索，最初参考了社区已有的 e 听说（ETS100）逆向实现：

- [`laststudio/Fuck_ets100`](https://github.com/laststudio/Fuck_ets100) —— 早期以 GPL-3.0 发布，现已闭源
- [`th-dd/Fuck_ets100`](https://github.com/th-dd/Fuck_ets100) —— 保留了早期 GPL-3.0 版本的源码

这些工作在云端协议结构、设备绑定流程与试卷包解密方向上提供了先导性的说明，省去了大量试错。本项目的 Python 实现为独立编写、未复制其源码；此致谢出于尊重，不构成任何许可证义务。

## 📄 许可证

[MIT](LICENSE)

本项目为独立实现，仅供个人学习与技术研究使用。使用者需自行承担遵守所在平台服务条款与当地法律法规的责任。
