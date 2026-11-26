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

| 环境变量 | 作用 | 是否必填 |
|---|---|---|
| `ETS100_SECRET_KEY` | 云端请求的签名密钥，取自你所使用的官方客户端。**本项目不随源码分发**，需自行提供 | 必填 |
| `ETSCAPER_SITE_PASSWORD` | 控制台访问口令。未设置时每次启动生成随机临时口令并打印到控制台 | 可选 |

把上面两个变量写进 `backend/.env.local`（该文件已被 `.gitignore` 排除），`start.bat` / `start-dev.bat` 会自动加载。

### 如何获得 `ETS100_SECRET_KEY`

它是官方客户端用于请求签名的固定字符串（`sign = md5(pid + 时间戳 + body_b64 + secret)`）。本项目不附带该值，可通过两种途径取得：

- **社区公开实现**：上游项目及其仍公开的早期分支（如 [`th-dd/Fuck_ets100`](https://github.com/th-dd/Fuck_ets100)）的源码中可见其取值，位置见 `app/src/main/java/com/shuaiqiu/fuckets100/ETS100ApiClient.kt` 的 `SECRET_KEY` 常量
- **官方客户端**：从你所使用的客户端实现中提取

该值属于服务方的协议参数，开源许可证（含 GPL）并不覆盖它。请在你自己的账号授权范围内使用，并自行承担相应责任。

## 📚 相关文档

- **协议与实现细节**：[Tech.md](Tech.md)
- **产品与设计规范**：[PRODUCT.md](PRODUCT.md) · [DESIGN.md](DESIGN.md)

## 🙏 致谢

本项目的协议链路探索，最初参考了社区已有的 e 听说（ETS100）逆向实现：

- [`laststudio/Fuck_ets100`](https://github.com/laststudio/Fuck_ets100) —— 早期以 GPL-3.0 发布，现已闭源
- [`th-dd/Fuck_ets100`](https://github.com/th-dd/Fuck_ets100) —— 保留了早期 GPL-3.0 版本的源码

这些工作在云端协议结构、设备绑定流程与试卷包解密方向上提供了先导性的说明，省去了大量试错。本项目的 Python 实现为独立编写、未复制其源码；此致谢出于尊重，不构成任何许可证义务。

## 📄 许可证

[MIT](LICENSE)

本项目为独立实现，仅供个人学习与技术研究使用。使用者需自行承担遵守所在平台服务条款与当地法律法规的责任。
